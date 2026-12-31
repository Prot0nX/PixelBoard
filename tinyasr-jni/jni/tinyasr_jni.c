/*
 * PixelBoard TinyASR JNI Bridge
 *
 * Wraps the native tinyasr C API (include/tinyasr.h) for Android arm64-v8a
 * with big-core thread pinning, monotonic clock support, and defensive JNI
 * boundary validation.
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

#define TINYASR_ERR_BUF_SIZE 512

static double monotonic_clock_seconds(void) {
    struct timespec ts;
    if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0) {
        return 0.0;
    }
    return (double)ts.tv_sec + (double)ts.tv_nsec * 1e-9;
}

static int pin_current_thread_to_big_cores(void) {
#ifdef __linux__
    int cap[CPU_SETSIZE];
    int n = 0;
    int max_cap = 0;
    int big = 0;

    for (; n < CPU_SETSIZE; n++) {
        char path[64];
        snprintf(path, sizeof(path), "/sys/devices/system/cpu/cpu%d/cpu_capacity", n);
        FILE *f = fopen(path, "r");
        if (f == NULL) {
            break;
        }
        if (fscanf(f, "%d", &cap[n]) != 1) {
            cap[n] = 0;
        }
        fclose(f);
        if (cap[n] > max_cap) {
            max_cap = cap[n];
        }
    }

    if (max_cap <= 0 || n <= 0) {
        return 0;
    }

    cpu_set_t set;
    CPU_ZERO(&set);
    for (int i = 0; i < n; i++) {
        if (cap[i] * 10 >= max_cap * 9) {
            CPU_SET(i, &set);
            big++;
        }
    }

    if (big > 0 && sched_setaffinity(0, sizeof(set), &set) == 0) {
        return big;
    }
#endif
    return 0;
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
        int effective_threads = (int)threads;
        if (effective_threads <= 0) {
            int big = pin_current_thread_to_big_cores();
            effective_threads = big > 0 ? big : 2;
        }
        if (effective_threads > 8) {
            effective_threads = 8;
        }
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
        return (*env)->NewStringUTF(env, "[]");
    }

    jsize array_len = (*env)->GetArrayLength(env, pcm);
    if (length > array_len) {
        length = array_len;
    }
    if (length <= 0) {
        return (*env)->NewStringUTF(env, "[]");
    }

    jfloat *samples = (*env)->GetFloatArrayElements(env, pcm, NULL);
    if (samples == NULL) {
        return (*env)->NewStringUTF(env, "[]");
    }

    const char *json = tinyasr_session_push(
            (tinyasr_session *)(uintptr_t)session_handle,
            (const float *)samples,
            (size_t)length);

    (*env)->ReleaseFloatArrayElements(env, pcm, samples, JNI_ABORT);
    return (*env)->NewStringUTF(env, json != NULL ? json : "[]");
}

JNIEXPORT jstring JNICALL
Java_com_akshaykadam_pixelboard_extension_tinyasr_TinyAsrNative_nativeSessionFinish(
        JNIEnv *env, jclass clazz, jlong session_handle) {
    (void)clazz;
    if (session_handle == 0) {
        return (*env)->NewStringUTF(env, "[]");
    }
    const char *json = tinyasr_session_finish((tinyasr_session *)(uintptr_t)session_handle);
    return (*env)->NewStringUTF(env, json != NULL ? json : "[]");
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
