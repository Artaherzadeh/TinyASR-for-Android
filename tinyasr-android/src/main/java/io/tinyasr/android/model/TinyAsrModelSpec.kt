package io.tinyasr.android.model

/**
 * Describes a TinyASR / TinyLID model artifact (`.tzf`, `silero_vad.onnx`, `tinylid.bin`, or `tinypar.tpar`).
 */
data class TinyAsrModelSpec(
    val id: String,
    val kind: ModelKind,
    val fileName: String,
    val gzipAssetPath: String? = null,
    val downloadUrl: String? = null,
    val sha256: String? = null,
    val compressedBytes: Long = 0L,
    val uncompressedBytes: Long = 0L,
    val minLibVersion: Int = 1,
    val languages: List<String> = emptyList(),
)

enum class ModelKind {
    Asr,
    Vad,
    Lid,
    Para,
}

/**
 * Metadata for a supported spoken language in TinyASR.
 */
data class TinyAsrLanguageInfo(
    val code: String,
    val nativeName: String,
    val englishName: String,
    val modelId: String,
    val variants: List<String> = listOf(code),
)

/**
 * Manifest of models known to [TinyAsrModelRegistry].
 */
data class TinyAsrModelManifest(
    val models: List<TinyAsrModelSpec>,
    val languageToModelId: Map<String, String>,
    val vadModelId: String = ModelIds.VAD,
    val lidModelId: String = ModelIds.LID,
    val paraModelId: String = ModelIds.PARA,
) {
    fun specById(id: String): TinyAsrModelSpec? = models.firstOrNull { it.id == id }

    fun asrSpecForLanguage(langCode: String): TinyAsrModelSpec? {
        val base = normalizeBaseLang(langCode)
        val mappedId = languageToModelId[base]
        if (mappedId != null) {
            return specById(mappedId)
        }
        return models.firstOrNull { spec ->
            spec.kind == ModelKind.Asr && spec.languages.any { normalizeBaseLang(it) == base }
        }
    }

    object ModelIds {
        const val EN_RU_UK = "en-ru-uk"
        const val EN_ES_IT_PT = "en-es-it-pt"
        const val UZ = "uz"
        const val EN_FA = "en-fa"
        const val EN_KM = "en-km"
        const val AR = "ar"
        const val ID_MS = "id-ms"
        const val FR_DE = "fr-de"
        const val ZH = "zh"
        const val TR_AZ = "tr-az"
        const val HI_MR_UR = "hi-mr-ur"
        const val PL_CS_SK = "pl-cs-sk"
        const val BG_SR_HR_BS_SL_MK = "bg-sr-hr-bs-sl-mk"
        const val KO = "ko"
        const val VI = "vi"
        const val VAD = "silero-vad"
        const val LID = "tinylid"
        const val PARA = "tinypar"
    }

    companion object {
        fun normalizeBaseLang(code: String): String =
            code.trim().lowercase().substringBefore('-').substringBefore('_')

        /** All 59 spoken language classes recognized by `tinylid.bin` (plus `other` = 60 total). */
        val ALL_LID_LANGUAGES: List<String> = listOf(
            "ar", "az", "bg", "bn", "bs", "ca", "cs", "da", "de", "el",
            "en", "es", "et", "fa", "fi", "fr", "he", "hi", "hr", "hu",
            "hy", "id", "is", "it", "ja", "ka", "kk", "km", "kn", "ko",
            "lo", "lt", "lv", "mk", "mn", "mr", "ms", "nl", "no", "pl",
            "pt", "ro", "ru", "sk", "sl", "sq", "sr", "sv", "ta", "te",
            "th", "tl", "tr", "uk", "ur", "uz", "vi", "yue", "zh",
        )

        /** Complete catalog of all 31 ASR-supported languages across the 15 TinyASR language packs. */
        val SUPPORTED_LANGUAGES: List<TinyAsrLanguageInfo> = listOf(
            TinyAsrLanguageInfo("en", "English", "English", ModelIds.EN_RU_UK),
            TinyAsrLanguageInfo("fa", "فارسی", "Persian", ModelIds.EN_FA),
            TinyAsrLanguageInfo(
                code = "ar",
                nativeName = "العربية",
                englishName = "Arabic",
                modelId = ModelIds.AR,
                variants = listOf(
                    "ar", "ar-EG", "ar-Levantine", "ar-Gulf", "ar-IQ",
                    "ar-MA", "ar-DZ", "ar-TN", "ar-LY", "ar-SD", "ar-YE", "ar-MR",
                ),
            ),
            TinyAsrLanguageInfo("ru", "Русский", "Russian", ModelIds.EN_RU_UK),
            TinyAsrLanguageInfo("uk", "Українська", "Ukrainian", ModelIds.EN_RU_UK),
            TinyAsrLanguageInfo("es", "Español", "Spanish", ModelIds.EN_ES_IT_PT),
            TinyAsrLanguageInfo("it", "Italiano", "Italian", ModelIds.EN_ES_IT_PT),
            TinyAsrLanguageInfo("pt", "Português", "Portuguese", ModelIds.EN_ES_IT_PT),
            TinyAsrLanguageInfo("fr", "Français", "French", ModelIds.FR_DE),
            TinyAsrLanguageInfo("de", "Deutsch", "German", ModelIds.FR_DE),
            TinyAsrLanguageInfo("tr", "Türkçe", "Turkish", ModelIds.TR_AZ),
            TinyAsrLanguageInfo("az", "Azərbaycan dili", "Azerbaijani", ModelIds.TR_AZ),
            TinyAsrLanguageInfo("zh", "中文", "Chinese", ModelIds.ZH, listOf("zh-Hans", "zh-Hant")),
            TinyAsrLanguageInfo("hi", "हिन्दी", "Hindi", ModelIds.HI_MR_UR, listOf("hi", "hi-Deva")),
            TinyAsrLanguageInfo("mr", "मराठी", "Marathi", ModelIds.HI_MR_UR, listOf("mr", "mr-Deva")),
            TinyAsrLanguageInfo("ur", "اردو", "Urdu", ModelIds.HI_MR_UR),
            TinyAsrLanguageInfo("id", "Bahasa Indonesia", "Indonesian", ModelIds.ID_MS),
            TinyAsrLanguageInfo("ms", "Bahasa Melayu", "Malay", ModelIds.ID_MS),
            TinyAsrLanguageInfo("uz", "Oʻzbekcha", "Uzbek", ModelIds.UZ, listOf("uz-Latn", "uz-Latin-Russian", "uz-Cyrl")),
            TinyAsrLanguageInfo("km", "ខ្មែរ", "Khmer", ModelIds.EN_KM),
            TinyAsrLanguageInfo("pl", "Polski", "Polish", ModelIds.PL_CS_SK),
            TinyAsrLanguageInfo("cs", "Čeština", "Czech", ModelIds.PL_CS_SK),
            TinyAsrLanguageInfo("sk", "Slovenčina", "Slovak", ModelIds.PL_CS_SK),
            TinyAsrLanguageInfo("bg", "Български", "Bulgarian", ModelIds.BG_SR_HR_BS_SL_MK),
            TinyAsrLanguageInfo("sr", "Српски", "Serbian", ModelIds.BG_SR_HR_BS_SL_MK, listOf("sr", "sr_latn")),
            TinyAsrLanguageInfo("hr", "Hrvatski", "Croatian", ModelIds.BG_SR_HR_BS_SL_MK),
            TinyAsrLanguageInfo("bs", "Bosanski", "Bosnian", ModelIds.BG_SR_HR_BS_SL_MK),
            TinyAsrLanguageInfo("sl", "Slovenščina", "Slovenian", ModelIds.BG_SR_HR_BS_SL_MK),
            TinyAsrLanguageInfo("mk", "Македонски", "Macedonian", ModelIds.BG_SR_HR_BS_SL_MK),
            TinyAsrLanguageInfo("ko", "한국어", "Korean", ModelIds.KO),
            TinyAsrLanguageInfo("vi", "Tiếng Việt", "Vietnamese", ModelIds.VI),
        )

        /**
         * Complete manifest registering all 15 TinyASR packs (31 languages), Silero VAD,
         * 59-language `tinylid.bin` (60 classes with `other`), and optional `tinypar.tpar`.
         */
        fun allLanguages(
            assetDir: String = "tinyasr",
            cdnBaseUrl: String? = null,
        ): TinyAsrModelManifest {
            fun urlFor(gzName: String): String? =
                cdnBaseUrl?.trimEnd('/')?.let { "$it/$gzName" }

            fun asr(
                id: String,
                fileName: String,
                compressedBytes: Long,
                uncompressedBytes: Long,
                minLibVersion: Int,
                languages: List<String>,
            ): TinyAsrModelSpec = TinyAsrModelSpec(
                id = id,
                kind = ModelKind.Asr,
                fileName = fileName,
                gzipAssetPath = "$assetDir/$fileName.gz",
                downloadUrl = urlFor("$fileName.gz"),
                compressedBytes = compressedBytes,
                uncompressedBytes = uncompressedBytes,
                minLibVersion = minLibVersion,
                languages = languages,
            )

            return TinyAsrModelManifest(
                models = listOf(
                    asr(ModelIds.EN_RU_UK, "en-ru-uk.tzf", 33_400_935L, 38_257_705L, 7, listOf("en", "ru", "uk")),
                    asr(ModelIds.EN_ES_IT_PT, "en-es-it-pt.tzf", 32_201_841L, 36_923_569L, 7, listOf("en", "es", "it", "pt")),
                    asr(ModelIds.UZ, "uz.tzf", 34_192_850L, 39_151_265L, 7, listOf("uz-Latn", "uz-Latin-Russian", "uz-Cyrl")),
                    asr(ModelIds.EN_FA, "en-fa.tzf", 30_111_631L, 34_619_127L, 7, listOf("en", "fa")),
                    asr(ModelIds.EN_KM, "en-km.tzf", 30_127_841L, 34_618_350L, 7, listOf("en", "km")),
                    asr(
                        ModelIds.AR,
                        "ar.tzf",
                        31_288_207L,
                        47_732_701L,
                        7,
                        listOf("ar", "ar-EG", "ar-Levantine", "ar-Gulf", "ar-IQ", "ar-MA", "ar-DZ", "ar-TN", "ar-LY", "ar-SD", "ar-YE", "ar-MR"),
                    ),
                    asr(ModelIds.ID_MS, "id-ms.tzf", 31_307_751L, 37_020_915L, 4, listOf("id", "ms")),
                    asr(ModelIds.FR_DE, "fr-de.tzf", 32_274_593L, 37_013_290L, 5, listOf("fr", "de")),
                    asr(ModelIds.ZH, "zh.tzf", 37_248_441L, 49_852_403L, 6, listOf("zh-Hans", "zh-Hant")),
                    asr(ModelIds.TR_AZ, "tr-az.tzf", 31_313_514L, 37_020_527L, 4, listOf("tr", "az")),
                    asr(ModelIds.HI_MR_UR, "hi-mr-ur.tzf", 31_845_599L, 42_916_681L, 6, listOf("hi", "hi-Deva", "mr", "mr-Deva", "ur")),
                    asr(ModelIds.PL_CS_SK, "pl-cs-sk.tzf", 31_813_790L, 39_697_123L, 6, listOf("pl", "cs", "sk")),
                    asr(ModelIds.BG_SR_HR_BS_SL_MK, "bg-sr-hr-bs-sl-mk.tzf", 36_792_926L, 41_178_617L, 7, listOf("bg", "sr", "sr_latn", "hr", "bs", "sl", "mk")),
                    asr(ModelIds.KO, "ko.tzf", 37_738_591L, 42_241_386L, 7, listOf("ko")),
                    asr(ModelIds.VI, "vi.tzf", 36_756_266L, 41_179_177L, 7, listOf("vi")),
                    TinyAsrModelSpec(
                        id = ModelIds.VAD,
                        kind = ModelKind.Vad,
                        fileName = "silero_vad.onnx",
                        gzipAssetPath = "$assetDir/silero_vad.onnx.gz",
                        downloadUrl = urlFor("silero_vad.onnx.gz"),
                        compressedBytes = 1_936_861L,
                        uncompressedBytes = 2_204_103L,
                        minLibVersion = 1,
                    ),
                    TinyAsrModelSpec(
                        id = ModelIds.LID,
                        kind = ModelKind.Lid,
                        fileName = "tinylid.bin",
                        gzipAssetPath = "$assetDir/tinylid.bin.gz",
                        downloadUrl = urlFor("tinylid.bin.gz"),
                        compressedBytes = 3_873_157L,
                        uncompressedBytes = 4_438_743L,
                        minLibVersion = 1,
                        languages = ALL_LID_LANGUAGES,
                    ),
                    TinyAsrModelSpec(
                        id = ModelIds.PARA,
                        kind = ModelKind.Para,
                        fileName = "tinypar.tpar",
                        gzipAssetPath = "$assetDir/tinypar.tpar.gz",
                        downloadUrl = urlFor("tinypar.tpar.gz"),
                        compressedBytes = 714_848L,
                        uncompressedBytes = 809_036L,
                        minLibVersion = 8,
                    ),
                ),
                languageToModelId = SUPPORTED_LANGUAGES.associate { it.code to it.modelId },
            )
        }
    }
}
