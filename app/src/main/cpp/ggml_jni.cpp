// JNI bridge for org.schabi.parakeetype.inference.NativeRuntime: loads ggml's compute backends
// once for the process. llama.cpp (post-processing) and transcribe.cpp (Cohere speech models)
// share this one ggml, so loading them twice would register every CPU device twice.

#include <jni.h>

#include <mutex>
#include <string>

#include "ggml-backend.h"

extern "C" JNIEXPORT void JNICALL
Java_org_schabi_parakeetype_inference_NativeRuntime_loadBackends(JNIEnv * env, jobject, jstring dir) {
    static std::once_flag once;
    const char * c = env->GetStringUTFChars(dir, nullptr);
    std::string path(c);
    env->ReleaseStringUTFChars(dir, c);
    // The CPU backend is one library per instruction-set level; this loads the best one.
    std::call_once(once, [&] { ggml_backend_load_all_from_path(path.c_str()); });
}
