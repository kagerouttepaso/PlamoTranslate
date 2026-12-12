#pragma once

#include <jni.h>
#include <string>
#include "ggml-backend.h"
#include "llama.h"

ggml_backend_dev_t gpu_device();
llama_token greedy_token(const float *logits, int count);
std::string to_std_string(JNIEnv *env, jstring value);
bool audio_request_cancelled(void *request);
void log_audio_stage(int64_t request, const char *stage);
