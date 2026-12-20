// mfa_jni.cpp - JNI surface of the mobile reader engine (studio.primeminutes.core.llm.MfaEngine) and of
// its SentencePiece tokenizer. One engine handle per loaded model; every call on a handle comes
// from the reader's single LLM thread, except nativeCancel.
#include <jni.h>
#include <android/log.h>

#include <algorithm>
#include <cctype>
#include <cstdlib>
#include <memory>
#include <string>
#include <vector>
#include <condition_variable>
#include <mutex>
#include <thread>
#include <omp.h>

#include "mfa_engine.h"
#include "sentencepiece_processor.h"

#define LOG_TAG "primeminutes-mfa"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

// The i8 attention op runs on the statically linked libomp. With affinity on, libomp re-applies the
// CPU mask it captured at start-up whenever it builds a new team; once Android has moved the process
// to another cpuset (background, thermal core offlining) that mask is invalid, sched_setaffinity
// fails and libomp aborts the process (__kmp_fatal in set_system_affinity, seen on the Note10+).
// Must run before the first parallel region, so here at load time.
//
// libomp also shuts itself down when the last thread that used it exits (the reader's worker thread
// ends with each session) and then asserts in __kmp_affinity_initialize when the next session forks
// (SIGABRT on the second reader session in one process, Note10+). A parked thread that joined the
// runtime once keeps it alive for the life of the process.
extern "C" JNIEXPORT jint JNI_OnLoad(JavaVM*, void*) {
    setenv("KMP_AFFINITY", "disabled", 0);
    setenv("KMP_BLOCKTIME", "0", 0);
    setenv("OMP_WAIT_POLICY", "PASSIVE", 0);
    std::thread([] {
        omp_set_num_threads(1);
#pragma omp parallel
        { (void)omp_get_thread_num(); }
        std::mutex m;
        std::condition_variable cv;
        std::unique_lock<std::mutex> lk(m);
        cv.wait(lk, [] { return false; });   // parked for good
    }).detach();
    return JNI_VERSION_1_6;
}

namespace {

std::string str(JNIEnv* env, jstring s) {
    if (!s) return {};
    const char* c = env->GetStringUTFChars(s, nullptr);
    std::string out(c);
    env->ReleaseStringUTFChars(s, c);
    return out;
}

void throwJava(JNIEnv* env, const std::string& msg) {
    jclass c = env->FindClass("java/lang/IllegalStateException");
    if (c) env->ThrowNew(c, msg.c_str());
}

mfa::Engine* engine(jlong h) { return reinterpret_cast<mfa::Engine*>(h); }
sentencepiece::SentencePieceProcessor* tok(jlong h) { return reinterpret_cast<sentencepiece::SentencePieceProcessor*>(h); }

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_studio_primeminutes_core_llm_MfaEngine_nativeLoad(JNIEnv* env, jclass, jstring dir, jstring main, jint ctx,
                                                jint threads, jstring cache, jint backend) {
    try {
        auto* e = new mfa::Engine(str(env, dir), str(env, main), ctx, threads, str(env, cache), backend);
        LOGI("loaded %s, context %d, kv %s", str(env, main).c_str(), e->context(), e->per_token_kv() ? "per-token" : "per-tensor");
        return reinterpret_cast<jlong>(e);
    } catch (const std::exception& ex) {
        LOGE("load failed: %s", ex.what());
        throwJava(env, std::string("mobile reader load failed: ") + ex.what());
        return 0;
    }
}

// Returns the generated ids; streams each one to callback.onToken(int): Boolean (false stops).
JNIEXPORT jintArray JNICALL
Java_studio_primeminutes_core_llm_MfaEngine_nativeGenerate(JNIEnv* env, jclass, jlong h, jintArray jids, jint maxNew,
                                                    jfloat temp, jint topK, jfloat topP, jint seed, jobject cb,
                                                    jdoubleArray jstats) {
    if (!h) { throwJava(env, "engine not loaded"); return nullptr; }
    const jsize n = env->GetArrayLength(jids);
    std::vector<int> ids(n);
    env->GetIntArrayRegion(jids, 0, n, reinterpret_cast<jint*>(ids.data()));
    jmethodID onToken = nullptr;
    if (cb) onToken = env->GetMethodID(env->GetObjectClass(cb), "onToken", "(I)Z");
    mfa::Stats st;
    std::vector<int> out;
    try {
        out = engine(h)->generate(ids, maxNew, temp, topK, topP, (unsigned)seed,
            [&](int t) -> bool {
                if (!onToken) return true;
                const jboolean go = env->CallBooleanMethod(cb, onToken, (jint)t);
                if (env->ExceptionCheck()) return false;
                return go == JNI_TRUE;
            }, &st);
    } catch (const std::exception& ex) {
        throwJava(env, ex.what());
        return nullptr;
    }
    if (env->ExceptionCheck()) return nullptr;
    if (jstats && env->GetArrayLength(jstats) >= 5) {
        const double s[5] = {(double)st.prefilled, (double)st.reused, (double)st.generated, st.prefill_s, st.decode_s};
        env->SetDoubleArrayRegion(jstats, 0, 5, s);
    }
    jintArray arr = env->NewIntArray((jsize)out.size());
    env->SetIntArrayRegion(arr, 0, (jsize)out.size(), reinterpret_cast<const jint*>(out.data()));
    return arr;
}

// The full sampler (sampler.h). f = [temp, top_p, repeat_penalty, dry_multiplier, dry_base, min_p, softcap];
// i = [top_k, seed, repeat_last_n, dry_allowed_length, dry_last_n, chain, history_prompt_tail]. Arrays may be null.
JNIEXPORT jintArray JNICALL
Java_studio_primeminutes_core_llm_MfaEngine_nativeGenerateEx(JNIEnv* env, jclass, jlong h, jintArray jids, jint maxNew,
                                                    jfloatArray jf, jintArray ji, jintArray jbreakers,
                                                    jintArray jbiasIds, jfloatArray jbiasVals, jintArray jban,
                                                    jintArray jseed, jobject cb, jdoubleArray jstats) {
    if (!h) { throwJava(env, "engine not loaded"); return nullptr; }
    auto ivec = [&](jintArray a) {
        std::vector<int> v;
        if (!a) return v;
        v.resize(env->GetArrayLength(a));
        env->GetIntArrayRegion(a, 0, (jsize)v.size(), reinterpret_cast<jint*>(v.data()));
        return v;
    };
    auto fvec = [&](jfloatArray a) {
        std::vector<float> v;
        if (!a) return v;
        v.resize(env->GetArrayLength(a));
        env->GetFloatArrayRegion(a, 0, (jsize)v.size(), v.data());
        return v;
    };
    const std::vector<int> ids = ivec(jids), iv = ivec(ji), biasIds = ivec(jbiasIds);
    const std::vector<float> fv = fvec(jf), biasVals = fvec(jbiasVals);
    if (fv.size() < 7 || iv.size() < 7 || biasIds.size() != biasVals.size()) { throwJava(env, "bad sampler params"); return nullptr; }
    mfa::SamplerParams p;
    p.temp = fv[0]; p.top_p = fv[1]; p.repeat_penalty = fv[2]; p.dry_multiplier = fv[3]; p.dry_base = fv[4];
    p.top_k = iv[0]; p.seed = (unsigned)iv[1]; p.repeat_last_n = iv[2]; p.dry_allowed_length = iv[3]; p.dry_last_n = iv[4];
    p.min_p = fv[5]; p.softcap = fv[6]; p.chain = iv[5] != 0; p.history_prompt_tail = iv[6];
    if (iv.size() >= 9) { p.v21_features = iv[7]; p.min_prose_chars = iv[8]; }   // SamplerProfile v2.1 (decode_ctl.h)
    if (iv.size() >= 11) { p.t_start = iv[9]; p.t_end = iv[10]; }                 // EOS unlock by time coverage (item 245)
    p.dry_breakers = ivec(jbreakers);
    for (size_t i = 0; i < biasIds.size(); ++i) p.bias.emplace_back(biasIds[i], biasVals[i]);
    p.ban_ids = ivec(jban);
    p.history_seed = ivec(jseed);
    jmethodID onToken = nullptr;
    if (cb) onToken = env->GetMethodID(env->GetObjectClass(cb), "onToken", "(I)Z");
    mfa::Stats st;
    std::vector<int> out;
    try {
        out = engine(h)->generate(ids, maxNew, p,
            [&](int t) -> bool {
                if (!onToken) return true;
                const jboolean go = env->CallBooleanMethod(cb, onToken, (jint)t);
                if (env->ExceptionCheck()) return false;
                return go == JNI_TRUE;
            }, &st);
    } catch (const std::exception& ex) {
        throwJava(env, ex.what());
        return nullptr;
    }
    if (env->ExceptionCheck()) return nullptr;
    if (jstats && env->GetArrayLength(jstats) >= 6) {
        const double s[13] = {(double)st.prefilled, (double)st.reused, (double)st.generated, st.prefill_s, st.decode_s,
                              st.rewound ? 1.0 : 0.0,
                              (double)st.ctl.eos_masked_steps, (double)st.ctl.line_guard_hits, (double)st.ctl.body_chars,
                              (double)st.ctl.released, (double)st.ctl.rep_stall_checks, (double)st.ctl.rep_stall_max,
                              (double)st.ctl.anchor_stall_max};
        env->SetDoubleArrayRegion(jstats, 0, std::min<jsize>(env->GetArrayLength(jstats), 13), s);
    }
    jintArray arr = env->NewIntArray((jsize)out.size());
    env->SetIntArrayRegion(arr, 0, (jsize)out.size(), reinterpret_cast<const jint*>(out.data()));
    return arr;
}

// The tokenizer's token texts (SpTokenizer.tokenTexts: blob + offsets) and the profile's divider ids: the tables of
// the SamplerProfile v2.1 controls (decode_ctl.h). offsets has n+1 entries; text i is blob[offsets[i], offsets[i+1]).
JNIEXPORT void JNICALL
Java_studio_primeminutes_core_llm_MfaEngine_nativeSetTokenTables(JNIEnv* env, jclass, jlong h, jbyteArray jblob, jintArray joffsets,
                                                        jint vocab, jintArray jstops, jintArray jdividers) {
    if (!h) return;
    auto ivec = [&](jintArray a) {
        std::vector<int> v;
        if (!a) return v;
        v.resize(env->GetArrayLength(a));
        env->GetIntArrayRegion(a, 0, (jsize)v.size(), reinterpret_cast<jint*>(v.data()));
        return v;
    };
    const std::vector<int> off = ivec(joffsets);
    std::vector<jbyte> blob(env->GetArrayLength(jblob));
    env->GetByteArrayRegion(jblob, 0, (jsize)blob.size(), blob.data());
    std::vector<std::string> texts;
    if (off.size() >= 1) texts.reserve(off.size() - 1);
    for (size_t i = 0; i + 1 < off.size(); ++i)
        texts.emplace_back(reinterpret_cast<const char*>(blob.data()) + off[i], (size_t)(off[i + 1] - off[i]));
    try { engine(h)->set_token_tables(std::make_shared<mfa::TokenTables>(std::move(texts), vocab, ivec(jstops), ivec(jdividers))); }
    catch (const std::exception& ex) { throwJava(env, ex.what()); }
}

// Diagnostic (Rc2ParityTest): teacher-force the next generate with [ids]; nativeForcedMisses returns (step, sampled, forced, gap) x n.
JNIEXPORT void JNICALL
Java_studio_primeminutes_core_llm_MfaEngine_nativeSetForced(JNIEnv* env, jclass, jlong h, jintArray jids) {
    if (!h) return;
    std::vector<int> v;
    if (jids) { v.resize(env->GetArrayLength(jids)); env->GetIntArrayRegion(jids, 0, (jsize)v.size(), reinterpret_cast<jint*>(v.data())); }
    engine(h)->set_forced(std::move(v));
}

// Gate A (replay.h): serve the recorded logits of one part (dir with req_NNN.bin) instead of the model; "" turns it off.
JNIEXPORT void JNICALL
Java_studio_primeminutes_core_llm_MfaEngine_nativeSetReplay(JNIEnv* env, jclass, jlong h, jstring jdir) {
    if (!h) return;
    const char* d = jdir ? env->GetStringUTFChars(jdir, nullptr) : nullptr;
    const std::string dir = d ? d : "";
    if (d) env->ReleaseStringUTFChars(jdir, d);
    engine(h)->set_replay(dir);
}

// Gate B (logit_rec.h): record the raw logits of every step to <dir>/req_NNN.rph; "" turns it off.
JNIEXPORT void JNICALL
Java_studio_primeminutes_core_llm_MfaEngine_nativeSetRecord(JNIEnv* env, jclass, jlong h, jstring jdir) {
    if (!h) return;
    const char* d = jdir ? env->GetStringUTFChars(jdir, nullptr) : nullptr;
    const std::string dir = d ? d : "";
    if (d) env->ReleaseStringUTFChars(jdir, d);
    engine(h)->set_record(dir);
}

JNIEXPORT jstring JNICALL
Java_studio_primeminutes_core_llm_MfaEngine_nativeReplayReport(JNIEnv* env, jclass, jlong h) {
    return env->NewStringUTF(h ? engine(h)->replay_report().c_str() : "");
}

JNIEXPORT jlongArray JNICALL
Java_studio_primeminutes_core_llm_MfaEngine_nativeTableStats(JNIEnv* env, jclass, jlong h) {
    std::vector<long long> o;
    if (h) o = engine(h)->table_stats();
    jlongArray a = env->NewLongArray((jsize)o.size());
    env->SetLongArrayRegion(a, 0, (jsize)o.size(), reinterpret_cast<const jlong*>(o.data()));
    return a;
}

JNIEXPORT jfloatArray JNICALL
Java_studio_primeminutes_core_llm_MfaEngine_nativeForcedMisses(JNIEnv* env, jclass, jlong h) {
    std::vector<float> o;
    if (h) for (const auto& m : engine(h)->forced_misses()) { o.push_back((float)m.step); o.push_back((float)m.sampled); o.push_back((float)m.forced); o.push_back(m.gap); }
    jfloatArray a = env->NewFloatArray((jsize)o.size());
    env->SetFloatArrayRegion(a, 0, (jsize)o.size(), o.data());
    return a;
}

JNIEXPORT jfloatArray JNICALL
Java_studio_primeminutes_core_llm_MfaEngine_nativeForcedTrace(JNIEnv* env, jclass, jlong h) {
    std::vector<float> o;   // 6 per step: raw top-1 id, raw top-1, raw forced, processed best id, processed best, processed forced
    if (h) for (const auto& m : engine(h)->forced_trace()) { o.push_back((float)m.raw_id); o.push_back(m.raw_v); o.push_back(m.raw_f); o.push_back((float)m.proc_id); o.push_back(m.proc_v); o.push_back(m.proc_f); }
    jfloatArray a = env->NewFloatArray((jsize)o.size());
    env->SetFloatArrayRegion(a, 0, (jsize)o.size(), o.data());
    return a;
}

JNIEXPORT void JNICALL
Java_studio_primeminutes_core_llm_MfaEngine_nativeSetBan(JNIEnv*, jclass, jlong h, jboolean on) { if (h) engine(h)->set_ban_active(on == JNI_TRUE); }

JNIEXPORT void JNICALL
Java_studio_primeminutes_core_llm_MfaEngine_nativeSetEosBoost(JNIEnv*, jclass, jlong h, jfloat b) { if (h) engine(h)->set_eos_boost(b); }

JNIEXPORT void JNICALL
Java_studio_primeminutes_core_llm_MfaEngine_nativeSetSwaGuard(JNIEnv*, jclass, jlong h, jint window) { if (h) engine(h)->set_swa_guard(window); }

JNIEXPORT void JNICALL
Java_studio_primeminutes_core_llm_MfaEngine_nativeSetSwaSnapshots(JNIEnv*, jclass, jlong h, jint n) { if (h) engine(h)->set_swa_snapshots(n); }

JNIEXPORT void JNICALL
Java_studio_primeminutes_core_llm_MfaEngine_nativeReset(JNIEnv* env, jclass, jlong h) {
    if (!h) return;
    try { engine(h)->reset(); } catch (const std::exception& ex) { throwJava(env, ex.what()); }
}

JNIEXPORT jboolean JNICALL
Java_studio_primeminutes_core_llm_MfaEngine_nativePerTokenKv(JNIEnv*, jclass, jlong h) { return h && engine(h)->per_token_kv() ? JNI_TRUE : JNI_FALSE; }

JNIEXPORT jint JNICALL
Java_studio_primeminutes_core_llm_MfaEngine_nativeAgree(JNIEnv* env, jclass, jlong h, jintArray jids, jintArray jforced) {
    if (!h) { throwJava(env, "engine not loaded"); return 0; }
    auto vec = [&](jintArray a) {
        std::vector<int> v(env->GetArrayLength(a));
        env->GetIntArrayRegion(a, 0, (jsize)v.size(), reinterpret_cast<jint*>(v.data()));
        return v;
    };
    try { return engine(h)->agree(vec(jids), vec(jforced)); }
    catch (const std::exception& ex) { throwJava(env, ex.what()); return 0; }
}

JNIEXPORT void JNICALL
Java_studio_primeminutes_core_llm_MfaEngine_nativeSetStops(JNIEnv* env, jclass, jlong h, jintArray jstops) {
    if (!h || !jstops) return;
    std::vector<int> v(env->GetArrayLength(jstops));
    env->GetIntArrayRegion(jstops, 0, (jsize)v.size(), reinterpret_cast<jint*>(v.data()));
    engine(h)->set_stops(std::move(v));
}

JNIEXPORT void JNICALL
Java_studio_primeminutes_core_llm_MfaEngine_nativeCancel(JNIEnv*, jclass, jlong h) { if (h) engine(h)->cancel(); }

JNIEXPORT void JNICALL
Java_studio_primeminutes_core_llm_MfaEngine_nativeFree(JNIEnv*, jclass, jlong h) { delete engine(h); }

JNIEXPORT jint JNICALL
Java_studio_primeminutes_core_llm_MfaEngine_nativeVocab(JNIEnv*, jclass, jlong h) { return h ? engine(h)->vocab() : 0; }

JNIEXPORT jint JNICALL
Java_studio_primeminutes_core_llm_MfaEngine_nativeContext(JNIEnv*, jclass, jlong h) { return h ? engine(h)->context() : 0; }

// ---- tokenizer -------------------------------------------------------------------------------

JNIEXPORT jlong JNICALL
Java_studio_primeminutes_core_llm_SpTokenizer_nativeLoad(JNIEnv* env, jclass, jstring path) {
    auto* sp = new sentencepiece::SentencePieceProcessor();
    const auto st = sp->Load(str(env, path));
    if (!st.ok()) { delete sp; throwJava(env, "tokenizer: " + st.ToString()); return 0; }
    return reinterpret_cast<jlong>(sp);
}

JNIEXPORT jintArray JNICALL
Java_studio_primeminutes_core_llm_SpTokenizer_nativeEncode(JNIEnv* env, jclass, jlong h, jstring text) {
    std::vector<int> ids;
    tok(h)->Encode(str(env, text), &ids);
    jintArray arr = env->NewIntArray((jsize)ids.size());
    env->SetIntArrayRegion(arr, 0, (jsize)ids.size(), reinterpret_cast<const jint*>(ids.data()));
    return arr;
}

// UTF-8 bytes, not a jstring: a partial reply can end inside a character, and NewStringUTF
// (modified UTF-8) aborts on that and on 4-byte sequences. Kotlin decodes them.
JNIEXPORT jbyteArray JNICALL
Java_studio_primeminutes_core_llm_SpTokenizer_nativeDecode(JNIEnv* env, jclass, jlong h, jintArray jids) {
    const jsize n = env->GetArrayLength(jids);
    std::vector<int> ids(n);
    env->GetIntArrayRegion(jids, 0, n, reinterpret_cast<jint*>(ids.data()));
    std::string out;
    tok(h)->Decode(ids, &out);
    jbyteArray arr = env->NewByteArray((jsize)out.size());
    env->SetByteArrayRegion(arr, 0, (jsize)out.size(), reinterpret_cast<const jbyte*>(out.data()));
    return arr;
}

// Ids whose piece contains any character of [chars] (DRY sequence breakers, lt_server.py BRK).
JNIEXPORT jintArray JNICALL
Java_studio_primeminutes_core_llm_SpTokenizer_nativeIdsContaining(JNIEnv* env, jclass, jlong h, jstring jchars) {
    const std::string chars = str(env, jchars);
    std::vector<int> ids;
    const int n = tok(h)->GetPieceSize();
    for (int i = 0; i < n; ++i) {
        const std::string& p = tok(h)->IdToPiece(i);
        if (p.find_first_of(chars) != std::string::npos) ids.push_back(i);
    }
    jintArray arr = env->NewIntArray((jsize)ids.size());
    env->SetIntArrayRegion(arr, 0, (jsize)ids.size(), reinterpret_cast<const jint*>(ids.data()));
    return arr;
}

// Ids whose piece contains the substring [sub] (the DRY breaker "##", lt_server_v2_1.py BRK2).
JNIEXPORT jintArray JNICALL
Java_studio_primeminutes_core_llm_SpTokenizer_nativeIdsContainingText(JNIEnv* env, jclass, jlong h, jstring jsub) {
    const std::string sub = str(env, jsub);
    std::vector<int> ids;
    const int n = tok(h)->GetPieceSize();
    for (int i = 0; i < n; ++i) if (tok(h)->IdToPiece(i).find(sub) != std::string::npos) ids.push_back(i);
    jintArray arr = env->NewIntArray((jsize)ids.size());
    env->SetIntArrayRegion(arr, 0, (jsize)ids.size(), reinterpret_cast<const jint*>(ids.data()));
    return arr;
}

// The text of every id as the HF tokenizer's decode([id]) gives it (decode_ctl.h): '\xE2\x96\x81' (U+2581) is a space,
// a byte piece <0xNN> is its character below 0x80 and U+FFFD above. [offsets] gets size+1 entries.
JNIEXPORT jbyteArray JNICALL
Java_studio_primeminutes_core_llm_SpTokenizer_nativeTokenTexts(JNIEnv* env, jclass, jlong h, jintArray joffsets) {
    const int n = tok(h)->GetPieceSize();
    std::string blob;
    std::vector<jint> off((size_t)n + 1, 0);
    for (int i = 0; i < n; ++i) {
        off[i] = (jint)blob.size();
        const std::string& p = tok(h)->IdToPiece(i);
        if (p.size() == 6 && p[0] == '<' && p[1] == '0' && p[2] == 'x' && p[5] == '>' && isxdigit((unsigned char)p[3]) && isxdigit((unsigned char)p[4])) {
            const int v = (int)strtol(p.substr(3, 2).c_str(), nullptr, 16);
            if (v < 0x80) blob.push_back((char)v); else blob += "\xEF\xBF\xBD";
            continue;
        }
        for (size_t k = 0; k < p.size();) {
            if (p.compare(k, 3, "\xE2\x96\x81") == 0) { blob.push_back(' '); k += 3; }
            else blob.push_back(p[k++]);
        }
    }
    off[n] = (jint)blob.size();
    if (joffsets && env->GetArrayLength(joffsets) >= n + 1) env->SetIntArrayRegion(joffsets, 0, n + 1, off.data());
    jbyteArray arr = env->NewByteArray((jsize)blob.size());
    env->SetByteArrayRegion(arr, 0, (jsize)blob.size(), reinterpret_cast<const jbyte*>(blob.data()));
    return arr;
}

JNIEXPORT jint JNICALL
Java_studio_primeminutes_core_llm_SpTokenizer_nativePieceCount(JNIEnv*, jclass, jlong h) { return tok(h)->GetPieceSize(); }

JNIEXPORT void JNICALL
Java_studio_primeminutes_core_llm_SpTokenizer_nativeFree(JNIEnv*, jclass, jlong h) { delete tok(h); }

}  // extern "C"
