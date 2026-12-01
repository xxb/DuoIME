#!/usr/bin/env python3
# SPDX-License-Identifier: BSD-3-Clause
# Copyright (c) 2026 DuoIME Contributors
"""Prune a static Maven repository directory and regenerate metadata/indexes."""

from __future__ import annotations

import argparse
from datetime import datetime, timezone
import hashlib
import html
from pathlib import Path
import re
import shutil
import xml.etree.ElementTree as ET

SEMVER_RE = re.compile(r"^(\d+)\.(\d+)\.(\d+)(?:-([0-9A-Za-z.-]+))?$")
CHECKSUM_ALGS = ("md5", "sha1", "sha256", "sha512")


def parse_semver(version: str) -> tuple[int, int, int, int, tuple[tuple[int, int | str], ...]] | None:
    """Return a SemVer comparison key, or None if not a valid SemVer directory."""
    match = SEMVER_RE.match(version)
    if not match:
        return None
    major, minor, patch = int(match.group(1)), int(match.group(2)), int(match.group(3))
    pre = match.group(4)
    if pre is None:
        return (major, minor, patch, 1, ())
    pre_parts: list[tuple[int, int | str]] = []
    for token in pre.split("."):
        if token.isdigit():
            pre_parts.append((0, int(token)))
        else:
            pre_parts.append((1, token))
    return (major, minor, patch, 0, tuple(pre_parts))


def is_final_version(version: str) -> bool:
    """Return True for stable X.Y.Z versions without prerelease suffixes."""
    match = SEMVER_RE.match(version)
    return bool(match and match.group(4) is None)


def write_checksums(target: Path, payload: bytes) -> None:
    """Write .md5, .sha1, .sha256, and .sha512 sidecar digests for target."""
    for alg in CHECKSUM_ALGS:
        digest = hashlib.new(alg, payload).hexdigest()
        target.with_name(f"{target.name}.{alg}").write_text(digest, encoding="utf-8")


def build_maven_metadata_xml(
    group_id: str,
    artifact_id: str,
    versions_asc: list[str],
    last_updated: str,
) -> bytes:
    """Render Maven 2 repository metadata XML for an artifact directory."""
    latest = versions_asc[-1]
    final_versions = [ver for ver in versions_asc if is_final_version(ver)]
    release = final_versions[-1] if final_versions else ""

    lines = [
        '<?xml version="1.0" encoding="UTF-8"?>',
        "<metadata>",
        f"  <groupId>{html.escape(group_id)}</groupId>",
        f"  <artifactId>{html.escape(artifact_id)}</artifactId>",
        "  <versioning>",
        f"    <latest>{html.escape(latest)}</latest>",
    ]
    if release:
        lines.append(f"    <release>{html.escape(release)}</release>")
    lines.append("    <versions>")
    for version in versions_asc:
        lines.append(f"      <version>{html.escape(version)}</version>")
    lines.extend(
        [
            "    </versions>",
            f"    <lastUpdated>{html.escape(last_updated)}</lastUpdated>",
            "  </versioning>",
            "</metadata>",
            "",
        ]
    )
    return "\n".join(lines).encode("utf-8")


def render_index_html(artifacts: dict[str, list[str]], base_url: str) -> str:
    """Render a minimal static HTML index listing retained dev.duoime versions."""
    items_html = []
    for artifact_id in sorted(artifacts):
        versions_desc = list(reversed(artifacts[artifact_id]))
        latest = versions_desc[0] if versions_desc else "none"
        badge_list = ", ".join(html.escape(v) for v in versions_desc)
        items_html.append(
            f"      <li><code>dev.duoime:{html.escape(artifact_id)}:{html.escape(latest)}</code> "
            f"(versions: {badge_list})</li>"
        )

    artifact_section = (
        "\n".join(items_html)
        if items_html
        else "      <li>No artifacts published yet.</li>"
    )
    escaped_url = html.escape(base_url.rstrip("/"))
    return f"""<!DOCTYPE html>
<html lang="en">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1" />
  <title>DuoIME Static Maven Repository</title>
  <style>
    body {{ font-family: system-ui, sans-serif; max-width: 780px; margin: 2rem auto; padding: 0 1rem; line-height: 1.5; }}
    pre {{ background: #f4f4f6; padding: 0.9rem; overflow-x: auto; border-radius: 6px; }}
  </style>
</head>
<body>
  <h1>DuoIME Static Maven Repository</h1>
  <p>Unauthenticated static Maven mirror for <code>dev.duoime</code> libraries (BSD-3-Clause).</p>
  <h2>Artifacts</h2>
  <ul>
{artifact_section}
  </ul>
  <h2>Gradle Usage</h2>
  <pre><code>maven {{
    url = uri("{escaped_url}")
    content {{
        includeGroup("dev.duoime")
    }}
}}</code></pre>
</body>
</html>
"""


def prune_repo(
    repo_dir: Path,
    keep: int = 20,
    group_id: str = "dev.duoime",
    base_url: str = "https://xxb.github.io/duoime-maven",
) -> dict[str, list[str]]:
    """Prune version directories beyond `keep` and regenerate metadata/index."""
    if keep < 1:
        raise ValueError(f"--keep must be >= 1, got {keep}")

    group_path = repo_dir / Path(*group_id.split("."))
    retained: dict[str, list[str]] = {}

    if group_path.is_dir():
        for artifact_dir in sorted(p for p in group_path.iterdir() if p.is_dir()):
            versioned: list[tuple[tuple, Path]] = []
            for entry in artifact_dir.iterdir():
                if not entry.is_dir():
                    continue
                key = parse_semver(entry.name)
                if key is not None:
                    versioned.append((key, entry))

            versioned.sort(key=lambda item: item[0])
            if not versioned:
                continue

            to_remove = versioned[:-keep] if len(versioned) > keep else []
            to_keep = versioned[-keep:]
            for _, old_dir in to_remove:
                shutil.rmtree(old_dir)

            kept_versions = [path.name for _, path in to_keep]
            retained[artifact_dir.name] = kept_versions

            last_updated = datetime.now(timezone.utc).strftime("%Y%m%d%H%M%S")
            metadata_bytes = build_maven_metadata_xml(
                group_id=group_id,
                artifact_id=artifact_dir.name,
                versions_asc=kept_versions,
                last_updated=last_updated,
            )
            metadata_path = artifact_dir / "maven-metadata.xml"
            metadata_path.write_bytes(metadata_bytes)
            write_checksums(metadata_path, metadata_bytes)
            # Validate generated XML before finishing.
            ET.fromstring(metadata_bytes.decode("utf-8"))

    repo_dir.mkdir(parents=True, exist_ok=True)
    (repo_dir / ".nojekyll").write_text("", encoding="utf-8")
    (repo_dir / "index.html").write_text(
        render_index_html(retained, base_url=base_url),
        encoding="utf-8",
    )
    return retained


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo-dir", required=True, type=Path, help="Path to static Maven root")
    parser.add_argument("--keep", type=int, default=20, help="Newest versions to retain per artifact")
    parser.add_argument("--group-id", default="dev.duoime", help="Maven groupId to prune")
    parser.add_argument(
        "--base-url",
        default="https://xxb.github.io/duoime-maven",
        help="Public repository base URL rendered in index.html",
    )
    args = parser.parse_args()
    retained = prune_repo(
        repo_dir=args.repo_dir,
        keep=args.keep,
        group_id=args.group_id,
        base_url=args.base_url,
    )
    for artifact_id, versions in sorted(retained.items()):
        print(f"{args.group_id}:{artifact_id} -> kept {len(versions)} version(s): {', '.join(versions)}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
