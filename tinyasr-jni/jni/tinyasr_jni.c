/*
 * PixelBoard TinyASR + TinyLID JNI Bridge
 *
 * Wraps the native tinyasr & tinylid C APIs (include/tinyasr.h, include/tinylid.h)
 * for Android arm64-v8a with resilient big/performance-core thread pinning
 * (cpu_capacity + cpuinfo_max_freq fallback), zero-allocation empty event fast-path,
 * monotonic clock support, and defensive JNI boundary validation.
 */

#define _GNU_SOURCE

#include <jni.h>
#include <sched.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#ifdef __ANDROID__
#include <android/log.h>
#define LOG_TAG "PixelBoardTinyASR"
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#else
#define LOGW(...) ((void)0)
#endif

#include "tinyasr.h"
#include "tinylid.h"

#define TINYASR_ERR_BUF_SIZE 512
#if defined(__arm__)
/* 32-bit ARMv7 devices typically have tighter thermal & RAM budgets; cap auto threads at 2. */
#define TINYASR_MAX_AUTO_THREADS 2
#else
#define TINYASR_MAX_AUTO_THREADS 4
#endif
#define TINYASR_MAX_THREADS 8
#define TINYLID_MAX_MODEL_BYTES (32u * 1024u * 1024u)
#define TINYASR_MAX_VAD_BYTES (16u * 1024u * 1024u)

static double monotonic_clock_seconds(void) {
    struct timespec ts;
    if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0) {
        return 0.0;
    }
    return (double)ts.tv_sec + (double)ts.tv_nsec * 1e-9;
}

static int read_cpu_metrics(const char *fmt, long *values, int max_cpus, long *out_max) {
    int count = 0;
    long best = 0;
    for (int i = 0; i < max_cpus; i++) {
        char path[96];
        snprintf(path, sizeof(path), fmt, i);
        FILE *f = fopen(path, "r");
        if (f == NULL) {
            if (i == 0) {
                return 0;
            }
            break;
        }
        long val = 0;
        if (fscanf(f, "%ld", &val) != 1 || val < 0) {
            val = 0;
        }
        fclose(f);
        values[i] = val;
        if (val > best) {
            best = val;
        }
        count = i + 1;
    }
    *out_max = best;
    return count;
}

static int pin_current_thread_to_big_cores(void) {
#ifdef __linux__
    const int limit = CPU_SETSIZE < 64 ? CPU_SETSIZE : 64;
    long metrics[64];
    long max_metric = 0;

    /* Prefer scheduler cpu_capacity; fall back to cpuinfo_max_freq if SELinux blocks capacity. */
    int n = read_cpu_metrics(
            "/sys/devices/system/cpu/cpu%d/cpu_capacity", metrics, limit, &max_metric);
    if (n <= 0 || max_metric <= 0) {
        n = read_cpu_metrics(
                "/sys/devices/system/cpu/cpu%d/cpufreq/cpuinfo_max_freq",
                metrics, limit, &max_metric);
    }
    if (n <= 0 || max_metric <= 0) {
        return 0;
    }

    /* Include prime + performance cores (>= 75% of max capacity/frequency), excluding little cores. */
    cpu_set_t set;
    CPU_ZERO(&set);
    int selected = 0;
    for (int i = 0; i < n; i++) {
        if (metrics[i] * 4 >= max_metric * 3) {
            CPU_SET(i, &set);
            selected++;
        }
    }

    if (selected > 0 && sched_setaffinity(0, sizeof(set), &set) == 0) {
        return selected;
    }
#endif
    return 0;
}

static int resolve_effective_threads(int requested_threads) {
    int effective = requested_threads;
    if (effective <= 0) {
        int big = pin_current_thread_to_big_cores();
        effective = big > 0 ? big : 2;
        if (effective > TINYASR_MAX_AUTO_THREADS) {
            effective = TINYASR_MAX_AUTO_THREADS;
        }
    }
    if (effective < 1) {
        effective = 1;
    }
    if (effective > TINYASR_MAX_THREADS) {
        effective = TINYASR_MAX_THREADS;
    }
    return effective;
}

static int read_entire_file(
        const char *path,
        size_t max_bytes,
        uint8_t **out_buf,
        size_t *out_len) {
    if (path == NULL || path[0] == '\0' || out_buf == NULL || out_len == NULL) {
        return 0;
    }
    FILE *f = fopen(path, "rb");
    if (f == NULL) {
        return 0;
    }
    if (fseek(f, 0, SEEK_END) != 0) {
        fclose(f);
        return 0;
    }
    long size = ftell(f);
    if (size <= 0 || (size_t)size > max_bytes) {
        fclose(f);
        return 0;
    }
    if (fseek(f, 0, SEEK_SET) != 0) {
        fclose(f);
        return 0;
    }
    uint8_t *buf = (uint8_t *)malloc((size_t)size);
    if (buf == NULL) {
        fclose(f);
        return 0;
    }
    size_t read = fread(buf, 1, (size_t)size, f);
    fclose(f);
    if (read != (size_t)size) {
        free(buf);
        return 0;
    }
    *out_buf = buf;
    *out_len = (size_t)size;
    return 1;
}

static void write_err_out(JNIEnv *env, jobjectArray err_out, const char *message) {
    if (err_out == NULL || message == NULL || message[0] == '\0') {
        return;
    }
    if ((*env)->GetArrayLength(env, err_out) <= 0) {
        return;
    }
    jstring jmsg = (*env)->NewStringUTF(env, message);
    if (jmsg != NULL) {
        (*env)->SetObjectArrayElement(env, err_out, 0, jmsg);
        (*env)->DeleteLocalRef(env, jmsg);
    }
}

/* ===== TINYASR JNI FUNCTIONS ===== */

JNIEXPORT jint JNICALL
Java_com_akshaykadam_pixelboard_extension_tinyasr_TinyAsrNative_nativeVersion(
        JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    return (jint)tinyasr_version();
}

JNIEXPORT jint JNICALL
Java_com_akshaykadam_pixelboard_extension_tinyasr_TinyAsrNative_nativePinBigCores(
        JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    return (jint)pin_current_thread_to_big_cores();
}

JNIEXPORT jlong JNICALL
Java_com_akshaykadam_pixelboard_extension_tinyasr_TinyAsrNative_nativeLoadModel(
        JNIEnv *env,
        jclass clazz,
        jstring asr_path,
        jstring vad_path,
        jstring para_path,
        jint threads,
        jobjectArray err_out) {
    (void)clazz;
    if (asr_path == NULL || vad_path == NULL) {
        write_err_out(env, err_out, "Model path and VAD path must not be null");
        return 0;
    }

    const char *c_asr = (*env)->GetStringUTFChars(env, asr_path, NULL);
    const char *c_vad = (*env)->GetStringUTFChars(env, vad_path, NULL);
    const char *c_para = para_path != NULL ? (*env)->GetStringUTFChars(env, para_path, NULL) : NULL;

    if (c_asr == NULL || c_vad == NULL) {
        if (c_asr != NULL) (*env)->ReleaseStringUTFChars(env, asr_path, c_asr);
        if (c_vad != NULL) (*env)->ReleaseStringUTFChars(env, vad_path, c_vad);
        if (c_para != NULL) (*env)->ReleaseStringUTFChars(env, para_path, c_para);
        write_err_out(env, err_out, "Failed to read UTF-8 model paths");
        return 0;
    }

    char err_buf[TINYASR_ERR_BUF_SIZE];
    err_buf[0] = '\0';

    tinyasr_models *models = tinyasr_load_file(c_asr, c_vad, err_buf, sizeof(err_buf));

    if (models != NULL) {
        if (c_para != NULL && c_para[0] != '\0') {
            char para_err[TINYASR_ERR_BUF_SIZE];
            para_err[0] = '\0';
            if (tinyasr_set_para_file(models, c_para, para_err, sizeof(para_err)) != 1) {
                LOGW("Optional tinypar load failed: %s", para_err);
            }
        }
        int effective_threads = resolve_effective_threads((int)threads);
        tinyasr_set_threads(models, (uint32_t)effective_threads);
    } else {
        write_err_out(env, err_out, err_buf[0] != '\0' ? err_buf : "tinyasr_load_file failed");
    }

    (*env)->ReleaseStringUTFChars(env, asr_path, c_asr);
    (*env)->ReleaseStringUTFChars(env, vad_path, c_vad);
    if (c_para != NULL) {
        (*env)->ReleaseStringUTFChars(env, para_path, c_para);
    }

    return (jlong)(uintptr_t)models;
}

JNIEXPORT void JNICALL
Java_com_akshaykadam_pixelboard_extension_tinyasr_TinyAsrNative_nativeFreeModel(
        JNIEnv *env, jclass clazz, jlong model_handle) {
    (void)env;
    (void)clazz;
    if (model_handle != 0) {
        tinyasr_free((tinyasr_models *)(uintptr_t)model_handle);
    }
}

JNIEXPORT jint JNICALL
Java_com_akshaykadam_pixelboard_extension_tinyasr_TinyAsrNative_nativeGetChunkMs(
        JNIEnv *env, jclass clazz, jlong model_handle) {
    (void)env;
    (void)clazz;
    if (model_handle == 0) {
        return 0;
    }
    return (jint)tinyasr_chunk_ms((const tinyasr_models *)(uintptr_t)model_handle);
}

JNIEXPORT jobjectArray JNICALL
Java_com_akshaykadam_pixelboard_extension_tinyasr_TinyAsrNative_nativeGetModelLanguages(
        JNIEnv *env, jclass clazz, jlong model_handle) {
    (void)clazz;
    jclass string_cls = (*env)->FindClass(env, "java/lang/String");
    if (string_cls == NULL) {
        return NULL;
    }
    if (model_handle == 0) {
        return (*env)->NewObjectArray(env, 0, string_cls, NULL);
    }

    const tinyasr_models *models = (const tinyasr_models *)(uintptr_t)model_handle;
    uint32_t count = tinyasr_lang_count(models);
    jobjectArray result = (*env)->NewObjectArray(env, (jsize)count, string_cls, NULL);
    if (result == NULL) {
        return NULL;
    }
    for (uint32_t i = 0; i < count; i++) {
        const char *code = tinyasr_lang(models, i);
        jstring jcode = (*env)->NewStringUTF(env, code != NULL ? code : "");
        if (jcode != NULL) {
            (*env)->SetObjectArrayElement(env, result, (jsize)i, jcode);
            (*env)->DeleteLocalRef(env, jcode);
        }
    }
    return result;
}

JNIEXPORT jlong JNICALL
Java_com_akshaykadam_pixelboard_extension_tinyasr_TinyAsrNative_nativeSessionNew(
        JNIEnv *env,
        jclass clazz,
        jlong model_handle,
        jstring lang,
        jint beam,
        jboolean low_cpu,
        jobjectArray err_out) {
    (void)clazz;
    if (model_handle == 0 || lang == NULL) {
        write_err_out(env, err_out, "Invalid model handle or null language code");
        return 0;
    }

    const char *c_lang = (*env)->GetStringUTFChars(env, lang, NULL);
    if (c_lang == NULL) {
        write_err_out(env, err_out, "Failed to read UTF-8 language code");
        return 0;
    }

    char err_buf[TINYASR_ERR_BUF_SIZE];
    err_buf[0] = '\0';

    const tinyasr_models *models = (const tinyasr_models *)(uintptr_t)model_handle;
    uint32_t effective_beam = beam < 0 ? 0u : (uint32_t)beam;
    tinyasr_session *session = tinyasr_session_new(
            models,
            c_lang,
            monotonic_clock_seconds,
            effective_beam,
            low_cpu ? 1 : 0,
            err_buf,
            sizeof(err_buf));

    if (session == NULL) {
        write_err_out(env, err_out, err_buf[0] != '\0' ? err_buf : "tinyasr_session_new failed");
    }

    (*env)->ReleaseStringUTFChars(env, lang, c_lang);
    return (jlong)(uintptr_t)session;
}

JNIEXPORT void JNICALL
Java_com_akshaykadam_pixelboard_extension_tinyasr_TinyAsrNative_nativeSessionSetContext(
        JNIEnv *env,
        jclass clazz,
        jlong session_handle,
        jstring title,
        jstring description,
        jstring caption,
        jfloat score) {
    (void)clazz;
    if (session_handle == 0) {
        return;
    }

    const char *c_title = title != NULL ? (*env)->GetStringUTFChars(env, title, NULL) : NULL;
    const char *c_desc = description != NULL ? (*env)->GetStringUTFChars(env, description, NULL) : NULL;
    const char *c_caption = caption != NULL ? (*env)->GetStringUTFChars(env, caption, NULL) : NULL;

    tinyasr_session_set_context(
            (tinyasr_session *)(uintptr_t)session_handle,
            c_title,
            c_desc,
            c_caption,
            (float)score);

    if (c_title != NULL) (*env)->ReleaseStringUTFChars(env, title, c_title);
    if (c_desc != NULL) (*env)->ReleaseStringUTFChars(env, description, c_desc);
    if (c_caption != NULL) (*env)->ReleaseStringUTFChars(env, caption, c_caption);
}

JNIEXPORT jstring JNICALL
Java_com_akshaykadam_pixelboard_extension_tinyasr_TinyAsrNative_nativeSessionPush(
        JNIEnv *env,
        jclass clazz,
        jlong session_handle,
        jfloatArray pcm,
        jint length) {
    (void)clazz;
    if (session_handle == 0 || pcm == NULL || length <= 0) {
        return NULL;
    }

    jsize array_len = (*env)->GetArrayLength(env, pcm);
    if (length > array_len) {
        length = array_len;
    }
    if (length <= 0) {
        return NULL;
    }

    jfloat *samples = (*env)->GetFloatArrayElements(env, pcm, NULL);
    if (samples == NULL) {
        return NULL;
    }

    const char *json = tinyasr_session_push(
            (tinyasr_session *)(uintptr_t)session_handle,
            (const float *)samples,
            (size_t)length);

    (*env)->ReleaseFloatArrayElements(env, pcm, samples, JNI_ABORT);

    /* Fast-path: avoid allocating a jstring for empty "[]" event batches. */
    if (json == NULL || (json[0] == '[' && json[1] == ']' && json[2] == '\0')) {
        return NULL;
    }
    return (*env)->NewStringUTF(env, json);
}

JNIEXPORT jstring JNICALL
Java_com_akshaykadam_pixelboard_extension_tinyasr_TinyAsrNative_nativeSessionFinish(
        JNIEnv *env, jclass clazz, jlong session_handle) {
    (void)clazz;
    if (session_handle == 0) {
        return NULL;
    }
    const char *json = tinyasr_session_finish((tinyasr_session *)(uintptr_t)session_handle);
    if (json == NULL || (json[0] == '[' && json[1] == ']' && json[2] == '\0')) {
        return NULL;
    }
    return (*env)->NewStringUTF(env, json);
}

JNIEXPORT void JNICALL
Java_com_akshaykadam_pixelboard_extension_tinyasr_TinyAsrNative_nativeSessionFree(
        JNIEnv *env, jclass clazz, jlong session_handle) {
    (void)env;
    (void)clazz;
    if (session_handle != 0) {
        tinyasr_session_free((tinyasr_session *)(uintptr_t)session_handle);
    }
}

/* ===== TINYLID JNI FUNCTIONS ===== */

JNIEXPORT jlong JNICALL
Java_com_akshaykadam_pixelboard_extension_tinyasr_TinyAsrNative_nativeLidLoadFile(
        JNIEnv *env,
        jclass clazz,
        jstring lid_path,
        jstring vad_path,
        jint threads,
        jobjectArray err_out) {
    (void)clazz;
    if (lid_path == NULL) {
        write_err_out(env, err_out, "TinyLID model path must not be null");
        return 0;
    }

    const char *c_lid = (*env)->GetStringUTFChars(env, lid_path, NULL);
    const char *c_vad = vad_path != NULL ? (*env)->GetStringUTFChars(env, vad_path, NULL) : NULL;
    if (c_lid == NULL) {
        if (c_vad != NULL) (*env)->ReleaseStringUTFChars(env, vad_path, c_vad);
        write_err_out(env, err_out, "Failed to read UTF-8 TinyLID path");
        return 0;
    }

    uint8_t *lid_bytes = NULL;
    size_t lid_len = 0;
    TinylidModel *model = NULL;

    if (!read_entire_file(c_lid, TINYLID_MAX_MODEL_BYTES, &lid_bytes, &lid_len)) {
        write_err_out(env, err_out, "Failed to read tinylid.bin from storage");
    } else {
        model = tinylid_load(lid_bytes, lid_len);
        free(lid_bytes);
        if (model == NULL) {
            write_err_out(env, err_out, "tinylid_load rejected model file");
        } else {
            if (c_vad != NULL && c_vad[0] != '\0') {
                uint8_t *vad_bytes = NULL;
                size_t vad_len = 0;
                if (read_entire_file(c_vad, TINYASR_MAX_VAD_BYTES, &vad_bytes, &vad_len)) {
                    if (tinylid_set_vad(model, vad_bytes, vad_len) != 0) {
                        LOGW("tinylid_set_vad failed for %s", c_vad);
                    }
                    free(vad_bytes);
                }
            }
            int effective_threads = resolve_effective_threads((int)threads);
            tinylid_set_threads(model, (uint32_t)effective_threads);
        }
    }

    (*env)->ReleaseStringUTFChars(env, lid_path, c_lid);
    if (c_vad != NULL) {
        (*env)->ReleaseStringUTFChars(env, vad_path, c_vad);
    }

    return (jlong)(uintptr_t)model;
}

JNIEXPORT jstring JNICALL
Java_com_akshaykadam_pixelboard_extension_tinyasr_TinyAsrNative_nativeLidDetect(
        JNIEnv *env,
        jclass clazz,
        jlong lid_handle,
        jfloatArray pcm,
        jint length,
        jstring candidates,
        jfloatArray prob_out) {
    (void)clazz;
    if (lid_handle == 0 || pcm == NULL || length <= 0) {
        return NULL;
    }

    jsize array_len = (*env)->GetArrayLength(env, pcm);
    if (length > array_len) {
        length = array_len;
    }
    if (length <= 0) {
        return NULL;
    }

    const char *c_cand = candidates != NULL ? (*env)->GetStringUTFChars(env, candidates, NULL) : NULL;
    jfloat *samples = (*env)->GetFloatArrayElements(env, pcm, NULL);
    if (samples == NULL) {
        if (c_cand != NULL) (*env)->ReleaseStringUTFChars(env, candidates, c_cand);
        return NULL;
    }

    char lang_buf[64];
    lang_buf[0] = '\0';
    float prob = 0.0f;

    int32_t rc = tinylid_detect(
            (const TinylidModel *)(uintptr_t)lid_handle,
            (const float *)samples,
            (size_t)length,
            c_cand,
            lang_buf,
            sizeof(lang_buf),
            &prob);

    (*env)->ReleaseFloatArrayElements(env, pcm, samples, JNI_ABORT);
    if (c_cand != NULL) {
        (*env)->ReleaseStringUTFChars(env, candidates, c_cand);
    }

    if (rc != 1 || lang_buf[0] == '\0') {
        return NULL;
    }
    if (prob_out != NULL && (*env)->GetArrayLength(env, prob_out) >= 1) {
        jfloat jprob = (jfloat)prob;
        (*env)->SetFloatArrayRegion(env, prob_out, 0, 1, &jprob);
    }
    return (*env)->NewStringUTF(env, lang_buf);
}

JNIEXPORT void JNICALL
Java_com_akshaykadam_pixelboard_extension_tinyasr_TinyAsrNative_nativeLidFree(
        JNIEnv *env, jclass clazz, jlong lid_handle) {
    (void)env;
    (void)clazz;
    if (lid_handle != 0) {
        tinylid_free((TinylidModel *)(uintptr_t)lid_handle);
    }
}
