#pragma once

#include "mtmd.h"

// 呼び手は同じコンテキストでの設定と推論を直列に行う。
extern "C" MTMD_API void plamo_mtmd_set_threads(mtmd_context *ctx, int threads);
