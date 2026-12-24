#!/usr/bin/env bash
# SPDX-License-Identifier: BSD-3-Clause
# Copyright (c) 2026 DuoIME Contributors
#
# Dispatches an optional downstream GitHub Actions workflow_dispatch event
# notifying consumers that a DuoIME SDK release is available on Maven.
#
# Environment variables:
#   DOWNSTREAM_SYNC_REPO     Comma- or whitespace-separated target GitHub repositories in owner/name format (required to dispatch)
#   DOWNSTREAM_SYNC_TOKEN    GitHub token with Actions write permission on target repos (required to dispatch)
#   DOWNSTREAM_SYNC_WORKFLOW Target workflow filename or ID (default: sync-duoime.yml)
#   DOWNSTREAM_SYNC_REF      Git ref on target repos (default: main)
#   VERSION_NAME             Optional DuoIME SemVer input passed as inputs.target_version
#   IS_PRERELEASE            Set to "true" to skip dispatching prereleases (default: false)
#   DOWNSTREAM_SYNC_STRICT   Set to "1" to fail non-zero on missing config or HTTP failure (default: 0)

set -euo pipefail

IS_PRERELEASE="${IS_PRERELEASE:-false}"
STRICT="${DOWNSTREAM_SYNC_STRICT:-0}"
RAW_REPOS="${DOWNSTREAM_SYNC_REPO:-}"
SYNC_TOKEN="${DOWNSTREAM_SYNC_TOKEN:-}"
WORKFLOW_FILE="${DOWNSTREAM_SYNC_WORKFLOW:-sync-duoime.yml}"
TARGET_REF="${DOWNSTREAM_SYNC_REF:-main}"
TARGET_VERSION="${VERSION_NAME:-}"

if [[ "$IS_PRERELEASE" == "true" ]]; then
    echo "Prerelease build; skipping downstream SDK sync dispatch."
    exit 0
fi

REPO_LIST=()
while IFS= read -r token; do
    if [[ -n "$token" ]]; then
        REPO_LIST+=("$token")
    fi
done < <(printf '%s\n' "$RAW_REPOS" | tr ', \t\r' '\n')

if [[ "${#REPO_LIST[@]}" -eq 0 || -z "$SYNC_TOKEN" ]]; then
    if [[ "$STRICT" == "1" ]]; then
        echo "::error::DOWNSTREAM_SYNC_REPO and DOWNSTREAM_SYNC_TOKEN must both be configured." >&2
        exit 1
    fi
    echo "::notice::DOWNSTREAM_SYNC_REPO or DOWNSTREAM_SYNC_TOKEN is not configured; skipping immediate downstream SDK sync dispatch."
    exit 0
fi

RESP_FILE="$(mktemp "${TMPDIR:-/tmp}/duoime-downstream-dispatch.XXXXXX")"
cleanup() {
    rm -f "$RESP_FILE"
}
trap cleanup EXIT

PAYLOAD="$(
    python3 -c 'import json, sys; print(json.dumps({"ref": sys.argv[1], "inputs": {"target_version": sys.argv[2]}}))' \
        "$TARGET_REF" \
        "$TARGET_VERSION"
)"

FAIL_COUNT=0
for repo in "${REPO_LIST[@]}"; do
    if [[ ! "$repo" =~ ^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$ ]]; then
        FAIL_COUNT=$((FAIL_COUNT + 1))
        if [[ "$STRICT" == "1" ]]; then
            echo "::error::Invalid downstream repository entry '${repo}' (expected owner/name)." >&2
        else
            echo "::warning::Invalid downstream repository entry '${repo}' (expected owner/name); continuing."
        fi
        continue
    fi

    : > "$RESP_FILE"
    API_URL="https://api.github.com/repos/${repo}/actions/workflows/${WORKFLOW_FILE}/dispatches"
    HTTP_CODE="$(
        curl --connect-timeout 15 --max-time 30 -sS \
            -o "$RESP_FILE" \
            -w '%{http_code}' \
            -X POST \
            -H "Accept: application/vnd.github+json" \
            -H "Authorization: Bearer ${SYNC_TOKEN}" \
            -H "X-GitHub-Api-Version: 2022-11-28" \
            "$API_URL" \
            -d "$PAYLOAD" || echo "000"
    )"

    if [[ "$HTTP_CODE" == "204" ]]; then
        echo "Dispatched ${repo} workflow ${WORKFLOW_FILE} (${TARGET_REF}) with target_version='${TARGET_VERSION:-<latest>}'."
        continue
    fi

    API_MSG="$(
        python3 - "$RESP_FILE" <<'PY'
import json
import sys

try:
    with open(sys.argv[1], "r", encoding="utf-8", errors="replace") as fh:
        data = json.load(fh)
    msg = str(data.get("message", "")).replace("\n", " ").strip()
    print(msg[:200] if msg else "no message")
except Exception:
    print("unreadable response")
PY
    )"

    FAIL_COUNT=$((FAIL_COUNT + 1))
    if [[ "$STRICT" == "1" ]]; then
        echo "::error::Downstream sync dispatch to ${repo}/${WORKFLOW_FILE} failed (HTTP ${HTTP_CODE}): ${API_MSG}" >&2
    else
        echo "::warning::Downstream sync dispatch to ${repo}/${WORKFLOW_FILE} returned HTTP ${HTTP_CODE} (${API_MSG}); release itself succeeded."
    fi
done

if [[ "$STRICT" == "1" && "$FAIL_COUNT" -gt 0 ]]; then
    exit 1
fi
