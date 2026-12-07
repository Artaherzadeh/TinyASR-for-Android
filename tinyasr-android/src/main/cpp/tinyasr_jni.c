#define _GNU_SOURCE
#include <android/log.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <pthread.h>
#include <sched.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

#include "tinyasr.h"

#define LOG_TAG "TinyAsrNative"
#define LOGD(...) __android_log_print(ANDROID_LOG_DEBUG, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

typedef struct {
    const uint8_t *data;
    size_t len;
    int is_mmap;
} MappedFile;

static int map_file_readonly(const char *path, MappedFile *out) {
    memset(out, 0, sizeof(*out));
    int fd = open(path, O_RDONLY);
    if (fd < 0) {
        LOGE("open(%s) failed: errno=%d", path, errno);
        return 0;
    }
    struct stat st;
    if (fstat(fd, &st) != 0 || st.st_size <= 0) {
        LOGE("fstat(%s) invalid size: errno=%d", path, errno);
        close(fd);
        return 0;
    }
    size_t len = (size_t) st.st_size;
    void *mapped = mmap(NULL, len, PROT_READ, MAP_PRIVATE, fd, 0);
    if (mapped != MAP_FAILED) {
        close(fd);
        out->data = (const uint8_t *) mapped;
        out->len = len;
        out->is_mmap = 1;
        return 1;
    }
    uint8_t *buf = (uint8_t *) malloc(len);
    if (buf == NULL) {
        close(fd);
        return 0;
    }
    size_t total = 0;
    while (total < len) {
        ssize_t r = read(fd, buf + total, len - total);
        if (r <= 0) {
            free(buf);
            close(fd);
            return 0;
        }
        total += (size_t) r;
    }
    close(fd);
    out->data = buf;
    out->len = len;
    out->is_mmap = 0;
    return 1;
}

static void unmap_file(MappedFile *f) {
    if (f->data == NULL) return;
    if (f->is_mmap) {
        munmap((void *) f->data, f->len);
    } else {
        free((void *) f->data);
    }
    f->data = NULL;
    f->len = 0;
    f->is_mmap = 0;
}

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

    MappedFile asr_file;
    MappedFile vad_file;
    int ok_asr = map_file_readonly(asr_p, &asr_file);
    int ok_vad = ok_asr ? map_file_readonly(vad_p, &vad_file) : 0;

    (*env)->ReleaseStringUTFChars(env, asrPath, asr_p);
    (*env)->ReleaseStringUTFChars(env, vadPath, vad_p);

    tinyasr_models *models = NULL;
    char err[256] = {0};

    if (ok_asr && ok_vad) {
        models = tinyasr_load(asr_file.data, asr_file.len, vad_file.data, vad_file.len, err, sizeof(err));
        if (models == NULL) {
            LOGE("tinyasr_load failed: %s", err);
        } else {
            init_core_topology();
            tinyasr_set_threads(models, (uint32_t) g_threads);
            LOGD("tinyasr loaded (%d thread(s), pinned %d/%d cores)", g_threads, g_pin_cores, g_all_cores);
        }
    } else {
        snprintf(err, sizeof(err), "Failed to read model or VAD file");
    }

    unmap_file(&asr_file);
    unmap_file(&vad_file);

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
    MappedFile para_file;
    int ok = map_file_readonly(p, &para_file);
    (*env)->ReleaseStringUTFChars(env, paraPath, p);
    if (!ok) return JNI_FALSE;

    char err[256] = {0};
    int res = tinyasr_set_para(m, para_file.data, para_file.len, err, sizeof(err));
    if (!res) {
        LOGE("tinyasr_set_para failed: %s", err);
    }
    unmap_file(&para_file);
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
    jstring langs,
    jstring startLang,
    jint beam,
    jboolean lowCpu
) {
    const char *l = langs != NULL ? (*env)->GetStringUTFChars(env, langs, NULL) : NULL;
    const char *sl = startLang != NULL ? (*env)->GetStringUTFChars(env, startLang, NULL) : NULL;
    tinyasr_session *session = tinyasr_session_new(
        (const tinyasr_models *) (intptr_t) modelsHandle,
        l,
        sl,
        monotonic_seconds,
        (uint32_t) beam,
        lowCpu ? 1 : 0
    );
    if (l != NULL) (*env)->ReleaseStringUTFChars(env, langs, l);
    if (sl != NULL) (*env)->ReleaseStringUTFChars(env, startLang, sl);
    return (jlong) (intptr_t) session;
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
