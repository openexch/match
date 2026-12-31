# SPDX-License-Identifier: Apache-2.0
"""package.py manifest: contract 2 from the jar's statement and interfaces.json, and its refusals."""
import hashlib
import json
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest
import zipfile

SCRIPT = Path(__file__).with_name("package.py")
REPO_INTERFACES = Path(__file__).resolve().parents[2] / "interfaces.json"

PROVIDES = {"order-wire": 15, "me-journal": 3, "nonzero-fill-quote": 1, "market-worst-price-bound": 1,
            "client-session-limit": 1}
SETTINGS = ["MATCH_MAX_CLIENT_SESSIONS", "ME_AUTH_CREDENTIAL", "ME_AUTH_KEYS"]
REQUIRES = {"aeron-protocol": [1, 1], "order-wire": [15, 15]}
MODULE = "io/aeron/cluster/"
OFFICIAL = {MODULE + "ConsensusModuleAgent.class": b"official agent", MODULE + "Election.class": b"official election"}
COPY = {MODULE + "ConsensusModuleAgent.class": b"copy agent", MODULE + "Election.class": b"copy election"}
MEMBER_AERON = "# test\n" + "".join(f"{n} {hashlib.sha256(content).hexdigest()} {name}\n"
                                    for n, aeron in ((1, OFFICIAL), (2, COPY)) for name, content in aeron.items())


class ManifestTest(unittest.TestCase):
    def manifest(self, provides=None, settings=None, requires=None, interfaces=None, extra=(), aeron=OFFICIAL):
        """Stage two jars and write the manifest; returns (exit code, stderr, manifest or None)."""
        with tempfile.TemporaryDirectory() as tmp:
            d = Path(tmp)
            # package.py reads the class sums beside it: here those of the two made-up Aerons
            script = d / "scripts" / "package.py"
            script.parent.mkdir()
            shutil.copyfile(SCRIPT, script)
            (script.parent / "member-aeron.sha256").write_text(MEMBER_AERON)
            with zipfile.ZipFile(d / "match-cluster.jar", "w") as z:
                for name, content in aeron.items():
                    z.writestr(name, content)
            (d / "match-common.jar").write_bytes(b"match-common.jar")
            describe = d / "describe.json"
            describe.write_text(json.dumps({"provides": PROVIDES if provides is None else provides,
                                            "settings": SETTINGS if settings is None else settings}))
            if interfaces is None:
                interfaces = d / "interfaces.json"
                interfaces.write_text(json.dumps({"requires": REQUIRES if requires is None else requires}))
            command = [sys.executable, "-I", str(script)]
            subprocess.run(command + ["stage", "--dist", tmp, "--out", tmp, "--files",
                                      "match-cluster.jar match-common.jar", "--goarch", "all"],
                           check=True, capture_output=True)
            r = subprocess.run(command + ["manifest", "--pkg", tmp, "--arch", "all", "--repo", "match",
                                          "--sha", "a" * 40, "--short-sha", "a" * 7, "--ref", "refs/heads/main",
                                          "--channel", "edge", "--built-at", "2026-01-01T00:00:00Z", "--run-id", "1",
                                          "--describe", str(describe), "--interfaces", str(interfaces)]
                               + list(extra), capture_output=True, text=True)
            path = d / "files" / "manifest.json"
            return r.returncode, r.stderr, json.loads(path.read_text()) if path.exists() else None

    def refused(self, needle, **kw):
        code, err, m = self.manifest(**kw)
        self.assertNotEqual(0, code)
        self.assertIsNone(m)
        self.assertIn(needle, err)

    def test_manifest_is_contract_2(self):
        code, err, m = self.manifest(settings=list(reversed(SETTINGS)))
        self.assertEqual(0, code, err)
        self.assertEqual(["contract", "repo", "sha", "shortSha", "ref", "tag", "channel", "version", "builtAt",
                          "runId", "provides", "requires", "settings", "artifacts"], list(m))
        self.assertEqual(2, m["contract"])
        self.assertEqual(PROVIDES, m["provides"])
        self.assertEqual(REQUIRES, m["requires"])
        self.assertEqual(SETTINGS, m["settings"], "sorted")
        self.assertEqual(["match-cluster.jar-linux-all", "match-common.jar-linux-all"],
                         [e["name"] for e in m["artifacts"]])

    def test_a_short_sha_is_exactly_the_first_seven_characters(self):
        for short in ("a" * 6, "a" * 8, "a" * 12, "a" * 40, "b" * 7, "A" * 7, ""):
            self.refused("is not the first 7 characters", extra=("--short-sha", short))

    def test_the_repository_interfaces_json_is_accepted(self):
        code, err, m = self.manifest(interfaces=REPO_INTERFACES)
        self.assertEqual(0, code, err)
        self.assertEqual(json.loads(REPO_INTERFACES.read_text())["requires"], m["requires"])

    def test_unknown_interface_names_are_refused(self):
        self.refused("provides names an unknown interface 'order-wires'", provides={"order-wires": 15})
        self.refused("requires names an unknown interface 'aeron'", requires={"aeron": [1, 1]})
        self.refused("provides names an unknown interface 'nonzero-fill-quote-v1'",
                     provides={"nonzero-fill-quote-v1": 1})

    def test_a_range_with_min_above_max_is_refused(self):
        self.refused("requires order-wire has min 15 above max 14", requires={"order-wire": [15, 14]})

    def test_malformed_versions_and_ranges_are_refused(self):
        self.refused("provides order-wire must be a positive integer", provides={"order-wire": 0})
        self.refused("provides order-wire must be a positive integer", provides={"order-wire": True})
        self.refused("provides order-wire must be a positive integer", provides={"order-wire": "15"})
        self.refused("requires order-wire must be [min, max]", requires={"order-wire": [15]})
        self.refused("requires order-wire must be [min, max]", requires={"order-wire": [15, 15, 15]})
        self.refused("requires order-wire must be [min, max]", requires={"order-wire": 15})
        self.refused("provides must be a non-empty object", provides={})

    def test_settings_must_be_unique_env_names(self):
        self.refused("settings lists a name twice", settings=["ME_AUTH_KEYS", "ME_AUTH_KEYS"])
        self.refused("settings must be a list of environment variable names", settings=["match.auth.keys"])

    def test_the_money_schema_sha_rides_only_with_money_wire(self):
        sha = "b" * 64
        self.refused("neither provides nor requires money-wire", extra=("--money-sha256", sha))
        requires = dict(REQUIRES, **{"money-wire": [12, 12]})
        self.refused("money-wire needs --money-sha256", requires=requires)
        code, err, m = self.manifest(requires=requires, extra=("--money-sha256", sha))
        self.assertEqual(0, code, err)
        self.assertEqual(sha, m["moneySchemaSha256"])
        self.assertEqual("moneySchemaSha256", list(m)[list(m).index("requires") + 1])

    def test_the_retired_fields_are_gone(self):
        code, err, m = self.manifest()
        self.assertEqual(0, code, err)
        for field in ("features", "moneySchemaVersion", "moneySchemaRef", "moneySchemaSha256"):
            self.assertNotIn(field, m)

    def test_the_number_and_the_aeron_of_the_member_agree(self):
        def provides(number):
            return dict(PROVIDES, **({} if number is None else {"cluster-consensus": number}))
        both = dict(OFFICIAL, **{MODULE + "Election.class": b"copy election"})
        for name, aeron, number, needle in (
                ("the copy without the number", COPY, None, "does not carry the Aeron of cluster-consensus 1"),
                ("the copy with 1", COPY, 1, "does not carry the Aeron of cluster-consensus 1"),
                ("official Aeron with 2", OFFICIAL, 2, "does not carry the Aeron of cluster-consensus 2"),
                ("a mixture with 2", both, 2, "does not carry the Aeron of cluster-consensus 2"),
                ("a mixture without the number", both, None, "does not carry the Aeron of cluster-consensus 1"),
                ("no Aeron", {}, 2, "does not carry the Aeron of cluster-consensus 2"),
                ("a number with no classes", COPY, 3, "names no classes for cluster-consensus 3")):
            with self.subTest(name):
                self.refused(needle, aeron=aeron, provides=provides(number))
        for aeron, number in ((COPY, 2), (OFFICIAL, None), (OFFICIAL, 1)):
            with self.subTest(number=number):
                code, err, m = self.manifest(aeron=aeron, provides=provides(number))
                self.assertEqual(0, code, err)
                self.assertEqual(number, m["provides"].get("cluster-consensus"))

    def test_the_repository_names_five_classes_for_each_number(self):
        lines = [line.split() for line in SCRIPT.with_name("member-aeron.sha256").read_text().splitlines()
                 if not line.startswith("#")]
        self.assertEqual({"1", "2"}, {n for n, _, _ in lines})
        one, two = ({c: h for n, h, c in lines if n == k} for k in "12")
        self.assertEqual(5, len(one))
        self.assertEqual(set(one), set(two))
        self.assertFalse(set(one.values()) & set(two.values()))


if __name__ == "__main__":
    unittest.main()
