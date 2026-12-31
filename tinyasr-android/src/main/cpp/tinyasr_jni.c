#define _GNU_SOURCE
#include <android/log.h>
#include <jni.h>
#include <pthread.h>
#include <sched.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

#include "tinyasr.h"

#define LOG_TAG "TinyAsrNative"
#define LOGD(...) __android_log_print(ANDROID_LOG_DEBUG, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

static double monotonic_seconds(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (double) ts.tv_sec + (double) ts.tv_nsec / 1e9;
}

static jbyteArray cstr_to_utf8_bytes(JNIEnv *env, const char *str) {
    if (str == NULL) return NULL;
    size_t len = strlen(str);
    jbyteArray arr = (*env)->NewByteArray(env, (jsize) len);
    if (arr == NULL) return NULL;
    if (len > 0) {
        (*env)->SetByteArrayRegion(env, arr, 0, (jsize) len, (const jbyte *) str);
    }
    return arr;
}

#define MAX_ASR_THREADS 4

static cpu_set_t g_pin_set;
static int g_pin_cores = 0;
static int g_all_cores = 0;
static int g_threads = 1;

static void detect_big_cores(void) {
    int cap[CPU_SETSIZE];
    int n = 0;
    int max_cap = 0;
    for (; n < CPU_SETSIZE; n++) {
        char path[64];
        snprintf(path, sizeof(path), "/sys/devices/system/cpu/cpu%d/cpu_capacity", n);
        FILE *f = fopen(path, "r");
        if (f == NULL) break;
        if (fscanf(f, "%d", &cap[n]) != 1) cap[n] = 0;
        fclose(f);
        if (cap[n] > max_cap) max_cap = cap[n];
    }
    g_all_cores = n;
    if (max_cap <= 0) {
        long online = sysconf(_SC_NPROCESSORS_ONLN);
        if (online > 1) {
            g_threads = online < MAX_ASR_THREADS ? (int) online : MAX_ASR_THREADS;
        }
        return;
    }
    int prime_count = 0;
    for (int i = 0; i < n; i++) {
        if (cap[i] * 10 >= max_cap * 9) prime_count++;
    }
    const int pct = prime_count >= 2 ? 9 : 6;
    CPU_ZERO(&g_pin_set);
    for (int i = 0; i < n; i++) {
        if (cap[i] * 10 >= max_cap * pct) {
            CPU_SET(i, &g_pin_set);
            g_pin_cores++;
        }
    }
    g_threads = g_pin_cores < MAX_ASR_THREADS ? g_pin_cores : MAX_ASR_THREADS;
    if (g_threads < 1) g_threads = 1;
}

static void init_core_topology(void) {
    static pthread_once_t once = PTHREAD_ONCE_INIT;
    pthread_once(&once, detect_big_cores);
}

JNIEXPORT jint JNICALL
Java_io_tinyasr_android_jni_TinyAsrNative_nativeVersion(JNIEnv *env, jclass clazz) {
    return (jint) tinyasr_version();
}

JNIEXPORT jint JNICALL
Java_io_tinyasr_android_jni_TinyAsrNative_nativeBigCoreCount(JNIEnv *env, jclass clazz) {
    init_core_topology();
    return (jint) (g_pin_cores > 0 ? g_pin_cores : g_threads);
}

JNIEXPORT void JNICALL
Java_io_tinyasr_android_jni_TinyAsrNative_nativePinFast(JNIEnv *env, jclass clazz) {
    init_core_topology();
    if (g_pin_cores > 0 && g_pin_cores < g_all_cores) {
        sched_setaffinity(0, sizeof(g_pin_set), &g_pin_set);
    }
}

JNIEXPORT jlong JNICALL
Java_io_tinyasr_android_jni_TinyAsrNative_nativeLoad(
    JNIEnv *env,
    jclass clazz,
    jstring asrPath,
    jstring vadPath,
    jobjectArray errOut
) {
    if (asrPath == NULL || vadPath == NULL) return 0;
    const char *asr_p = (*env)->GetStringUTFChars(env, asrPath, NULL);
    const char *vad_p = (*env)->GetStringUTFChars(env, vadPath, NULL);
    if (asr_p == NULL || vad_p == NULL) {
        if (asr_p != NULL) (*env)->ReleaseStringUTFChars(env, asrPath, asr_p);
        if (vad_p != NULL) (*env)->ReleaseStringUTFChars(env, vadPath, vad_p);
        return 0;
    }

    char err[256] = {0};
    tinyasr_models *models = tinyasr_load_file(asr_p, vad_p, err, sizeof(err));

    (*env)->ReleaseStringUTFChars(env, asrPath, asr_p);
    (*env)->ReleaseStringUTFChars(env, vadPath, vad_p);

    if (models == NULL) {
        LOGE("tinyasr_load_file failed: %s", err);
    } else {
        init_core_topology();
        tinyasr_set_threads(models, (uint32_t) g_threads);
        LOGD("tinyasr v%u loaded (%d thread(s), pinned %d/%d cores)",
             tinyasr_version(), g_threads, g_pin_cores, g_all_cores);
    }

    if (models == NULL && errOut != NULL && (*env)->GetArrayLength(env, errOut) > 0) {
        jstring errStr = (*env)->NewStringUTF(env, err);
        if (errStr != NULL) {
            (*env)->SetObjectArrayElement(env, errOut, 0, errStr);
            (*env)->DeleteLocalRef(env, errStr);
        }
    }
    return (jlong) (intptr_t) models;
}

JNIEXPORT jboolean JNICALL
Java_io_tinyasr_android_jni_TinyAsrNative_nativeSetPara(
    JNIEnv *env,
    jclass clazz,
    jlong modelsHandle,
    jstring paraPath
) {
    tinyasr_models *m = (tinyasr_models *) (intptr_t) modelsHandle;
    if (m == NULL) return JNI_FALSE;
    if (paraPath == NULL) {
        return tinyasr_set_para(m, NULL, 0, NULL, 0) != 0 ? JNI_TRUE : JNI_FALSE;
    }
    const char *p = (*env)->GetStringUTFChars(env, paraPath, NULL);
    if (p == NULL) return JNI_FALSE;

    char err[256] = {0};
    int res = tinyasr_set_para_file(m, p, err, sizeof(err));
    (*env)->ReleaseStringUTFChars(env, paraPath, p);
    if (!res) {
        LOGE("tinyasr_set_para_file failed: %s", err);
    }
    return res != 0 ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_io_tinyasr_android_jni_TinyAsrNative_nativeFree(JNIEnv *env, jclass clazz, jlong modelsHandle) {
    tinyasr_free((tinyasr_models *) (intptr_t) modelsHandle);
}

JNIEXPORT jint JNICALL
Java_io_tinyasr_android_jni_TinyAsrNative_nativeChunkMs(JNIEnv *env, jclass clazz, jlong modelsHandle) {
    return (jint) tinyasr_chunk_ms((const tinyasr_models *) (intptr_t) modelsHandle);
}

JNIEXPORT jobjectArray JNICALL
Java_io_tinyasr_android_jni_TinyAsrNative_nativeLanguages(JNIEnv *env, jclass clazz, jlong modelsHandle) {
    const tinyasr_models *m = (const tinyasr_models *) (intptr_t) modelsHandle;
    const uint32_t count = tinyasr_lang_count(m);
    jclass strClass = (*env)->FindClass(env, "java/lang/String");
    if (strClass == NULL) return NULL;
    jobjectArray out = (*env)->NewObjectArray(env, (jsize) count, strClass, NULL);
    if (out == NULL) return NULL;
    for (uint32_t i = 0; i < count; i++) {
        const char *code = tinyasr_lang(m, i);
        if (code == NULL) continue;
        jstring s = (*env)->NewStringUTF(env, code);
        (*env)->SetObjectArrayElement(env, out, (jsize) i, s);
        (*env)->DeleteLocalRef(env, s);
    }
    return out;
}

JNIEXPORT jlong JNICALL
Java_io_tinyasr_android_jni_TinyAsrNative_nativeSessionNew(
    JNIEnv *env,
    jclass clazz,
    jlong modelsHandle,
    jstring lang,
    jint beam,
    jboolean lowCpu
) {
    const char *l = lang != NULL ? (*env)->GetStringUTFChars(env, lang, NULL) : NULL;
    char err[256] = {0};
    tinyasr_session *session = tinyasr_session_new(
        (const tinyasr_models *) (intptr_t) modelsHandle,
        l,
        monotonic_seconds,
        (uint32_t) beam,
        lowCpu ? 1 : 0,
        err,
        sizeof(err)
    );
    if (l != NULL) (*env)->ReleaseStringUTFChars(env, lang, l);
    if (session == NULL && err[0] != '\0') {
        LOGE("tinyasr_session_new failed: %s", err);
    }
    return (jlong) (intptr_t) session;
}

JNIEXPORT void JNICALL
Java_io_tinyasr_android_jni_TinyAsrNative_nativeSessionSetContext(
    JNIEnv *env,
    jclass clazz,
    jlong sessionHandle,
    jstring title,
    jstring description,
    jstring caption,
    jfloat score
) {
    if (sessionHandle == 0) return;
    const char *t = title != NULL ? (*env)->GetStringUTFChars(env, title, NULL) : NULL;
    const char *d = description != NULL ? (*env)->GetStringUTFChars(env, description, NULL) : NULL;
    const char *c = caption != NULL ? (*env)->GetStringUTFChars(env, caption, NULL) : NULL;
    tinyasr_session_set_context(
        (tinyasr_session *) (intptr_t) sessionHandle,
        t,
        d,
        c,
        (float) score
    );
    if (t != NULL) (*env)->ReleaseStringUTFChars(env, title, t);
    if (d != NULL) (*env)->ReleaseStringUTFChars(env, description, d);
    if (c != NULL) (*env)->ReleaseStringUTFChars(env, caption, c);
}

JNIEXPORT jbyteArray JNICALL
Java_io_tinyasr_android_jni_TinyAsrNative_nativeSessionPushPcm16(
    JNIEnv *env,
    jclass clazz,
    jlong sessionHandle,
    jbyteArray pcmBytes,
    jint offset,
    jint length
) {
    if (sessionHandle == 0 || pcmBytes == NULL || length < 2) return NULL;
    const size_t samples = (size_t) length / 2;
    float *audio = (float *) malloc(samples * sizeof(float));
    if (audio == NULL) return NULL;

    jbyte *bytes = (*env)->GetByteArrayElements(env, pcmBytes, NULL);
    if (bytes == NULL) {
        free(audio);
        return NULL;
    }
    const uint8_t *p = (const uint8_t *) bytes + offset;
    for (size_t i = 0; i < samples; i++) {
        int16_t sample = (int16_t) (p[i * 2] | (p[i * 2 + 1] << 8));
        audio[i] = (float) sample / 32768.0f;
    }
    (*env)->ReleaseByteArrayElements(env, pcmBytes, bytes, JNI_ABORT);

    const char *events = tinyasr_session_push((tinyasr_session *) (intptr_t) sessionHandle, audio, samples);
    free(audio);
    return cstr_to_utf8_bytes(env, events);
}

JNIEXPORT jbyteArray JNICALL
Java_io_tinyasr_android_jni_TinyAsrNative_nativeSessionFinish(JNIEnv *env, jclass clazz, jlong sessionHandle) {
    if (sessionHandle == 0) return NULL;
    const char *events = tinyasr_session_finish((tinyasr_session *) (intptr_t) sessionHandle);
    return cstr_to_utf8_bytes(env, events);
}

JNIEXPORT jstring JNICALL
Java_io_tinyasr_android_jni_TinyAsrNative_nativeSessionLang(JNIEnv *env, jclass clazz, jlong sessionHandle) {
    if (sessionHandle == 0) return NULL;
    const char *lang = tinyasr_session_lang((const tinyasr_session *) (intptr_t) sessionHandle);
    return lang != NULL ? (*env)->NewStringUTF(env, lang) : NULL;
}

JNIEXPORT void JNICALL
Java_io_tinyasr_android_jni_TinyAsrNative_nativeSessionFree(JNIEnv *env, jclass clazz, jlong sessionHandle) {
    tinyasr_session_free((tinyasr_session *) (intptr_t) sessionHandle);
}
