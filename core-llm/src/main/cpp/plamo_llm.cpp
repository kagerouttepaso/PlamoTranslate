// llama.cppのJNIラッパー（docs/設計/翻訳コア.md）。
// Kotlin側の LlamaNative から呼ぶ。1つのハンドルを同時に複数スレッドから使わないこと（Kotlin側で直列化する）。
#if defined(__ANDROID__)
#include <android/log.h>
#include <android/performance_hint.h>
#include <dirent.h>
#include <dlfcn.h>
#include <unistd.h>
#elif defined(_WIN32)
#define NOMINMAX
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <filesystem>
#endif
#include <jni.h>
#include <cerrno>
#include "cpu_affinity.h"

#include <algorithm>
#include <cstdarg>
#include <cstring>
#include <cstdio>
#include <cstdlib>
#include <fstream>
#include <set>
#include <string>
#include <utility>
#include <vector>

#include "ggml-backend.h"
#include "ggml-cpu.h"
#include "llama.h"
#include "llama_jni.h"
#include "mtmd-helper.h"

#define TAG "PlamoTranslate"
#define LOGI(...) plamo_log(LOG_PRIORITY_INFO, __VA_ARGS__)
#define LOGW(...) plamo_log(LOG_PRIORITY_WARN, __VA_ARGS__)
#define LOGE(...) plamo_log(LOG_PRIORITY_ERROR, __VA_ARGS__)

namespace {

#if defined(__ANDROID__)
constexpr int LOG_PRIORITY_INFO = ANDROID_LOG_INFO;
constexpr int LOG_PRIORITY_WARN = ANDROID_LOG_WARN;
constexpr int LOG_PRIORITY_ERROR = ANDROID_LOG_ERROR;
#else
constexpr int LOG_PRIORITY_INFO = 4;
constexpr int LOG_PRIORITY_WARN = 5;
constexpr int LOG_PRIORITY_ERROR = 6;
#endif

// ロガー（docs/設計/アーキテクチャ.md「ログ」）。ネイティブのログも Kotlin の Logs を通し、アプリのファイルにも残す。
// JNI_OnLoad で Java のコールバック（LlamaNative.onNativeLog）を覚えておき、JVM につながっているスレッドからはそこへ渡す。
// llama.cpp の計算スレッドのように JVM につながっていないスレッドからは、つなぎに行かず logcat にだけ出す
// （つないだスレッドは外さないまま終わると異常終了になるため）。
JavaVM *g_vm = nullptr;
jclass g_native_class = nullptr;
jmethodID g_on_native_log = nullptr;

void emit_log(int priority, const char *text) {
    JNIEnv *env = nullptr;
    // 呼んだ側で Java の例外が起きていれば、Java を呼ばない（JNI の決まり）。その例外は呼んだ側が確かめるので消さない
    if (g_vm && g_on_native_log && g_vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) == JNI_OK &&
        !env->ExceptionCheck()) {
        const jsize n = static_cast<jsize>(strlen(text));
        jbyteArray bytes = env->NewByteArray(n);
        if (bytes) {
            env->SetByteArrayRegion(bytes, 0, n, reinterpret_cast<const jbyte *>(text));
            env->CallStaticVoidMethod(g_native_class, g_on_native_log, static_cast<jint>(priority), bytes);
            env->DeleteLocalRef(bytes);
        }
        // ここで起きた例外（配列を作れない、コールバックの失敗）は自分のものなので消して、logcat へ逃がす
        if (!env->ExceptionCheck()) return;
        env->ExceptionClear();
    }
#if defined(__ANDROID__)
    __android_log_write(priority, TAG, text);  // logcat へのフォールバック
#else
    std::fprintf(stderr, "%s: %s\n", TAG, text);
#endif
}

void plamo_log(int priority, const char *format, ...) {
    char buffer[1024];
    va_list args;
    va_start(args, format);
    vsnprintf(buffer, sizeof(buffer), format, args);
    va_end(args);
    emit_log(priority, buffer);
}

// nativeTranslateJobs の戻り値（負の値は失敗）
// -1 は以前の「トークンに分けられない」、-2 は以前の「長すぎる」（今はどちらも onTooLong で依頼ごとに返す）
constexpr jint ERR_DECODE = -3;
constexpr jint ERR_CALLBACK = -4;

// 1トークンの生成にかけたい時間。性能ヒントでこれを目標として伝える（約80トークン/秒）
constexpr int64_t TARGET_TOKEN_NANOS = 12'000'000;

struct Engine {
    llama_model *model = nullptr;
    llama_context *ctx = nullptr;
    llama_batch batch{};
    bool reuse_input = false;
    // 同じ列の直前の入力。生成した部分は次の依頼には使わない。
    std::vector<std::vector<llama_token>> prompts;
    std::vector<llama_token> stop_tokens;  // <|plamo:tag|>、<|plamo:bos|>
    int n_ctx = 0;

    // 常駐スレッドプール。毎回スレッドを作り直さず、性能ヒントの対象を固定できる
    ggml_threadpool *threadpool = nullptr;
    std::vector<int32_t> worker_tids;
    // 性能ヒント（ADPF）。別アプリが前面でもCPUの周波数・配置を上げてもらう
    bool boost = true;
#if defined(__ANDROID__)
    APerformanceHintSession *hint = nullptr;
    pid_t hint_caller = 0;
#endif
    // 初回推論だけ段階とメモリを残し、通常の翻訳のログ量と処理負荷を増やさない。
    bool first_run = true;
};

#if defined(__ANDROID__)
std::set<int32_t> list_threads() {
    std::set<int32_t> tids;
    if (DIR *dir = opendir("/proc/self/task")) {
        while (dirent *e = readdir(dir)) {
            if (e->d_name[0] != '.') tids.insert(atoi(e->d_name));
        }
        closedir(dir);
    }
    return tids;
}

std::string read_first_line(const std::string &path) {
    std::ifstream in(path);
    std::string line;
    std::getline(in, line);
    return line;
}

// 数値はOSが返す単位（kB）のまま残す。読めない項目は「取得不可」とし、0と誤認させない。
std::string memory_field(const char *path, const char *key) {
    std::ifstream in(path);
    std::string line;
    while (std::getline(in, line)) {
        if (line.rfind(key, 0) == 0) return line.substr(strlen(key));
    }
    return "取得不可";
}

void startup_stage(const char *stage) {
    LOGI("起動診断: %s RSS=%s available=%s total=%s", stage,
         memory_field("/proc/self/status", "VmRSS:").c_str(),
         memory_field("/proc/meminfo", "MemAvailable:").c_str(),
         memory_field("/proc/meminfo", "MemTotal:").c_str());
}

// 診断用：自分のプロセスのcpusetと、各コアの現在のクロック（MHz）
std::string cpu_state() {
    std::string s = "cpuset=" + read_first_line("/proc/self/cpuset") + " MHz=";
    for (int i = 0; i < 8; ++i) {
        std::string f = read_first_line("/sys/devices/system/cpu/cpu" + std::to_string(i) + "/cpufreq/scaling_cur_freq");
        s += (i ? "," : "") + (f.empty() ? std::string("?") : std::to_string(atol(f.c_str()) / 1000));
    }
    return s;
}

// 呼び出し元スレッドが変わったら作り直す。作れない端末・状態では null のまま進める
void ensure_hint(Engine *e) {
    const pid_t caller = gettid();
    if (!e->boost) {
        if (e->hint) { APerformanceHint_closeSession(e->hint); e->hint = nullptr; }
        return;
    }
    if (e->hint && e->hint_caller == caller) return;
    if (e->hint) APerformanceHint_closeSession(e->hint);
    std::vector<int32_t> tids = e->worker_tids;
    tids.push_back(caller);
    e->hint = APerformanceHint_createSession(APerformanceHint_getManager(), tids.data(), tids.size(), TARGET_TOKEN_NANOS);
    e->hint_caller = caller;
    if (e->hint) {
        LOGI("性能ヒントを作りました（%zuスレッド）", tids.size());
    } else {
        LOGW("性能ヒントを作れませんでした");
    }
}

void report_hint(Engine *e, int64_t nanos) {
    if (e->hint) APerformanceHint_reportActualWorkDuration(e->hint, nanos);
}

bool has_hint(Engine *e) { return e->hint != nullptr; }
#else
void startup_stage(const char *stage) { LOGI("起動診断: %s", stage); }
std::string cpu_state() { return {}; }
void ensure_hint(Engine *) {}
bool has_hint(Engine *) { return false; }
#endif

// llama_decode を実行し、かかった時間を性能ヒントへ伝える
int decode(Engine *e, llama_batch batch) {
#if defined(__ANDROID__)
    const int64_t t0 = ggml_time_us();
    const int rc = llama_decode(e->ctx, batch);
    report_hint(e, (ggml_time_us() - t0) * 1000);
    return rc;
#else
    return llama_decode(e->ctx, batch);
#endif
}

void log_callback(ggml_log_level level, const char *text, void *) {
    // llama.cppの情報ログは量が多いので、警告以上だけlogcatへ出す
    if (level == GGML_LOG_LEVEL_ERROR) {
        emit_log(LOG_PRIORITY_ERROR, text);
    } else if (level == GGML_LOG_LEVEL_WARN) {
        emit_log(LOG_PRIORITY_WARN, text);
    } else if (level == GGML_LOG_LEVEL_INFO &&
               (strstr(text, "ggml_opencl: OpenCL device:") || strstr(text, "ggml_opencl: OpenCL driver:"))) {
        // 端末による失敗の切り分けに必要な識別情報だけを、既存のログ経路へ渡す。
        emit_log(LOG_PRIORITY_INFO, text);
#if defined(_WIN32)
    } else if (level == GGML_LOG_LEVEL_INFO && strstr(text, "loaded CPU backend from ")) {
        emit_log(LOG_PRIORITY_INFO, text);
    } else if (level == GGML_LOG_LEVEL_INFO && strstr(text, "using device Vulkan")) {
        emit_log(LOG_PRIORITY_INFO, text);
#endif
    }
}

// CPUバックエンド（libggml-cpu-*.so）は実行時に読み込むので、スレッドプールの関数も読み込んだ後に探す
using threadpool_new_fn = decltype(ggml_threadpool_new) *;
using threadpool_free_fn = decltype(ggml_threadpool_free) *;
threadpool_new_fn g_threadpool_new = nullptr;
threadpool_free_fn g_threadpool_free = nullptr;

#if defined(_WIN32)
void load_windows_cpu(const std::string & lib_dir) {
    namespace fs = std::filesystem;
    const auto directory = fs::u8path(lib_dir);
    fs::path best = directory / "ggml-cpu.dll";
    int best_score = 0;
    std::error_code ec;
    for (fs::directory_iterator entry(directory, ec), end; entry != end && !ec; entry.increment(ec)) {
        const auto path = entry->path();
        if (path.extension() != L".dll" || path.filename().native().rfind(L"ggml-cpu-", 0) != 0) continue;
        const auto handle = LoadLibraryW(path.c_str());
        if (!handle) continue;
        const auto score = reinterpret_cast<int (*)()>(GetProcAddress(handle, "ggml_backend_score"));
        const int value = score ? score() : 0;
        FreeLibrary(handle);
        if (value > best_score) {
            best_score = value;
            best = path;
        }
    }
    ggml_backend_load(best.u8string().c_str());
}
#endif

// 読み込んだCPUバックエンドのファイル名（設定の画面に出す）
std::string g_cpu_backend;

}  // namespace

ggml_backend_dev_t gpu_device() {
    auto device = ggml_backend_dev_by_type(GGML_BACKEND_DEVICE_TYPE_GPU);
    return device ? device : ggml_backend_dev_by_type(GGML_BACKEND_DEVICE_TYPE_IGPU);
}

void log_audio_stage(int64_t request, const char *stage) {
    LOGI("ASR #%lld %s", static_cast<long long>(request), stage);
}

namespace {
void find_cpu_functions() {
    ggml_backend_dev_t cpu = ggml_backend_dev_by_type(GGML_BACKEND_DEVICE_TYPE_CPU);
    if (!cpu) {
        LOGE("CPUのバックエンドが見つかりません");
        return;
    }
    ggml_backend_reg_t reg = ggml_backend_dev_backend_reg(cpu);
    g_threadpool_new = (threadpool_new_fn) ggml_backend_reg_get_proc_address(reg, "ggml_threadpool_new");
    g_threadpool_free = (threadpool_free_fn) ggml_backend_reg_get_proc_address(reg, "ggml_threadpool_free");
}

}  // namespace

std::string to_std_string(JNIEnv *env, jstring s) {
#if defined(_WIN32)
    const auto length = env->GetStringLength(s);
    if (length == 0) return {};
    const jchar *chars = env->GetStringChars(s, nullptr);
    if (!chars) return {};
    const auto *wide = reinterpret_cast<const wchar_t *>(chars);
    const int size = WideCharToMultiByte(CP_UTF8, 0, wide, length, nullptr, 0, nullptr, nullptr);
    std::string result(size, '\0');
    if (size > 0) WideCharToMultiByte(CP_UTF8, 0, wide, length, result.data(), size, nullptr, nullptr);
    env->ReleaseStringChars(s, chars);
#else
    const char *chars = env->GetStringUTFChars(s, nullptr);
    std::string result(chars);
    env->ReleaseStringUTFChars(s, chars);
#endif
    return result;
}

namespace {
std::vector<llama_token> tokenize(const llama_vocab *vocab, const std::string &text, bool add_special) {
    // parse_special を有効にしないと <|plamo:tag|> などが特殊トークンにならない
    int n = -llama_tokenize(vocab, text.c_str(), (int32_t) text.size(), nullptr, 0, add_special, true);
    std::vector<llama_token> tokens(std::max(n, 0));
    if (n <= 0 ||
        llama_tokenize(vocab, text.c_str(), (int32_t) text.size(), tokens.data(), n, add_special, true) < 0) {
        tokens.clear();
    }
    return tokens;
}

std::string token_to_piece(const llama_vocab *vocab, llama_token token) {
    char buf[256];
    int n = llama_token_to_piece(vocab, token, buf, sizeof(buf), 0, false);
    if (n >= 0) return {buf, (size_t) n};
    std::string big(-n, '\0');
    n = llama_token_to_piece(vocab, token, big.data(), (int32_t) big.size(), 0, false);
    big.resize(std::max(n, 0));
    return big;
}

}  // namespace

// 温度0の貪欲法。全語彙の候補配列を作らず、独立した列ごとに最大値を求める。
// 最後に先頭から探すことで、最大値が複数あっても llama.cpp と同じ最初の語を選ぶ。
llama_token greedy_token(const float *logits, int count) {
    constexpr int width = 8;
    float maxima[width];
    std::fill_n(maxima, width, logits[0]);
    int i = 0;
    for (; i + width <= count; i += width) {
        for (int j = 0; j < width; ++j) maxima[j] = std::max(maxima[j], logits[i + j]);
    }
    float best = *std::max_element(maxima, maxima + width);
    for (; i < count; ++i) best = std::max(best, logits[i]);
    if (!(best > logits[0])) return 0;
    return (llama_token) (std::find(logits, logits + count, best) - logits);
}

namespace {
// 末尾の不完全なUTF-8の並びを除いた長さを返す。1文字が複数トークンに分かれる場合に備える
size_t complete_utf8_length(const std::string &s) {
    size_t len = s.size();
    // 末尾から最大3バイト戻って、文字の先頭バイトを探す
    for (size_t back = 1; back <= std::min<size_t>(4, len); ++back) {
        auto c = (unsigned char) s[len - back];
        if ((c & 0xC0) == 0x80) continue;  // 継続バイト
        size_t need = (c & 0x80) == 0 ? 1 : (c & 0xE0) == 0xC0 ? 2 : (c & 0xF0) == 0xE0 ? 3 : 4;
        return back >= need ? len : len - back;
    }
    return len;
}

}  // namespace

// ライブラリを読み込んだときに、ログのコールバックを覚える（emit_log）
extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *) {
    JNIEnv *env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK) return JNI_VERSION_1_6;
    jclass cls = env->FindClass("app/plamotranslate/llm/LlamaNative");
    if (cls) {
        g_native_class = static_cast<jclass>(env->NewGlobalRef(cls));
        g_on_native_log = env->GetStaticMethodID(cls, "onNativeLog", "(I[B)V");
        env->DeleteLocalRef(cls);
    }
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        g_on_native_log = nullptr;
    }
    g_vm = vm;
    return JNI_VERSION_1_6;
}

static void reset_cpu_affinity() {
#ifdef __ANDROID__
    auto allowed = [] {
        std::ifstream status("/proc/thread-self/status");
        std::string line;
        while (std::getline(status, line)) {
            if (line.find("Cpus_allowed_list:") == 0) return line.substr(line.find(':') + 1);
        }
        return std::string("?");
    };
    const auto before = allowed();
    if (allow_all_cpus() != 0) {
        LOGW("sched_setaffinity: %s", strerror(errno));
        return;
    }
    const auto after = allowed();
    if (before != after) LOGI("Cpus_allowed_list:%s →%s", before.c_str(), after.c_str());
#endif
}

extern "C" JNIEXPORT void JNICALL
Java_app_plamotranslate_llm_LlamaNative_nativeResetCpuAffinity(JNIEnv *, jobject) {
    reset_cpu_affinity();
}

extern "C" JNIEXPORT void JNICALL
Java_app_plamotranslate_llm_LlamaNative_nativeInitCpu(JNIEnv *env, jobject, jstring jlib_dir, jstring jcpu_variant) {
    const std::string lib_dir = to_std_string(env, jlib_dir);
    llama_log_set(log_callback, nullptr);
    mtmd_helper_log_set(log_callback, nullptr);
    startup_stage("バックエンド初期化 開始");
#if defined(__ANDROID__)
    const std::string cpu_variant = to_std_string(env, jcpu_variant);
    std::string best;
    int best_score = 0;
    if (DIR *dir = opendir(lib_dir.c_str())) {
        while (dirent *e = readdir(dir)) {
            const std::string name = e->d_name;
            if (name.rfind("libggml-cpu", 0) != 0) continue;
            if (!cpu_variant.empty() && name != cpu_variant) continue;
            const std::string full = lib_dir + "/" + name;
            void *handle = dlopen(full.c_str(), RTLD_NOW | RTLD_LOCAL);
            if (!handle) continue;
            using score_fn = int (*)();
            auto score = (score_fn) dlsym(handle, "ggml_backend_score");
            const int s = score ? score() : 0;
            dlclose(handle);
            if (s > best_score) {
                best_score = s;
                best = full;
            }
        }
        closedir(dir);
    }
    if (!best.empty() && ggml_backend_load(best.c_str())) {
        LOGI("CPUのバックエンド: %s（スコア%d）", best.c_str(), best_score);
        g_cpu_backend = best.substr(best.find_last_of('/') + 1);
    } else {
        LOGE("CPUのバックエンドを読み込めませんでした: %s", lib_dir.c_str());
    }
#elif defined(_WIN32)
    load_windows_cpu(lib_dir);
#endif
    if (!ggml_backend_dev_by_type(GGML_BACKEND_DEVICE_TYPE_CPU)) {
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), "CPUのバックエンドを登録できませんでした");
        return;
    }
    llama_backend_init();
    find_cpu_functions();
    startup_stage("バックエンド初期化 完了");
}

extern "C" JNIEXPORT jboolean JNICALL
Java_app_plamotranslate_llm_LlamaNative_nativeRegisterGpu(JNIEnv *env, jobject, jstring jlib_dir) {
    const std::string lib_dir = to_std_string(env, jlib_dir);
#if defined(__ANDROID__)
    ggml_backend_load((lib_dir + "/libggml-opencl.so").c_str());
#elif defined(_WIN32)
    ggml_backend_load((std::filesystem::u8path(lib_dir) / "ggml-vulkan.dll").u8string().c_str());
#endif
    return gpu_device() ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jlong JNICALL
Java_app_plamotranslate_llm_LlamaNative_nativeLoad(JNIEnv *env, jobject, jstring jpath, jint n_ctx, jint n_threads,
                                                   jint n_gpu_layers, jint poll, jboolean use_pool, jboolean use_mmap,
                                                   jboolean boost, jint n_seq_max) {
    const std::string path = to_std_string(env, jpath);
#if defined(_WIN32)
    const auto separator = path.find_last_of("/\\");
#else
    const auto separator = path.find_last_of('/');
#endif
    LOGI("起動診断: model=%s gpu_layers=%d n_ctx=%d", path.substr(separator + 1).c_str(), n_gpu_layers, n_ctx);
    startup_stage("モデル読込 開始");
    llama_model_params mparams = llama_model_default_params();
    // false なら、モデルをメモリマップ（mmap）ではなくメモリへ読み込む
    if (!use_mmap) mparams.load_mode = LLAMA_LOAD_MODE_NONE;
    // 0ならCPUだけ、99なら全層をGPU（OpenCL、Adreno）に載せる
    mparams.n_gpu_layers = n_gpu_layers;
    // CPUだけのときは、GPUのデバイスを一切使わない（計算の一部をGPUへ回す既定の動きも止める）
    ggml_backend_dev_t devices[] = {n_gpu_layers == 0 ? nullptr : gpu_device(), nullptr};
    mparams.devices = devices;
    llama_model *model = llama_model_load_from_file(path.c_str(), mparams);
    if (!model) {
        LOGE("モデルを読めませんでした: %s", path.c_str());
        return 0;
    }

    startup_stage("モデル読込 完了 / コンテキスト作成 開始");
    llama_context_params cparams = llama_context_default_params();
    cparams.n_ctx = n_ctx;
    cparams.n_batch = n_ctx;  // プロンプトを1回のdecodeで処理する
    // 複数の文を同時に訳すためのシーケンスの数（nativeTranslateJobs）。KVキャッシュは全部のシーケンスで1つを分け合うので、
    // 1文だけを訳すときは n_ctx をそのまま使える（分けると1本あたり n_ctx / n_seq になり、長い文が入らない）
    cparams.n_seq_max = n_seq_max;
    // 入力が何トークンでも、次の語の得点が要るのは各列の末尾だけ。
    cparams.n_outputs_max = n_seq_max;
    cparams.n_outputs_max_per_seq = 1;
    cparams.kv_unified = true;
    cparams.n_threads = n_threads;
    cparams.n_threads_batch = n_threads;
    cparams.no_perf = true;
    if (n_gpu_layers == 0) {
        cparams.op_offload = false;
        cparams.offload_kqv = false;
    }
    llama_context *ctx = llama_init_from_model(model, cparams);
    if (!ctx) {
        LOGE("コンテキストを作れませんでした");
        llama_model_free(model);
        return 0;
    }

    startup_stage("コンテキスト作成 完了");
    auto *engine = new Engine();
    engine->model = model;
    engine->ctx = ctx;
    engine->n_ctx = n_ctx;
#if defined(__ANDROID__)
    // 入力を分割したときに出力を照合できたのは Android の CPU。GPU と Windows では全入力を計算する。
    engine->reuse_input = n_gpu_layers == 0;
#endif
    engine->boost = boost;

    // スレッドプールを先に作って常駐させ、増えたスレッドを性能ヒントの対象として覚える
#if defined(__ANDROID__)
    const auto before = list_threads();
#endif
    ggml_threadpool_params tp_params = ggml_threadpool_params_default(n_threads);
    // use_pool が false なら作らず、llama.cppが推論のたびにスレッドを用意する既定の動きにする。
    // poll は処理を待つ間のスピン待機の度合い（0は眠って待つ、既定50）
    tp_params.poll = (uint32_t) poll;
    // プールのスレッドは作成時に呼び出し元の CPU 指定を引き継ぐ。
    if (use_pool && g_threadpool_new) reset_cpu_affinity();
    engine->threadpool = use_pool && g_threadpool_new ? g_threadpool_new(&tp_params) : nullptr;
    if (engine->threadpool) {
        llama_attach_threadpool(ctx, engine->threadpool, engine->threadpool);
#if defined(__ANDROID__)
        for (int32_t tid : list_threads()) {
            if (!before.count(tid)) engine->worker_tids.push_back(tid);
        }
#endif
    }
    engine->batch = llama_batch_init(n_ctx, 0, 1);

    const llama_vocab *vocab = llama_model_get_vocab(model);
    for (const char *stop : {"<|plamo:tag|>", "<|plamo:bos|>"}) {
        auto t = tokenize(vocab, stop, false);
        if (t.size() == 1) {
            engine->stop_tokens.push_back(t[0]);
        } else {
            LOGW("停止トークン %s が1トークンになりません（%zu）", stop, t.size());
        }
    }
    LOGI("モデルを読みました: n_ctx=%d threads=%d gpu_layers=%d 常駐ワーカー=%zu poll=%d mmap=%d ヒント=%d %s", n_ctx,
         n_threads, n_gpu_layers, engine->worker_tids.size(), poll, use_mmap, boost, llama_print_system_info());
    return reinterpret_cast<jlong>(engine);
}

extern "C" JNIEXPORT jstring JNICALL
Java_app_plamotranslate_llm_LlamaNative_nativeCpuBackend(JNIEnv *env, jobject) {
    return env->NewStringUTF(g_cpu_backend.c_str());
}

#if defined(_WIN32)
extern "C" JNIEXPORT jintArray JNICALL
Java_app_plamotranslate_llm_LlamaNative_nativeWindowsCoreClasses(JNIEnv *env, jobject) {
    DWORD size = 0;
    GetLogicalProcessorInformationEx(RelationProcessorCore, nullptr, &size);
    if (size == 0) return nullptr;

    std::vector<unsigned char> buffer(size);
    auto *info = reinterpret_cast<SYSTEM_LOGICAL_PROCESSOR_INFORMATION_EX *>(buffer.data());
    if (!GetLogicalProcessorInformationEx(RelationProcessorCore, info, &size)) return nullptr;

    DWORD_PTR allowed, system;
    if (!GetProcessAffinityMask(GetCurrentProcess(), &allowed, &system)) return nullptr;
    PROCESSOR_NUMBER current{};
    GetCurrentProcessorNumberEx(&current);
    std::vector<jint> classes;
    for (DWORD offset = 0; offset < size;) {
        const auto *core = reinterpret_cast<const SYSTEM_LOGICAL_PROCESSOR_INFORMATION_EX *>(buffer.data() + offset);
        for (WORD i = 0; i < core->Processor.GroupCount; ++i) {
            const auto &group = core->Processor.GroupMask[i];
            if (group.Group != current.Group) continue;
            auto mask = group.Mask & allowed;
            for (int bit = 0; mask; ++bit, mask >>= 1) {
                if (mask & 1) {
                    classes.push_back(current.Group * 64 + bit);
                    classes.push_back(core->Processor.EfficiencyClass);
                    // 同じ物理コアを共有する論理 CPU は、同じレコードに属する。
                    classes.push_back(static_cast<jint>(offset));
                }
            }
        }
        offset += core->Size;
    }
    const auto count = static_cast<jsize>(classes.size());
    auto result = env->NewIntArray(count);
    if (result && count > 0) env->SetIntArrayRegion(result, 0, count, classes.data());
    return result;
}
#endif

extern "C" JNIEXPORT void JNICALL
Java_app_plamotranslate_llm_LlamaNative_nativeFree(JNIEnv *, jobject, jlong handle) {
    auto *engine = reinterpret_cast<Engine *>(handle);
    if (!engine) return;
#if defined(__ANDROID__)
    if (engine->hint) APerformanceHint_closeSession(engine->hint);
#endif
    llama_batch_free(engine->batch);
    llama_free(engine->ctx);
    if (engine->threadpool && g_threadpool_free) g_threadpool_free(engine->threadpool);
    llama_model_free(engine->model);
    delete engine;
}

// 訳す依頼を呼ぶ側から1件ずつ受け取り、最大 n_slots 本のシーケンスで同時に訳す（2026-11-12。docs/設計/翻訳コア.md
// 「複数の文を同時に訳す」）。1回のdecodeで全部のシーケンスを1トークンずつ進めるので、1件ずつ訳すより合計が速い。
// 訳し終わったシーケンスには、ほかのシーケンスの終わりを待たずに、すぐ次の依頼を入れる（作者の指摘「Discordでボットの長文の訳が
// 終わるまで、次の短文の訳が始まらない」。初めは同時に入れた全部が終わるまで次を入れない作りだった）。
//
// callback（Kotlin の LlamaNative.JobCallback）：
//   nextJob() → 次の依頼の番号。無ければ -1。prompt(id) → その依頼のプロンプト。
//   onToken(id, bytes) → 0＝続ける、1＝その依頼だけ止める、2＝全部止める。
//   onFinished(id, complete) → その依頼の生成が終わった。終端に達したときだけ complete。中で次の依頼を足してよい。
//   onTooLong(id) → トークンに分けられなかったか、シーケンス1本分のコンテキストに入らないので訳さなかった
//   （呼ぶ側がシーケンスを減らして訳し直す）。
// 戻り値は全部の依頼を合わせた生成トークン数、または負のエラーコード（ERR_DECODE・ERR_CALLBACK）。
extern "C" JNIEXPORT jint JNICALL
Java_app_plamotranslate_llm_LlamaNative_nativeTranslateJobs(JNIEnv *env, jobject, jlong handle, jint jslots,
                                                            jint max_tokens, jobject callback) {
    auto *engine = reinterpret_cast<Engine *>(handle);
    const bool trace_startup = engine->first_run;
    engine->first_run = false;
    if (trace_startup) startup_stage("初回推論 開始");
    const llama_vocab *vocab = llama_model_get_vocab(engine->model);

    jclass cb_class = env->GetObjectClass(callback);
    jmethodID m_next = env->GetMethodID(cb_class, "nextJob", "()I");
    jmethodID m_prompt = env->GetMethodID(cb_class, "prompt", "(I)Ljava/lang/String;");
    jmethodID m_token = env->GetMethodID(cb_class, "onToken", "(I[B)I");
    jmethodID m_finished = env->GetMethodID(cb_class, "onFinished", "(IZ)V");
    jmethodID m_too_long = env->GetMethodID(cb_class, "onTooLong", "(I)V");
    if (!m_next || !m_prompt || !m_token || !m_finished || !m_too_long) return ERR_CALLBACK;

    const int n_slots = std::clamp<int>(jslots, 1, (int) llama_n_seq_max(engine->ctx));
    // KVキャッシュは全部のシーケンスで1つを分け合う（kv_unified）。シーケンス1本が使える分を均等に決め、合計があふれないようにする
    const int budget = engine->n_ctx / n_slots;

    ensure_hint(engine);
    llama_memory_t memory = llama_get_memory(engine->ctx);
    auto &prompts = engine->prompts;
    if (!engine->reuse_input || (int) prompts.size() != n_slots) {
        // 列あたりの容量が変わるので、前の割り当ては全て無効にする。
        llama_memory_clear(memory, false);
        prompts.assign(n_slots, {});
    }
    const int n_vocab = llama_vocab_n_tokens(vocab);

    struct Slot {
        int job = -1;        // 訳している依頼の番号。-1なら空き
        int n_past = 0;
        int i_logits = -1;   // 直前のdecodeで、このシーケンスの最後のトークンが入っていた位置
        int n_generated = 0;
        int n_predict = 0;
        std::string pending; // 文字の途中で切れたUTF-8
    };
    std::vector<Slot> slots(n_slots);

    // 1回のdecodeに入るのは、各シーケンスの新しいプロンプト（シーケンス1本分まで）か生成の1トークンなので、n_ctx に収まる
    llama_batch &batch = engine->batch;
    auto add = [&batch](llama_token token, int pos, int seq, bool logits) {
        batch.token[batch.n_tokens] = token;
        batch.pos[batch.n_tokens] = pos;
        batch.n_seq_id[batch.n_tokens] = 1;
        batch.seq_id[batch.n_tokens][0] = seq;
        batch.logits[batch.n_tokens] = logits;
        return batch.n_tokens++;
    };
    auto finish = [&](int s, bool complete) {
        env->CallVoidMethod(callback, m_finished, (jint) slots[s].job, complete ? JNI_TRUE : JNI_FALSE);
        llama_memory_seq_rm(memory, s, (int) prompts[s].size(), -1);
        slots[s] = Slot();
    };

    const int64_t t_start = ggml_time_us();
#if defined(_WIN32)
    int64_t first_token_us = 0;
#endif
    int64_t t_decode = 0;
    int total = 0;
    int n_prompt = 0;
    int n_reused = 0;
    int n_jobs = 0;
    int n_max_busy = 0;
    int rc = 0;
    bool stop_all = false;
    int decode_count = 0;
    while (!stop_all) {
        batch.n_tokens = 0;

        // 1. 前のdecodeの結果から、各シーケンスの次のトークンを選ぶ
        for (int s = 0; s < n_slots && !stop_all; ++s) {
            Slot &q = slots[s];
            if (q.job < 0 || q.i_logits < 0) continue;
            const float *logits = llama_get_logits_ith(engine->ctx, q.i_logits);
            if (!logits) {
                rc = ERR_DECODE;
                stop_all = true;
                break;
            }
            const llama_token token = greedy_token(logits, n_vocab);
            if (trace_startup && total == 0) startup_stage("最初のトークン選択 完了");
            q.i_logits = -1;
            if (llama_vocab_is_eog(vocab, token) ||
                std::find(engine->stop_tokens.begin(), engine->stop_tokens.end(), token) != engine->stop_tokens.end()) {
                finish(s, true);
                if (env->ExceptionCheck()) stop_all = true;
                continue;
            }
            ++q.n_generated;
            ++total;
#if defined(_WIN32)
            if (n_slots == 1 && total == 1) first_token_us = ggml_time_us();
#endif
            q.pending += token_to_piece(vocab, token);
            const size_t ready = complete_utf8_length(q.pending);
            if (ready > 0) {
                jbyteArray bytes = env->NewByteArray((jsize) ready);
                env->SetByteArrayRegion(bytes, 0, (jsize) ready, reinterpret_cast<const jbyte *>(q.pending.data()));
                const jint action = env->CallIntMethod(callback, m_token, (jint) q.job, bytes);
                env->DeleteLocalRef(bytes);
                q.pending.erase(0, ready);
                if (env->ExceptionCheck() || action == 2) {
                    stop_all = true;
                    break;
                }
                if (action == 1) {
                    finish(s, false);
                    if (env->ExceptionCheck()) stop_all = true;
                    continue;
                }
            }
            if (q.n_generated >= q.n_predict) {
                finish(s, false);
                if (env->ExceptionCheck()) stop_all = true;
                continue;
            }
            q.i_logits = add(token, q.n_past++, s, true);
        }
        if (stop_all) break;

        // 2. 空いたシーケンスに次の依頼を入れる。プロンプトは、ほかのシーケンスの生成の1トークンと同じdecodeで処理する。
        // 依頼は onFinished の中で足されることがある（訳し直し）ので、一度「無い」と返されても、毎回聞き直す
        // （2026-11-12、一度無いと返された後は聞かず、後から足された訳し直しを取りこぼして訳が空のまま残った）
        bool exhausted = false;
        for (int s = 0; s < n_slots && !exhausted && !stop_all; ++s) {
            Slot &q = slots[s];
            if (q.job >= 0) continue;
            while (true) {
                const jint id = env->CallIntMethod(callback, m_next);
                if (env->ExceptionCheck()) {
                    stop_all = true;
                    break;
                }
                if (id < 0) {
                    exhausted = true;
                    break;
                }
                auto jprompt = (jstring) env->CallObjectMethod(callback, m_prompt, id);
                if (env->ExceptionCheck() || !jprompt) {
                    stop_all = true;
                    break;
                }
                auto tokens = tokenize(vocab, to_std_string(env, jprompt), true);
                env->DeleteLocalRef(jprompt);
                const int n = (int) tokens.size();
                // 原文と同じくらいの長さの訳がシーケンス1本分に入らなければ、途中で切れるので訳さない
                if (n == 0 || budget - n < n) {
                    env->CallVoidMethod(callback, m_too_long, id);
                    if (env->ExceptionCheck()) {
                        stop_all = true;
                        break;
                    }
                    continue;
                }
                // PFML3を組み立てた後のトークンで比較。末尾は次の語の得点を得るため必ず計算する。
                // 試走は同じ文を繰り返すので、完全一致では入力の計算も含めて測る。
                auto &previous = prompts[s];
                int common = 0;
                if (!previous.empty() && previous != tokens && llama_memory_seq_pos_min(memory, s) == 0) {
                    const int limit = std::min({n - 1, (int) previous.size(), llama_memory_seq_pos_max(memory, s) + 1});
                    while (common < limit && tokens[common] == previous[common]) ++common;
                    // 入力の末尾を同じ行位置で処理できるよう、8行単位で再利用する。
                    common = common / 8 * 8;
                }
                if (!previous.empty() && !llama_memory_seq_rm(memory, s, common, -1)) {
                    llama_memory_seq_rm(memory, s, -1, -1);
                    common = 0;
                }
                for (int i = common; i < n; ++i) {
                    const int at = add(tokens[i], i, s, i == n - 1);
                    if (i == n - 1) q.i_logits = at;
                }
                q.job = id;
                q.n_past = n;
                q.n_predict = std::min<int>(max_tokens, budget - n);
                if (engine->reuse_input) previous = std::move(tokens);
                n_prompt += n - common;
                n_reused += common;
                ++n_jobs;
                break;
            }
        }
        if (stop_all || batch.n_tokens == 0) break;

        int busy = 0;
        for (const Slot &q : slots) busy += q.job >= 0;
        n_max_busy = std::max(n_max_busy, busy);
        const int64_t t0 = ggml_time_us();
        if (trace_startup && decode_count < 2) startup_stage(decode_count == 0 ? "入力準備 完了 / 最初の入力計算 開始" : "最初の生成計算 開始");
        if (decode(engine, batch) != 0) {
            if (trace_startup) startup_stage("初回推論 計算エラー");
            rc = ERR_DECODE;
            break;
        }
        if (trace_startup && decode_count < 2) startup_stage(decode_count == 0 ? "最初の入力計算 完了" : "最初の生成計算 完了");
        ++decode_count;
        t_decode += ggml_time_us() - t0;
    }
    // 途中までしか計算していない列を次の依頼に渡さない。
    if (stop_all || rc != 0 || env->ExceptionCheck()) prompts.clear();
    if (env->ExceptionCheck()) return ERR_CALLBACK;
    if (rc != 0) return rc;
    if (trace_startup) startup_stage("初回推論 完了");
    const int64_t t_end = ggml_time_us();
    LOGI("翻訳（同時%d本）: %d件、プロンプト %d トークン、生成 %d トークン、%.0fms（合計 %.1f トークン/秒、最大%d本が同時） ヒント=%s threads=%d 再利用=%d %s",
         n_slots, n_jobs, n_prompt, total, (t_end - t_start) / 1000.0,
         t_end > t_start ? (n_prompt + total) * 1e6 / (double) (t_end - t_start) : 0.0, n_max_busy,
         has_hint(engine) ? "有" : "無", llama_n_threads(engine->ctx), n_reused, cpu_state().c_str());
#if defined(_WIN32)
    if (n_jobs == 1 && total > 1 && first_token_us > 0 && t_end > first_token_us) {
        LOGI("生成: %.1f トークン/秒（最初の生成トークンから終了まで）", (total - 1) * 1e6 / (t_end - first_token_us));
    }
#endif
    return total;
}

// 性能ヒントの有無とスレッド数を、読み直さずに変える（TranslationEngine.configure。会話翻訳が聞いている間の
// スレッド数の切り替えと、デバッグ版の画面翻訳の計測から呼ぶ）
extern "C" JNIEXPORT void JNICALL
Java_app_plamotranslate_llm_LlamaNative_nativeConfigure(JNIEnv *, jobject, jlong handle, jboolean boost, jint n_threads) {
    auto *engine = reinterpret_cast<Engine *>(handle);
    engine->boost = boost;
    if (n_threads > 0) llama_set_n_threads(engine->ctx, n_threads, n_threads);
    LOGI("設定変更: ヒント=%s threads=%d", boost ? "有" : "無", llama_n_threads(engine->ctx));
}
