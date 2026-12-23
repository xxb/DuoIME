# DuoIME Extension Protocol v1 & 3-Layer SDK Embedding Guide

DuoIME exposes two clean host-integration mechanisms from a single BSD-3-Clause codebase:

1. **System IME Extension Protocol v1 (`EditorInfo.extras["dev.duoime.ext.v1"]`)**: Any Android host app (such as terminals, note-takers, or dual-screen tools) can pass a sandboxed JSON configuration string in `EditorInfo.extras` (or `EditorInfo.privateImeOptions` fallback) to customize toolbar actions, layout hints, gamepad passthrough, whiteboard image delivery, and voice privacy lockouts when DuoIME is active as the system IME.
2. **In-Process 3-Layer Compose SDK (`dev.duoime:duoime-embed`, `dev.duoime:duoime-runtime`, `dev.duoime:duoime-settings`)**: Host apps can adopt just the lightweight zero-M3 Compose keyboard + standalone sketch panel (`:duoime-embed`), add host-owned Rime/handwriting/voice/clipboard/backup runtime orchestration (`:duoime-runtime`), and optionally mount ready-made capability-gated Material 3 settings cards (`:duoime-settings`).

---

## 1. System IME Extension Protocol (`dev.duoime.ext.v1`)

### 1.1 Transport & Payload Limits

Attach a UTF-8 JSON object string to `EditorInfo.extras` inside your custom `View.onCreateInputConnection(outAttrs: EditorInfo)`:

- **Bundle key**: `dev.duoime.ext.v1` (`DuoImeCoreInfo.EXTENSION_SCHEMA_KEY` / `EmbedEditorInfoMapper.EXTENSION_EXTRA_KEY`)
- **`privateImeOptions` fallback**: When `EditorInfo.extras` is unavailable or does not contain a non-blank `dev.duoime.ext.v1` string, DuoIME falls back to parsing a `dev.duoime.ext.v1=<payload>` token inside `EditorInfo.privateImeOptions` (supporting inline JSON `{...}`, RFC 3986 percent-encoded JSON `%7B...%7D`, or standard/URL-safe Base64 with optional `base64:` prefix). If `EditorInfo.extras["dev.duoime.ext.v1"]` is non-blank, it always takes precedence and fails closed when invalid.
- **Maximum UTF-8 byte size**: `8,192` bytes (`ExtensionConfigParser.MAX_RAW_JSON_BYTES`; `32,768` bytes max raw `privateImeOptions` envelope)
- **Parser mode**: Strict JSON (`isLenient = false`). Oversized, malformed, non-object, wrong-typed core fields, or unsupported `version` payloads **fail closed to `null`** (DuoIME ignores the extension payload and falls back to standard IME behavior).
- **Forward compatibility**: Unknown top-level keys are silently ignored. Additive optional v1 fields fail soft **per field** to `null` when unrecognized or wrong-typed without discarding the rest of the valid configuration.

### 1.2 Top-Level Schema (`version = 1`)

| Field | JSON Type | Parsing Rule | Description |
|---|---|---|---|
| `version` | `Int` (optional, default `1`) | Strict; must equal `1` | Schema version. Any other integer or wrong type rejects the entire payload. |
| `hostName` | `String` (optional) | Strict type; sanitized `<= 48` code points | Display identifier for the host app (control & `\p{Cf}` bidi-override characters stripped). |
| `preferInline` | `Boolean` (optional, default `false`) | Strict type | Requests inline rendering on the host screen instead of the opposite-display overlay. |
| `toolbarButtons` | `Array<Button>` (optional, max `12`) | Strict array type; invalid entries skipped individually | Sandboxed host-defined quick buttons shown in the DuoIME toolbar. Deduplicated by `id`. |
| `acceptImageMimes` | `Array<String>` (optional, max `8`) | Strict array type; regex `^image/[a-z0-9.+-]{1,48}$` | Image MIME types the host accepts for Whiteboard PNG/image export (in addition to standard `EditorInfoCompat.getContentMimeTypes`). |
| `fieldKind` | `String` (optional) | Soft per-field | Hints input kind: `text`, `number`, `decimal`, `signed_number`, `phone`, `datetime`, `password`, `uri` (`url`), `email`, `terminal`. |
| `initialLanguage` | `String` (optional) | Soft per-field | Initial language hint: `chinese` (`zh`, `cn`) or `english` (`en`). |
| `defaultSymbolTab` | `String` (optional) | Soft per-field | Preferred symbol tab: `common`, `chinese` (`zh`, `cn`), `cli`, `english` (`en`), `pair`, `math_unit`, `superscript_subscript` (`sup_sub`, `scripts`), `sequence`, `arrow_special`, `greek_phonetic`, `emoji` (`emojis`), `kaomoji` (`emoticon`, `emoticons`). |
| `langKeyPlacement` | `String` (optional) | Soft per-field | Language switcher placement: `grid`, `host`, or `toolbar`. |
| `candidatePaging` | `String` (optional) | Soft per-field | Candidate strip interaction: `scroll` or `paged`. |
| `noLearning` | `Boolean` (optional) | Soft per-field | When `true`, forces per-session no-learning hygiene (disables Rime userdb learning and clipboard capture without blocking voice or language toggling). |
| `allowVoice` | `Boolean` (optional) | Soft per-field | When `false`, locks voice input (`VoiceLockoutReason.HOST_DISABLED`). Cannot override explicit user Incognito mode (`INCOGNITO > HOST_DISABLED`). |
| `gamepadPassthrough` | `Boolean` (optional) | Soft per-field | When `true`, disables DuoIME's composing-only gamepad candidate navigation keymap so D-pad and controller buttons pass directly through to the host app. |

### 1.3 Sandboxed `toolbarButtons` Actions

Each element in `toolbarButtons` is validated independently (up to `12` unique buttons):

| Field | Constraints |
|---|---|
| `id` | Required `String`, regex `^[A-Za-z0-9._-]{1,48}$`, unique per payload. |
| `label` | Required `String`, sanitized `<= 16` Unicode code points (`\p{Cc}` and `\p{Cf}` stripped). |
| `action` | Required `String`: `send_text`, `send_key`, or `host_command`. |
| `value` | Required `String` (may be empty for `host_command`, non-empty required for `send_text`), sanitized `<= 64` Unicode code points. |

**Sandboxing guarantees**: Extension buttons can **never** trigger clipboard reads, filesystem access, permissions dialogs, or network requests. Only three actions exist:

1. `send_text`: Flushes composing text and commits `value` directly to the active `InputConnection`.
2. `send_key`: Parses `value` as an Android `KeyEvent.KEYCODE_*` integer and dispatches a soft-keyboard down/up key event.
3. `host_command`: Invokes `InputConnection.performPrivateCommand("dev.duoime.cmd.<id>", bundle)` where `bundle.getString("payload")` contains `value`.

### 1.4 Whiteboard Image Delivery (`commitContent` + `sketch_image_uri`)

When the user exports a drawing from DuoIME's Whiteboard panel:

1. DuoIME checks `EditorInfoCompat.getContentMimeTypes(editorInfo)` and `ExtensionConfig.acceptImageMimes` via `SketchMimeMatcher`.
2. If supported, DuoIME first attempts `InputConnectionCompat.commitContent(...)` with a read-only `FileProvider` URI (`INPUT_CONTENT_GRANT_READ_URI_PERMISSION`).
3. If the host declares `acceptImageMimes` and `commitContent` is not handled, DuoIME grants temporary `FLAG_GRANT_READ_URI_PERMISSION` to the verified foreground host package and sends private command `dev.duoime.cmd.sketch_image_uri` with a JSON payload in `Bundle["payload"]` containing the content URI and MIME type.
4. Otherwise, DuoIME falls back cleanly to clipboard image copy with user feedback.

### 1.5 Privacy & Lockout Precedence

- **Password fields (`isPassword = true` / `fieldKind = "password"`)**: Default to English while keeping manual Chinese/English toggling, voice input, and opposite-display overlays available (falling back to Inline only if the host blocks overlays), while silently disabling Rime userdb learning and clipboard history recording.
- **Editor `noLearning` (`IME_FLAG_NO_PERSONALIZED_LEARNING`, `"noLearning": true`, or `FieldKind.TERMINAL`)**: Silently disables Rime userdb learning and clipboard history recording without blocking voice input or manual language toggling.
- **User Incognito mode (`Always Incognito` setting or Quick Drawer Incognito toggle)**: Disables learning, clipboard capture, and hard-locks voice recording (`VoiceLockoutReason.INCOGNITO`) even if `"allowVoice": true`.
- **Host voice opt-out (`"allowVoice": false`)**: Hard-locks voice recording (`VoiceLockoutReason.HOST_DISABLED`) with zero audio capture and zero network I/O.

### 1.6 Android Host Integration Example

```kotlin
override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
    val ic = super.onCreateInputConnection(outAttrs)
    val extras = outAttrs.extras ?: Bundle().also { outAttrs.extras = it }
    extras.putString(
        "dev.duoime.ext.v1",
        """
        {
          "version": 1,
          "hostName": "MyTerminal",
          "preferInline": false,
          "fieldKind": "terminal",
          "initialLanguage": "english",
          "defaultSymbolTab": "cli",
          "allowVoice": true,
          "acceptImageMimes": ["image/png"],
          "toolbarButtons": [
            {"id": "esc", "label": "ESC", "action": "send_key", "value": "111"},
            {"id": "pipe", "label": "|", "action": "send_text", "value": "|"},
            {"id": "split", "label": "Split", "action": "host_command", "value": "vertical"}
          ]
        }
        """.trimIndent()
    )
    return ic
}
```

In your `InputConnection` implementation, handle `dev.duoime.cmd.*`:

```kotlin
override fun performPrivateCommand(action: String?, data: Bundle?): Boolean {
    if (action == "dev.duoime.cmd.split") {
        val payload = data?.getString("payload").orEmpty()
        handleSplitCommand(payload)
        return true
    }
    return super.performPrivateCommand(action, data)
}
```

---

## 2. Embedding DuoIME's 3-Layer SDK in Jetpack Compose Apps

### 2.1 SDK Layer Guarantees

All 7 public SDK API modules (`:core`, `:model-download`, `:engine-lite`, `:keyboard-ui`, `:duoime-embed`, `:duoime-runtime`, `:duoime-settings`) compile with Kotlin `explicitApi()` and Binary Compatibility Validator (`.api`) snapshots, and every library AAR is verified in CI against strict hygiene gates:

| Layer | Artifact | Capabilities | Hygiene Guarantees |
|---|---|---|---|
| **Layer 1 (UI & Controller)** | `dev.duoime:duoime-embed` (transitive `core`, `keyboard-ui`, `engine-lite`) | `KeyboardController`, `DuoImeState`, `DuoImeKeyboard`, `DuoImeTextInputHost`, `DuoSketchPanel`, `SketchBoardState`, `SketchBitmapExporter` | Zero `.so`, zero Material 3, zero permissions/manifest components, zero network deps, zero non-skippable restartables |
| **Layer 2 (Runtime & Engines)** | `dev.duoime:duoime-runtime` (transitive `duoime-embed`, `engine-rime`, `engine-handwriting`, `engine-voice-offline`) | Host-owned `DuoImeRuntime` (`AutoCloseable`), Rime/Lite engine session factory, Rime/Handwriting/Voice workspace coordinators, settings store, clipboard monitor, sketch importer/cache, `VoiceImeSessionHelper`, `AndroidVoiceAudioRecorder`, opt-in `AndroidKeystoreSecretStore`, backup codec | Zero `.so` in runtime AAR, zero Material 3, zero permissions/manifest components, zero `:engine-voice-online` / `:model-download` hard deps |
| **Layer 3 (Settings UI)** | `dev.duoime:duoime-settings` (transitive `duoime-runtime` + Compose Material 3) | Capability-gated Material 3 settings cards & dialogs (`DuoImeSettingsSections`), `DuoImeBackupCoordinator`, 5-locale `duoime_`-prefixed strings, host-owned control toggles (`showThemePresetSelector`, `showHeightControl`) | Zero `.so`, zero permissions/manifest components, zero `:engine-voice-online` / `:model-download` / `AndroidKeystoreSecretStore` / `material-icons-extended` deps |

### 2.2 Public Static Maven Repository & Local Development (11 Modules)

All 11 library modules are published anonymously to GitHub Pages (`https://xxb.github.io/duoime-maven`, with a portable `DuoIME-vX.Y.Z-maven-repo.zip` attached to every GitHub Release):

- **Core & Fallback**: `dev.duoime:core`, `dev.duoime:engine-lite`, `dev.duoime:keyboard-ui`
- **3-Layer SDK**: `dev.duoime:duoime-embed`, `dev.duoime:duoime-runtime`, `dev.duoime:duoime-settings`
- **Optional Engines & Online Helpers**: `dev.duoime:engine-rime`, `dev.duoime:engine-handwriting` (zero-weights AAR), `dev.duoime:engine-voice-offline` (zero-weights AAR), `dev.duoime:model-download`, `dev.duoime:engine-voice-online`

Both `:engine-handwriting` and `:engine-voice-offline` AARs ship **zero bundled `.onnx` weights** and store downloaded or SAF-imported models inside versioned workspaces (`models/<modelId>/<version>/` + `active.json`).

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        maven {
            url = uri("https://xxb.github.io/duoime-maven")
            content {
                includeGroup("dev.duoime")
            }
        }
        google()
        mavenCentral()
    }
}
```

Declare only the layers your host needs:

```kotlin
// app/build.gradle.kts
dependencies {
    // Layer 1 only (lightweight Compose keyboard + standalone sketch panel, zero M3):
    implementation("dev.duoime:duoime-embed:0.4.0")

    // Layer 2 (adds Rime, handwriting, offline voice, clipboard, backup runtime — zero M3):
    // implementation("dev.duoime:duoime-runtime:0.4.0")

    // Layer 3 (adds capability-gated Material 3 settings cards & dialogs):
    // implementation("dev.duoime:duoime-settings:0.4.0")

    // Optional online-only modules (inject via DuoImeOnlineVoiceCapability / ModelDownloadCapabilities):
    // implementation("dev.duoime:model-download:0.4.0")
    // implementation("dev.duoime:engine-voice-online:0.4.0")
}
```

#### Local Co-Development (`includeBuild` or `publishToMavenLocal`)

For live source co-development without publishing intermediate versions, wire DuoIME via Gradle composite builds in your host `settings.gradle.kts`:

```kotlin
// settings.gradle.kts (host project)
val localDuoImeDir = file("../DuoIME")
if (localDuoImeDir.exists()) {
    includeBuild(localDuoImeDir) {
        dependencySubstitution {
            val modules = listOf(
                "core", "model-download", "engine-lite", "keyboard-ui",
                "duoime-embed", "duoime-runtime", "duoime-settings",
                "engine-rime", "engine-handwriting", "engine-voice-offline", "engine-voice-online"
            )
            for (m in modules) {
                substitute(module("dev.duoime:$m")).using(project(":$m"))
            }
        }
    }
}
```

Or publish all 11 modules locally to `~/.m2/repository`:

```bash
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
  :engine-voice-online:publishToMavenLocal \
  -PduoimeVersion=0.4.0
```

### 2.3 Minimal Layer 1 Compose Usage (`:duoime-embed`)

```kotlin
@Composable
fun EmbeddedEditorScreen() {
    val duoState = rememberDuoImeState()
    var text by remember { mutableStateOf("") }

    Column(modifier = Modifier.fillMaxSize()) {
        Box(modifier = Modifier.weight(1f)) {
            DuoImeTextInputHost(state = duoState) {
                BasicTextField(
                    value = text,
                    onValueChange = { text = it },
                    modifier = Modifier.fillMaxSize().padding(16.dp)
                )
            }
        }
        DuoImeKeyboard(
            state = duoState,
            chromePolicy = ChromePolicy.EMBED_DEFAULT,
            hostChrome = HostChrome.NONE,
            modifier = Modifier.fillMaxWidth()
        )
    }
}
```

### 2.4 Layer 2 & Layer 3 Integration (`:duoime-runtime` & `:duoime-settings`)

Host apps that want full Rime + handwriting + voice + clipboard + backup orchestration own a lifecycle-scoped `DuoImeRuntime` (`AutoCloseable` — zero hidden global singletons) and optionally mount `DuoImeSettingsSections`:

```kotlin
// Layer 2: Create once at host scope and close() on teardown
val runtime = DuoImeRuntime(
    context = appContext,
    config = DuoImeRuntimeConfig(
        // Defaults to offline-only voice and zero downloaders; inject DuoImeOnlineVoiceCapability
        // and DuoImeModelDownloadCapabilities only in online-enabled host builds.
        voiceCapabilities = DuoImeVoiceCapabilities(),
        modelDownloadCapabilities = DuoImeModelDownloadCapabilities()
    )
)
val initialSettings = runtime.settingsStore.load()
val controller = runtime.createKeyboardController(
    scope = hostScope,
    sessionConfig = KeyboardSessionConfig(initialSettings = initialSettings)
)

// Layer 3: Mount capability-gated Material 3 settings cards inside your settings screen
DuoImeSettingsSections(
    runtime = runtime,
    settings = currentSettings,
    onSettingsChanged = { updated ->
        runtime.settingsStore.save(updated)
        currentSettings = updated
    },
    config = DuoImeSettingsSectionsConfig(
        keyboardPrefsOptions = DuoImeKeyboardPrefsCardOptions(
            showSameScreenToggle = false,
            showThemePresetSelector = false, // hide when host supplies custom DuoColorTokens
            showHeightControl = false        // hide when host sets ChromePolicy.hostOwnsHeight = true
        )
    )
)
```

### 2.5 Phase 2 Host Extension Slots

1. **Decoupled Visual Tokens & Sketch Export Palette**: Keep a behavioral preset (`DuoThemePreset.EINK` disables animations and defaults to paged candidates) while supplying custom `DuoColorTokens` (including `Color.Transparent` `keyboardBackground`), `DuoDimensionTokens`, and `DuoSketchPalette(exportPalette = DuoDarkSketchPalette)` via `ChromePolicy` or `DuoTheme(...)`.
2. **Host Layout Authority & Key Feedback Coordinates**: Set `ChromePolicy(hostOwnsHeight = true)` to hide the height quick-pin and let your container own exact keyboard height. `KeyboardHostCallbacks.onFeedbackKey` / `onRepeatFeedbackKey` deliver `FeedbackKey.bounds: FeedbackKeyBounds?` (window coordinates) for custom host key-popup/ripple/sound overlays.
3. **Semantic Candidate Navigation, `GamepadKeymap` & Host Modifiers**:
   - Observe `duoState.isSelectionActive: StateFlow<Boolean>` and route controller/D-pad actions through `duoState.dispatchNav(action, onPassThrough)` or `duoState.dispatchGamepadKey(keyCode, keymap, onPassThrough)` — active selection is evaluated atomically on the controller's FIFO actor thread and invokes `onPassThrough` when idle.
   - Customize or disable the composing-only keymap with `GamepadKeymap.DEFAULT.withOverrides(...)` / `GamepadKeymap.NONE` (or `"gamepadPassthrough": true` in `dev.duoime.ext.v1`).
   - Forward held/locked host modifier keys (`Ctrl` / `Alt` / `Shift` / `Meta`) via `duoState.setHostModifiers(ctrl = ..., alt = ..., shift = ..., meta = ...)` so mapped key presses bypass composition and emit `InputSink.sendKey(keyCode, metaState)` directly.
4. **Strict Handwriting / Whiteboard Isolation & Standalone `DuoSketchPanel`**:
   - Pass a host-owned `SketchBoardState(pinnedMode = SketchMode.WHITEBOARD)` via `KeyboardControllerConfig(externalWhiteboardBoard = boardState)` so controller handwriting listeners, panel closes, `reset()`, and fresh-editor `clearAllSilent()` only clear the controller's internal handwriting scratchpad and never clobber the external whiteboard.
   - Gate single-active-editor touch input via `HostChrome(sketchInputEnabled = ...)` or `DuoSketchPanel(..., inputEnabled = ...)` (cancels active strokes and detaches pointer input when `false`, keeping handwriting interactive).
   - Mount `DuoSketchPanel` standalone with `SketchChrome.STRIP` (compact single-row chrome reserving `>= 55%` canvas height on 64–100dp auxiliary strips) or `SketchChrome.FULLSCREEN`, attach custom buttons via `DuoSketchCallbacks.hostActions: List<SketchHostAction>`, observe geometric snaps via `onShapeSnapped`, and export PNG bytes off the main thread via `onExportPngBytes: ((ByteArray) -> Unit)?` or `SketchBitmapExporter.exportBoardPngBytes(...)`.

5. **Dedicated Host Accessory Strip (`"accessoryButtons"`, `hostAccessorySlot`, `"action": "modifier"`, long-press actions, & `"dev.duoime.ext.v1.ack"`)**:
   - Hosts requiring dense shortcuts (e.g., terminal/editor strips) may declare up to **24** buttons in `"accessoryButtons"` inside `dev.duoime.ext.v1` instead of squeezing buttons into `DuoToolbar`.
   - DuoIME renders `"accessoryButtons"` in a dedicated horizontally scrollable strip **above** the `DuoToolbar` / `CandidateBar` header slot whose height scales dynamically to match `toolbarHeight` and main keyboard keycap rows so active CJK candidates never cover host shortcuts. Users can show or hide the accessory bar cleanly from the Quick Drawer (persisted in `KeyboardPrefs.showHostAccessoryBar`). When `"accessoryButtons"` is non-empty, legacy `"toolbarButtons"` entries are omitted from `DuoToolbar` to avoid duplicate controls.
   - Any accessory or toolbar button may declare `"repeatable": true` for hold-to-repeat dispatch (`350ms` initial delay, `55ms` repeat interval), `"action": "modifier"` with `"value"` in `{"ctrl", "alt", "shift", "meta"}` for controller-managed sticky latching (`tap` = one-shot, double-tap / long-press = locked, auto-clear one-shots after the next key/shortcut dispatch, reset on fresh editor session), or optional standard long-press behavior on non-repeatable non-modifier buttons via `"longPressAction"` + `"longPressValue"` (e.g., short-tap `Tab` / long-press `shift+tab`), optional `"longPressLabel"` (`<= 8` code points, e.g., `"⇧"` / `"↑"`, with automatic semantic fallback when omitted), or `"longPressSubmit": true` on `"send_text"` buttons (short-tap inserts text, long-press inserts text and dispatches Enter).
   - `DuoToolbar` uses a non-scrolling fixed-priority row (reserving horizontal scrolling for `DuoHostAccessoryBar`): when a host supplies all four cardinal arrow keys (`DPAD_LEFT/UP/DOWN/RIGHT`) in `toolbarButtons`, DuoIME renders them expanded on wide layouts and automatically folds them into a single stationary 4-way hold-to-repeat directional joystick on narrow layouts.
   - Embedded hosts may supply `hostAccessorySlot: (@Composable () -> Unit)?` on `DuoImeKeyboard(...)` or `DuoKeyboardSurface(...)` to replace the built-in accessory bar while preserving adaptive keycap-row height scaling.
   - System IME hosts: when `DuoImeService` receives a non-empty `"accessoryButtons"` array in `dev.duoime.ext.v1`, it invokes `InputConnection.performPrivateCommand("dev.duoime.ext.v1.ack", bundle)` with `version = 1` and `accessoryBarActive = true`, allowing the editor view to suppress any redundant inline extra-key bar while DuoIME renders it directly inside the IME window.

Host apps that want to wire optional voice UI into `:duoime-embed` directly (without `:duoime-runtime`) can supply `HostChrome(voiceState = ..., onVoiceEvent = ...)` and commit recognized text atomically via `duoState.controller.commitVoiceText(...)` without `:duoime-embed` ever requesting `RECORD_AUDIO` or `INTERNET`.
