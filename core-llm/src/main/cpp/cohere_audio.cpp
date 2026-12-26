#include "cohere_v2.h"
#include "llama_jni.h"
#include <cstdlib>
#include <cstring>
#include <memory>
#include <stdexcept>
#include <vector>

extern "C" JNIEXPORT jlong JNICALL Java_app_plamotranslate_llm_LlamaNative_nativeLoadCohere(
        JNIEnv *env, jobject, jstring path, jint threads) {
    try {
        // エンコーダーの自己注意を ggml_flash_attn_ext で計算させない（CrispASR は CPU では既定で使う）。ggml の CPU 実装は、
        // 問い合わせの行が64（音声約5.1秒）以上になると64行のタイル単位の計算に切り替わり、スレッドに分けた行が64に
        // 満たない分を0で埋めて計算するので、5秒を超える音声の書き起こしが遅くなる
        // （docs/判断/2026-12-14_Cohereのエンコーダーの自己注意をflash_attn_extで計算しない.md）。
        // 切り替えの口は CrispASR が読む環境変数だけなので、モデルを読み込む前に設定する。
        setenv("CRISPASR_COHERE_V2_ENC_FLASH", "0", 1);
        auto params = cohere_v2_context_default_params();
        params.n_threads = threads;
        params.verbosity = 0;
        auto model = cohere_v2_init_from_file(to_std_string(env, path).c_str(), params);
        if (!model) throw std::runtime_error("Cohere のモデルを読み込めません");
        return reinterpret_cast<jlong>(model);
    } catch (const std::exception &e) {
        if (!env->ExceptionCheck()) env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), e.what());
        return 0;
    }
}

extern "C" JNIEXPORT jbyteArray JNICALL Java_app_plamotranslate_llm_LlamaNative_nativeTranscribeCohere(
        JNIEnv *env, jobject, jlong handle, jobject token, jfloatArray pcm, jstring language, jint threads) {
    auto model = reinterpret_cast<cohere_v2_context *>(handle);
    auto request = env->GetDirectBufferAddress(token);
    // JNI の呼び出しを抜ける前に、要求のバッファへの参照を必ず外す。
    struct Reset {
        cohere_v2_context *model;
        int threads;
        ~Reset() { cohere_v2_configure_cpu(model, threads, nullptr, nullptr); }
    } reset{model, threads};
    try {
        std::vector<float> samples(env->GetArrayLength(pcm));
        env->GetFloatArrayRegion(pcm, 0, samples.size(), samples.data());
        if (env->ExceptionCheck() || audio_request_cancelled(request)) return nullptr;
        auto lang = to_std_string(env, language);
        cohere_v2_configure_cpu(model, threads, audio_request_cancelled, request);
        std::unique_ptr<cohere_v2_result, decltype(&cohere_v2_result_free)> result(
            cohere_v2_transcribe_with_timestamps(model, samples.data(), samples.size(), lang.c_str(), "verbatim", false),
            cohere_v2_result_free);
        if (audio_request_cancelled(request)) return nullptr;
        if (!result || !result->text) throw std::runtime_error("Cohere の書き起こしに失敗しました");
        auto length = static_cast<jsize>(std::strlen(result->text));
        auto bytes = env->NewByteArray(length);
        if (bytes) env->SetByteArrayRegion(bytes, 0, length, reinterpret_cast<const jbyte *>(result->text));
        return bytes;
    } catch (const std::exception &e) {
        if (!env->ExceptionCheck()) env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), e.what());
        return nullptr;
    }
}

extern "C" JNIEXPORT void JNICALL Java_app_plamotranslate_llm_LlamaNative_nativeFreeCohere(JNIEnv *, jobject, jlong handle) {
    cohere_v2_free(reinterpret_cast<cohere_v2_context *>(handle));
}
