// JNI bridge for org.schabi.parakeetype.postprocess.LlamaNative: greedy generation with a
// llama.cpp model and a reusable prompt prefix (its key/value cache stays in sequence 0).

#include <jni.h>

#include <algorithm>
#include <chrono>
#include <string>
#include <vector>

#include "ggml-backend.h"
#include "llama.h"

#include <android/log.h>

namespace {

struct Llm {
    llama_model * model = nullptr;
    llama_context * ctx = nullptr;
    llama_sampler * sampler = nullptr;
    llama_batch_ext * batch = nullptr;
    const llama_vocab * vocab = nullptr;
    int n_batch = 0;
    // Tokens whose key/values are in the cache at positions [0, prefix.size()).
    std::vector<llama_token> prefix;
};

void log_to_logcat(ggml_log_level level, const char * text, void *) {
    if (level >= GGML_LOG_LEVEL_WARN) __android_log_write(level == GGML_LOG_LEVEL_ERROR ? ANDROID_LOG_ERROR : ANDROID_LOG_WARN, "llama", text);
}

int64_t now_ms() {
    return std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now().time_since_epoch()).count();
}

std::string to_string(JNIEnv * env, jstring s) {
    const char * c = env->GetStringUTFChars(s, nullptr);
    std::string out(c);
    env->ReleaseStringUTFChars(s, c);
    return out;
}

// Text crosses JNI as UTF-8 bytes: GetStringUTFChars gives modified UTF-8, which differs for emoji.
std::vector<llama_token> tokenize(const Llm & llm, const std::string & text) {
    std::vector<llama_token> tokens(text.size() + 16);
    int n = llama_tokenize(llm.vocab, text.data(), (int32_t) text.size(), tokens.data(), (int32_t) tokens.size(), false, true);
    if (n < 0) {
        tokens.resize(-n);
        n = llama_tokenize(llm.vocab, text.data(), (int32_t) text.size(), tokens.data(), (int32_t) tokens.size(), false, true);
    }
    tokens.resize(std::max(n, 0));
    return tokens;
}

std::string bytes(JNIEnv * env, jbyteArray a) {
    jsize n = env->GetArrayLength(a);
    std::string s((size_t) n, '\0');
    env->GetByteArrayRegion(a, 0, n, reinterpret_cast<jbyte *>(s.data()));
    return s;
}

// Runs tokens[from, to) at positions from…to-1 in sequence 0; logits only for the last token.
bool decode(Llm & llm, const std::vector<llama_token> & tokens, size_t from, size_t to) {
    for (size_t start = from; start < to; start += (size_t) llm.n_batch) {
        size_t end = std::min(to, start + (size_t) llm.n_batch);
        llama_batch_ext_clear(llm.batch);
        for (size_t i = start; i < end; i++) {
            int32_t idx = llama_batch_ext_add_token(llm.batch, 0, tokens[i]);
            if (idx < 0) return false;
            llama_pos pos = (llama_pos) i;
            llama_batch_ext_set_pos(llm.batch, idx, &pos);
            llama_batch_ext_set_output_logits(llm.batch, idx, i == to - 1);
        }
        if (llama_process(llm.ctx, LLAMA_PROCESS_TYPE_DECODE, llm.batch) != 0) return false;
    }
    return true;
}

} // namespace

extern "C" {

JNIEXPORT void JNICALL
Java_org_schabi_parakeetype_postprocess_LlamaNative_init(JNIEnv * env, jobject, jstring backendDir) {
    llama_log_set(log_to_logcat, nullptr);
    // The CPU backend is one library per instruction-set level; load the best one.
    ggml_backend_load_all_from_path(to_string(env, backendDir).c_str());
    llama_backend_init();
}

JNIEXPORT jlong JNICALL
Java_org_schabi_parakeetype_postprocess_LlamaNative_load(JNIEnv * env, jobject, jstring path, jint threads, jint nCtx) {
    auto * llm = new Llm();
    llama_model_params mp = llama_model_default_params();
    llm->model = llama_model_load_from_file(to_string(env, path).c_str(), mp);
    if (llm->model == nullptr) { delete llm; return 0; }
    llama_context_params cp = llama_context_default_params();
    cp.n_ctx = (uint32_t) nCtx;
    cp.n_batch = 512;
    cp.n_ubatch = 512;
    cp.n_seq_max = 1;
    cp.n_threads = threads;
    cp.n_threads_batch = threads;
    cp.no_perf = true;
    llm->ctx = llama_init_from_model(llm->model, cp);
    if (llm->ctx == nullptr) { llama_model_free(llm->model); delete llm; return 0; }
    llm->vocab = llama_model_get_vocab(llm->model);
    llm->n_batch = (int) llama_n_batch(llm->ctx);
    llm->batch = llama_batch_ext_init(llm->ctx);
    llm->sampler = llama_sampler_init_greedy();
    return reinterpret_cast<jlong>(llm);
}

JNIEXPORT void JNICALL
Java_org_schabi_parakeetype_postprocess_LlamaNative_free(JNIEnv *, jobject, jlong handle) {
    auto * llm = reinterpret_cast<Llm *>(handle);
    if (llm == nullptr) return;
    llama_sampler_free(llm->sampler);
    llama_batch_ext_free(llm->batch);
    llama_free(llm->ctx);
    llama_model_free(llm->model);
    delete llm;
}

JNIEXPORT jstring JNICALL
Java_org_schabi_parakeetype_postprocess_LlamaNative_metadata(JNIEnv * env, jobject, jlong handle, jstring key) {
    auto * llm = reinterpret_cast<Llm *>(handle);
    char buf[256];
    if (llama_model_meta_val_str(llm->model, to_string(env, key).c_str(), buf, sizeof(buf)) < 0) return nullptr;
    return env->NewStringUTF(buf);
}

JNIEXPORT jint JNICALL
Java_org_schabi_parakeetype_postprocess_LlamaNative_tokenCount(JNIEnv * env, jobject, jlong handle, jbyteArray text) {
    return (jint) tokenize(*reinterpret_cast<Llm *>(handle), bytes(env, text)).size();
}

// Computes and keeps the key/value cache of `prefix`; returns its token count, or -1.
JNIEXPORT jint JNICALL
Java_org_schabi_parakeetype_postprocess_LlamaNative_setPrefix(JNIEnv * env, jobject, jlong handle, jbyteArray prefix) {
    auto * llm = reinterpret_cast<Llm *>(handle);
    std::vector<llama_token> tokens = tokenize(*llm, bytes(env, prefix));
    if (tokens == llm->prefix) return (jint) tokens.size();
    llm->prefix.clear();
    llama_memory_clear(llama_get_memory(llm->ctx), true);
    if (tokens.empty() || !decode(*llm, tokens, 0, tokens.size())) return -1;
    llm->prefix = tokens;
    return (jint) tokens.size();
}

// Greedy generation after `prompt` (UTF-8), reusing the cached prefix when the prompt starts
// with it. Returns the generated UTF-8 bytes, or null on a failure. stats[0..5]: prompt tokens,
// cached tokens, new tokens, hit limit (1/0), prefill ms, decode ms. `cancel.cancelled()` is
// polled before every token; a cancelled generation reports hit limit.
JNIEXPORT jbyteArray JNICALL
Java_org_schabi_parakeetype_postprocess_LlamaNative_generate(
        JNIEnv * env, jobject, jlong handle, jbyteArray prompt, jint maxNewTokens, jobject cancel, jlongArray stats) {
    auto * llm = reinterpret_cast<Llm *>(handle);
    jmethodID cancelled = env->GetMethodID(env->GetObjectClass(cancel), "cancelled", "()Z");
    std::vector<llama_token> tokens = tokenize(*llm, bytes(env, prompt));
    const size_t n_prompt = tokens.size();
    if (n_prompt == 0 || n_prompt + (size_t) maxNewTokens > llama_n_ctx(llm->ctx)) return nullptr;

    size_t keep = llm->prefix.size();
    if (keep >= n_prompt || !std::equal(llm->prefix.begin(), llm->prefix.end(), tokens.begin())) keep = 0;
    llama_memory_t mem = llama_get_memory(llm->ctx);
    llama_memory_seq_rm(mem, 0, (llama_pos) keep, -1);
    if (keep == 0) llm->prefix.clear(); // its cache is gone now

    const int64_t t0 = now_ms();
    if (!decode(*llm, tokens, keep, n_prompt)) return nullptr;
    const int64_t t1 = now_ms();

    std::string out;
    bool hit_limit = true;
    int n_new = 0;
    char piece[256];
    while (n_new < maxNewTokens) {
        if (env->CallBooleanMethod(cancel, cancelled)) break;
        llama_token tok = llama_sampler_sample(llm->sampler, llm->ctx, -1);
        if (llama_vocab_is_eog(llm->vocab, tok)) { hit_limit = false; break; }
        int n = llama_token_to_piece(llm->vocab, tok, piece, sizeof(piece), 0, false);
        if (n > 0) out.append(piece, (size_t) n);
        n_new++;
        tokens.push_back(tok);
        if (!decode(*llm, tokens, tokens.size() - 1, tokens.size())) return nullptr;
    }
    const int64_t t2 = now_ms();
    // Back to just the prefix for the next call.
    llama_memory_seq_rm(mem, 0, (llama_pos) llm->prefix.size(), -1);

    jlong s[6] = {(jlong) n_prompt, (jlong) keep, n_new, hit_limit ? 1 : 0, t1 - t0, t2 - t1};
    env->SetLongArrayRegion(stats, 0, 6, s);
    jbyteArray result = env->NewByteArray((jsize) out.size());
    env->SetByteArrayRegion(result, 0, (jsize) out.size(), reinterpret_cast<const jbyte *>(out.data()));
    return result;
}

} // extern "C"
