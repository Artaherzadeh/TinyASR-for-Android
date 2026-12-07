# TinyASR for Android

Offline, real-time on-device speech-to-text and spoken language identification for Android, built on top of [`tinyasr`](https://github.com/dkaraush/tinyasr) and [`tinylid`](https://github.com/dkaraush/tinylid).

- **100% on-device & private** — no network calls, no cloud APIs, and recorded audio stays strictly in RAM and is zero-wiped immediately when a session ends or cancels.
- **Streaming + full-context accuracy** — emits live partial transcripts (`stableLength` + draft tail) while recording, then runs a final full-context beam pass on `stopListening()`.
- **31 spoken languages across 15 ASR packs** + **59-language automatic detection** (`tinylid`, 60 classes including `other`) with seamless full-audio replay on mid-utterance language switches.
- **Small native footprint** — a single combined `libtinyasr_android.so` (~941 KB stripped on `arm64-v8a`) with zero C++ STL dependency (`-DANDROID_STL=none`).

---

## Architecture

```text
Microphone (16 kHz mono PCM16)
        │
        ▼
 PcmAudioCapture (RAM-only buffer + wipe())
        │
        ▼
 TinyAsrController (StateFlow<SpeechState> / StateFlow<SpeechMetrics>)
   ├── TinyAsrSession ───────► TinyAsrNative (JNI) ──┐
   │      (streaming + final)                        │
   ├── TinyLidClassifier ────► TinyLidNative (JNI) ──┼──► libtinyasr_android.so
   │      (Auto mode only)                           │      └── libtinyasr_bundle.a
   └── TinyAsrModelsManager                          │            (tinyasr + tinylid,
          └── TinyAsrModelRegistry                   │             single Rust std)
                ├── AssetModelSource (APK assets)
                ├── HttpCdnModelSource (HTTPS + SHA-256)
                └── FallbackModelSource
```

---

## Technical Highlights & Android Improvements

Compared to raw C-API bindings, this library adds Android-specific native, memory, concurrency, and packaging improvements:

1. **Single Combined Rust Staticlib (`tinyasr` + `tinylid`)**
   - `rust-bundle/` compiles both `tinyasr` and `tinylid` into one `staticlib` (`libtinyasr_bundle.a`) so the final `.so` contains only **one** copy of Rust `core`/`alloc`/`std`, one allocator, and one panic runtime (`panic = "abort"`, `lto = "thin"`, `opt-level = 3`).
   - During the build (`scripts/build_rust_android.ps1`), `ld.lld -r --whole-archive` pre-links the archive and `llvm-objcopy --wildcard --keep-global-symbol=tinyasr_* --keep-global-symbol=tinylid_*` hides all internal Rust symbols so they cannot collide with other native libraries in a host app.

2. **Zero-Copy `mmap` Model Loading in JNI**
   - `tinyasr_jni.c` and `tinylid_jni.c` map extracted `.tzf`, `silero_vad.onnx`, `tinypar.tpar`, and `tinylid.bin` files with read-only `mmap(..., PROT_READ, MAP_PRIVATE, ...)` and immediately `munmap()` after the Rust loader parses weights (falling back to `malloc` + `read` if `mmap` fails).
   - This eliminates transient 40–90 MB native heap spikes when loading larger packs such as `ar.tzf` (45.5 MiB) or `zh.tzf` (47.5 MiB).

3. **Safe Raw UTF-8 JNI Returns (`jbyteArray`)**
   - ART's `NewStringUTF` expects **Modified UTF-8** and aborts with a fatal JNI error on 4-byte supplementary Unicode characters.
   - All recognition event strings from `tinyasr_session_push` and `tinyasr_session_finish` are returned as raw UTF-8 `jbyteArray` buffers and decoded in Kotlin via `String(bytes, Charsets.UTF_8)`.

4. **Big-Core CPU Topology Detection & Thread Affinity**
   - On Android big.LITTLE / tri-cluster SoCs, scheduling inference threads onto efficiency (little) cores causes heavy stalls.
   - `tinyasr_jni.c` reads `/sys/devices/system/cpu/cpu*/cpu_capacity` once via `pthread_once`:
     - Uses a **90% of max capacity** threshold when 2+ prime/big cores exist (e.g., 4×A78 + 4×A55), or **60% of max capacity** on 1+3+4 tri-cluster SoCs so both prime and performance cores are included while excluding efficiency cores.
     - Caps thread count at `MAX_ASR_THREADS = 4` and pins the session thread via `sched_setaffinity`, which worker threads inherit.

5. **16 KB ELF Page-Size Alignment (Android 15+)**
   - `CMakeLists.txt` links `libtinyasr_android.so` with `-Wl,-z,max-page-size=16384` and `-DANDROID_STL=none` for Android 15+ 16 KB page-size compatibility and minimal binary size.

6. **Zero-Clipping Audio Buffering, Full-Audio Replay & RAM Wipe**
   - `PcmAudioCapture` starts capturing 16 kHz mono PCM16 into RAM **immediately** on `startListening()`, before native models finish loading. Once the ASR session is ready, audio is fed starting at byte `0` so opening syllables are never clipped.
   - In `SpeechMode.Auto`, if `tinylid` switches languages mid-utterance, the new ASR session replays the captured RAM buffer from byte `0` so the whole utterance is transcribed in the detected language.
   - On finish, cancel, or `release()`, `PcmAudioCapture.wipe()` overwrites every retained audio buffer with zeroes and clears it from memory; nothing is ever written to disk.

7. **Reference-Counted Single-ASR Memory Budget**
   - `TinyAsrModelsManager` enforces at most **one** ASR model loaded in native RAM at a time.
   - Active leases are reference-counted so switching models or calling `release()` never frees a native handle while a worker thread is still inside `tinyasr_session_push` or `tinyasr_session_finish`.

8. **Swappable Model Delivery with AGP Gzip Auto-Detection**
   - Android Gradle Plugin (`aapt2`) automatically decompresses `.gz` files placed in `assets/` and strips the `.gz` suffix in the APK.
   - `AssetModelSource` probes both stripped and `.gz` paths, and `TinyAsrModelRegistry` inspects the first two bytes (`0x1F 0x8B`) via `PushbackInputStream` to decompress only when actually gzipped.
   - `HttpCdnModelSource` supports on-demand HTTPS downloads with progress callbacks, optional SHA-256 verification, and atomic `.part` file replacement.

---

## Supported Models & Languages

All 18 compressed model files are included under [`models/`](models/). Ship only the packs your app needs (either in `assets/tinyasr/` or hosted on your CDN).

### ASR Language Packs (15 Packs, 31 Languages)

| Model ID | File | Gzip Size | Raw Size | Min Lib | Languages / Variants |
| --- | --- | ---: | ---: | :---: | --- |
| `en-ru-uk` | `en-ru-uk.tzf.gz` | 31.85 MiB | 36.49 MiB | 7 | `en`, `ru`, `uk` |
| `en-es-it-pt` | `en-es-it-pt.tzf.gz` | 30.71 MiB | 35.21 MiB | 7 | `en`, `es`, `it`, `pt` |
| `en-fa` | `en-fa.tzf.gz` | 28.72 MiB | 33.02 MiB | 7 | `en`, `fa` |
| `en-km` | `en-km.tzf.gz` | 28.73 MiB | 33.01 MiB | 7 | `en`, `km` |
| `ar` | `ar.tzf.gz` | 29.84 MiB | 45.52 MiB | 7 | `ar` + 11 dialects (`ar-EG`, `ar-Levantine`, `ar-Gulf`, `ar-IQ`, `ar-MA`, `ar-DZ`, `ar-TN`, `ar-LY`, `ar-SD`, `ar-YE`, `ar-MR`) |
| `fr-de` | `fr-de.tzf.gz` | 30.78 MiB | 35.30 MiB | 5 | `fr`, `de` |
| `tr-az` | `tr-az.tzf.gz` | 29.86 MiB | 35.31 MiB | 4 | `tr`, `az` |
| `zh` | `zh.tzf.gz` | 35.52 MiB | 47.54 MiB | 6 | `zh-Hans`, `zh-Hant` |
| `hi-mr-ur` | `hi-mr-ur.tzf.gz` | 30.37 MiB | 40.93 MiB | 6 | `hi`, `hi-Deva`, `mr`, `mr-Deva`, `ur` |
| `id-ms` | `id-ms.tzf.gz` | 29.86 MiB | 35.31 MiB | 4 | `id`, `ms` |
| `pl-cs-sk` | `pl-cs-sk.tzf.gz` | 30.34 MiB | 37.86 MiB | 6 | `pl`, `cs`, `sk` |
| `bg-sr-hr-bs-sl-mk` | `bg-sr-hr-bs-sl-mk.tzf.gz` | 35.09 MiB | 39.27 MiB | 7 | `bg`, `sr`, `sr_latn`, `hr`, `bs`, `sl`, `mk` |
| `uz` | `uz.tzf.gz` | 32.61 MiB | 37.34 MiB | 7 | `uz-Latn`, `uz-Latin-Russian`, `uz-Cyrl` |
| `ko` | `ko.tzf.gz` | 35.99 MiB | 40.28 MiB | 7 | `ko` |
| `vi` | `vi.tzf.gz` | 35.05 MiB | 39.27 MiB | 7 | `vi` |

### Auxiliary Models

| Model ID | File | Gzip Size | Raw Size | Purpose |
| --- | --- | ---: | ---: | --- |
| `silero-vad` | `silero_vad.onnx.gz` | 1.85 MiB | 2.10 MiB | Required voice activity detector for all ASR models |
| `tinylid` | `tinylid.bin.gz` | 3.69 MiB | 4.23 MiB | Required only for `SpeechMode.Auto` (59 languages + `other` = 60 classes) |
| `tinypar` | `tinypar.tpar.gz` | 0.68 MiB | 0.77 MiB | Optional paragraph segmentation model (`TinyAsrNative.nativeSetPara`) |

---

## Quick Start

### 1. Include the Library Module

In your Android project's `settings.gradle.kts`:

```kotlin
include(":tinyasr-android")
project(":tinyasr-android").projectDir = file("../TinyASR-for-Android/tinyasr-android")
```

In your app module's `build.gradle.kts`:

```kotlin
dependencies {
    implementation(project(":tinyasr-android"))
}
```

Ensure your app requests `android.permission.RECORD_AUDIO` at runtime before calling `startListening()` (the library manifest already declares `<uses-permission android:name="android.permission.RECORD_AUDIO" />`).

### 2. Provide Models (Bundled Assets or On-Demand CDN)

**Option A — Bundle selected models in APK assets**

Copy `silero_vad.onnx.gz`, your chosen `.tzf.gz` pack(s), and (if using `SpeechMode.Auto`) `tinylid.bin.gz` from `models/` into:

```text
app/src/main/assets/tinyasr/
├── silero_vad.onnx.gz
├── en-ru-uk.tzf.gz
└── tinylid.bin.gz
```

On first use, `TinyAsrModelRegistry` extracts each model atomically into `context.filesDir/tinyasr/`.

**Option B — Download models on demand from a CDN**

Host the `.tzf.gz`, `silero_vad.onnx.gz`, and `tinylid.bin.gz` files on HTTPS and pass `HttpCdnModelSource` (or `FallbackModelSource`):

```kotlin
val controller = TinyAsrController(
    context = applicationContext,
    manifest = TinyAsrModelManifest.allLanguages(
        cdnBaseUrl = "https://cdn.example.com/tinyasr/models"
    ),
    modelSource = HttpCdnModelSource(),
)
```

### 3. Recognize Speech in Kotlin

```kotlin
val controller = TinyAsrController(
    context = applicationContext,
    beamWidth = 0,            // 0 = library default (4), 1 = greedy, 2 = fast beam
    lowCpu = false,           // true reduces CPU load on low-end devices
    idleUnloadDelayMs = 0L,   // 0 = manual release(); set e.g. 30_000L to auto-unload after idle
)

// Observe live recognition state
lifecycleScope.launch {
    controller.state.collect { state ->
        when (state) {
            is SpeechState.Idle -> { /* ready */ }
            is SpeechState.LoadingModel -> { /* loading state.modelId */ }
            is SpeechState.Listening -> {
                val stableText = state.text.take(state.stableLength)
                val draftText = state.text.drop(state.stableLength)
                val micLevel = state.level // 0f..1f RMS level for mic animation
            }
            is SpeechState.Finalizing -> { /* running final full-context pass */ }
            is SpeechState.Error -> { /* show state.message */ }
        }
    }
}

// Single fixed language (does not load tinylid)
controller.startListening(
    mode = SpeechMode.Single("en"),
    onFinalText = { finalTranscript -> /* use finalTranscript */ },
)

// Or automatic detection across chosen languages (uses tinylid + full-audio replay)
controller.startListening(
    mode = SpeechMode.Auto(
        allowedLanguages = listOf("en", "fa", "ar"),
        preferredStartLanguage = "en",
    ),
    onFinalText = { finalTranscript -> /* use finalTranscript */ },
)

// Finish recording and trigger final full-context pass
controller.stopListening()

// Or abort immediately without emitting a final transcript
controller.cancelListening()

// Free native ASR & LID models when leaving the screen / backgrounding the app
controller.release()
```

You can also observe `controller.metrics: StateFlow<SpeechMetrics>` for cold load times (`lastAsrLoadMs`, `lastLidLoadMs`), session audio duration, busy inference time, and real-time factor (`lastRtf`).

---

## Real-Device Benchmarks

Measured on a **Samsung Galaxy A55 5G (`SM-A556E`)** — Exynos 1480 (4× Cortex-A78 + 4× Cortex-A55), 8 GB RAM, `arm64-v8a`, default config (`beamWidth = 0` → beam 4, `lowCpu = false`, 4 threads pinned to the 4 big cores):

| Metric | Measured Result |
| --- | --- |
| Stripped `libtinyasr_android.so` (`arm64-v8a`) | **941 KB** |
| Cold load `tinylid.bin` (60 classes, `mmap`) | **51 – 59 ms** |
| Cold load `en-fa.tzf` (`mmap`) | **183 – 215 ms** |
| Cold load `en-ru-uk.tzf` (`mmap`) | **196 – 217 ms** |
| Cold load `ar.tzf` (`mmap`) | **225 – 251 ms** |
| Streaming + final full-context RTF (`en`, `fa`, `ar`, 6.6–14 s utterances) | **0.29 – 0.47** (median **~0.39**) |

> **Tip for budget / 2–4 GB RAM devices:** Instantiate `TinyAsrController` with `beamWidth = 2` (or `1`), `lowCpu = true`, and a non-zero `idleUnloadDelayMs` (e.g., `15_000L`–`30_000L`), and call `controller.release()` from `Activity.onStop()`.

---

## Rebuilding the Native Rust Archive

A prebuilt `arm64-v8a` archive is checked into `tinyasr-android/src/main/cpp/prebuilt/arm64-v8a/libtinyasr_bundle.a` so Gradle builds work out of the box without installing Rust.

To rebuild `arm64-v8a` or add `x86_64` / `armeabi-v7a`:

### Prerequisites

- **Rust ≥ 1.85** (Edition 2024) via [`rustup`](https://rustup.rs/)
- Target toolchains for the ABIs you want:
  ```powershell
  rustup target add aarch64-linux-android x86_64-linux-android armv7-linux-androideabi
  ```
- **Android NDK** (`ANDROID_NDK_HOME` or `$env:ANDROID_HOME\ndk\<version>`)

### Build Command

```powershell
# Default: arm64-v8a
.\scripts\build_rust_android.ps1

# Multiple ABIs (also add them to abiFilters in tinyasr-android/build.gradle.kts)
.\scripts\build_rust_android.ps1 -Abis arm64-v8a,x86_64,armeabi-v7a -ApiLevel 26
```

`rust-bundle/Cargo.toml` pulls `tinyasr` and `tinylid` directly from their upstream GitHub repositories (you can swap those lines to local `path = "..."` dependencies if working from local checkouts).

---

## Repository Structure

```text
TinyASR-for-Android/
├── LICENSE                                 # GNU GPL v3.0 full license text
├── NOTICE                                  # GPLv3 Section 7(b) attribution & authorization notice
├── models/                                 # 15 ASR packs (.tzf.gz) + Silero VAD + tinylid + tinypar
├── rust-bundle/                            # Combined Cargo crate (tinyasr + tinylid staticlib)
├── scripts/
│   └── build_rust_android.ps1              # Cross-compile + ld.lld + llvm-objcopy symbol hiding
└── tinyasr-android/                        # Android library module (:tinyasr-android)
    ├── build.gradle.kts
    ├── consumer-rules.pro
    └── src/main/
        ├── cpp/
        │   ├── CMakeLists.txt              # 16 KB page alignment, -DANDROID_STL=none
        │   ├── include/                    # tinyasr.h, tinylid.h
        │   ├── prebuilt/arm64-v8a/         # libtinyasr_bundle.a
        │   ├── tinyasr_jni.c               # mmap loader, big-core affinity, UTF-8 byte JNI
        │   └── tinylid_jni.c               # mmap loader, PCM16 -> f32 + tinylid_restrict
        └── java/io/tinyasr/android/
            ├── TinyAsrController.kt        # High-level StateFlow controller
            ├── audio/PcmAudioCapture.kt    # RAM-only 16 kHz PCM16 recorder with wipe()
            ├── engine/                     # TinyAsrModelsManager, TinyAsrSession, TinyLidClassifier
            ├── jni/                        # TinyAsrNative, TinyLidNative
            └── model/                      # TinyAsrModelSpec, TinyAsrModelRegistry, ModelSources
```

---

## License & Attribution

This Android port was created and published with the **permission and authorization of the original creator, Dmytro Karaush ([@dkaraush](https://github.com/dkaraush))**.

- **License:** **GNU General Public License v3.0 or later (`GPL-3.0-or-later`)** — see [LICENSE](LICENSE) and [NOTICE](NOTICE).
- **Upstream Projects:** Licensing for the core `tinyasr` and `tinylid` libraries and models belongs to **Dmytro Karaush ([@dkaraush](https://github.com/dkaraush))**. If you use the upstream projects directly, follow the licensing terms in [`dkaraush/tinyasr`](https://github.com/dkaraush/tinyasr) and [`dkaraush/tinylid`](https://github.com/dkaraush/tinylid).
- **Using This Android Port:** Free to use under **GNU GPL v3.0 or later**, provided you:
  1. **Use an open-source license compatible with GPL-3.0-or-later** for any distributed app or derivative project that incorporates this library or its models.
  2. **Respect and credit the original creator** — **Dmytro Karaush ([@dkaraush](https://github.com/dkaraush))** — with links to [`tinyasr`](https://github.com/dkaraush/tinyasr) and [`tinylid`](https://github.com/dkaraush/tinylid).
  3. **Credit this Android port and its author on your product page / app credits** (per GPLv3 Section 7(b) attribution notices): **[@Artaherzadeh](https://github.com/Artaherzadeh)** — **[TinyASR-for-Android](https://github.com/Artaherzadeh/TinyASR-for-Android)**.
- **Silero VAD** (`silero_vad.onnx`): Licensed under the **MIT License** ([snakers4/silero-vad](https://github.com/snakers4/silero-vad)).

### Credits

- **Android Port:** [@Artaherzadeh](https://github.com/Artaherzadeh)
- **Android Port Repository:** [https://github.com/Artaherzadeh/TinyASR-for-Android](https://github.com/Artaherzadeh/TinyASR-for-Android)
- **Original Author:** Dmytro Karaush ([@dkaraush](https://github.com/dkaraush))
  - [`tinyasr`](https://github.com/dkaraush/tinyasr)
  - [`tinylid`](https://github.com/dkaraush/tinylid)
- **License:** GNU GPL v3.0 or later ([LICENSE](LICENSE))
