#!/usr/bin/env bash
# SPDX-License-Identifier: BSD-3-Clause
# Copyright (c) 2026 DuoIME Contributors
#
# Live dual-screen verification harness for Window.setHideOverlayWindows(true) and FLAG_SECURE
# fallback behavior against an installed dev.duoime.app instance.
#
# Builds a tiny standalone helper APK under a distinct package/UID (dev.duoime.test.hideoverlay)
# declaring android.permission.HIDE_OVERLAY_WINDOWS, because Android WindowManagerService exempts
# same-UID overlays from HIDE_NON_SYSTEM_OVERLAY_WINDOWS. Never installs over or uninstalls
# dev.duoime.app; uninstalls only dev.duoime.test.hideoverlay on exit.
#
# Usage:
#   bash scripts/verify_hide_overlay_live.sh [-s <adb-serial>] [--display <id>] [--flag-secure] [--password] [--keep-helper]

set -euo pipefail

ADB_SERIAL="${ADB_SERIAL:-}"
TARGET_DISPLAY="0"
FLAG_SECURE="false"
PASSWORD_FIELD="false"
KEEP_HELPER="0"

usage() {
    cat >&2 <<'USAGE'
Usage: verify_hide_overlay_live.sh [-s <adb-serial>] [--display <id>] [--flag-secure] [--password] [--keep-helper]
USAGE
    exit 2
}

while (( $# > 0 )); do
    case "$1" in
        -s|--serial)
            shift
            if (( $# == 0 )); then usage; fi
            ADB_SERIAL="$1"
            ;;
        --display)
            shift
            if (( $# == 0 )); then usage; fi
            TARGET_DISPLAY="$1"
            ;;
        --flag-secure)
            FLAG_SECURE="true"
            ;;
        --password)
            PASSWORD_FIELD="true"
            ;;
        --keep-helper)
            KEEP_HELPER="1"
            ;;
        -h|--help)
            usage
            ;;
        *)
            usage
            ;;
    esac
    shift
done

SDK_DIR="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [[ -z "$SDK_DIR" || ! -d "$SDK_DIR" ]]; then
    echo "ERROR: ANDROID_HOME or ANDROID_SDK_ROOT must point to a valid Android SDK." >&2
    exit 1
fi

find_sdk_tool() {
    local tool_name="$1"
    if [[ -x "$SDK_DIR/build-tools/34.0.0/$tool_name" ]]; then
        printf '%s\n' "$SDK_DIR/build-tools/34.0.0/$tool_name"
        return 0
    fi
    if [[ -d "$SDK_DIR/build-tools" ]]; then
        local found
        found="$(find "$SDK_DIR/build-tools" -maxdepth 2 -type f -name "$tool_name" 2>/dev/null | sort -V | tail -n 1 || true)"
        if [[ -n "$found" && -x "$found" ]]; then
            printf '%s\n' "$found"
            return 0
        fi
    fi
    command -v "$tool_name"
}

ANDROID_JAR=""
for api in 35 34 33 32 31; do
    if [[ -f "$SDK_DIR/platforms/android-${api}/android.jar" ]]; then
        ANDROID_JAR="$SDK_DIR/platforms/android-${api}/android.jar"
        break
    fi
done
if [[ -z "$ANDROID_JAR" ]]; then
    echo "ERROR: android.jar (API 31-35) not found under $SDK_DIR/platforms/." >&2
    exit 1
fi

AAPT2_BIN="$(find_sdk_tool aapt2)"
D8_BIN="$(find_sdk_tool d8)"
ZIPALIGN_BIN="$(find_sdk_tool zipalign)"
APKSIGNER_BIN="$(find_sdk_tool apksigner)"

ADB_CMD=(adb)
if [[ -n "$ADB_SERIAL" ]]; then
    ADB_CMD+=(-s "$ADB_SERIAL")
fi

run_adb() {
    local secs="$1"
    shift
    timeout -k 5 "$secs" "${ADB_CMD[@]}" "$@"
}

HELPER_PKG="dev.duoime.test.hideoverlay"
WORK_DIR="$(mktemp -d)"
INSTALLED="0"

cleanup() {
    if [[ "$INSTALLED" == "1" && "$KEEP_HELPER" != "1" ]]; then
        echo "==> Uninstalling temporary helper package ${HELPER_PKG}..."
        run_adb 15 uninstall "$HELPER_PKG" >/dev/null 2>&1 || true
    fi
    rm -rf "$WORK_DIR"
}
trap cleanup EXIT

mkdir -p "$WORK_DIR/src/dev/duoime/test/hideoverlay" "$WORK_DIR/classes" "$WORK_DIR/dex"

cat > "$WORK_DIR/AndroidManifest.xml" <<'EOF'
<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    package="dev.duoime.test.hideoverlay"
    android:versionCode="1"
    android:versionName="1.0">

    <uses-sdk
        android:minSdkVersion="31"
        android:targetSdkVersion="35" />

    <uses-permission android:name="android.permission.HIDE_OVERLAY_WINDOWS" />

    <application
        android:allowBackup="false"
        android:label="DuoIME HideOverlay Helper">
        <activity
            android:name=".HideOverlayTestActivity"
            android:exported="true"
            android:resizeableActivity="true"
            android:windowSoftInputMode="adjustResize">
            <intent-filter>
                <action android:name="android.intent.action.MAIN" />
                <category android:name="android.intent.category.LAUNCHER" />
            </intent-filter>
        </activity>
    </application>
</manifest>
EOF

cat > "$WORK_DIR/src/dev/duoime/test/hideoverlay/HideOverlayTestActivity.java" <<'EOF'
package dev.duoime.test.hideoverlay;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

public final class HideOverlayTestActivity extends Activity {
    private final Handler handler = new Handler(Looper.getMainLooper());
    private TextView statusView;
    private EditText editText;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#182030"));
        root.setPadding(48, 80, 48, 48);

        statusView = new TextView(this);
        statusView.setTextColor(Color.WHITE);
        statusView.setTextSize(16f);
        root.addView(statusView);

        editText = new EditText(this);
        editText.setTextColor(Color.WHITE);
        editText.setHintTextColor(Color.LTGRAY);
        editText.setBackgroundColor(Color.parseColor("#2A364F"));
        editText.setPadding(24, 24, 24, 24);
        editText.setHint("Focus field to verify DuoIME overlay fallback");
        root.addView(editText);

        setContentView(root);
        applyConfig(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        applyConfig(intent);
    }

    private void applyConfig(Intent intent) {
        handler.removeCallbacksAndMessages(null);
        boolean hideOverlay = intent == null || intent.getBooleanExtra("hide_overlay", true);
        boolean flagSecure = intent != null && intent.getBooleanExtra("flag_secure", false);
        boolean password = intent != null && intent.getBooleanExtra("password", false);
        boolean granted = checkSelfPermission("android.permission.HIDE_OVERLAY_WINDOWS")
                == PackageManager.PERMISSION_GRANTED;

        if (flagSecure) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }
        if (Build.VERSION.SDK_INT >= 31) {
            getWindow().setHideOverlayWindows(hideOverlay);
        }
        editText.setInputType(password
                ? (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD)
                : InputType.TYPE_CLASS_TEXT);

        int displayId = getDisplay() != null ? getDisplay().getDisplayId() : -1;
        statusView.setText("Display=" + displayId
                + " permGranted=" + granted
                + " hideOverlay=" + hideOverlay
                + " flagSecure=" + flagSecure
                + " password=" + password);

        handler.postDelayed(() -> {
            editText.requestFocus();
            InputMethodManager imm = getSystemService(InputMethodManager.class);
            if (imm != null) {
                imm.showSoftInput(editText, InputMethodManager.SHOW_IMPLICIT);
            }
        }, 350L);
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }
}
EOF

echo "==> Compiling standalone cross-UID helper APK (${HELPER_PKG})..."
javac -source 17 -target 17 -cp "$ANDROID_JAR" -d "$WORK_DIR/classes" \
    "$WORK_DIR/src/dev/duoime/test/hideoverlay/HideOverlayTestActivity.java"
"$D8_BIN" --min-api 31 --lib "$ANDROID_JAR" --output "$WORK_DIR/dex" \
    "$WORK_DIR"/classes/dev/duoime/test/hideoverlay/*.class
"$AAPT2_BIN" link -I "$ANDROID_JAR" --manifest "$WORK_DIR/AndroidManifest.xml" -o "$WORK_DIR/unaligned.apk"
(cd "$WORK_DIR/dex" && zip -q -j "$WORK_DIR/unaligned.apk" classes.dex)
"$ZIPALIGN_BIN" -f 4 "$WORK_DIR/unaligned.apk" "$WORK_DIR/aligned.apk"

KS_PASS="$(python3 -c 'import secrets; print(secrets.token_hex(16))')"
keytool -genkeypair -storetype PKCS12 \
    -keystore "$WORK_DIR/helper.p12" -storepass "$KS_PASS" -keypass "$KS_PASS" \
    -alias helper -keyalg RSA -keysize 2048 -validity 1 \
    -dname "CN=DuoIME HideOverlay Helper" >/dev/null 2>&1
"$APKSIGNER_BIN" sign --ks "$WORK_DIR/helper.p12" --ks-pass "pass:${KS_PASS}" --key-pass "pass:${KS_PASS}" \
    --out "$WORK_DIR/helper.apk" "$WORK_DIR/aligned.apk"

echo "==> Installing helper APK (leaving dev.duoime.app untouched)..."
run_adb 30 install -r "$WORK_DIR/helper.apk"
INSTALLED="1"

echo "==> Launching HideOverlayTestActivity on display ${TARGET_DISPLAY} (hide_overlay=true, flag_secure=${FLAG_SECURE}, password=${PASSWORD_FIELD})..."
run_adb 15 shell am start -W --display "$TARGET_DISPLAY" \
    -n "${HELPER_PKG}/.HideOverlayTestActivity" \
    --ez hide_overlay true \
    --ez flag_secure "$FLAG_SECURE" \
    --ez password "$PASSWORD_FIELD"

echo "==> Waiting 2s for DuoIME overlay show + TrustedPresentation fallback window..."
python3 -c 'import time; time.sleep(2.0)'

echo "==> WindowManager inspection (InputMethod vs dev.duoime.app overlay vs HideOverlayTestActivity):"
run_adb 15 shell "dumpsys window windows" | awk '/Window #/{p=0} /dev\.duoime\.app|HideOverlayTestActivity|InputMethod/{p=1} p' \
    | grep -E 'Window #|mDisplayId=|ty=|pfl=|mViewVisibility=|mPolicyVisibility=|mForceHide|Frames:|mTouchableInsets|Surface:|isOnScreen=|isVisible=' || true
