#!/usr/bin/env bash
# SPDX-License-Identifier: BSD-3-Clause
# Copyright (c) 2026 DuoIME Contributors
#
# Verifies built :app release APKs (offline / online / both), :duoime-embed / :duoime-runtime /
# :duoime-settings release AARs, and engine AARs (:engine-rime, :engine-handwriting,
# :engine-voice-offline) against M1-M5 gates:
# - APK size <= 44 MiB (with arm64-v8a ORT 1.23.2 + bundled compressed PP-OCRv5 model)
# - Package ID == dev.duoime.app across BOTH flavors
# - offline APK: ZERO android.permission.INTERNET & NO network_security_config.xml
# - online APK: HAS android.permission.INTERNET + network_security_config.xml + data_extraction_rules.xml
# - BOTH APKs: HAS RECORD_AUDIO; ZERO ACCESS_NETWORK_STATE/storage/location/contacts permissions
# - Zero ai.onnxruntime.TelemetryInitializer providers
# - android:allowBackup="false", directBootAware absent/false
# - FileProvider, SketchPhotoPickerActivity & VoicePermissionActivity exported="false" (no noHistory="true")
# - When --require-release-signed (or REQUIRE_RELEASE_SIGNED=1):
#   - Requires signed app-<flavor>-release.apk (rejects unsigned APK)
#   - Verifies APK signature with apksigner and rejects Android Debug certificates
# - When --require-rime-native / --require-handwriting-model:
#   - Enforces arm64-v8a Rime/ORT native libs & bundled PP-OCRv5 handwriting assets
# - Every native .so in APK/AAR has ELF PT_LOAD p_align >= 16384 (16 KB) and APK .so entries
#   are stored uncompressed (ZIP_STORED) at 16 KB-aligned file offsets
# - Zero banned binaries/assets (Yuyan, pinyin4j, GPL/LGPL Rime packs, prebuilt *.bin) in APK/AAR
# - :duoime-embed & :duoime-runtime AARs have zero jni/*.so, empty manifest (zero components/permissions), zero Material 3 classes, zero online/download classes
# - :duoime-settings AAR has zero jni/*.so, empty manifest (zero components/permissions), zero online/download/keystore classes
#
# Usage:
#   bash scripts/verify_artifacts.sh [--flavor offline|online|both] [--require-release-signed] [--require-rime-native] [--require-handwriting-model]

set -euo pipefail

FLAVOR_MODE="${VERIFY_FLAVOR:-both}"
REQUIRE_RELEASE_SIGNED="${REQUIRE_RELEASE_SIGNED:-0}"
REQUIRE_RIME_NATIVE="${REQUIRE_RIME_NATIVE:-0}"
REQUIRE_HANDWRITING_MODEL="${REQUIRE_HANDWRITING_MODEL:-0}"

usage() {
    echo "Usage: $0 [--flavor offline|online|both] [--require-release-signed] [--require-rime-native] [--require-handwriting-model]" >&2
    exit 2
}

while (( $# > 0 )); do
    case "$1" in
        --flavor)
            shift
            if (( $# == 0 )); then usage; fi
            FLAVOR_MODE="$1"
            ;;
        --flavor=*)
            FLAVOR_MODE="${1#*=}"
            ;;
        --require-release-signed)
            REQUIRE_RELEASE_SIGNED=1
            ;;
        --require-rime-native)
            REQUIRE_RIME_NATIVE=1
            ;;
        --require-handwriting-model)
            REQUIRE_HANDWRITING_MODEL=1
            ;;
        *)
            usage
            ;;
    esac
    shift
done

FLAVORS=()
case "$FLAVOR_MODE" in
    offline) FLAVORS=(offline) ;;
    online) FLAVORS=(online) ;;
    both) FLAVORS=(offline online) ;;
    *)
        echo "ERROR: Invalid --flavor value '$FLAVOR_MODE' (expected offline, online, or both)" >&2
        exit 2
        ;;
esac

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$REPO_ROOT"

AAR_PATH="duoime-embed/build/outputs/aar/duoime-embed-release.aar"
if [[ ! -f "$AAR_PATH" ]]; then
    echo "ERROR: embed AAR not found at $AAR_PATH" >&2
    exit 1
fi

SDK_DIR="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"

find_sdk_tool() {
    local tool_name="$1"
    if [[ -n "$SDK_DIR" && -x "$SDK_DIR/build-tools/34.0.0/$tool_name" ]]; then
        printf '%s\n' "$SDK_DIR/build-tools/34.0.0/$tool_name"
        return 0
    fi
    if [[ -n "$SDK_DIR" && -d "$SDK_DIR/build-tools" ]]; then
        local candidate
        candidate="$(find "$SDK_DIR/build-tools" -maxdepth 2 -type f -name "$tool_name" 2>/dev/null | sort -V | tail -n 1 || true)"
        if [[ -n "$candidate" && -x "$candidate" ]]; then
            printf '%s\n' "$candidate"
            return 0
        fi
    fi
    if command -v "$tool_name" >/dev/null 2>&1; then
        command -v "$tool_name"
        return 0
    fi
    return 1
}

AAPT2_BIN="$(find_sdk_tool aapt2 || true)"
if [[ -z "$AAPT2_BIN" ]]; then
    echo "ERROR: aapt2 binary not found in ANDROID_HOME/build-tools or PATH" >&2
    exit 1
fi

MAX_BYTES=46137344
RESOLVED_APKS=()

verify_single_apk() {
    local flavor="$1"
    local signed_apk="app/build/outputs/apk/${flavor}/release/app-${flavor}-release.apk"
    local unsigned_apk="app/build/outputs/apk/${flavor}/release/app-${flavor}-release-unsigned.apk"
    local apk_path=""

    if [[ "$REQUIRE_RELEASE_SIGNED" == "1" ]]; then
        if [[ ! -f "$signed_apk" ]]; then
            echo "ERROR: release-signed ${flavor} APK required at $signed_apk (unsigned APK is rejected when signing is required)" >&2
            exit 1
        fi
        apk_path="$signed_apk"
    else
        for candidate in "$signed_apk" "$unsigned_apk"; do
            if [[ -f "$candidate" ]]; then
                apk_path="$candidate"
                break
            fi
        done
        if [[ -z "$apk_path" ]]; then
            echo "ERROR: release ${flavor} APK not found under app/build/outputs/apk/${flavor}/release/" >&2
            exit 1
        fi
    fi

    local apk_bytes
    apk_bytes="$(wc -c < "$apk_path" | tr -d '[:space:]')"
    local apk_mb
    apk_mb="$(python3 -c "print(f'{int($apk_bytes) / (1024 * 1024):.2f}')")"
    echo "==> [${flavor}] Release APK: $apk_path (${apk_bytes} bytes / ${apk_mb} MiB; limit 44.00 MiB)"
    if (( apk_bytes > MAX_BYTES )); then
        echo "ERROR: [${flavor}] APK size ${apk_bytes} exceeds 44 MiB budget (${MAX_BYTES} bytes)" >&2
        exit 1
    fi

    if [[ "$REQUIRE_RELEASE_SIGNED" == "1" || "$apk_path" == "$signed_apk" ]]; then
        local apksigner_bin
        apksigner_bin="$(find_sdk_tool apksigner || true)"
        if [[ -z "$apksigner_bin" ]]; then
            echo "ERROR: apksigner binary not found in ANDROID_HOME/build-tools or PATH" >&2
            exit 1
        fi
        echo "==> [${flavor}] Verifying APK signature via apksigner..."
        local signer_out
        signer_out="$("$apksigner_bin" verify --print-certs "$apk_path")"
        printf '%s\n' "$signer_out"
        if ! grep -Fq "Signer #1 certificate DN:" <<< "$signer_out"; then
            echo "ERROR: [${flavor}] apksigner verify output missing Signer #1 certificate DN" >&2
            exit 1
        fi
        if [[ "$REQUIRE_RELEASE_SIGNED" == "1" ]]; then
            if grep -Eiq 'CN=Android Debug|OU=Android,\s*O=Android' <<< "$signer_out"; then
                echo "ERROR: [${flavor}] Release APK is signed with an Android Debug certificate!" >&2
                exit 1
            fi
        fi
    fi

    echo "==> [${flavor}] Inspecting APK permissions via aapt2..."
    local perms_out
    perms_out="$("$AAPT2_BIN" dump permissions "$apk_path")"
    printf '%s\n' "$perms_out"

    if ! grep -Fq "package: dev.duoime.app" <<< "$perms_out"; then
        echo "ERROR: [${flavor}] Expected package dev.duoime.app in aapt2 permissions output" >&2
        exit 1
    fi

    if ! grep -Fq "android.permission.RECORD_AUDIO" <<< "$perms_out"; then
        echo "ERROR: [${flavor}] Expected android.permission.RECORD_AUDIO in APK permissions" >&2
        exit 1
    fi

    if [[ "$flavor" == "offline" ]]; then
        if grep -Fq "android.permission.INTERNET" <<< "$perms_out"; then
            echo "ERROR: [offline] Forbidden android.permission.INTERNET found in offline APK!" >&2
            exit 1
        fi
    elif [[ "$flavor" == "online" ]]; then
        if ! grep -Fq "android.permission.INTERNET" <<< "$perms_out"; then
            echo "ERROR: [online] Expected android.permission.INTERNET in online APK!" >&2
            exit 1
        fi
    fi

    for forbidden_perm in \
        "android.permission.ACCESS_NETWORK_STATE" \
        "android.permission.READ_EXTERNAL_STORAGE" \
        "android.permission.WRITE_EXTERNAL_STORAGE" \
        "android.permission.READ_MEDIA_IMAGES" \
        "android.permission.MANAGE_EXTERNAL_STORAGE" \
        "android.permission.READ_CONTACTS" \
        "android.permission.ACCESS_FINE_LOCATION" \
        "android.permission.ACCESS_COARSE_LOCATION"; do
        if grep -Fq "$forbidden_perm" <<< "$perms_out"; then
            echo "ERROR: [${flavor}] Forbidden permission found in APK: $forbidden_perm" >&2
            exit 1
        fi
    done

    echo "==> [${flavor}] Inspecting APK AndroidManifest flags via aapt2 xmltree..."
    local manifest_tree
    manifest_tree="$("$AAPT2_BIN" dump xmltree "$apk_path" --file AndroidManifest.xml)"
    local resources_dump
    resources_dump="$("$AAPT2_BIN" dump resources "$apk_path")"

    if ! grep -Eq 'allowBackup\(0x[0-9a-f]+\)=(false|\(type 0x12\)0x0)' <<< "$manifest_tree"; then
        echo "ERROR: [${flavor}] APK AndroidManifest must declare android:allowBackup=\"false\"" >&2
        exit 1
    fi
    if grep -Eq 'directBootAware\(0x[0-9a-f]+\)=(true|\(type 0x12\)0xffffffff)' <<< "$manifest_tree"; then
        echo "ERROR: [${flavor}] APK AndroidManifest must not enable android:directBootAware=\"true\"" >&2
        exit 1
    fi
    if grep -Fq "TelemetryInitializer" <<< "$manifest_tree"; then
        echo "ERROR: [${flavor}] APK AndroidManifest contains banned ai.onnxruntime.TelemetryInitializer provider" >&2
        exit 1
    fi

    if [[ "$flavor" == "offline" ]]; then
        if grep -Fq "networkSecurityConfig" <<< "$manifest_tree"; then
            echo "ERROR: [offline] offline APK AndroidManifest must NOT declare networkSecurityConfig" >&2
            exit 1
        fi
        if grep -Fq "xml/network_security_config" <<< "$resources_dump"; then
            echo "ERROR: [offline] offline APK must NOT package xml/network_security_config" >&2
            exit 1
        fi
    elif [[ "$flavor" == "online" ]]; then
        if ! grep -Fq "networkSecurityConfig" <<< "$manifest_tree"; then
            echo "ERROR: [online] online APK AndroidManifest must declare networkSecurityConfig" >&2
            exit 1
        fi
        if ! grep -Fq "dataExtractionRules" <<< "$manifest_tree"; then
            echo "ERROR: [online] online APK AndroidManifest must declare dataExtractionRules" >&2
            exit 1
        fi
        if ! grep -Fq "xml/network_security_config" <<< "$resources_dump"; then
            echo "ERROR: [online] online APK must package xml/network_security_config" >&2
            exit 1
        fi
        if ! grep -Fq "xml/data_extraction_rules" <<< "$resources_dump"; then
            echo "ERROR: [online] online APK must package xml/data_extraction_rules" >&2
            exit 1
        fi
    fi

    MANIFEST_TREE="$manifest_tree" FLAVOR_NAME="$flavor" python3 - <<'PY'
import os
import re
import sys

flavor = os.environ["FLAVOR_NAME"]
lines = os.environ["MANIFEST_TREE"].splitlines()
elem_re = re.compile(r"^(\s*)E:\s+([A-Za-z0-9_.-]+)\b")
attr_re = re.compile(r"^(\s*)A:\s+([^\s=(]+)(?:\([^)]*\))?=(.*)$")

providers = []
checked_activities = {"SketchPhotoPickerActivity": [], "VoicePermissionActivity": []}
i = 0
while i < len(lines):
    m = elem_re.match(lines[i])
    if not m:
        i += 1
        continue
    indent = len(m.group(1))
    tag = m.group(2)
    if tag not in ("provider", "activity"):
        i += 1
        continue
    attrs = {}
    j = i + 1
    while j < len(lines):
        if lines[j].strip() == "":
            j += 1
            continue
        cur_indent = len(lines[j]) - len(lines[j].lstrip(" "))
        if cur_indent <= indent:
            break
        am = attr_re.match(lines[j])
        if am and cur_indent == indent + 2:
            attr_key = am.group(2).rsplit(":", 1)[-1]
            attrs[attr_key] = am.group(3).strip()
        j += 1
    name = attrs.get("name", "")
    exported = attrs.get("exported", "")
    no_history = attrs.get("noHistory", "")
    is_exported_false = bool(re.search(r"^(false|\(type 0x12\)0x0)$", exported))
    is_no_history_true = bool(re.search(r"^(true|\(type 0x12\)0xffffffff)$", no_history))
    if tag == "provider":
        providers.append((name, exported, is_exported_false))
    elif tag == "activity":
        for key in checked_activities:
            if key in name:
                checked_activities[key].append((name, exported, is_exported_false, no_history, is_no_history_true))
    i = j

if not any("FileProvider" in name for name, _, _ in providers):
    sys.exit(f"ERROR: [{flavor}] Expected FileProvider <provider> in APK AndroidManifest")
for name, exported, ok in providers:
    if not ok:
        sys.exit(f"ERROR: [{flavor}] APK <provider> {name} must enforce android:exported=\"false\" (got '{exported}')")
for act_key, entries in checked_activities.items():
    if not entries:
        sys.exit(f"ERROR: [{flavor}] Expected {act_key} in APK AndroidManifest")
    for name, exported, ok, no_history, bad_no_history in entries:
        if not ok:
            sys.exit(
                f"ERROR: [{flavor}] APK {act_key} {name} must enforce android:exported=\"false\" (got '{exported}')"
            )
        if bad_no_history:
            sys.exit(
                f"ERROR: [{flavor}] APK {act_key} {name} must not set android:noHistory=\"true\" (got '{no_history}')"
            )
PY

    RESOLVED_APKS+=("${flavor}:${apk_path}")
}

for flavor in "${FLAVORS[@]}"; do
    verify_single_apk "$flavor"
done

RUNTIME_AAR_PATH="duoime-runtime/build/outputs/aar/duoime-runtime-release.aar"
if [[ -f "duoime-runtime/build.gradle.kts" && ! -f "$RUNTIME_AAR_PATH" ]]; then
    echo "ERROR: :duoime-runtime AAR required at $RUNTIME_AAR_PATH" >&2
    exit 1
fi

SETTINGS_AAR_PATH="duoime-settings/build/outputs/aar/duoime-settings-release.aar"
if [[ -f "duoime-settings/build.gradle.kts" && ! -f "$SETTINGS_AAR_PATH" ]]; then
    echo "ERROR: :duoime-settings AAR required at $SETTINGS_AAR_PATH" >&2
    exit 1
fi

RIME_AAR_PATH="engine-rime/build/outputs/aar/engine-rime-release.aar"
if [[ "$REQUIRE_RIME_NATIVE" == "1" && -f "engine-rime/build.gradle.kts" && ! -f "$RIME_AAR_PATH" ]]; then
    echo "ERROR: :engine-rime AAR required at $RIME_AAR_PATH when --require-rime-native is set" >&2
    exit 1
fi

HW_AAR_PATH="engine-handwriting/build/outputs/aar/engine-handwriting-release.aar"
if [[ -f "engine-handwriting/build.gradle.kts" && ! -f "$HW_AAR_PATH" ]]; then
    echo "ERROR: :engine-handwriting AAR required at $HW_AAR_PATH" >&2
    exit 1
fi

VOICE_OFFLINE_AAR_PATH="engine-voice-offline/build/outputs/aar/engine-voice-offline-release.aar"
if [[ -f "engine-voice-offline/build.gradle.kts" && ! -f "$VOICE_OFFLINE_AAR_PATH" ]]; then
    echo "ERROR: :engine-voice-offline AAR required at $VOICE_OFFLINE_AAR_PATH" >&2
    exit 1
fi

echo "==> Inspecting APK(s) and AAR contents, 16 KB ELF/ZIP alignment, and hygiene..."
python3 - \
    "$AAR_PATH" \
    "$RUNTIME_AAR_PATH" \
    "$SETTINGS_AAR_PATH" \
    "$RIME_AAR_PATH" \
    "$HW_AAR_PATH" \
    "$VOICE_OFFLINE_AAR_PATH" \
    "$REQUIRE_RIME_NATIVE" \
    "$REQUIRE_HANDWRITING_MODEL" \
    "${RESOLVED_APKS[@]}" <<'PY'
import io
import os
import re
import struct
import sys
import zipfile

(
    aar_path,
    runtime_aar_path,
    settings_aar_path,
    rime_aar_path,
    hw_aar_path,
    voice_aar_path,
    require_rime_flag,
    require_hw_flag,
) = sys.argv[1:9]
flavor_apks = [arg.split(":", 1) for arg in sys.argv[9:]]
require_rime_native = require_rime_flag == "1"
require_handwriting_model = require_hw_flag == "1"

banned_re = re.compile(
    r"(libyuyanime\.so|libyuyanwriting\.so|rec\.nb|pinyindb|pinyin4j|"
    r"rime-ice|rime-frost|rime-prelude|rime-essay|rime-luna-pinyin|"
    r"essay\.txt|luna_pinyin|\.(?:table|prism|reverse)\.bin$)",
    re.IGNORECASE,
)


def verify_elf_16kb(raw: bytes, label: str) -> None:
    if len(raw) < 64 or raw[:4] != b"\x7fELF":
        sys.exit(f"ERROR: {label} is not a valid ELF shared object")
    ei_class = raw[4]
    ei_data = raw[5]
    endian = "<" if ei_data == 1 else ">"
    load_segments = []
    if ei_class == 2:
        (e_phoff,) = struct.unpack_from(endian + "Q", raw, 32)
        e_phentsize, e_phnum = struct.unpack_from(endian + "HH", raw, 54)
        for i in range(e_phnum):
            off = e_phoff + i * e_phentsize
            (p_type,) = struct.unpack_from(endian + "I", raw, off)
            if p_type == 1:  # PT_LOAD
                p_offset, p_vaddr = struct.unpack_from(endian + "QQ", raw, off + 8)
                (p_align,) = struct.unpack_from(endian + "Q", raw, off + 48)
                load_segments.append((p_offset, p_vaddr, p_align))
    elif ei_class == 1:
        (e_phoff,) = struct.unpack_from(endian + "I", raw, 28)
        e_phentsize, e_phnum = struct.unpack_from(endian + "HH", raw, 42)
        for i in range(e_phnum):
            off = e_phoff + i * e_phentsize
            (p_type,) = struct.unpack_from(endian + "I", raw, off)
            if p_type == 1:  # PT_LOAD
                p_offset, p_vaddr = struct.unpack_from(endian + "II", raw, off + 4)
                (p_align,) = struct.unpack_from(endian + "I", raw, off + 28)
                load_segments.append((p_offset, p_vaddr, p_align))
    else:
        sys.exit(f"ERROR: {label} has unsupported ELF class {ei_class}")
    if not load_segments:
        sys.exit(f"ERROR: {label} has no PT_LOAD segments")
    for idx, (p_offset, p_vaddr, p_align) in enumerate(load_segments):
        if p_align < 16384 or (p_align % 16384) != 0:
            sys.exit(f"ERROR: {label} PT_LOAD[{idx}] p_align={hex(p_align)} < 0x4000 (16 KB)")
        if (p_offset % 16384) != (p_vaddr % 16384) or (p_offset % p_align) != (p_vaddr % p_align):
            sys.exit(
                f"ERROR: {label} PT_LOAD[{idx}] incongruent offset/vaddr "
                f"(p_offset={hex(p_offset)}, p_vaddr={hex(p_vaddr)}, p_align={hex(p_align)})"
            )


def verify_apk_so_zip_alignment(apk_file, info: zipfile.ZipInfo, label: str) -> None:
    if info.compress_type != zipfile.ZIP_STORED:
        sys.exit(
            f"ERROR: {label} native library {info.filename} must be uncompressed (ZIP_STORED) for 16 KB alignment"
        )
    apk_file.seek(info.header_offset)
    local_hdr = apk_file.read(30)
    if len(local_hdr) != 30 or local_hdr[:4] != b"PK\x03\x04":
        sys.exit(f"ERROR: invalid ZIP local file header for {label}:{info.filename}")
    fname_len, extra_len = struct.unpack("<HH", local_hdr[26:30])
    data_offset = info.header_offset + 30 + fname_len + extra_len
    if data_offset % 16384 != 0:
        sys.exit(
            f"ERROR: {label} native library {info.filename} data offset {data_offset} "
            f"(mod 16384 = {data_offset % 16384}) is not 16 KB aligned"
        )


def verify_library_aar(
    archive_path: str,
    label: str,
    forbid_native: bool,
    forbid_material: bool = True,
    forbid_keystore: bool = False,
) -> tuple[list[str], set[str]]:
    found_so = []
    with zipfile.ZipFile(archive_path, "r") as zf:
        names = zf.namelist()
        name_set = set(names)
        for name in names:
            if banned_re.search(name):
                sys.exit(f"ERROR: Banned entry in {label}: {name}")
            if name.startswith("assets/") and name != "assets/" and not name.startswith("assets/duoime/"):
                sys.exit(f"ERROR: {label} asset outside assets/duoime/: {name}")
            if name.startswith("jni/") or name.endswith(".so"):
                if forbid_native:
                    sys.exit(f"ERROR: {label} must not package native libraries: {name}")
                if name.endswith(".so"):
                    verify_elf_16kb(zf.read(name), f"{label}:{name}")
                    found_so.append(name)
        if "AndroidManifest.xml" in names:
            manifest = zf.read("AndroidManifest.xml").decode("utf-8", errors="replace")
            if "<service" in manifest or "BIND_INPUT_METHOD" in manifest:
                sys.exit(f"ERROR: {label} AndroidManifest must not declare an IME service")
            if "<uses-permission" in manifest:
                sys.exit(f"ERROR: {label} AndroidManifest must declare zero permissions")
            if "<provider" in manifest:
                sys.exit(f"ERROR: {label} AndroidManifest must declare zero providers")
            if "<activity" in manifest or "<receiver" in manifest:
                sys.exit(f"ERROR: {label} AndroidManifest must declare zero activities or receivers")
            if "TelemetryInitializer" in manifest:
                sys.exit(f"ERROR: {label} AndroidManifest contains banned TelemetryInitializer")
        if "classes.jar" in names:
            with zipfile.ZipFile(io.BytesIO(zf.read("classes.jar")), "r") as cjf:
                for cls in cjf.namelist():
                    if forbid_material and (
                        "androidx/compose/material3/" in cls or "com/google/android/material/" in cls
                    ):
                        sys.exit(f"ERROR: Forbidden Material class in {label} classes.jar: {cls}")
                    if "ai/onnxruntime/TelemetryInitializer" in cls:
                        sys.exit(f"ERROR: Banned TelemetryInitializer class in {label} classes.jar: {cls}")
                    if "dev/duoime/engine/voice/online/" in cls:
                        sys.exit(f"ERROR: Forbidden online voice class in {label} classes.jar: {cls}")
                    if "dev/duoime/model/download/" in cls:
                        sys.exit(f"ERROR: Forbidden model-download class in {label} classes.jar: {cls}")
                    if forbid_keystore and "AndroidKeystoreSecretStore" in cls:
                        sys.exit(f"ERROR: Forbidden AndroidKeystoreSecretStore class in {label} classes.jar: {cls}")
    return found_so, name_set


offline_forbidden_dex_markers = (
    b"dev/duoime/engine/voice/online",
    b"dev/duoime/model/download",
    b"ResumableModelDownloader",
    b"HandwritingOnlineDownloadCoordinator",
    b"AndroidKeystoreSecretStore",
    b"VoiceOnlineDownloadCoordinator",
    b"duoime_voice_secrets_v1",
    b"audio/transcriptions",
    b"chat/completions",
)

for flavor, apk_path in flavor_apks:
    label = f"APK[{flavor}]"
    apk_so_entries = []
    apk_entry_names = set()
    with open(apk_path, "rb") as raw_apk, zipfile.ZipFile(raw_apk, "r") as zf:
        for info in zf.infolist():
            name = info.filename
            apk_entry_names.add(name)
            if banned_re.search(name):
                sys.exit(f"ERROR: Banned entry in {label}: {name}")
            if name.startswith("assets/duoime/voice/"):
                sys.exit(f"ERROR: {label} must never bundle offline voice model weights: {name}")
            if flavor == "online" and name.startswith("assets/duoime/handwriting/") and name.lower().endswith(".onnx"):
                sys.exit(f"ERROR: [online] APK must remain zero-weights for handwriting, found: {name}")
            if flavor == "offline" and "network_security_config" in name:
                sys.exit(f"ERROR: [offline] APK must not bundle {name}")
            if flavor == "offline" and name.endswith(".dex"):
                dex_bytes = zf.read(info)
                for marker in offline_forbidden_dex_markers:
                    if marker in dex_bytes:
                        sys.exit(
                            f"ERROR: [offline] APK DEX {name} leaked online-only marker: "
                            f"{marker.decode('ascii', errors='replace')}"
                        )
            if name.startswith("lib/") and name.endswith(".so"):
                verify_elf_16kb(zf.read(info), f"{label}:{name}")
                verify_apk_so_zip_alignment(raw_apk, info, label)
                apk_so_entries.append(name)

    if require_rime_native and "lib/arm64-v8a/libduoime_rime.so" not in apk_so_entries:
        sys.exit(
            f"ERROR: --require-rime-native set, but lib/arm64-v8a/libduoime_rime.so is missing from {label}"
        )

    if require_handwriting_model:
        if flavor == "offline":
            for required_asset in (
                "assets/duoime/handwriting/inference.onnx",
                "assets/duoime/handwriting/ppocrv5_dict.txt",
                "assets/duoime/handwriting/manifest.json",
            ):
                if required_asset not in apk_entry_names:
                    sys.exit(
                        f"ERROR: --require-handwriting-model set, but {required_asset} is missing from {label}"
                    )
        for required_ort_so in (
            "lib/arm64-v8a/libonnxruntime.so",
            "lib/arm64-v8a/libonnxruntime4j_jni.so",
        ):
            if required_ort_so not in apk_so_entries:
                sys.exit(
                    f"ERROR: --require-handwriting-model set, but {required_ort_so} is missing from {label}"
                )

    print(f"{label} inspected ({len(apk_so_entries)} native libs, 16 KB ELF/ZIP verified).")

verify_library_aar(aar_path, "Embed AAR", forbid_native=True, forbid_material=True, forbid_keystore=True)

if os.path.isfile(runtime_aar_path):
    _, runtime_names = verify_library_aar(
        runtime_aar_path,
        "Runtime AAR",
        forbid_native=True,
        forbid_material=True,
        forbid_keystore=False,
    )
    for rt_entry in runtime_names:
        if rt_entry.lower().endswith(".onnx"):
            sys.exit(f"ERROR: Runtime AAR must never bundle model weights: {rt_entry}")
    print("Runtime AAR inspected (0 native libs, 0 Material 3/online/download classes, empty manifest verified).")

if os.path.isfile(settings_aar_path):
    _, settings_names = verify_library_aar(
        settings_aar_path,
        "Settings AAR",
        forbid_native=True,
        forbid_material=False,
        forbid_keystore=True,
    )
    for st_entry in settings_names:
        if st_entry.lower().endswith(".onnx"):
            sys.exit(f"ERROR: Settings AAR must never bundle model weights: {st_entry}")
    print("Settings AAR inspected (0 native libs, 0 online/download/keystore classes, empty manifest verified).")

if os.path.isfile(rime_aar_path):
    rime_so, _ = verify_library_aar(rime_aar_path, "Rime AAR", forbid_native=False)
    if require_rime_native and "jni/arm64-v8a/libduoime_rime.so" not in rime_so:
        sys.exit(
            "ERROR: --require-rime-native set, but jni/arm64-v8a/libduoime_rime.so is missing from Rime AAR"
        )
    print(f"Rime AAR inspected ({len(rime_so)} native libs, 16 KB ELF verified).")

if os.path.isfile(hw_aar_path):
    hw_so, hw_names = verify_library_aar(hw_aar_path, "Handwriting AAR", forbid_native=True)
    for hw_entry in hw_names:
        if hw_entry.lower().endswith(".onnx") or hw_entry.startswith("assets/duoime/handwriting/"):
            sys.exit(f"ERROR: Handwriting AAR must remain zero-weights, found bundled entry: {hw_entry}")
    print("Handwriting AAR inspected (0 native libs, 0 bundled handwriting weights, manifest verified).")

if os.path.isfile(voice_aar_path):
    _, voice_names = verify_library_aar(voice_aar_path, "Voice Offline AAR", forbid_native=True)
    for voice_entry in voice_names:
        if voice_entry.lower().endswith(".onnx") or voice_entry.startswith("assets/duoime/voice/"):
            sys.exit(f"ERROR: Voice Offline AAR must never bundle voice model weights: {voice_entry}")
    print("Voice Offline AAR inspected (0 native libs, 0 bundled voice weights, manifest & hygiene verified).")

print("All APK and AAR inspections passed.")
PY

echo "==> Artifact verification passed."
