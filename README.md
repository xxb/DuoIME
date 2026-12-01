# DuoIME

An open-source, dual-screen-first Android input method editor (IME) built with **100% Jetpack Compose**, shipping both a standalone system IME (`:app` in `offline` and `online` flavors) and an embeddable Compose library (`:duoime-embed`) from a single permissive **BSD-3-Clause** codebase.

## Highlights

- **Dual-Screen Native UX**: Zero-height local IME window paired with an opposite-display overlay keyboard (40%–95% adjustable height), one-tap screen swap, and automatic inline fallback when overlay permission is absent, the opposite screen is off, or a host window restricts overlays (e.g., banking apps using `setHideOverlayWindows`).
- **Single Codebase, Dual Output (3-Layer SDK)**: `:app` is a thin system IME + dual-screen overlay shell built directly on DuoIME's 3-layer embeddable SDK (`:duoime-embed` -> `:duoime-runtime` -> `:duoime-settings`), so third-party Compose apps can adopt just the zero-M3 keyboard/sketch UI, add full Rime/handwriting/voice runtime orchestration, or mount ready-made Material 3 settings cards from the static Maven repository or local `includeBuild`.
- **Privacy & Permissive License First**:
  - **100% BSD-3-Clause** repository and default binaries (with MIT / Apache-2.0 / BSL-1.0 / BSD-2-Clause notices preserved for integrated permissive components).
  - **Strict Flavor Isolation**:
    - `offline` flavor (default): **ZERO `INTERNET` permission**, zero `network_security_config.xml`, zero `:engine-voice-online` classes in DEX. Full local Rime, offline PP-OCRv5 handwriting, and offline ONNX voice ASR (SenseVoice-Small / Paraformer-zh via user SAF import).
    - `online` flavor (opt-in): Same `dev.duoime.app` package ID, adds `INTERNET` strictly for user-configured OpenAI-compatible STT/LLM polish (with platform `AndroidKeyStore` AES-256-GCM secret storage, HTTPS default + fail-closed opt-in LAN/Tailscale HTTP guard) and optional SHA-256-verified one-tap HTTPS offline model downloads.
  - **Zero telemetry & zero bundled copyleft/non-OSI weights**: `onnxruntime-android` is pinned to `1.23.2` (blocking `1.29+` telemetry injection); no GPL-3 dictionaries, proprietary `.so` binaries, or voice weights are committed or bundled in APKs.

## Module Architecture

| Module | Type | Responsibility |
|---|---|---|
| `:core` | Pure JVM (`explicitApi`, BCV) | Domain models, `InputEngine`, `InputSink`, keyboard layouts, `CandidateNavAction`, `GamepadKeymap`, `HostModifiers`, `DisplayPlacementPolicy`, `ModelCatalog` / `InstalledModelManifest` / `VersionedModelStore`, voice contracts/lockout policy, `dev.duoime.ext.v1` parser |
| `:model-download` | Pure JVM (`explicitApi`, BCV, opt-in) | HTTPS-only resumable model downloader (`Range` + `If-Range`, streaming SHA-256 verification, byte caps, cooperative cancellation) |
| `:engine-lite` | Pure JVM (`explicitApi`, BCV) | Lightweight pure-Kotlin input engine (M1 brain & permanent fallback) |
| `:keyboard-ui` | Android Library (Compose, `explicitApi`, BCV) | Decoupled `DuoThemePreset` + custom `DuoColorTokens` / `DuoDimensionTokens` / `DuoSketchPalette` (with `exportPalette`), single-pointer `KeyGrid` with `FeedbackKeyBounds`, `CandidateBar`, toolbar, feedback, standalone `DuoSketchPanel` (`KEYBOARD` / `STRIP` / `FULLSCREEN` chrome, in-process PNG `ByteArray` export) & voice panels |
| `:duoime-embed` | Android Library (AAR, `explicitApi`, BCV) | Layer 1 SDK: Pure-Kotlin Jetpack Compose embed API (`KeyboardController`, `DuoImeState`, `DuoImeKeyboard`, `DuoImeTextInputHost`, `externalWhiteboardBoard` isolation, `GamepadKeymap`, `HostModifiers`, `ChromePolicy.hostOwnsHeight`; zero `.so`, zero Material 3, zero permissions/manifest components) |
| `:duoime-runtime` | Android Library (AAR, `explicitApi`, BCV) | Layer 2 SDK: Host-owned lifecycle-scoped `DuoImeRuntime` (`AutoCloseable`), Rime/Lite engine session factory, Rime/Handwriting/Voice workspace coordinators, settings store, clipboard history & monitor, sketch importer/cache, `VoiceImeSessionHelper`, `AndroidVoiceAudioRecorder`, opt-in `AndroidKeystoreSecretStore` & backup codec (zero `.so`, zero Material 3, zero network deps, zero manifest components/permissions) |
| `:duoime-settings` | Android Library (AAR, `explicitApi`, BCV) | Layer 3 SDK: Capability-gated Material 3 settings cards & dialogs (`DuoImeSettingsSections`), `DuoImeBackupCoordinator`, host-owned control toggles (`showThemePresetSelector`, `showHeightControl`), 5-locale `duoime_`-prefixed string parity (zero `.so`, zero network deps, zero manifest components/permissions) |
| `:engine-rime` | Android Library | Clean-room BSD-3 JNI consumer over self-built 16 KB-aligned `librime` + `librime-lua` + OpenCC (automatic fallback to `:engine-lite`) |
| `:engine-handwriting` | Android Library (zero-weights AAR) | Offline PP-OCRv5 handwriting recognizer on ONNX Runtime `1.23.2` (versioned workspace + SAF/resumable install, zero bundled weights in AAR) |
| `:engine-voice-offline` | Android Library (zero-weights AAR) | Offline ONNX ASR frontend (pure-Kotlin Kaldi Fbank/LFR/CMVN + SenseVoice-Small / Paraformer-zh decoders + versioned workspace manager) |
| `:engine-voice-online` | Pure JVM (`online` flavor / opt-in) | Zero-OkHttp `HttpURLConnection` OpenAI-compatible STT, Stage-2 LLM text polisher, `VoiceEndpointPolicy`, and resumable HTTPS voice model downloader |
| `:app` | Android Application | Thin system `InputMethodService` + dual-screen overlay/inline host shell built on `:duoime-embed` / `:duoime-runtime` / `:duoime-settings`, shipping `offline` (bundled PP-OCRv5, zero `INTERNET`) and `online` (opt-in HTTPS model downloads + cloud STT/LLM) flavors |

## Milestone Status

- **M1 — Dual-Screen Compose Shell + Lite Brain**: Complete (`:core`, `:engine-lite`, `:keyboard-ui`, `:duoime-embed`, inline & opposite-display overlay IME, procedural sound & haptics).
- **M2 — Self-Built Rime Engine**: Complete (clean-room BSD-3 JNI over `librime` + `librime-lua` + OpenCC, 16 KB aligned, S/T toggle, symbols, clipboard history, incognito, SAF dictionary import).
- **M3 — Pen & Whiteboard**: Complete (unified Handwriting ↔ Geometry/Physics Whiteboard canvas, offline ONNX PP-OCRv5 handwriting recognition, dual-channel image export).
- **M4 — Voice, Embed & Extension Protocol**: Complete (`offline` & `online` flavors, dual-screen Voice panel, 3-point lockout, offline ONNX SenseVoice-Small / Paraformer-zh engine, OpenAI-compatible STT + independent Stage-2 LLM polish, `AndroidKeyStore` secrets, one-tap SHA-256 HTTPS model download, `:duoime-embed` Maven publication, and [`docs/extension-protocol-v1.md`](docs/extension-protocol-v1.md)).
- **M5 — Full 3-Layer Modular SDK (`v0.4.0`)**: Complete (`:duoime-runtime` & `:duoime-settings` extracted, host extension slots for theme tokens / `hostOwnsHeight` / `FeedbackKeyBounds` / `privateImeOptions` / `CandidateNavAction` + `GamepadKeymap` + `HostModifiers` / standalone `DuoSketchPanel` + `externalWhiteboardBoard` isolation, Kotlin `explicitApi()` + BCV `.api` stabilization across all 7 public SDK API modules, and 11-module static Maven publication).

## Build Requirements

- **JDK 21** (targets Java/Kotlin bytecode 17)
- **Android SDK**: `compileSdk = 35`, `buildToolsVersion = "34.0.0"`, `minSdk = 26`, `targetSdk = 35`
- Optional local tools for full verification: `shellcheck`, `python3`, `aapt2`

### Quick Start

```bash
# Configure git hooks and GitHub noreply author identity
git config core.hooksPath .githooks
git config user.email "<id>+<username>@users.noreply.github.com"

# Run full local verification (hygiene, ktlint, detekt, unit tests, lint, offline + online APKs, AARs, Maven Local)
bash scripts/check.sh

# Build a specific connectivity flavor
./gradlew :app:assembleOfflineRelease   # Default: ZERO INTERNET permission
./gradlew :app:assembleOnlineRelease    # Opt-in: OpenAI-compatible STT/LLM + verified HTTPS model downloads

# Publish all 11 library packages to Maven Local
./gradlew \
  :core:publishToMavenLocal \
  :model-download:publishToMavenLocal \
  :engine-lite:publishToMavenLocal \
  :keyboard-ui:publishToMavenLocal \
  :duoime-embed:publishToMavenLocal \
  :duoime-runtime:publishToMavenLocal \
  :duoime-settings:publishToMavenLocal \
  :engine-rime:publishToMavenLocal \
  :engine-handwriting:publishToMavenLocal \
  :engine-voice-offline:publishToMavenLocal \
  :engine-voice-online:publishToMavenLocal

# Consume all 11 released dev.duoime:* artifacts anonymously from the static Maven repository:
# maven { url = uri("https://xxb.github.io/duoime-maven"); content { includeGroup("dev.duoime") } }

# Verify PII scanner self-tests
bash scripts/test_pii_check.sh
```

### Native Rime & Handwriting Prebuilt Integration

GitHub Actions (`.github/workflows/build-rime-native.yml`) is the **default reproducible builder** for DuoIME's 16 KB page-aligned `libduoime_rime.so` (Option A 100% permissive: `librime` + `librime-lua` + `Lua 5.4` + header-only `Boost` + `yaml-cpp` + `leveldb` + `marisa-trie` under BSD-2-Clause + `OpenCC`). Native `.so` binaries and `.onnx` models are never committed to git; they are pinned by SHA-256 in [`native/rime/prebuilt.env`](native/rime/prebuilt.env) and [`native/handwriting/model.env`](native/handwriting/model.env) and fetched outside the repository:

```bash
# Fetch pinned SHA-256-verified Rime native bundle & PP-OCRv5 handwriting model outside the repo
bash scripts/fetch_rime_prebuilt.sh --output-dir /tmp/duoime_rime_prebuilt
bash scripts/fetch_handwriting_model.sh --output-dir /tmp/duoime_handwriting_model

# Run full local verification enforcing bundled Rime native libs & handwriting model
DUOIME_RIME_PREBUILT_DIR=/tmp/duoime_rime_prebuilt \
DUOIME_HANDWRITING_MODEL_DIR=/tmp/duoime_handwriting_model \
REQUIRE_RIME_NATIVE=1 REQUIRE_HANDWRITING_MODEL=1 \
bash scripts/check.sh
```

### Extension Protocol & 3-Layer SDK Embedding

See [`docs/extension-protocol-v1.md`](docs/extension-protocol-v1.md) for the complete `EditorInfo.extras["dev.duoime.ext.v1"]` schema (including `privateImeOptions` fallback and `gamepadPassthrough`), sandboxed toolbar actions, whiteboard image delivery, voice lockout rules, and the 3-layer SDK guide (`:duoime-embed`, `:duoime-runtime`, `:duoime-settings`, standalone `DuoSketchPanel`, custom theme tokens, and `includeBuild` local setup).

### NixOS Notes

On NixOS with a read-only Android SDK, pass the Nix-packaged `aapt2` binary (detected automatically by `scripts/check.sh`):

```bash
./gradlew :app:assembleOfflineDebug \
  -Pandroid.aapt2FromMavenOverride="$ANDROID_HOME/build-tools/34.0.0/aapt2"
```

An optional [`flake.nix`](flake.nix) is provided for reproducible dev shells (`nix develop` for JDK 21 / hygiene tools, and `nix develop .#android-ndk` on `x86_64-linux` for optional local NDK builds).

Never commit `local.properties`, absolute host paths, `.so`/`.a`/`.onnx` binaries, or keystore files.

## License

Licensed under the [BSD-3-Clause License](LICENSE). See [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) for third-party attributions.
