#!/usr/bin/env bash
# SPDX-License-Identifier: BSD-3-Clause
# Copyright (c) 2026 DuoIME Contributors
#
# Downloads and SHA-256 verifies the pinned Apache-2.0 PP-OCRv5 handwriting
# recognition model (inference.onnx) and dictionary (ppocrv5_dict.txt) into an
# external cache directory (NEVER inside the git repository).
#
# Usage:
#   bash scripts/fetch_handwriting_model.sh \
#     [--tag <model-tag>] [--output-dir <dir>]

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
MODEL_ENV="${REPO_ROOT}/native/handwriting/model.env"

MODEL_TAG=""
MODEL_LICENSE="Apache-2.0"
MODEL_ONNX_REPO=""
MODEL_ONNX_COMMIT=""
MODEL_ONNX_FILE="inference.onnx"
MODEL_ONNX_URL=""
MODEL_ONNX_SHA256=""
MODEL_DICT_REPO=""
MODEL_DICT_COMMIT=""
MODEL_DICT_FILE="ppocrv5_dict.txt"
MODEL_DICT_URL=""
MODEL_DICT_SHA256=""

if [[ -f "$MODEL_ENV" ]]; then
    # shellcheck source=../native/handwriting/model.env disable=SC1091
    source "$MODEL_ENV"
fi

TAG="$MODEL_TAG"
ONNX_URL="$MODEL_ONNX_URL"
ONNX_SHA256="$MODEL_ONNX_SHA256"
DICT_URL="$MODEL_DICT_URL"
DICT_SHA256="$MODEL_DICT_SHA256"
OUTPUT_DIR=""

usage() {
    cat <<EOF >&2
Usage: $0 [--tag <tag>] [--onnx-url <url>] [--onnx-sha256 <hex>] [--dict-url <url>] [--dict-sha256 <hex>] [--output-dir <dir>]
Defaults are read from native/handwriting/model.env when present.
EOF
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --tag)
            TAG="${2:?missing value for --tag}"
            shift 2
            ;;
        --onnx-url)
            ONNX_URL="${2:?missing value for --onnx-url}"
            shift 2
            ;;
        --onnx-sha256)
            ONNX_SHA256="${2:?missing value for --onnx-sha256}"
            shift 2
            ;;
        --dict-url)
            DICT_URL="${2:?missing value for --dict-url}"
            shift 2
            ;;
        --dict-sha256)
            DICT_SHA256="${2:?missing value for --dict-sha256}"
            shift 2
            ;;
        --output-dir)
            OUTPUT_DIR="${2:?missing value for --output-dir}"
            shift 2
            ;;
        -h|--help)
            usage
            exit 0
            ;;
        *)
            echo "ERROR: unknown argument: $1" >&2
            usage
            exit 2
            ;;
    esac
done

if [[ -z "$TAG" || -z "$ONNX_URL" || -z "$ONNX_SHA256" || -z "$DICT_URL" || -z "$DICT_SHA256" ]]; then
    echo "ERROR: tag, onnx/dict URLs, and SHA-256 checksums are required (see native/handwriting/model.env)." >&2
    exit 1
fi

if [[ -z "$OUTPUT_DIR" ]]; then
    CACHE_BASE="${XDG_CACHE_HOME:-${HOME}/.cache}"
    OUTPUT_DIR="${CACHE_BASE}/duoime/handwriting-model/${TAG}"
fi

mkdir -p "$OUTPUT_DIR"
OUTPUT_DIR="$(cd "$OUTPUT_DIR" && pwd)"

case "$OUTPUT_DIR" in
    "${REPO_ROOT}"|"${REPO_ROOT}"/*)
        echo "ERROR: --output-dir must be outside the git repository (${REPO_ROOT})." >&2
        exit 1
        ;;
esac

ONNX_TARGET="${OUTPUT_DIR}/${MODEL_ONNX_FILE}"
DICT_TARGET="${OUTPUT_DIR}/${MODEL_DICT_FILE}"
MANIFEST_TARGET="${OUTPUT_DIR}/manifest.json"
STAMP_KEY="${ONNX_SHA256:0:16}-${DICT_SHA256:0:16}"
STAMP_FILE="${OUTPUT_DIR}/.verified-${STAMP_KEY}"

if [[ -f "$ONNX_TARGET" && -f "$DICT_TARGET" && -f "$MANIFEST_TARGET" && -f "$STAMP_FILE" ]] && grep -Fq '"schemaVersion"' "$MANIFEST_TARGET"; then
    echo "Verified handwriting model already present at ${OUTPUT_DIR}"
    exit 0
fi

if ! command -v curl >/dev/null 2>&1; then
    echo "ERROR: curl is required to fetch handwriting model artifacts." >&2
    exit 1
fi

TMP_DIR="$(mktemp -d)"
cleanup() {
    rm -rf "$TMP_DIR"
}
trap cleanup EXIT

ONNX_TMP="${TMP_DIR}/${MODEL_ONNX_FILE}"
DICT_TMP="${TMP_DIR}/${MODEL_DICT_FILE}"

echo "==> Fetching ${ONNX_URL}..."
curl -fsSL --retry 3 --retry-delay 2 -o "$ONNX_TMP" "$ONNX_URL"
echo "==> Verifying ${MODEL_ONNX_FILE} SHA-256 (${ONNX_SHA256})..."
echo "${ONNX_SHA256}  ${ONNX_TMP}" | sha256sum -c -

echo "==> Fetching ${DICT_URL}..."
curl -fsSL --retry 3 --retry-delay 2 -o "$DICT_TMP" "$DICT_URL"
echo "==> Verifying ${MODEL_DICT_FILE} SHA-256 (${DICT_SHA256})..."
echo "${DICT_SHA256}  ${DICT_TMP}" | sha256sum -c -

DICT_LINES="$(wc -l < "$DICT_TMP" | tr -d '[:space:]')"
if (( DICT_LINES < 100 )); then
    echo "ERROR: dictionary file has unexpectedly few lines (${DICT_LINES})" >&2
    exit 1
fi
ONNX_BYTES="$(wc -c < "$ONNX_TMP" | tr -d '[:space:]')"

MANIFEST_TMP="${TMP_DIR}/manifest.json"
python3 - "$MANIFEST_TMP" \
    "$TAG" \
    "$MODEL_LICENSE" \
    "$MODEL_ONNX_REPO" \
    "$MODEL_ONNX_COMMIT" \
    "$MODEL_ONNX_FILE" \
    "$ONNX_SHA256" \
    "$ONNX_BYTES" \
    "$MODEL_DICT_REPO" \
    "$MODEL_DICT_COMMIT" \
    "$MODEL_DICT_FILE" \
    "$DICT_SHA256" \
    "$DICT_LINES" <<'PY'
import json
import sys

(
    out_path,
    tag,
    license_id,
    onnx_repo,
    onnx_commit,
    onnx_file,
    onnx_sha256,
    onnx_bytes,
    dict_repo,
    dict_commit,
    dict_file,
    dict_sha256,
    dict_lines,
) = sys.argv[1:14]

payload = {
    "schemaVersion": 1,
    "modelId": "ppocrv5-mobile-rec",
    "version": "ed152b8",
    "capability": "HANDWRITING",
    "adapterId": "ppocrv5-ctc-v1",
    "displayName": "PP-OCRv5 Mobile",
    "licenseId": license_id,
    "sha256": onnx_sha256,
    "modelSizeBytes": int(onnx_bytes),
    "installedAtEpochMs": 0,
    "handwritingParams": {
        "inputHeight": 48,
        "blankIndex": 0,
        "postSoftmax": True,
        "dictLineCount": int(dict_lines),
    },
    "tag": tag,
    "license": license_id,
    "onnx": {
        "repo": onnx_repo,
        "commit": onnx_commit,
        "file": onnx_file,
        "sha256": onnx_sha256,
    },
    "dict": {
        "repo": dict_repo,
        "commit": dict_commit,
        "file": dict_file,
        "sha256": dict_sha256,
        "lines": int(dict_lines),
    },
}
with open(out_path, "w", encoding="utf-8") as fh:
    json.dump(payload, fh, indent=2, sort_keys=True)
    fh.write("\n")
PY

cp -f "$ONNX_TMP" "$ONNX_TARGET"
cp -f "$DICT_TMP" "$DICT_TARGET"
cp -f "$MANIFEST_TMP" "$MANIFEST_TARGET"

rm -f "${OUTPUT_DIR}/.verified-"*
printf '%s\n%s\n' "$ONNX_SHA256" "$DICT_SHA256" > "$STAMP_FILE"
echo "==> Verified handwriting model ready at ${OUTPUT_DIR} (${DICT_LINES} dict entries)"
