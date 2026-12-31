# TinyASR for Android

An Android-ready Kotlin + JNI library built on top of the upstream [`tinyasr`](https://github.com/dkaraush/tinyasr) engine (v10, including `tinylid`), improved specifically for real-world Android apps, mobile hardware constraints, and privacy.

This repository packages the upstream `tinyasr` Rust engine and all **75-language ASR packs** + **78-language spoken language identification** into a drop-in Android library module (`:tinyasr-android`), adding native Android optimizations, hardware-adaptive tuning, lifecycle & audio-focus management, smarter auto-detect, and hardened model delivery.

---

## What We Improved for Android

Starting from the upstream [`dkaraush/tinyasr`](https://github.com/dkaraush/tinyasr) C API and models, we added the following Android-specific improvements:

### Native & Performance Layer
1. **Single Unified Rust Static Library with Hidden Internal Symbols**
   - Compiles `tinyasr` (and its built-in `tinylid` module) into a single `libtinyasr_bundle.a` archive (`panic = "abort"`, `lto = "thin"`, `opt-level = 3`) so the final `.so` carries only one Rust `std`/allocator and zero C++ STL (`-DANDROID_STL=none`).
   - Pre-links with `ld.lld -r --whole-archive`, strips non-public symbols via `llvm-objcopy` (exporting only `tinyasr_*` and `tinylid_*` to prevent symbol clashes in host apps), remaps build paths (`--remap-path-prefix`), and links with 16 KB ELF page alignment (`-Wl,-z,max-page-size=16384`) for Android 15+.
2. **Streaming-from-Disk ASR Loading & Zero-Copy `mmap` for LID**
   - `tinyasr_jni.c` loads `.tzf` and `tinypar.tpar` directly from disk via `tinyasr_load_file` and `tinyasr_set_para_file`, streaming one tensor at a time instead of holding the full raw file in RAM alongside packed weights.
   - `tinylid_jni.c` maps `tinylid.bin` and `silero_vad.onnx` read-only with `mmap` and unmaps immediately after parsing (with a safe `read()` fallback).
3. **Big-Core CPU Topology Detection & Thread Affinity**
   - Reads `/sys/devices/system/cpu/cpu*/cpu_capacity` once via `pthread_once` to detect big/performance cores on big.LITTLE and tri-cluster (1+3+4) Android SoCs, caps ASR threads at 4, and pins worker threads with `sched_setaffinity` so inference never stalls on efficiency cores.
4. **Safe Raw UTF-8 JNI Transport**
   - Returns recognition event JSON as raw UTF-8 `jbyteArray` buffers decoded in Kotlin rather than ART's `NewStringUTF` (which expects Modified UTF-8 and crashes on 4-byte Unicode characters).

### Recognition, Auto-Detect & Privacy
5. **Native Silero-VAD-Backed, Multi-Threaded Language Identification**
   - Attaches `silero_vad.onnx` directly to `tinylid` (`tinylid_set_vad`) and runs `tinylid_speech` + `tinylid_predict_parallel` on a dedicated unpinned thread (1–2 threads based on device tier), stripping music, silence, and background noise before predicting language (with a Kotlin energy-gate fallback if VAD isn't attached).
   - Adds normalized dominance scoring among `allowedLanguages`, configurable speech-window caps (`maxSpeechMs`), early lock-in (stopping redundant LID polls once strongly confident), optional post-lock LID unloading on low-RAM phones, and persistent memory of the user's last detected language (`preferLastDetectedLanguage`).
6. **Zero-Clipping RAM-Only Audio Capture & Mid-Utterance Replay**
   - `PcmAudioCapture` begins capturing 16 kHz mono PCM16 into RAM immediately on `startListening()`, before models finish loading, feeding from byte `0` so opening syllables are never lost.
   - If `SpeechMode.Auto` switches language mid-utterance, the new ASR session replays the buffered RAM audio from byte `0` so the entire utterance is transcribed in the detected language.
   - Audio never touches disk and is explicitly zero-wiped via `PcmAudioCapture.wipe()` on finish, cancel, error, or backgrounding.
7. **Shallow-Fusion Context Biasing, Model Pinning & Variant Preservation**
   - Exposes `SpeechContextBias(title, description, caption, score)` (`tinyasr_session_set_context`) to bias rare names, brands, and domain vocabulary while automatically filtering common single-token words.
   - Supports explicit pack pinning via `SpeechMode.Single(languageCode, modelId)` and preserves script/dialect subtags (`ku-Sorani`, `ku-Kurmanji`, `zh-Hant`, `uz-Cyrl`, `ar-EG`, `ja-Hira`, `no-Nynorsk`, etc.) end-to-end.

### Android Lifecycle, Device Adaptation & Model Delivery
8. **One-Time Hardware Profiling (`DeviceSpeechProfile`)**
   - Probes device RAM, `ActivityManager.isLowRamDevice`, and native big-core count (`nativeBigCoreCount`) once per device (cached by `Build.FINGERPRINT`) and selects `High`, `Balanced`, or `LowRam` defaults for `beamWidth`, `lowCpu`, `idleUnloadMs` (30 s / 25 s / 12 s), `maxLidSpeechMs` (10 s / 8 s / 5 s), LID threads, and post-confirm LID unloading. All defaults can be overridden in `TinyAsrController`.
9. **Android Audio Focus & Reference-Counted Memory Lifecycle**
   - Requests transient exclusive audio focus (`AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE`) during recording and cleanly stops dictation if audio focus is lost.
   - Enforces at most one loaded ASR model in RAM with reference-counted session leases, automatic idle unload, and instant cleanup via `onAppBackgrounded()`, `unloadModelsNow()`, or `release()`.
10. **Hardened Asset & CDN Model Delivery (`TinyAsrModelRegistry`)**
    - Full catalog of all 37 active ASR packs (75 languages), legacy `en-fa`, Silero VAD, 78-language `tinylid`, and `tinypar` with exact compressed/uncompressed byte sizes, `minLibVersion` checks, and SHA-256 checksums.
    - Validates installed files against `uncompressedBytes` so model updates automatically replace stale local files.
    - Transparently handles both gzipped and AGP-auto-decompressed APK assets via gzip magic-byte detection (`0x1F 0x8B`) with atomic `.part` file replacement.
    - `HttpCdnModelSource` supports coroutine cancellation (disconnecting active sockets immediately), `Accept-Encoding: identity` for intact `.gz` SHA-256 verification, optional `headersProvider` with one-shot HTTP 403 `Date`-header clock-skew retry, and manual redirect handling that never forwards custom headers to redirect targets.

---

## Included Models (`models/`)

All 41 compressed upstream model files are included under [`models/`](models/). Ship only the packs your app needs (in `assets/tinyasr/` or on your own HTTPS CDN).

### Active ASR Packs (37 Packs, 75 Languages)

| Model ID | File | Gzip | Raw | Min Lib | Languages / Variants |
| --- | --- | ---: | ---: | :---: | --- |
| `en-ru-uk` | `en-ru-uk.tzf.gz` | 31.85 MiB | 36.49 MiB | 7 | `en`, `ru`, `uk` |
| `en-es-it-pt` | `en-es-it-pt.tzf.gz` | 30.71 MiB | 35.21 MiB | 7 | `en`, `es`, `it`, `pt` |
| `fa` | `fa.tzf.gz` | 34.16 MiB | 38.26 MiB | 9 | `fa` (v2 Zapformer, ZWNJ + inline English) |
| `en-km` | `en-km.tzf.gz` | 28.73 MiB | 33.01 MiB | 7 | `en`, `km` |
| `ar` | `ar.tzf.gz` | 29.84 MiB | 45.52 MiB | 7 | `ar` + 11 dialects (`ar-EG`, `ar-Levantine`, `ar-Gulf`, `ar-IQ`, `ar-MA`, `ar-DZ`, `ar-TN`, `ar-LY`, `ar-SD`, `ar-YE`, `ar-MR`) |
| `fr-de` | `fr-de.tzf.gz` | 30.78 MiB | 35.30 MiB | 5 | `fr`, `de` |
| `tr-az` | `tr-az.tzf.gz` | 29.86 MiB | 35.31 MiB | 4 | `tr`, `az` |
| `zh` | `zh.tzf.gz` | 35.52 MiB | 47.54 MiB | 6 | `zh-Hans`, `zh-Hant` |
| `yue` | `yue.tzf.gz` | 37.89 MiB | 42.30 MiB | 9 | `yue` |
| `ja` | `ja.tzf.gz` | 36.97 MiB | 41.30 MiB | 9 | `ja`, `ja-Hira`, `ja-Kana` |
| `ko` | `ko.tzf.gz` | 36.02 MiB | 40.28 MiB | 9 | `ko` |
| `vi` | `vi.tzf.gz` | 35.09 MiB | 39.27 MiB | 9 | `vi` |
| `hi-mr-ur` | `hi-mr-ur.tzf.gz` | 30.37 MiB | 40.93 MiB | 6 | `hi`, `hi-Deva`, `mr`, `mr-Deva`, `ur` |
| `bn` | `bn.tzf.gz` | 34.17 MiB | 38.26 MiB | 9 | `bn` |
| `gu-bn-pa-si-or-as` | `gu-bn-pa-si-or-as.tzf.gz` | 36.52 MiB | 40.81 MiB | 9 | `gu`, `bn`, `pa`, `si`, `or`, `as` |
| `ta-te-kn-ml` | `ta-te-kn-ml.tzf.gz` | 36.95 MiB | 41.32 MiB | 9 | `ta`, `te`, `kn`, `ml` |
| `id-ms` | `id-ms.tzf.gz` | 29.86 MiB | 35.31 MiB | 4 | `id`, `ms` |
| `th-lo` | `th-lo.tzf.gz` | 35.10 MiB | 39.28 MiB | 9 | `th`, `lo` |
| `my` | `my.tzf.gz` | 34.18 MiB | 38.26 MiB | 9 | `my` |
| `nl-sv-no-da-is-af` | `nl-sv-no-da-is-af.tzf.gz` | 36.50 MiB | 40.79 MiB | 9 | `nl`, `sv`, `no-Bokmål`, `no-Nynorsk`, `da`, `is`, `af` |
| `pl-cs-sk` | `pl-cs-sk.tzf.gz` | 30.34 MiB | 37.86 MiB | 6 | `pl`, `cs`, `sk` |
| `bg-sr-hr-bs-sl-mk` | `bg-sr-hr-bs-sl-mk.tzf.gz` | 35.09 MiB | 39.27 MiB | 9 | `bg`, `sr`, `sr_latn`, `hr`, `bs`, `sl`, `mk` |
| `hu-fi-et` | `hu-fi-et.tzf.gz` | 36.02 MiB | 40.28 MiB | 9 | `hu`, `fi`, `et` |
| `ro-sq` | `ro-sq.tzf.gz` | 35.10 MiB | 39.27 MiB | 9 | `ro`, `sq` |
| `el` | `el.tzf.gz` | 34.18 MiB | 38.26 MiB | 9 | `el` |
| `lt-lv` | `lt-lv.tzf.gz` | 35.10 MiB | 39.27 MiB | 9 | `lt`, `lv` |
| `be` | `be.tzf.gz` | 35.07 MiB | 39.27 MiB | 9 | `be` |
| `he` | `he.tzf.gz` | 36.05 MiB | 40.29 MiB | 9 | `he` |
| `ka-hy` | `ka-hy.tzf.gz` | 35.11 MiB | 39.28 MiB | 9 | `ka`, `hy` |
| `ku` | `ku.tzf.gz` | 35.08 MiB | 39.27 MiB | 9 | `ku-Kurmanji`, `ku-Sorani` |
| `uz` | `uz.tzf.gz` | 32.61 MiB | 37.34 MiB | 7 | `uz-Latn`, `uz-Latin-Russian`, `uz-Cyrl` |
| `kk-ky` | `kk-ky.tzf.gz` | 36.02 MiB | 40.29 MiB | 9 | `kk`, `ky` |
| `tg` | `tg.tzf.gz` | 35.04 MiB | 39.27 MiB | 9 | `tg` |
| `tk` | `tk.tzf.gz` | 35.07 MiB | 39.27 MiB | 9 | `tk` |
| `tt-ba` | `tt-ba.tzf.gz` | 36.01 MiB | 40.29 MiB | 9 | `tt`, `ba` |
| `mn` | `mn.tzf.gz` | 35.01 MiB | 39.28 MiB | 9 | `mn` |
| `am` | `am.tzf.gz` | 35.03 MiB | 39.28 MiB | 9 | `am` |

*(Legacy `en-fa.tzf.gz` is also included under `ModelIds.EN_FA` for backwards compatibility; `"fa"` uses the v2 `fa.tzf` model by default.)*

### Auxiliary Models

| Model ID | File | Gzip | Raw | Purpose |
| --- | --- | ---: | ---: | --- |
| `silero-vad` | `silero_vad.onnx.gz` | 1.85 MiB | 2.10 MiB | Required voice activity detector for ASR and Silero-VAD-backed `tinylid` |
| `tinylid` | `tinylid.bin.gz` | 3.70 MiB | 4.24 MiB | Required for `SpeechMode.Auto` (78 languages + `other`) |
| `tinypar` | `tinypar.tpar.gz` | 0.68 MiB | 0.77 MiB | Optional paragraph / line-break formatter |

---

## Quick Start

### 1. Add the Module

In `settings.gradle.kts`:

```kotlin
include(":tinyasr-android")
project(":tinyasr-android").projectDir = file("../TinyASR-for-Android/tinyasr-android")
```

In your app's `build.gradle.kts`:

```kotlin
dependencies {
    implementation(project(":tinyasr-android"))
}
```

Request `android.permission.RECORD_AUDIO` at runtime before calling `startListening()`.

### 2. Deliver Models (Assets or HTTPS CDN)

- **Bundled assets**: copy `silero_vad.onnx.gz`, your chosen `.tzf.gz` pack(s), and (if using `SpeechMode.Auto`) `tinylid.bin.gz` into `app/src/main/assets/tinyasr/`.
- **On-demand CDN**: host the `.gz` files over HTTPS and initialize `TinyAsrController` with `TinyAsrModelManifest.allLanguages(cdnBaseUrl = "https://cdn.example.com/tinyasr/models")` and `HttpCdnModelSource()`.

### 3. Transcribe Live Speech

```kotlin
val controller = TinyAsrController(
    context = applicationContext,
    // Optional overrides; leave null to use DeviceSpeechProfile automatically
    idleUnloadDelayOverrideMs = null,
    beamWidthOverride = null,
    lowCpuOverride = null,
)

// Observe live transcripts and mic level
lifecycleScope.launch {
    controller.state.collect { state ->
        when (state) {
            is SpeechState.Idle -> Unit
            is SpeechState.LoadingModel -> { /* loading state.modelId */ }
            is SpeechState.Listening -> {
                val stable = state.text.take(state.stableLength)
                val draft = state.text.drop(state.stableLength)
                val level = state.level // 0f..1f
            }
            is SpeechState.Finalizing -> { /* running final full-context pass */ }
            is SpeechState.Error -> { /* handle state.message */ }
        }
    }
}

// Single language with optional model pinning & shallow-fusion context biasing
controller.startListening(
    mode = SpeechMode.Single(languageCode = "en"),
    contextBias = SpeechContextBias(
        title = "Project Apollo",
        description = "Kubernetes, Zapformer, TensorRT",
    ),
    onFinalText = { transcript -> /* final text */ },
)

// Or automatic language detection across selected languages
controller.startListening(
    mode = SpeechMode.Auto(
        allowedLanguages = listOf("en", "fa", "ar"),
        preferredStartLanguage = "en",
        preferLastDetectedLanguage = true,
    ),
    onFinalText = { transcript -> /* final text */ },
)

// Finish and run final full-context pass
controller.stopListening()

// Or cancel and wipe RAM immediately
controller.cancelListening()

// Call from Activity.onStop() / background lifecycle hook
controller.onAppBackgrounded() // or controller.release()
```

Runtime telemetry (cold load times, RTF, active language, and resolved `DeviceSpeechConfig`) is exposed via `controller.metrics: StateFlow<SpeechMetrics>`.

---

## Rebuilding the Native Rust Archive

A prebuilt `arm64-v8a` archive is checked into `tinyasr-android/src/main/cpp/prebuilt/arm64-v8a/libtinyasr_bundle.a`.

To rebuild `arm64-v8a` or add `x86_64` / `armeabi-v7a` (requires Rust ≥ 1.85 with the desired Android targets installed and Android NDK):

```powershell
# Build from upstream github.com/dkaraush/tinyasr
.\scripts\build_rust_android.ps1

# Or build against a local tinyasr checkout (also syncs include/tinyasr.h and tinylid.h)
.\scripts\build_rust_android.ps1 -LocalTinyAsrPath ..\tinyasr

# Multiple ABIs (also add them to abiFilters in tinyasr-android/build.gradle.kts)
.\scripts\build_rust_android.ps1 -Abis arm64-v8a,x86_64,armeabi-v7a -ApiLevel 26
```

---

## Credits & License

- **Upstream Engine & Models:** [`dkaraush/tinyasr`](https://github.com/dkaraush/tinyasr) by **Dmytro Karaush ([@dkaraush](https://github.com/dkaraush))** (upstream is licensed under Apache License 2.0).
- **Android Port & Enhancements:** **[@Artaherzadeh](https://github.com/Artaherzadeh)** — [TinyASR-for-Android](https://github.com/Artaherzadeh/TinyASR-for-Android), created and published with the permission and authorization of the original creator.
- **Silero VAD:** [`snakers4/silero-vad`](https://github.com/snakers4/silero-vad) (MIT License).
- **Repository License:** See [LICENSE](LICENSE) and [NOTICE](NOTICE).
