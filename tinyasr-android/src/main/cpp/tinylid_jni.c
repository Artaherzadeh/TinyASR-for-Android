#include <android/log.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>

#include "tinylid.h"

#define LOG_TAG "TinyLidNative"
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

static float *pcm16_to_float(JNIEnv *env, jbyteArray pcmBytes, jint offset, jint length, size_t *outSamples) {
    if (pcmBytes == NULL || length < 2) return NULL;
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
    *outSamples = samples;
    return audio;
}

JNIEXPORT jlong JNICALL
Java_io_tinyasr_android_jni_TinyLidNative_nativeLoadFile(
    JNIEnv *env,
    jclass clazz,
    jstring modelPath,
    jstring vadPath,
    jint threads
) {
    if (modelPath == NULL) return 0;
    const char *path = (*env)->GetStringUTFChars(env, modelPath, NULL);
    if (path == NULL) return 0;

    MappedFile lid_file;
    int ok_lid = map_file_readonly(path, &lid_file);
    (*env)->ReleaseStringUTFChars(env, modelPath, path);
    if (!ok_lid) return 0;

    TinylidModel *model = tinylid_load(lid_file.data, lid_file.len);
    unmap_file(&lid_file);
    if (model == NULL) {
        LOGE("tinylid_load rejected model file");
        return 0;
    }

    int vad_attached = 0;
    if (vadPath != NULL) {
        const char *vp = (*env)->GetStringUTFChars(env, vadPath, NULL);
        if (vp != NULL) {
            MappedFile vad_file;
            if (map_file_readonly(vp, &vad_file)) {
                if (tinylid_set_vad(model, vad_file.data, vad_file.len) == 0) {
                    vad_attached = 1;
                } else {
                    LOGE("tinylid_set_vad failed for %s", vp);
                }
                unmap_file(&vad_file);
            }
            (*env)->ReleaseStringUTFChars(env, vadPath, vp);
        }
    }

    uint32_t t = threads > 1 ? (uint32_t) threads : 1u;
    if (t > 1u) {
        tinylid_set_threads(model, t);
    }
    LOGD("tinylid loaded (classes=%u, vad=%d, threads=%u)",
         tinylid_num_languages(model), vad_attached, t);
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

/**
 * Measures Silero-VAD speech milliseconds in a 16 kHz PCM16 buffer (capped at maxSpeechMs).
 * Returns -1 if Silero VAD is not attached or allocation fails.
 */
JNIEXPORT jint JNICALL
Java_io_tinyasr_android_jni_TinyLidNative_nativeSpeechMsPcm16(
    JNIEnv *env,
    jclass clazz,
    jlong modelHandle,
    jbyteArray pcmBytes,
    jint offset,
    jint length,
    jint maxSpeechMs
) {
    const TinylidModel *m = (const TinylidModel *) (intptr_t) modelHandle;
    if (m == NULL || pcmBytes == NULL || length < 2) return -1;

    size_t samples = 0;
    float *audio = pcm16_to_float(env, pcmBytes, offset, length, &samples);
    if (audio == NULL) return -1;

    float *speech = (float *) malloc(samples * sizeof(float));
    if (speech == NULL) {
        free(audio);
        return -1;
    }

    const int64_t speech_samples = tinylid_speech(m, audio, samples, speech);
    free(speech);
    free(audio);
    if (speech_samples < 0) return -1;

    int speech_ms = (int) (speech_samples / 16);
    if (maxSpeechMs > 0 && speech_ms > maxSpeechMs) {
        speech_ms = maxSpeechMs;
    }
    return (jint) speech_ms;
}

/**
 * Extracts speech-only audio using Silero VAD (`tinylid_speech`), caps at `maxSpeechMs`,
 * and runs `tinylid_predict_parallel` if at least `minSpeechMs` of speech was found.
 * Returns speech milliseconds (>0) when predictions were written to `probsOut`,
 * 0 if speech was below `minSpeechMs`, or -1 if VAD is unavailable or prediction failed.
 */
JNIEXPORT jint JNICALL
Java_io_tinyasr_android_jni_TinyLidNative_nativePredictSpeechPcm16(
    JNIEnv *env,
    jclass clazz,
    jlong modelHandle,
    jbyteArray pcmBytes,
    jint offset,
    jint length,
    jint minSpeechMs,
    jint maxSpeechMs,
    jboolean exact,
    jfloatArray probsOut
) {
    const TinylidModel *m = (const TinylidModel *) (intptr_t) modelHandle;
    if (m == NULL || pcmBytes == NULL || probsOut == NULL || length < 2) return -1;

    size_t samples = 0;
    float *audio = pcm16_to_float(env, pcmBytes, offset, length, &samples);
    if (audio == NULL) return -1;

    float *speech = (float *) malloc(samples * sizeof(float));
    if (speech == NULL) {
        free(audio);
        return -1;
    }

    const int64_t speech_samples = tinylid_speech(m, audio, samples, speech);
    free(audio);
    if (speech_samples < 0) {
        free(speech);
        return -1;
    }

    size_t capped_samples = (size_t) speech_samples;
    if (maxSpeechMs > 0) {
        const size_t max_samples = (size_t) maxSpeechMs * 16u;
        if (capped_samples > max_samples) capped_samples = max_samples;
    }
    const int speech_ms = (int) (capped_samples / 16u);
    if (speech_ms < minSpeechMs || capped_samples < 16u) {
        free(speech);
        return 0;
    }

    jfloat *probs = (*env)->GetFloatArrayElements(env, probsOut, NULL);
    if (probs == NULL) {
        free(speech);
        return -1;
    }
    const int32_t res = tinylid_predict_parallel(m, speech, capped_samples, 16000, exact ? 1 : 0, probs);
    (*env)->ReleaseFloatArrayElements(env, probsOut, probs, 0);
    free(speech);
    return res == 0 ? (jint) speech_ms : -1;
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

    size_t samples = 0;
    float *audio = pcm16_to_float(env, pcmBytes, offset, length, &samples);
    if (audio == NULL) return JNI_FALSE;

    jfloat *probs = (*env)->GetFloatArrayElements(env, probsOut, NULL);
    if (probs == NULL) {
        free(audio);
        return JNI_FALSE;
    }
    const int32_t res = tinylid_predict_parallel(m, audio, samples, 16000, exact ? 1 : 0, probs);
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
