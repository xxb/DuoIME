#!/usr/bin/env bash
# SPDX-License-Identifier: BSD-3-Clause
# Copyright (c) 2026 DuoIME Contributors
#
# Enforces Option A pure-permissive licensing (BSD-3-Clause / MIT SPDX headers),
# bans proprietary/GPL artifacts & material-icons-extended, and checks M1-M2 manifest privacy.

set -euo pipefail

exec python3 - <<'PY'
import os
import re
import subprocess
import sys
import xml.etree.ElementTree as ET
from pathlib import Path


def git_run(*cmd, text=False):
    return subprocess.run(
        ["git", *cmd],
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=text,
        check=True,
    )


repo_root = Path(git_run("rev-parse", "--show-toplevel", text=True).stdout.strip())
os.chdir(repo_root)

tracked = git_run("ls-files", "-z").stdout.split(b"\x00")
untracked = git_run("ls-files", "--others", "--exclude-standard", "-z").stdout.split(b"\x00")
paths = sorted({raw.decode("utf-8", errors="surrogateescape") for raw in tracked + untracked if raw})

SOURCE_EXTS = {".kt", ".java", ".cc", ".cpp", ".h", ".hpp", ".sh", ".py", ".cmake", ".nix"}
SOURCE_FILENAMES = {"CMakeLists.txt"}
ALLOWED_SPDX = (
    "SPDX-License-Identifier: BSD-3-Clause",
    "SPDX-License-Identifier: MIT",
    "SPDX-License-Identifier: Apache-2.0",
)
RE_COPYLEFT_SPDX = re.compile(r"SPDX-License-Identifier:\s*.*(?:GPL|LGPL|AGPL)", re.IGNORECASE)

BANNED_PATH_PATTERNS = [
    (re.compile(r"\.(?:so|a)$", re.IGNORECASE), "banned_committed_native_binary"),
    (re.compile(r"\.onnx$", re.IGNORECASE), "banned_committed_onnx_model"),
    (re.compile(r"(?:^|/)libyuyanime\.so$", re.IGNORECASE), "banned_yuyan_so"),
    (re.compile(r"(?:^|/)libyuyanwriting\.so$", re.IGNORECASE), "banned_yuyan_so"),
    (re.compile(r"(?:^|/)rec\.nb$", re.IGNORECASE), "banned_yuyan_model"),
    (re.compile(r"(?:^|/)pinyin4j(?:/|$)", re.IGNORECASE), "banned_pinyin4j"),
    (re.compile(r"(?:^|/)assets/pinyindb(?:/|$)", re.IGNORECASE), "banned_pinyindb"),
    (re.compile(r"(?:^|/)assets/rime/build/.*\.bin$", re.IGNORECASE), "banned_prebuilt_rime_bin"),
    (re.compile(r"(?:^|/)assets/.*\.(?:table|prism|reverse)\.bin$", re.IGNORECASE), "banned_prebuilt_rime_bin"),
    (re.compile(r"(?:^|/)dict-[^/]+(?:/|$)", re.IGNORECASE), "banned_gpl_dict_module"),
    (re.compile(r"(?:^|/)assets/.*(?:rime-ice|rime-frost).*", re.IGNORECASE), "banned_gpl_dict_asset"),
    (re.compile(r"(?:^|/)(?:rime-prelude|rime-essay|rime-luna-pinyin)(?:/|$)", re.IGNORECASE), "banned_lgpl_rime_data"),
    (re.compile(r"(?:^|/)essay\.txt$", re.IGNORECASE), "banned_lgpl_rime_essay"),
    (re.compile(r"(?:^|/)luna_pinyin.*\.yaml$", re.IGNORECASE), "banned_lgpl_luna_pinyin"),
]

violations = []


def fail(path, rule, detail=""):
    msg = f"  {path}: {rule}" + (f" ({detail})" if detail else "")
    violations.append(msg)


for rel in paths:
    for pat, rule in BANNED_PATH_PATTERNS:
        if pat.search(rel):
            fail(rel, rule)

    full = repo_root / rel
    if not full.is_file() or full.is_symlink():
        continue

    suffix = full.suffix.lower()
    needs_spdx = (
        suffix in SOURCE_EXTS
        or full.name in SOURCE_FILENAMES
        or (rel.startswith("native/rime/schemas/") and suffix in {".yaml", ".yml"})
    )
    if needs_spdx:
        text = full.read_text(encoding="utf-8", errors="replace")
        head = "\n".join(text.splitlines()[:15])
        if RE_COPYLEFT_SPDX.search(head):
            fail(rel, "copyleft_spdx_forbidden_under_option_a")
        elif not any(tag in head for tag in ALLOWED_SPDX):
            fail(rel, "missing_permissive_spdx_header", "expected BSD-3-Clause, MIT, or Apache-2.0 within first 15 lines")

    # Enforce build/dependency rules on Gradle and version catalog files.
    if rel == "gradle/libs.versions.toml" or rel.endswith("build.gradle.kts") or rel == "settings.gradle.kts":
        text = full.read_text(encoding="utf-8", errors="replace")
        if "material-icons-extended" in text:
            fail(rel, "banned_material_icons_extended")
        if "pinyin4j" in text.lower():
            fail(rel, "banned_pinyin4j_dependency")
        if re.search(r"""project\s*\(\s*["']:dict-""", text) or re.search(r"""include\s*\(\s*["']:dict-""", text):
            fail(rel, "banned_gpl_dict_dependency")
        if "TelemetryInitializer" in text:
            fail(rel, "banned_ort_telemetry_initializer")
        for ver_match in re.finditer(
            r"""(?:onnxruntime\s*=\s*["']|onnxruntime-android:)(\d+)\.(\d+)(?:\.(\d+))?""",
            text,
        ):
            major, minor = int(ver_match.group(1)), int(ver_match.group(2))
            if major > 1 or (major == 1 and minor >= 29):
                fail(
                    rel,
                    "banned_onnxruntime_1_29_plus",
                    f"onnxruntime {ver_match.group(0)} injects INTERNET & TelemetryInitializer; pin 1.23.2",
                )
        is_consumer_smoke = rel == "scripts/consumer-smoke/build.gradle.kts"
        if not is_consumer_smoke and rel != "settings.gradle.kts" and ":engine-voice-online" in text:
            if rel != "app/build.gradle.kts":
                fail(
                    rel,
                    "engine_voice_online_must_only_depend_in_app_online_flavor",
                    "only app/build.gradle.kts onlineImplementation may reference :engine-voice-online",
                )
            else:
                for line in text.splitlines():
                    if ":engine-voice-online" in line and "onlineImplementation" not in line:
                        fail(
                            rel,
                            "engine_voice_online_must_use_online_implementation",
                            line.strip(),
                        )
        if not is_consumer_smoke and rel != "settings.gradle.kts" and ":model-download" in text:
            if rel not in ("app/build.gradle.kts", "engine-voice-online/build.gradle.kts"):
                fail(
                    rel,
                    "model_download_must_only_depend_in_online_modules",
                    "only engine-voice-online or app onlineImplementation may reference :model-download",
                )
            elif rel == "app/build.gradle.kts":
                for line in text.splitlines():
                    if ":model-download" in line and "onlineImplementation" not in line:
                        fail(
                            rel,
                            "model_download_must_use_online_implementation",
                            line.strip(),
                        )

    if (
        rel.startswith("app/src/offline/")
        or rel.startswith("duoime-embed/")
        or rel.startswith("duoime-runtime/")
        or rel.startswith("duoime-settings/")
        or rel.startswith("engine-voice-offline/")
        or rel.startswith("engine-handwriting/")
    ) and suffix in {".kt", ".java"}:
        src_text = full.read_text(encoding="utf-8", errors="replace")
        forbidden_refs = [
            "dev.duoime.engine.voice.online",
            "dev.duoime.model.download",
            "ResumableModelDownloader",
            "HandwritingOnlineDownloadCoordinator",
            "VoiceOnlineDownloadCoordinator",
            "OnlineVoiceSettingsContent",
        ]
        # AndroidKeystoreSecretStore is a local AndroidKeyStore AES-GCM utility hosted in
        # :duoime-runtime (zero network deps) and injected strictly by online hosts/flavors;
        # keep it banned in offline flavor and non-runtime library modules.
        if not rel.startswith("duoime-runtime/"):
            forbidden_refs.append("AndroidKeystoreSecretStore")
        for forbidden_ref in forbidden_refs:
            if forbidden_ref in src_text:
                fail(rel, "offline_or_embed_must_not_reference_online_code", forbidden_ref)

    # Enforce manifest privacy and library isolation rules.
    if rel.endswith("AndroidManifest.xml"):
        text = full.read_text(encoding="utf-8", errors="replace")
        if "android.permission.INTERNET" in text and rel != "app/src/online/AndroidManifest.xml":
            fail(rel, "banned_internet_permission", "INTERNET is permitted ONLY in app/src/online/AndroidManifest.xml")
        for forbidden_perm in (
            "android.permission.ACCESS_NETWORK_STATE",
            "android.permission.READ_EXTERNAL_STORAGE",
            "android.permission.WRITE_EXTERNAL_STORAGE",
            "android.permission.READ_MEDIA_IMAGES",
            "android.permission.MANAGE_EXTERNAL_STORAGE",
        ):
            if forbidden_perm in text:
                fail(rel, "banned_manifest_permission", forbidden_perm)
        if "TelemetryInitializer" in text:
            fail(rel, "banned_ort_telemetry_initializer")
        if re.search(r"""android:directBootAware\s*=\s*["']true["']""", text):
            fail(rel, "banned_direct_boot_aware")
        if rel == "app/src/main/AndroidManifest.xml":
            if not re.search(r"""android:allowBackup\s*=\s*["']false["']""", text):
                fail(rel, "missing_allow_backup_false")
            try:
                ns = "{http://schemas.android.com/apk/res/android}"
                root = ET.fromstring(text)
                app_el = root.find("application")
                providers = app_el.findall("provider") if app_el is not None else []
                activities = app_el.findall("activity") if app_el is not None else []
                if not providers:
                    fail(rel, "missing_app_fileprovider")
                for prov in providers:
                    if prov.attrib.get(f"{ns}exported") != "false":
                        fail(
                            rel,
                            "app_manifest_provider_must_not_be_exported",
                            prov.attrib.get(f"{ns}name", "<provider>"),
                        )
                for act_simple_name, rule_prefix in (
                    ("SketchPhotoPickerActivity", "sketch_photo_picker_activity"),
                    ("VoicePermissionActivity", "voice_permission_activity"),
                ):
                    matched = [
                        act for act in activities if act_simple_name in act.attrib.get(f"{ns}name", "")
                    ]
                    if not matched:
                        fail(rel, f"missing_{rule_prefix}")
                    for act in matched:
                        if act.attrib.get(f"{ns}exported") != "false":
                            fail(
                                rel,
                                f"{rule_prefix}_must_not_be_exported",
                                act.attrib.get(f"{ns}name", ""),
                            )
                        if act.attrib.get(f"{ns}noHistory") == "true":
                            fail(
                                rel,
                                f"{rule_prefix}_must_not_set_no_history",
                                act.attrib.get(f"{ns}name", ""),
                            )
            except ET.ParseError as exc:
                fail(rel, "invalid_android_manifest_xml", str(exc))
        if (
            rel.startswith("duoime-embed/")
            or rel.startswith("duoime-runtime/")
            or rel.startswith("duoime-settings/")
            or rel.startswith("engine-rime/")
            or rel.startswith("engine-handwriting/")
            or rel.startswith("engine-voice-offline/")
        ):
            if "<service" in text or "BIND_INPUT_METHOD" in text:
                fail(rel, "library_aar_must_not_declare_ime_service")
            if "<activity" in text:
                fail(rel, "library_aar_must_not_declare_activity")
            if "<uses-permission" in text:
                fail(rel, "library_aar_must_declare_zero_permissions")
            if "<provider" in text:
                fail(rel, "library_aar_must_not_declare_provider")

    if rel == "app/src/main/res/xml/duoime_file_paths.xml":
        try:
            paths_root = ET.fromstring(full.read_text(encoding="utf-8", errors="replace"))
            children = list(paths_root)
            if not children:
                fail(rel, "empty_file_provider_paths")
            for child in children:
                if child.tag != "cache-path":
                    fail(rel, "file_provider_must_only_expose_cache_path", child.tag)
        except ET.ParseError as exc:
            fail(rel, "invalid_file_provider_paths_xml", str(exc))

if violations:
    print("License & dependency policy check FAILED:", file=sys.stderr)
    for item in violations:
        print(item, file=sys.stderr)
    sys.exit(1)

print("License, SPDX, dependency & manifest hygiene check passed (Option A: 100% permissive).")
PY
