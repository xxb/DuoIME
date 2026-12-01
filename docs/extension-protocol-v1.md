# DuoIME Extension Protocol v1 & `:duoime-embed` Guide

DuoIME exposes two clean host-integration mechanisms from a single BSD-3-Clause codebase:

1. **System IME Extension Protocol v1 (`EditorInfo.extras["dev.duoime.ext.v1"]`)**: Any Android host app (such as terminals, note-takers, or dual-screen tools) can pass a sandboxed JSON configuration string in `EditorInfo.extras` to customize toolbar actions, layout hints, whiteboard image delivery, and voice privacy lockouts when DuoIME is active as the system IME.
2. **In-Process Compose Embedding (`dev.duoime:duoime-embed`)**: Host apps can embed the exact same Jetpack Compose keyboard UI + `:engine-lite` engine directly inside their own Compose hierarchy with zero native `.so` binaries, zero Material 3 dependency, zero permissions, and zero `<provider>`/`<service>` manifest entries.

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
| `defaultSymbolTab` | `String` (optional) | Soft per-field | Preferred symbol tab: `common`, `chinese` (`zh`, `cn`), `cli`, `english` (`en`), `pair`, `math_unit`, `sequence`, `arrow_special`, `greek_phonetic`. |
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

## 2. Embedding `:duoime-embed` in Jetpack Compose Apps

### 2.1 Artifact Guarantees

`dev.duoime:duoime-embed` (with transitive `dev.duoime:core`, `dev.duoime:keyboard-ui`, and `dev.duoime:engine-lite`) is verified in CI against strict library hygiene gates:

- **100% permissive BSD-3-Clause** (MIT notices preserved for ported components)
- **Zero native `.so` binaries** (pure Kotlin + Jetpack Compose Foundation)
- **Zero Material 3 / Material Components** transitive dependencies
- **Zero Android manifest permissions, `<service>`, or `<provider>` declarations**
- **Zero network code** (`:engine-voice-online` is never included in `:duoime-embed`)
- **Zero non-skippable restartable Compose functions**

### 2.2 Public Static Maven Repository & Local Development

Released artifacts (`dev.duoime:core`, `dev.duoime:model-download`, `dev.duoime:engine-lite`, `dev.duoime:keyboard-ui`, `dev.duoime:duoime-embed`, `dev.duoime:engine-rime`, `dev.duoime:engine-handwriting`, `dev.duoime:engine-voice-offline`, and `dev.duoime:engine-voice-online`) are published to an unauthenticated GitHub Pages Maven repository (with a portable `DuoIME-vX.Y.Z-maven-repo.zip` attached to every GitHub Release). Both `:engine-handwriting` and `:engine-voice-offline` AARs ship **zero bundled `.onnx` weights** and store downloaded or SAF-imported models inside versioned workspaces (`models/<modelId>/<version>/` + `active.json`):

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

For local co-development, you can either use Gradle composite builds (`includeBuild(...)` with `dependencySubstitution`) or publish locally to `~/.m2/repository`:

```bash
# Publish DuoIME core, embed, downloader, and engine modules to ~/.m2/repository
./gradlew \
  :core:publishToMavenLocal \
  :model-download:publishToMavenLocal \
  :engine-lite:publishToMavenLocal \
  :keyboard-ui:publishToMavenLocal \
  :duoime-embed:publishToMavenLocal \
  :engine-rime:publishToMavenLocal \
  :engine-handwriting:publishToMavenLocal \
  :engine-voice-offline:publishToMavenLocal \
  :engine-voice-online:publishToMavenLocal \
  -PduoimeVersion=0.3.0
```

Then declare the dependency in your app module:

```kotlin
dependencies {
    implementation("dev.duoime:duoime-embed:0.3.0")
    // Optional engine & downloader modules:
    // implementation("dev.duoime:engine-rime:0.3.0")
    // implementation("dev.duoime:engine-handwriting:0.3.0")
    // implementation("dev.duoime:engine-voice-offline:0.3.0")
    // implementation("dev.duoime:model-download:0.3.0")
}
```

### 2.3 Minimal Compose Usage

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

Host apps that want to wire optional voice UI into `:duoime-embed` can supply `HostChrome(voiceState = ..., onVoiceEvent = ...)` and commit recognized text atomically via `duoState.controller.commitVoiceText(...)` without `:duoime-embed` ever requesting `RECORD_AUDIO` or `INTERNET`.
