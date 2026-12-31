package io.tinyasr.android.jni

internal object TinyLidNative {
    fun ensureLoaded() {
        TinyAsrNative.ensureLoaded()
    }

    @JvmStatic
    external fun nativeLoadFile(modelPath: String, vadPath: String?, threads: Int): Long

    @JvmStatic
    external fun nativeFree(modelHandle: Long)

    @JvmStatic
    external fun nativeLanguages(modelHandle: Long): Array<String>?

    @JvmStatic
    external fun nativeSpeechMsPcm16(
        modelHandle: Long,
        pcmBytes: ByteArray,
        offset: Int,
        length: Int,
        maxSpeechMs: Int,
    ): Int

    @JvmStatic
    external fun nativePredictSpeechPcm16(
        modelHandle: Long,
        pcmBytes: ByteArray,
        offset: Int,
        length: Int,
        minSpeechMs: Int,
        maxSpeechMs: Int,
        exact: Boolean,
        probsOut: FloatArray,
    ): Int

    @JvmStatic
    external fun nativePredictPcm16(
        modelHandle: Long,
        pcmBytes: ByteArray,
        offset: Int,
        length: Int,
        exact: Boolean,
        probsOut: FloatArray,
    ): Boolean

    @JvmStatic
    external fun nativeRestrict(
        modelHandle: Long,
        probsInOut: FloatArray,
        allowedLangs: String,
    ): Boolean
}
