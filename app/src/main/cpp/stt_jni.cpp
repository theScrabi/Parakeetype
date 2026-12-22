// JNI bridge for org.schabi.parakeetype.inference.TranscribeNative: offline speech recognition
// with a transcribe.cpp session (Cohere Transcribe GGUF models). One session is used by one
// thread at a time (the engine's lock).

#include <jni.h>

#include <cmath>
#include <string>
#include <vector>

#include "transcribe.h"

#include <android/log.h>

namespace {

void log_to_logcat(transcribe_log_level level, const char * msg, void *) {
    int prio;
    switch (level) {
        case TRANSCRIBE_LOG_LEVEL_ERROR: prio = ANDROID_LOG_ERROR; break;
        case TRANSCRIBE_LOG_LEVEL_WARN: prio = ANDROID_LOG_WARN; break;
        case TRANSCRIBE_LOG_LEVEL_INFO: prio = ANDROID_LOG_INFO; break;
        default: return;  // debug chatter and continuation lines
    }
    __android_log_write(prio, "transcribe", msg);
}

std::string to_string(JNIEnv * env, jstring s) {
    const char * c = env->GetStringUTFChars(s, nullptr);
    std::string out(c);
    env->ReleaseStringUTFChars(s, c);
    return out;
}

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_org_schabi_parakeetype_inference_TranscribeNative_open(JNIEnv * env, jobject, jstring path, jint threads) {
    transcribe_log_set(log_to_logcat, nullptr);
    transcribe_model_load_params lp;
    transcribe_model_load_params_init(&lp);
    lp.backend = TRANSCRIBE_BACKEND_CPU;
    // Copy the weights into the process instead of memory-mapping the file. Mapped weights are
    // file-backed pages Android reclaims at will, and the first transcription afterwards read
    // them back from storage page by page (slow). A copy stays fast; InferenceService's memory
    // check unloads the whole engine when the system runs low on memory instead.
    lp.no_mmap = true;
    transcribe_session_params sp;
    transcribe_session_params_init(&sp);
    sp.n_threads = threads;
    transcribe_session * session = nullptr;
    transcribe_status st = transcribe_open(to_string(env, path).c_str(), &lp, &sp, &session);
    if (st != TRANSCRIBE_OK) {
        __android_log_print(ANDROID_LOG_ERROR, "transcribe", "transcribe_open: %s", transcribe_status_string(st));
        return 0;
    }
    return reinterpret_cast<jlong>(session);
}

JNIEXPORT void JNICALL
Java_org_schabi_parakeetype_inference_TranscribeNative_close(JNIEnv *, jobject, jlong handle) {
    transcribe_close(reinterpret_cast<transcribe_session *>(handle));
}

/**
 * Transcribes 16 kHz mono PCM ([-1, 1]). [language] is a language code, or null for the model's
 * language detection. Returns the text as UTF-8 (GetStringUTFChars' modified UTF-8 differs for
 * emoji), or null on a failure. confidence[0] receives the geometric mean of the tokens'
 * probabilities, or NaN when the model reports none.
 */
JNIEXPORT jbyteArray JNICALL
Java_org_schabi_parakeetype_inference_TranscribeNative_transcribe(
        JNIEnv * env, jobject, jlong handle, jfloatArray pcm, jstring language, jfloatArray confidence) {
    auto * session = reinterpret_cast<transcribe_session *>(handle);
    const jsize n = env->GetArrayLength(pcm);
    std::vector<float> samples((size_t) n);
    env->GetFloatArrayRegion(pcm, 0, n, samples.data());

    std::string lang;
    transcribe_run_params rp;
    transcribe_run_params_init(&rp);
    rp.timestamps = TRANSCRIBE_TIMESTAMPS_NONE;
    if (language != nullptr) {
        lang = to_string(env, language);
        rp.language = lang.c_str();
    }
    transcribe_status st = transcribe_run(session, samples.data(), (int) n, &rp);
    if (st != TRANSCRIBE_OK) {
        __android_log_print(ANDROID_LOG_ERROR, "transcribe", "transcribe_run: %s", transcribe_status_string(st));
        return nullptr;
    }

    double log_sum = 0.0;
    int counted = 0;
    const int n_tokens = transcribe_n_tokens(session);
    for (int i = 0; i < n_tokens; i++) {
        transcribe_token token;
        transcribe_token_init(&token);
        if (transcribe_get_token(session, i, &token) != TRANSCRIBE_OK) continue;
        if (std::isfinite(token.p) && token.p > 0.0f) {
            log_sum += std::log((double) token.p);
            counted++;
        }
    }
    const float conf = counted > 0 ? (float) std::exp(log_sum / counted) : NAN;
    env->SetFloatArrayRegion(confidence, 0, 1, &conf);

    const char * text = transcribe_full_text(session);
    const jsize len = text != nullptr ? (jsize) std::char_traits<char>::length(text) : 0;
    jbyteArray out = env->NewByteArray(len);
    if (out != nullptr && len > 0) env->SetByteArrayRegion(out, 0, len, reinterpret_cast<const jbyte *>(text));
    return out;
}

} // extern "C"
