// mtmd_context の定義を共有し、内部のメンバー配置に依存せずにスレッド数を変更する。
#include "mtmd.cpp"
#include "mtmd_threads.h"

extern "C" MTMD_API void plamo_mtmd_set_threads(mtmd_context *ctx, int threads) {
    ctx->n_threads = threads;
}
