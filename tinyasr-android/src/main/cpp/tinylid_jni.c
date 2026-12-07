#include <android/log.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>

#include "tinylid.h"

#define LOG_TAG "TinyLidNative"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

JNIEXPORT jlong JNICALL
Java_io_tinyasr_android_jni_TinyLidNative_nativeLoadFile(JNIEnv *env, jclass clazz, jstring modelPath) {
    if (modelPath == NULL) return 0;
    const char *path = (*env)->GetStringUTFChars(env, modelPath, NULL);
    if (path == NULL) return 0;

    int fd = open(path, O_RDONLY);
    (*env)->ReleaseStringUTFChars(env, modelPath, path);
    if (fd < 0) {
        LOGE("open tinylid model failed: errno=%d", errno);
        return 0;
    }

    struct stat st;
    if (fstat(fd, &st) != 0 || st.st_size <= 0) {
        close(fd);
        return 0;
    }
    size_t len = (size_t) st.st_size;
    void *mapped = mmap(NULL, len, PROT_READ, MAP_PRIVATE, fd, 0);
    TinylidModel *model = NULL;
    if (mapped != MAP_FAILED) {
        close(fd);
        model = tinylid_load((const uint8_t *) mapped, len);
        munmap(mapped, len);
    } else {
        uint8_t *buf = (uint8_t *) malloc(len);
        if (buf != NULL) {
            size_t total = 0;
            while (total < len) {
                ssize_t r = read(fd, buf + total, len - total);
                if (r <= 0) {
                    total = 0;
                    break;
                }
                total += (size_t) r;
            }
            if (total == len) {
                model = tinylid_load(buf, len);
            }
            free(buf);
        }
        close(fd);
    }
    if (model == NULL) {
        LOGE("tinylid_load rejected model file (%zu bytes)", len);
    }
    return (jlong) (intptr_t) model;
}

JNIEXPORT void JNICALL
Java_io_tinyasr_android_jni_TinyLidNative_nativeFree(JNIEnv *env, jclass clazz, jlong modelHandle) {
    tinylid_free((TinylidModel *) (intptr_t) modelHandle);
}

JNIEXPORT jobjectArray JNICALL
Java_io_tinyasr_android_jni_TinyLidNative_nativeLanguages(JNIEnv *env, jclass clazz, jlong modelHandle) {
    const TinylidModel *m = (const TinylidModel *) (intptr_t) modelHandle;
    if (m == NULL) return NULL;
    const uint32_t count = tinylid_num_languages(m);
    jclass strClass = (*env)->FindClass(env, "java/lang/String");
    if (strClass == NULL) return NULL;
    jobjectArray out = (*env)->NewObjectArray(env, (jsize) count, strClass, NULL);
    if (out == NULL) return NULL;
    for (uint32_t i = 0; i < count; i++) {
        const char *code = tinylid_language(m, i);
        if (code == NULL) continue;
        jstring s = (*env)->NewStringUTF(env, code);
        (*env)->SetObjectArrayElement(env, out, (jsize) i, s);
        (*env)->DeleteLocalRef(env, s);
    }
    return out;
}

JNIEXPORT jboolean JNICALL
Java_io_tinyasr_android_jni_TinyLidNative_nativePredictPcm16(
    JNIEnv *env,
    jclass clazz,
    jlong modelHandle,
    jbyteArray pcmBytes,
    jint offset,
    jint length,
    jboolean exact,
    jfloatArray probsOut
) {
    const TinylidModel *m = (const TinylidModel *) (intptr_t) modelHandle;
    if (m == NULL || pcmBytes == NULL || probsOut == NULL || length < 2) return JNI_FALSE;
    const size_t samples = (size_t) length / 2;
    float *audio = (float *) malloc(samples * sizeof(float));
    if (audio == NULL) return JNI_FALSE;

    jbyte *bytes = (*env)->GetByteArrayElements(env, pcmBytes, NULL);
    if (bytes == NULL) {
        free(audio);
        return JNI_FALSE;
    }
    const uint8_t *p = (const uint8_t *) bytes + offset;
    for (size_t i = 0; i < samples; i++) {
        int16_t sample = (int16_t) (p[i * 2] | (p[i * 2 + 1] << 8));
        audio[i] = (float) sample / 32768.0f;
    }
    (*env)->ReleaseByteArrayElements(env, pcmBytes, bytes, JNI_ABORT);

    jfloat *probs = (*env)->GetFloatArrayElements(env, probsOut, NULL);
    if (probs == NULL) {
        free(audio);
        return JNI_FALSE;
    }
    const int32_t res = tinylid_predict(m, audio, samples, 16000, exact ? 1 : 0, probs);
    (*env)->ReleaseFloatArrayElements(env, probsOut, probs, 0);
    free(audio);
    return res == 0 ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_io_tinyasr_android_jni_TinyLidNative_nativeRestrict(
    JNIEnv *env,
    jclass clazz,
    jlong modelHandle,
    jfloatArray probsInOut,
    jstring allowedLangs
) {
    const TinylidModel *m = (const TinylidModel *) (intptr_t) modelHandle;
    if (m == NULL || probsInOut == NULL || allowedLangs == NULL) return JNI_FALSE;
    if ((uint32_t) (*env)->GetArrayLength(env, probsInOut) < tinylid_num_languages(m)) return JNI_FALSE;

    const char *list = (*env)->GetStringUTFChars(env, allowedLangs, NULL);
    if (list == NULL) return JNI_FALSE;

    jfloat *probs = (*env)->GetFloatArrayElements(env, probsInOut, NULL);
    const int32_t res = probs != NULL ? tinylid_restrict(m, probs, list, probs) : -1;
    if (probs != NULL) {
        (*env)->ReleaseFloatArrayElements(env, probsInOut, probs, 0);
    }
    (*env)->ReleaseStringUTFChars(env, allowedLangs, list);
    return res == 0 ? JNI_TRUE : JNI_FALSE;
}
