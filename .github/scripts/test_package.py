# SPDX-License-Identifier: Apache-2.0
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
import zipfile

SCRIPT = Path(__file__).with_name("package.py")
FEATURE = "nonzero-fill-quote-v1"


class QuoteFloorPackageTest(unittest.TestCase):
    def test_feature_comes_from_staged_engine_only(self):
        for marker in (None, b"0\n", b"1\n"):
            with self.subTest(marker=marker), tempfile.TemporaryDirectory() as tmp:
                directory = Path(tmp)
                for name, payload in (("match-cluster.jar", marker), ("match-common.jar", b"1\n")):
                    with zipfile.ZipFile(directory / name, "w") as jar:
                        if payload is not None:
                            jar.writestr(FEATURE, payload)
                command = [sys.executable, "-I", str(SCRIPT)]
                subprocess.run(command + ["stage", "--dist", tmp, "--out", tmp, "--files",
                               "match-cluster.jar match-common.jar", "--goarch", "all"], check=True)
                subprocess.run(command + ["manifest", "--pkg", tmp, "--arch", "all", "--repo", "match",
                               "--sha", "a" * 40, "--short-sha", "a" * 7, "--ref", "refs/heads/main",
                               "--channel", "edge", "--built-at", "2026-01-01T00:00:00Z", "--run-id", "1",
                               "--no-money-schema"], check=True)
                manifest = json.loads((directory / "files" / "manifest.json").read_text())
                if marker == b"1\n":
                    self.assertEqual([FEATURE], manifest["features"])
                else:
                    self.assertNotIn("features", manifest)


if __name__ == "__main__":
    unittest.main()
