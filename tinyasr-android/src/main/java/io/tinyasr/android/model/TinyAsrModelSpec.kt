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
 * Maps language codes (e.g. `"en"`, `"fa"`, `"ar"`, `"fr"`, `"de"`, `"ku-Sorani"`, ...) to their preferred ASR model ID.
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
        val trimmed = langCode.trim()
        val exactId = languageToModelId[trimmed]
            ?: languageToModelId.entries.firstOrNull { it.key.equals(trimmed, ignoreCase = true) }?.value
        if (exactId != null) {
            return specById(exactId)
        }
        val base = normalizeBaseLang(trimmed)
        val mappedId = languageToModelId[base]
        if (mappedId != null) {
            return specById(mappedId)
        }
        return models.firstOrNull { spec ->
            spec.kind == ModelKind.Asr && spec.languages.any {
                it.equals(trimmed, ignoreCase = true) || normalizeBaseLang(it) == base
            }
        }
    }

    object ModelIds {
        const val EN_RU_UK = "en-ru-uk"
        const val EN_ES_IT_PT = "en-es-it-pt"
        const val UZ = "uz"
        const val FA = "fa"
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
        const val NL_SV_NO_DA_IS_AF = "nl-sv-no-da-is-af"
        const val JA = "ja"
        const val HE = "he"
        const val KK_KY = "kk-ky"
        const val TH_LO = "th-lo"
        const val MY = "my"
        const val GU_BN_PA_SI_OR_AS = "gu-bn-pa-si-or-as"
        const val TA_TE_KN_ML = "ta-te-kn-ml"
        const val HU_FI_ET = "hu-fi-et"
        const val RO_SQ = "ro-sq"
        const val EL = "el"
        const val KA_HY = "ka-hy"
        const val YUE = "yue"
        const val LT_LV = "lt-lv"
        const val KU = "ku"
        const val TT_BA = "tt-ba"
        const val MN = "mn"
        const val TG = "tg"
        const val TK = "tk"
        const val AM = "am"
        const val BE = "be"
        const val BN = "bn"
        const val VAD = "silero-vad"
        const val LID = "tinylid"
        const val PARA = "tinypar"
    }

    companion object {
        fun normalizeBaseLang(code: String): String =
            code.trim().lowercase().substringBefore('-').substringBefore('_')

        /** Spoken language classes recognized by `tinylid.bin` (78 languages + `other`). */
        val ALL_LID_LANGUAGES: List<String> = listOf(
            "af", "am", "ar", "as", "az", "ba", "be", "bg", "bn", "bs",
            "ca", "cs", "da", "de", "el", "en", "es", "et", "fa", "fi",
            "fr", "gu", "he", "hi", "hr", "hu", "hy", "id", "is", "it",
            "ja", "ka", "kk", "km", "kn", "ko", "ku-Kurmanji", "ku-Sorani",
            "ky", "lo", "lt", "lv", "mk", "ml", "mn", "mr", "ms", "my",
            "ne", "nl", "no", "or", "pa", "pl", "pt", "ro", "ru", "si",
            "sk", "sl", "sq", "sr", "sv", "ta", "te", "tg", "th", "tk",
            "tl", "tr", "tt", "uk", "ur", "uz", "vi", "yue", "zh",
        )

        /** Complete catalog of all 75 ASR-supported languages across the 37 active TinyASR language packs. */
        val SUPPORTED_LANGUAGES: List<TinyAsrLanguageInfo> = listOf(
            TinyAsrLanguageInfo("en", "English", "English", ModelIds.EN_RU_UK),
            TinyAsrLanguageInfo("fa", "فارسی", "Persian", ModelIds.FA),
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
            TinyAsrLanguageInfo("yue", "粵語", "Cantonese", ModelIds.YUE),
            TinyAsrLanguageInfo("ja", "日本語", "Japanese", ModelIds.JA, listOf("ja", "ja-Hira", "ja-Kana")),
            TinyAsrLanguageInfo("ko", "한국어", "Korean", ModelIds.KO),
            TinyAsrLanguageInfo("vi", "Tiếng Việt", "Vietnamese", ModelIds.VI),
            TinyAsrLanguageInfo("hi", "हिन्दी", "Hindi", ModelIds.HI_MR_UR, listOf("hi", "hi-Deva")),
            TinyAsrLanguageInfo("mr", "मराठी", "Marathi", ModelIds.HI_MR_UR, listOf("mr", "mr-Deva")),
            TinyAsrLanguageInfo("ur", "اردو", "Urdu", ModelIds.HI_MR_UR),
            TinyAsrLanguageInfo("bn", "বাংলা", "Bengali", ModelIds.BN),
            TinyAsrLanguageInfo("gu", "ગુજરાતી", "Gujarati", ModelIds.GU_BN_PA_SI_OR_AS),
            TinyAsrLanguageInfo("pa", "ਪੰਜਾਬੀ", "Punjabi", ModelIds.GU_BN_PA_SI_OR_AS),
            TinyAsrLanguageInfo("si", "සිංහල", "Sinhala", ModelIds.GU_BN_PA_SI_OR_AS),
            TinyAsrLanguageInfo("or", "ଓଡ଼ିଆ", "Odia", ModelIds.GU_BN_PA_SI_OR_AS),
            TinyAsrLanguageInfo("as", "অসমীয়া", "Assamese", ModelIds.GU_BN_PA_SI_OR_AS),
            TinyAsrLanguageInfo("ta", "தமிழ்", "Tamil", ModelIds.TA_TE_KN_ML),
            TinyAsrLanguageInfo("te", "తెలుగు", "Telugu", ModelIds.TA_TE_KN_ML),
            TinyAsrLanguageInfo("kn", "ಕನ್ನಡ", "Kannada", ModelIds.TA_TE_KN_ML),
            TinyAsrLanguageInfo("ml", "മലയാളം", "Malayalam", ModelIds.TA_TE_KN_ML),
            TinyAsrLanguageInfo("id", "Bahasa Indonesia", "Indonesian", ModelIds.ID_MS),
            TinyAsrLanguageInfo("ms", "Bahasa Melayu", "Malay", ModelIds.ID_MS),
            TinyAsrLanguageInfo("th", "ไทย", "Thai", ModelIds.TH_LO),
            TinyAsrLanguageInfo("lo", "ລາວ", "Lao", ModelIds.TH_LO),
            TinyAsrLanguageInfo("my", "မြန်မာ", "Burmese", ModelIds.MY),
            TinyAsrLanguageInfo("km", "ខ្មែរ", "Khmer", ModelIds.EN_KM),
            TinyAsrLanguageInfo("nl", "Nederlands", "Dutch", ModelIds.NL_SV_NO_DA_IS_AF),
            TinyAsrLanguageInfo("sv", "Svenska", "Swedish", ModelIds.NL_SV_NO_DA_IS_AF),
            TinyAsrLanguageInfo("no", "Norsk", "Norwegian", ModelIds.NL_SV_NO_DA_IS_AF, listOf("no-Bokmål", "no-Nynorsk")),
            TinyAsrLanguageInfo("da", "Dansk", "Danish", ModelIds.NL_SV_NO_DA_IS_AF),
            TinyAsrLanguageInfo("is", "Íslenska", "Icelandic", ModelIds.NL_SV_NO_DA_IS_AF),
            TinyAsrLanguageInfo("af", "Afrikaans", "Afrikaans", ModelIds.NL_SV_NO_DA_IS_AF),
            TinyAsrLanguageInfo("pl", "Polski", "Polish", ModelIds.PL_CS_SK),
            TinyAsrLanguageInfo("cs", "Čeština", "Czech", ModelIds.PL_CS_SK),
            TinyAsrLanguageInfo("sk", "Slovenčina", "Slovak", ModelIds.PL_CS_SK),
            TinyAsrLanguageInfo("bg", "Български", "Bulgarian", ModelIds.BG_SR_HR_BS_SL_MK),
            TinyAsrLanguageInfo("sr", "Српски", "Serbian", ModelIds.BG_SR_HR_BS_SL_MK, listOf("sr", "sr_latn")),
            TinyAsrLanguageInfo("hr", "Hrvatski", "Croatian", ModelIds.BG_SR_HR_BS_SL_MK),
            TinyAsrLanguageInfo("bs", "Bosanski", "Bosnian", ModelIds.BG_SR_HR_BS_SL_MK),
            TinyAsrLanguageInfo("sl", "Slovenščina", "Slovenian", ModelIds.BG_SR_HR_BS_SL_MK),
            TinyAsrLanguageInfo("mk", "Македонски", "Macedonian", ModelIds.BG_SR_HR_BS_SL_MK),
            TinyAsrLanguageInfo("hu", "Magyar", "Hungarian", ModelIds.HU_FI_ET),
            TinyAsrLanguageInfo("fi", "Suomi", "Finnish", ModelIds.HU_FI_ET),
            TinyAsrLanguageInfo("et", "Eesti", "Estonian", ModelIds.HU_FI_ET),
            TinyAsrLanguageInfo("ro", "Română", "Romanian", ModelIds.RO_SQ),
            TinyAsrLanguageInfo("sq", "Shqip", "Albanian", ModelIds.RO_SQ),
            TinyAsrLanguageInfo("el", "Ελληνικά", "Greek", ModelIds.EL),
            TinyAsrLanguageInfo("lt", "Lietuvių", "Lithuanian", ModelIds.LT_LV),
            TinyAsrLanguageInfo("lv", "Latviešu", "Latvian", ModelIds.LT_LV),
            TinyAsrLanguageInfo("be", "Беларуская", "Belarusian", ModelIds.BE),
            TinyAsrLanguageInfo("he", "עברית", "Hebrew", ModelIds.HE),
            TinyAsrLanguageInfo("ka", "ქართული", "Georgian", ModelIds.KA_HY),
            TinyAsrLanguageInfo("hy", "Հայերեն", "Armenian", ModelIds.KA_HY),
            TinyAsrLanguageInfo("ku-Kurmanji", "Kurmancî", "Kurdish (Kurmanji)", ModelIds.KU),
            TinyAsrLanguageInfo("ku-Sorani", "کوردیی ناوەندی", "Kurdish (Sorani)", ModelIds.KU),
            TinyAsrLanguageInfo("uz", "Oʻzbekcha", "Uzbek", ModelIds.UZ, listOf("uz-Latn", "uz-Latin-Russian", "uz-Cyrl")),
            TinyAsrLanguageInfo("kk", "Қазақша", "Kazakh", ModelIds.KK_KY),
            TinyAsrLanguageInfo("ky", "Кыргызча", "Kyrgyz", ModelIds.KK_KY),
            TinyAsrLanguageInfo("tg", "Тоҷикӣ", "Tajik", ModelIds.TG),
            TinyAsrLanguageInfo("tk", "Türkmençe", "Turkmen", ModelIds.TK),
            TinyAsrLanguageInfo("tt", "Татарча", "Tatar", ModelIds.TT_BA),
            TinyAsrLanguageInfo("ba", "Башҡортса", "Bashkir", ModelIds.TT_BA),
            TinyAsrLanguageInfo("mn", "Монгол", "Mongolian", ModelIds.MN),
            TinyAsrLanguageInfo("am", "አማርኛ", "Amharic", ModelIds.AM),
        )

        /**
         * Complete manifest registering all 37 active TinyASR packs (75 languages, plus legacy `en-fa`),
         * Silero VAD, 78-language `tinylid.bin`, and optional `tinypar.tpar`.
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
                sha256: String? = null,
            ): TinyAsrModelSpec = TinyAsrModelSpec(
                id = id,
                kind = ModelKind.Asr,
                fileName = fileName,
                gzipAssetPath = "$assetDir/$fileName.gz",
                downloadUrl = urlFor("$fileName.gz"),
                sha256 = sha256,
                compressedBytes = compressedBytes,
                uncompressedBytes = uncompressedBytes,
                minLibVersion = minLibVersion,
                languages = languages,
            )

            return TinyAsrModelManifest(
                models = listOf(
                    asr(
                        id = ModelIds.EN_RU_UK,
                        fileName = "en-ru-uk.tzf",
                        compressedBytes = 33_400_935L,
                        uncompressedBytes = 38_257_705L,
                        minLibVersion = 7,
                        languages = listOf("en", "ru", "uk"),
                        sha256 = "5215d4e6c90b9c119f1267862d83833ba5b6ea9c28c5df4ebefe4265e26f2f53",
                    ),
                    asr(
                        id = ModelIds.EN_ES_IT_PT,
                        fileName = "en-es-it-pt.tzf",
                        compressedBytes = 32_201_841L,
                        uncompressedBytes = 36_923_569L,
                        minLibVersion = 7,
                        languages = listOf("en", "es", "it", "pt"),
                        sha256 = "7f2dcfcf16abd076769291aff538afa48ae08697c1ec69b90c7b9896f28b2e20",
                    ),
                    asr(
                        id = ModelIds.UZ,
                        fileName = "uz.tzf",
                        compressedBytes = 34_192_850L,
                        uncompressedBytes = 39_151_265L,
                        minLibVersion = 7,
                        languages = listOf("uz-Latn", "uz-Latin-Russian", "uz-Cyrl"),
                        sha256 = "525696fb30a35ca5adb5615faec55553f451b9c2aa5401b33fa15bec2ae833b6",
                    ),
                    asr(
                        id = ModelIds.FA,
                        fileName = "fa.tzf",
                        compressedBytes = 35_815_700L,
                        uncompressedBytes = 40_114_515L,
                        minLibVersion = 9,
                        languages = listOf("fa"),
                        sha256 = "aaec798b1752cac92070a21f76ade1eb5773d118990345006f92891978a81514",
                    ),
                    asr(
                        id = ModelIds.EN_FA,
                        fileName = "en-fa.tzf",
                        compressedBytes = 30_111_631L,
                        uncompressedBytes = 34_619_127L,
                        minLibVersion = 7,
                        languages = listOf("en", "fa"),
                        sha256 = "026ec5da9f9eede7619f2c18e1fe2766a389dd6368f998572d2edc7cb9e36411",
                    ),
                    asr(
                        id = ModelIds.EN_KM,
                        fileName = "en-km.tzf",
                        compressedBytes = 30_127_841L,
                        uncompressedBytes = 34_618_350L,
                        minLibVersion = 7,
                        languages = listOf("en", "km"),
                        sha256 = "3c967ecf85208ef859f8610084df306b844f01a82f072aeda1413f960774d590",
                    ),
                    asr(
                        id = ModelIds.AR,
                        fileName = "ar.tzf",
                        compressedBytes = 31_288_207L,
                        uncompressedBytes = 47_732_701L,
                        minLibVersion = 7,
                        languages = listOf(
                            "ar", "ar-EG", "ar-Levantine", "ar-Gulf", "ar-IQ",
                            "ar-MA", "ar-DZ", "ar-TN", "ar-LY", "ar-SD", "ar-YE", "ar-MR",
                        ),
                        sha256 = "5fe1ead077de58c3ad899b9ca8f25bf64797872ca8f8a380d41a8ed927e8cbb4",
                    ),
                    asr(
                        id = ModelIds.ID_MS,
                        fileName = "id-ms.tzf",
                        compressedBytes = 31_307_751L,
                        uncompressedBytes = 37_020_915L,
                        minLibVersion = 4,
                        languages = listOf("id", "ms"),
                        sha256 = "6182c427226c7ac59e92690fb86cde8414eba8ecb41af1d048bfb19d0e552756",
                    ),
                    asr(
                        id = ModelIds.FR_DE,
                        fileName = "fr-de.tzf",
                        compressedBytes = 32_274_593L,
                        uncompressedBytes = 37_013_290L,
                        minLibVersion = 5,
                        languages = listOf("fr", "de"),
                        sha256 = "bad824503ae2250abab9004e36e863746e540209e01200a2294314e185a6b226",
                    ),
                    asr(
                        id = ModelIds.ZH,
                        fileName = "zh.tzf",
                        compressedBytes = 37_248_441L,
                        uncompressedBytes = 49_852_403L,
                        minLibVersion = 6,
                        languages = listOf("zh-Hans", "zh-Hant"),
                        sha256 = "5c381dab6ed388ac485c957835e3fe0d67edaebf00c98163b0666dabab478eea",
                    ),
                    asr(
                        id = ModelIds.TR_AZ,
                        fileName = "tr-az.tzf",
                        compressedBytes = 31_313_514L,
                        uncompressedBytes = 37_020_527L,
                        minLibVersion = 4,
                        languages = listOf("tr", "az"),
                        sha256 = "84120b4649fa4d0d44888ef149d03cac9e4cdfd895d3dd17739f07cc63c85f67",
                    ),
                    asr(
                        id = ModelIds.HI_MR_UR,
                        fileName = "hi-mr-ur.tzf",
                        compressedBytes = 31_845_599L,
                        uncompressedBytes = 42_916_681L,
                        minLibVersion = 6,
                        languages = listOf("hi", "hi-Deva", "mr", "mr-Deva", "ur"),
                        sha256 = "5f537351717b1770462a9d5b5c073e02a8f861b7610afcf517f7b7127cff3840",
                    ),
                    asr(
                        id = ModelIds.PL_CS_SK,
                        fileName = "pl-cs-sk.tzf",
                        compressedBytes = 31_813_790L,
                        uncompressedBytes = 39_697_123L,
                        minLibVersion = 6,
                        languages = listOf("pl", "cs", "sk"),
                        sha256 = "571550b959e5214de3d8426db75cf108eda63bb532795200c32f0838fbb91849",
                    ),
                    asr(
                        id = ModelIds.BG_SR_HR_BS_SL_MK,
                        fileName = "bg-sr-hr-bs-sl-mk.tzf",
                        compressedBytes = 36_792_926L,
                        uncompressedBytes = 41_178_617L,
                        minLibVersion = 9,
                        languages = listOf("bg", "sr", "sr_latn", "hr", "bs", "sl", "mk"),
                        sha256 = "633afa5ce0d5f8395bf340c40d74135e8c688e9039d7a29b2f3793ceb1fe55a9",
                    ),
                    asr(
                        id = ModelIds.KO,
                        fileName = "ko.tzf",
                        compressedBytes = 37_771_646L,
                        uncompressedBytes = 42_241_406L,
                        minLibVersion = 9,
                        languages = listOf("ko"),
                        sha256 = "90628502ceb88b0d06f7d47a0d01f2a2c5be7ff5df940050c8a58837396a24f0",
                    ),
                    asr(
                        id = ModelIds.VI,
                        fileName = "vi.tzf",
                        compressedBytes = 36_794_081L,
                        uncompressedBytes = 41_179_177L,
                        minLibVersion = 9,
                        languages = listOf("vi"),
                        sha256 = "3181dd5e2382c447fb09e204b90dd43f5cf93d44dab32ee20bb2b162cee139bb",
                    ),
                    asr(
                        id = ModelIds.NL_SV_NO_DA_IS_AF,
                        fileName = "nl-sv-no-da-is-af.tzf",
                        compressedBytes = 38_278_216L,
                        uncompressedBytes = 42_774_575L,
                        minLibVersion = 9,
                        languages = listOf("nl", "sv", "no-Bokmål", "no-Nynorsk", "da", "is", "af"),
                        sha256 = "f3953e13b986071c11fc333ae6d9ca973fc0a67e9364fb5203e4ac7082e8d234",
                    ),
                    asr(
                        id = ModelIds.JA,
                        fileName = "ja.tzf",
                        compressedBytes = 38_764_152L,
                        uncompressedBytes = 43_302_166L,
                        minLibVersion = 9,
                        languages = listOf("ja", "ja-Hira", "ja-Kana"),
                        sha256 = "a45ae9ceefd835f445129186d305162ee40a2c7603b2c8bd762e4a51cbb303d7",
                    ),
                    asr(
                        id = ModelIds.HE,
                        fileName = "he.tzf",
                        compressedBytes = 37_799_563L,
                        uncompressedBytes = 42_249_722L,
                        minLibVersion = 9,
                        languages = listOf("he"),
                        sha256 = "dcda824d137c690816796803af6dfccaab82beb3a1d9387e446803b12aa2d365",
                    ),
                    asr(
                        id = ModelIds.KK_KY,
                        fileName = "kk-ky.tzf",
                        compressedBytes = 37_766_871L,
                        uncompressedBytes = 42_249_763L,
                        minLibVersion = 9,
                        languages = listOf("kk", "ky"),
                        sha256 = "8cebf29c2f128fbbeed46a93681f47303dc80d0418a723671ba56fe2c2da1f06",
                    ),
                    asr(
                        id = ModelIds.TH_LO,
                        fileName = "th-lo.tzf",
                        compressedBytes = 36_804_890L,
                        uncompressedBytes = 41_183_271L,
                        minLibVersion = 9,
                        languages = listOf("th", "lo"),
                        sha256 = "eb8454822468b5d6b84846cd51ad92b1714278d435cefb818f8b43de68916e5c",
                    ),
                    asr(
                        id = ModelIds.MY,
                        fileName = "my.tzf",
                        compressedBytes = 35_838_550L,
                        uncompressedBytes = 40_117_529L,
                        minLibVersion = 9,
                        languages = listOf("my"),
                        sha256 = "d0deec7b8c745e5f66424c3b98e745d300b0c5f881372a040216dfcbdffda7ce",
                    ),
                    asr(
                        id = ModelIds.GU_BN_PA_SI_OR_AS,
                        fileName = "gu-bn-pa-si-or-as.tzf",
                        compressedBytes = 38_290_793L,
                        uncompressedBytes = 42_788_832L,
                        minLibVersion = 9,
                        languages = listOf("gu", "bn", "pa", "si", "or", "as"),
                        sha256 = "5199fb8981ed019731d7baa1b078043607814b9c10ee76f0ef741a4583d9c83d",
                    ),
                    asr(
                        id = ModelIds.TA_TE_KN_ML,
                        fileName = "ta-te-kn-ml.tzf",
                        compressedBytes = 38_749_394L,
                        uncompressedBytes = 43_324_246L,
                        minLibVersion = 9,
                        languages = listOf("ta", "te", "kn", "ml"),
                        sha256 = "650a602c38c3472f0edc7aed79419fa059dc1b8887dc2e49e2333503add04853",
                    ),
                    asr(
                        id = ModelIds.HU_FI_ET,
                        fileName = "hu-fi-et.tzf",
                        compressedBytes = 37_774_766L,
                        uncompressedBytes = 42_240_304L,
                        minLibVersion = 9,
                        languages = listOf("hu", "fi", "et"),
                        sha256 = "1a9748a89206e1dd0d34111d36e9c26e6ce81118da9258287601adcaaebca353",
                    ),
                    asr(
                        id = ModelIds.RO_SQ,
                        fileName = "ro-sq.tzf",
                        compressedBytes = 36_809_390L,
                        uncompressedBytes = 41_175_750L,
                        minLibVersion = 9,
                        languages = listOf("ro", "sq"),
                        sha256 = "3ded1e7a2330cf38ebabbf1521d90f91ab6f3c32fbf01be009910fc190546d91",
                    ),
                    asr(
                        id = ModelIds.EL,
                        fileName = "el.tzf",
                        compressedBytes = 35_845_004L,
                        uncompressedBytes = 40_113_843L,
                        minLibVersion = 9,
                        languages = listOf("el"),
                        sha256 = "d3f8672c1908d2bcc34c92ee33b32ea89deea0c0e94559b923d5b4a7f3cc2361",
                    ),
                    asr(
                        id = ModelIds.KA_HY,
                        fileName = "ka-hy.tzf",
                        compressedBytes = 36_813_389L,
                        uncompressedBytes = 41_183_471L,
                        minLibVersion = 9,
                        languages = listOf("ka", "hy"),
                        sha256 = "28977ea8f4dae34968e1bc8f717dc8c34773fdbad97e5991c4fa369e22e5d73b",
                    ),
                    asr(
                        id = ModelIds.YUE,
                        fileName = "yue.tzf",
                        compressedBytes = 39_728_127L,
                        uncompressedBytes = 44_359_429L,
                        minLibVersion = 9,
                        languages = listOf("yue"),
                        sha256 = "8e7cce5aed5c546930259bb7f0eb5073b72194c2a403775b5b30e00c32fec29e",
                    ),
                    asr(
                        id = ModelIds.LT_LV,
                        fileName = "lt-lv.tzf",
                        compressedBytes = 36_807_639L,
                        uncompressedBytes = 41_175_992L,
                        minLibVersion = 9,
                        languages = listOf("lt", "lv"),
                        sha256 = "908d833e27a77289c20ff114b9567e45836d33eb7b79af037df649906b7d6991",
                    ),
                    asr(
                        id = ModelIds.KU,
                        fileName = "ku.tzf",
                        compressedBytes = 36_787_172L,
                        uncompressedBytes = 41_178_347L,
                        minLibVersion = 9,
                        languages = listOf("ku-Kurmanji", "ku-Sorani"),
                        sha256 = "9036cad19914bbdef6e57e75632c397bfea8a38fa2c247ac07098deb73e4b04a",
                    ),
                    asr(
                        id = ModelIds.TT_BA,
                        fileName = "tt-ba.tzf",
                        compressedBytes = 37_754_690L,
                        uncompressedBytes = 42_248_672L,
                        minLibVersion = 9,
                        languages = listOf("tt", "ba"),
                        sha256 = "ef115fb5378a2dfed47504c39383fb64a57561fdc417044e1732a2959b7feb7c",
                    ),
                    asr(
                        id = ModelIds.MN,
                        fileName = "mn.tzf",
                        compressedBytes = 36_715_471L,
                        uncompressedBytes = 41_184_009L,
                        minLibVersion = 9,
                        languages = listOf("mn"),
                        sha256 = "4ad0c074a4996f2e7de27a96504b5967fb53dc218b1c701c7c7b34d87f50f295",
                    ),
                    asr(
                        id = ModelIds.TG,
                        fileName = "tg.tzf",
                        compressedBytes = 36_742_404L,
                        uncompressedBytes = 41_182_427L,
                        minLibVersion = 9,
                        languages = listOf("tg"),
                        sha256 = "33eaf337b15c98673606e8865be06aa5847c329aed16fd623ac80cdf46592785",
                    ),
                    asr(
                        id = ModelIds.TK,
                        fileName = "tk.tzf",
                        compressedBytes = 36_778_359L,
                        uncompressedBytes = 41_178_490L,
                        minLibVersion = 9,
                        languages = listOf("tk"),
                        sha256 = "17c8a03f92f6a80f3d20536fea81b685b8fe801f7b2226c767cf0f27fb27c967",
                    ),
                    asr(
                        id = ModelIds.AM,
                        fileName = "am.tzf",
                        compressedBytes = 36_730_123L,
                        uncompressedBytes = 41_182_851L,
                        minLibVersion = 9,
                        languages = listOf("am"),
                        sha256 = "51a75b6df8bdc1b1d220015c5a9849499dfe63b8e1c59b7e9d4fa5777f6bb827",
                    ),
                    asr(
                        id = ModelIds.BE,
                        fileName = "be.tzf",
                        compressedBytes = 36_771_925L,
                        uncompressedBytes = 41_182_431L,
                        minLibVersion = 9,
                        languages = listOf("be"),
                        sha256 = "550c75a2e67f7d9a8f9a294a30d174ea3d4e6823035ce7905581f034c406f744",
                    ),
                    asr(
                        id = ModelIds.BN,
                        fileName = "bn.tzf",
                        compressedBytes = 35_834_382L,
                        uncompressedBytes = 40_115_488L,
                        minLibVersion = 9,
                        languages = listOf("bn"),
                        sha256 = "acf676cdf33b97072f83224a5af7af105f1a4d86d7e448b6a4afc5d387cba791",
                    ),
                    TinyAsrModelSpec(
                        id = ModelIds.VAD,
                        kind = ModelKind.Vad,
                        fileName = "silero_vad.onnx",
                        gzipAssetPath = "$assetDir/silero_vad.onnx.gz",
                        downloadUrl = urlFor("silero_vad.onnx.gz"),
                        sha256 = "4f4fd094f7d05a852d037c5c190c91fd2c0b87047f4f788da63ad7322e7fbc13",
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
                        sha256 = "3c5a84e8ef21c8245f07a9fe1f3ea2c0bf1366b2a2db7ecc26668d491ecf8e79",
                        compressedBytes = 3_878_012L,
                        uncompressedBytes = 4_443_098L,
                        minLibVersion = 1,
                        languages = ALL_LID_LANGUAGES,
                    ),
                    TinyAsrModelSpec(
                        id = ModelIds.PARA,
                        kind = ModelKind.Para,
                        fileName = "tinypar.tpar",
                        gzipAssetPath = "$assetDir/tinypar.tpar.gz",
                        downloadUrl = urlFor("tinypar.tpar.gz"),
                        sha256 = "e8b35212b43fd673de7fd86ced813fe44a2b126132a52b1c394d227e04917f4c",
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
