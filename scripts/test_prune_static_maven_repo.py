#!/usr/bin/env python3
# SPDX-License-Identifier: BSD-3-Clause
# Copyright (c) 2026 DuoIME Contributors
"""Self-tests for prune_static_maven_repo.py."""

from __future__ import annotations

import hashlib
from pathlib import Path
import tempfile
import unittest
import xml.etree.ElementTree as ET

from prune_static_maven_repo import CHECKSUM_ALGS, parse_semver, prune_repo


class PruneStaticMavenRepoTest(unittest.TestCase):
    def test_semver_ordering_handles_numeric_components_and_prereleases(self) -> None:
        versions = ["0.10.0", "0.2.0", "0.9.0", "0.2.0-rc.2", "0.2.0-rc.10", "1.0.0"]
        ordered = sorted(versions, key=lambda v: parse_semver(v) or ())
        self.assertEqual(
            ordered,
            ["0.2.0-rc.2", "0.2.0-rc.10", "0.2.0", "0.9.0", "0.10.0", "1.0.0"],
        )

    def test_prune_keeps_newest_20_and_regenerates_metadata_and_checksums(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            repo_dir = Path(tmp)
            artifact_dir = repo_dir / "dev" / "duoime" / "engine-lite"
            versions = [f"0.{minor}.0" for minor in range(1, 26)]
            for ver in versions:
                vdir = artifact_dir / ver
                vdir.mkdir(parents=True, exist_ok=True)
                (vdir / f"engine-lite-{ver}.jar").write_bytes(b"jar-bytes")

            retained = prune_repo(repo_dir=repo_dir, keep=20)
            kept = retained["engine-lite"]
            expected = [f"0.{minor}.0" for minor in range(6, 26)]
            self.assertEqual(kept, expected)

            for removed in [f"0.{minor}.0" for minor in range(1, 6)]:
                self.assertFalse((artifact_dir / removed).exists())
            for kept_ver in expected:
                self.assertTrue((artifact_dir / kept_ver).is_dir())

            meta_path = artifact_dir / "maven-metadata.xml"
            self.assertTrue(meta_path.is_file())
            root = ET.fromstring(meta_path.read_text(encoding="utf-8"))
            self.assertEqual(root.findtext("./groupId"), "dev.duoime")
            self.assertEqual(root.findtext("./artifactId"), "engine-lite")
            self.assertEqual(root.findtext("./versioning/latest"), "0.25.0")
            self.assertEqual(root.findtext("./versioning/release"), "0.25.0")
            xml_versions = [node.text for node in root.findall("./versioning/versions/version")]
            self.assertEqual(xml_versions, expected)

            raw_meta = meta_path.read_bytes()
            for alg in CHECKSUM_ALGS:
                digest = (artifact_dir / f"maven-metadata.xml.{alg}").read_text(encoding="utf-8")
                self.assertEqual(digest, hashlib.new(alg, raw_meta).hexdigest())

            self.assertTrue((repo_dir / ".nojekyll").is_file())
            index_html = (repo_dir / "index.html").read_text(encoding="utf-8")
            self.assertIn("dev.duoime:engine-lite:0.25.0", index_html)
            self.assertIn('includeGroup("dev.duoime")', index_html)


if __name__ == "__main__":
    unittest.main()
