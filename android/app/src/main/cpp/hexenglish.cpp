#include <jni.h>
#include <android/log.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <string>
#include <vector>

#include "transcribe.h"

// Labs dictation models through transcribe.cpp 0.6.0, on the CPU only, from the file ModelStore verified, in
// libhexenglish.so. The Parakeet entry points are the former Faster English dictation engine's, kept working
// unchanged; the CohereNano entry points are 14-language dictation's (Labs), loaded only while that switch on
// routes a dictation to them. Today's Parakeet (sherpa-onnx, Parakeet.kt) does not call this library.

// The dictation the person discarded (✕, or Home's Cancel), by MicCapture's job number, as in hexspeech.cpp.
// transcribe.cpp asks before each stretch of speech it decodes, so a discarded dictation ends there.
static std::atomic<jlong> abandoned{0};
// Why the last load failed (transcribe_status), so the app can tell running out of memory from an unusable file.
// One per engine: whichever model was loaded last.
static std::atomic<int> failure{TRANSCRIBE_OK};
static std::atomic<int> cohereFailure{TRANSCRIBE_OK};

static void silenceLog() {
    // Nothing transcribe.cpp logs reaches logcat: some of it names words it heard.
    static const bool quiet = [] {
        transcribe_log_set([](transcribe_log_level, const char *, void *) {}, nullptr);
        return true;
    }();
    (void) quiet;
}

static jlong openSession(JNIEnv *env, jstring file, jint threads, std::atomic<int> &lastFailure) {
    silenceLog();
    const char *path = env->GetStringUTFChars(file, nullptr);
    if (!path) { lastFailure.store(TRANSCRIBE_ERR_OOM); return 0; }
    transcribe_model_load_params load;
    transcribe_model_load_params_init(&load);
    load.backend = TRANSCRIBE_BACKEND_CPU;
    transcribe_session_params options;
    transcribe_session_params_init(&options);
    options.n_threads = std::clamp<int>(threads, 1, 4);
    transcribe_session *session = nullptr;
    const transcribe_status status = transcribe_open(path, &load, &options, &session);
    env->ReleaseStringUTFChars(file, path);
    lastFailure.store(status);
    return status == TRANSCRIBE_OK ? reinterpret_cast<jlong>(session) : 0;
}

static bool readPcm(JNIEnv *env, jshortArray samples, jint count, std::vector<float> &pcm) {
    pcm.resize(count);
    jshort page[2048];
    for (int i = 0; i < count; i += 2048) {
        const int n = std::min(2048, count - i);
        env->GetShortArrayRegion(samples, i, n, page);
        if (env->ExceptionCheck()) return false;
        for (int j = 0; j < n; ++j) pcm[i + j] = page[j] / 32768.0f;
    }
    return true;
}

static jbyteArray toBytes(JNIEnv *env, const std::string &bytes) {
    // JNI's modified UTF-8 is not standard UTF-8 (notably for supplementary code points).
    auto result = env->NewByteArray(static_cast<jsize>(bytes.size()));
    if (result) env->SetByteArrayRegion(result, 0, static_cast<jsize>(bytes.size()), reinterpret_cast<const jbyte *>(bytes.data()));
    return result;
}

static void setAbort(transcribe_session *session, const jlong *job) {
    transcribe_set_abort_callback(session, [](void *mine) { return abandoned.load() == *static_cast<const jlong *>(mine); },
                                  const_cast<jlong *>(job));
}

extern "C" JNIEXPORT jlong JNICALL
Java_ly_anoma_hex_speech_Parakeet_load(JNIEnv *env, jobject, jstring file, jint threads) {
    return openSession(env, file, threads, failure);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_ly_anoma_hex_speech_Parakeet_outOfMemory(JNIEnv *, jobject) { return failure.load() == TRANSCRIBE_ERR_OOM; }

extern "C" JNIEXPORT void JNICALL
Java_ly_anoma_hex_speech_Parakeet_free(JNIEnv *, jobject, jlong handle) {
    transcribe_session_free(reinterpret_cast<transcribe_session *>(handle));
}

extern "C" JNIEXPORT void JNICALL
Java_ly_anoma_hex_speech_Parakeet_abort(JNIEnv *, jobject, jlong job) { abandoned.store(job); }

extern "C" JNIEXPORT jbyteArray JNICALL
Java_ly_anoma_hex_speech_Parakeet_decode(JNIEnv *env, jobject, jlong handle, jshortArray samples, jint count,
                                          jobjectArray vocabulary, jlong job) {
    auto session = reinterpret_cast<transcribe_session *>(handle);
    if (!session || count < 1 || count > env->GetArrayLength(samples)) return nullptr;
    std::vector<float> pcm;
    if (!readPcm(env, samples, count, pcm)) return nullptr;
    // Custom vocabulary: transcribe.cpp rescores Parakeet's reading of these terms, in priority order.
    std::vector<std::string> terms;
    const jsize n = vocabulary ? env->GetArrayLength(vocabulary) : 0;
    for (jsize i = 0; i < n; ++i) {
        auto term = static_cast<jstring>(env->GetObjectArrayElement(vocabulary, i));
        if (!term) continue;
        const char *chars = env->GetStringUTFChars(term, nullptr);
        if (chars) { terms.emplace_back(chars); env->ReleaseStringUTFChars(term, chars); }
        env->DeleteLocalRef(term);
        if (env->ExceptionCheck()) return nullptr;
    }
    std::vector<const char *> words;
    for (const auto &term : terms) words.push_back(term.c_str());
    transcribe_run_params params;
    transcribe_run_params_init(&params);
    params.vocabulary = words.empty() ? nullptr : words.data();
    params.n_vocabulary = static_cast<int32_t>(words.size());
    // Each word's start and end, for SentenceEnds (Kotlin): the text is the same with or without them, and they cost
    // no measurable time.
    params.timestamps = TRANSCRIBE_TIMESTAMPS_WORD;
    setAbort(session, &job);
#ifndef NDEBUG
    const auto started = std::chrono::steady_clock::now();
#endif
    const transcribe_status status = transcribe_run(session, pcm.data(), count, &params);
    transcribe_set_abort_callback(session, nullptr, nullptr);
#ifndef NDEBUG
    // As hexspeech.cpp's line: the engine and outcome only, never audio or words.
    const auto ms = std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now() - started).count();
    __android_log_print(ANDROID_LOG_DEBUG, "HexSpeech", "english %s in %lld ms, %d samples, %d terms",
                        status == TRANSCRIBE_OK ? "complete" : status == TRANSCRIBE_ERR_ABORTED ? "abandoned" : "failed",
                        static_cast<long long>(ms), count, static_cast<int>(words.size()));
#endif
    if (status != TRANSCRIBE_OK) return nullptr;
    const char *text = transcribe_full_text(session);
    if (!text) return nullptr;
    // The text on the first line, then one "start\tend\tword" line (milliseconds) per word.
    std::string bytes(text);
    for (char &ch : bytes) if (ch == '\n') ch = ' ';
    const int n_words = transcribe_n_words(session);
    for (int i = 0; i < n_words; ++i) {
        transcribe_word word;
        transcribe_word_init(&word);
        if (transcribe_get_word(session, i, &word) != TRANSCRIBE_OK || !word.text) continue;
        bytes += '\n' + std::to_string(word.t0_ms) + '\t' + std::to_string(word.t1_ms) + '\t' + word.text;
    }
    return toBytes(env, bytes);
}

// 14-language dictation (Labs): Cohere Transcribe 2 Nano through transcribe.cpp, same session shape as Parakeet
// above. Long audio needs no splitting here: cohere_v2 reports no hard input limit (max_audio_ms 0,
// TRANSCRIBE_FEATURE_LONG_FORM) and its own energy chunker cuts audio over its single-pass limit into pieces of
// at most 35 s inside transcribe_run, so a whole 60 s dictation goes in one call.

extern "C" JNIEXPORT jlong JNICALL
Java_ly_anoma_hex_speech_CohereNano_load(JNIEnv *env, jobject, jstring file, jint threads) {
    return openSession(env, file, threads, cohereFailure);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_ly_anoma_hex_speech_CohereNano_outOfMemory(JNIEnv *, jobject) { return cohereFailure.load() == TRANSCRIBE_ERR_OOM; }

extern "C" JNIEXPORT void JNICALL
Java_ly_anoma_hex_speech_CohereNano_free(JNIEnv *, jobject, jlong handle) {
    transcribe_session_free(reinterpret_cast<transcribe_session *>(handle));
}

extern "C" JNIEXPORT void JNICALL
Java_ly_anoma_hex_speech_CohereNano_abort(JNIEnv *, jobject, jlong job) { abandoned.store(job); }

extern "C" JNIEXPORT jbyteArray JNICALL
Java_ly_anoma_hex_speech_CohereNano_decode(JNIEnv *env, jobject, jlong handle, jshortArray samples, jint count,
                                            jstring language, jlong job) {
    auto session = reinterpret_cast<transcribe_session *>(handle);
    if (!session || count < 1 || count > env->GetArrayLength(samples)) return nullptr;
    std::vector<float> pcm;
    if (!readPcm(env, samples, count, pcm)) return nullptr;
    const char *hint = language ? env->GetStringUTFChars(language, nullptr) : nullptr;
    if (language && !hint) return nullptr;
    transcribe_run_params params;
    transcribe_run_params_init(&params);
    params.language = hint;
    // Only the text is used, so no word alignment is asked for (timestamps NONE skips it in cohere_v2).
    params.timestamps = TRANSCRIBE_TIMESTAMPS_NONE;
    // No vocabulary or prompt: cohere_v2 advertises neither (FEATURE_VOCABULARY and FEATURE_CONTEXT_PROMPT are
    // false; a prompt would only be ignored with a warning), so custom words are never passed. transcript_style
    // stays at its default, which cohere_v2 resolves to verbatim: Hex's own styles trim or keep what was said.
    setAbort(session, &job);
#ifndef NDEBUG
    const auto started = std::chrono::steady_clock::now();
#endif
    const transcribe_status status = transcribe_run(session, pcm.data(), count, &params);
    transcribe_set_abort_callback(session, nullptr, nullptr);
    if (hint) env->ReleaseStringUTFChars(language, hint);
#ifndef NDEBUG
    const auto ms = std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now() - started).count();
    __android_log_print(ANDROID_LOG_DEBUG, "HexSpeech", "fourteen-language %s in %lld ms, %d samples",
                        status == TRANSCRIBE_OK ? "complete" : status == TRANSCRIBE_ERR_ABORTED ? "abandoned" : "failed",
                        static_cast<long long>(ms), count);
#endif
    // Any non-OK status (abandoned, truncated output, backend failure) is a failure here: the caller falls back
    // to today's model on the same audio rather than inserting a partial transcript.
    if (status != TRANSCRIBE_OK) return nullptr;
    const char *text = transcribe_full_text(session);
    if (!text) return nullptr;
    std::string bytes(text);
    for (char &ch : bytes) if (ch == '\n') ch = ' ';
    return toBytes(env, bytes);
}
