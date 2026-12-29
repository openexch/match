#!/usr/bin/env python3
"""Package a build for the console: stage per-architecture files, write manifest.json, push and verify.

One package is a flat set of files plus manifest.json. Each file is named <name>-<goos>-<goarch>, so the amd64 and arm64
builds of a release sit side by side in one GitHub Release and one OCI artifact without colliding; the manifest names
each file's goos/goarch, and the installed name is the file name without that suffix. An architecture-neutral file (a
JVM jar) has goarch "all" and is published once, for every architecture.

Subcommands (all refuse rather than guess; a refusal exits non-zero with the reason on stderr):
  stage      copy dist/<f> to <out>/files/<f>-<goos>-<goarch> and record its entry in <out>/entries/<goarch>.json
  manifest   merge the staged entries into <pkg>/files/manifest.json (contract 2) with the build's identity, the
             interfaces it provides and requires, and the settings it accepts
  verify     check a directory against its manifest.json: exactly the listed files, each sha256 and size
  sums       write SHA256SUMS for the artifact files of a package
  push       oras push a package directory as one OCI artifact (to a registry or a local OCI layout)
  pull       oras pull an artifact into an empty directory, check the OCI manifest, then verify the files
  exists     print "present" or "absent" for a registry tag; anything else (auth, network) is a refusal
"""

import argparse
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import zipfile

ARTIFACT_TYPE = "application/vnd.openexchange.component.v1+json"
MANIFEST_MEDIA_TYPE = "application/vnd.openexchange.manifest.v1+json"
FILE_MEDIA_TYPE = "application/octet-stream"
TITLE = "org.opencontainers.image.title"
REVISION = "org.opencontainers.image.revision"
SOURCE = "org.opencontainers.image.source"
MANIFEST = "manifest.json"

SHA_RE = re.compile(r"^[0-9a-f]{40}$")
ARCHES = ("amd64", "arm64", "all")
CHANNELS = ("edge", "release")
VERSION_RE = re.compile(r"^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)(?:-rc\.[1-9][0-9]*)?$")
NAME_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._+-]*$")
SETTING_RE = re.compile(r"^[A-Z][A-Z0-9_]*$")

CONTRACT = 2
CLUSTER_JAR = "match-cluster.jar-linux-all"
# Every interface name a manifest may carry, in provides or requires. A name outside this list is refused.
INTERFACES = frozenset((
    "money-wire", "order-wire", "me-journal", "order-journal", "cluster-auth", "core-behaviour", "match-behaviour",
    "aeron-protocol", "config-status", "genesis-input", "genesis-activation", "bridge-cli", "engine-http",
    "money-read-db", "market-history-db", "projection-db", "gateway-api",
    "market-catalog", "reserved-position-limit", "nonzero-fill-quote", "ready-edge", "ready-edge-environment",
    "market-sim-catalog", "market-worst-price-sent", "market-worst-price-bound",
    "client-session-limit", "cluster-consensus",
))


def refuse(msg):
    print(f"package.py: {msg}", file=sys.stderr)
    sys.exit(1)


def sha256_of(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def check_sha(value, what):
    if not SHA_RE.match(value or ""):
        refuse(f"{what} must be a full 40-hex commit sha, got {value!r}")


def is_version(v):
    return type(v) is int and v >= 1


def load_json(path, what):
    try:
        with open(path) as f:
            return json.load(f)
    except (OSError, ValueError) as e:
        refuse(f"{what} {path}: {e}")


def read_provides_settings(path):
    """The jar's own statement (PackageInterfaces): {"provides": {name: version}, "settings": [ENV_KEY, ...]}."""
    d = load_json(path, "--describe")
    if not isinstance(d, dict) or set(d) != {"provides", "settings"}:
        refuse(f"--describe {path} must hold exactly provides and settings")
    provides, settings = d["provides"], d["settings"]
    if not isinstance(provides, dict) or not provides:
        refuse("provides must be a non-empty object")
    for name, v in provides.items():
        if name not in INTERFACES:
            refuse(f"provides names an unknown interface {name!r}")
        if not is_version(v):
            refuse(f"provides {name} must be a positive integer, got {v!r}")
    if not isinstance(settings, list) or not all(isinstance(k, str) and SETTING_RE.match(k) for k in settings):
        refuse(f"settings must be a list of environment variable names, got {settings!r}")
    if len(set(settings)) != len(settings):
        refuse(f"settings lists a name twice: {settings}")
    return dict(sorted(provides.items())), sorted(settings)


def read_requires(path):
    """interfaces.json: {"requires": {name: [min, max]}}, each range inclusive."""
    d = load_json(path, "--interfaces")
    if not isinstance(d, dict) or set(d) != {"requires"} or not isinstance(d["requires"], dict):
        refuse(f"--interfaces {path} must hold exactly a requires object")
    for name, r in d["requires"].items():
        if name not in INTERFACES:
            refuse(f"requires names an unknown interface {name!r}")
        if not (isinstance(r, list) and len(r) == 2 and all(is_version(v) for v in r)):
            refuse(f"requires {name} must be [min, max] of positive integers, got {r!r}")
        if r[0] > r[1]:
            refuse(f"requires {name} has min {r[0]} above max {r[1]}")
    return dict(sorted(d["requires"].items()))


# The number of the consensus rules the members of one cluster follow. A build that does not name it counts as 1.
CONSENSUS = "cluster-consensus"
MEMBER_AERON = os.path.join(os.path.dirname(os.path.abspath(__file__)), "member-aeron.sha256")


def check_member_aeron(jar, provides):
    """The cluster jar carries exactly the consensus module classes that member-aeron.sha256 names for its number: the
    Aeron version string is the same for both numbers, the class bytes are not."""
    number = provides.get(CONSENSUS, 1)
    names, want = set(), {}
    with open(MEMBER_AERON) as f:
        for line in f:
            if line.strip() and not line.startswith("#"):
                n, digest, name = line.split()
                names.add(name)
                if int(n) == number:
                    want[name] = digest
    if not want:
        refuse(f"{MEMBER_AERON} names no classes for {CONSENSUS} {number}")
    with zipfile.ZipFile(jar) as z:
        entries = z.namelist()
        have = {n: hashlib.sha256(z.read(n)).hexdigest() for n in sorted(names) if n in entries}
    if have != want:
        refuse(f"{os.path.basename(jar)} does not carry the Aeron of {CONSENSUS} {number}: {have}")


def cmd_stage(a):
    if a.goarch not in ARCHES:
        refuse(f"unknown goarch {a.goarch!r}")
    if a.goos != "linux":
        refuse(f"unknown goos {a.goos!r}")
    reported = {}
    for pair in a.reported or []:
        name, _, sha = pair.partition("=")
        check_sha(sha, f"reportedSha of {name}")
        reported[name] = sha
    files = a.files.split()
    if not files or len(set(files)) != len(files):
        refuse("--files must name each file once")
    unknown = set(reported) - set(files)
    if unknown:
        refuse(f"reportedSha given for files not staged: {sorted(unknown)}")
    os.makedirs(os.path.join(a.out, "files"), exist_ok=True)
    os.makedirs(os.path.join(a.out, "entries"), exist_ok=True)
    entries_path = os.path.join(a.out, "entries", f"{a.goarch}.json")
    if os.path.exists(entries_path):
        refuse(f"{entries_path} already exists: one stage per architecture")
    entries = []
    for f in files:
        if not NAME_RE.match(f):
            refuse(f"file name {f!r} is not a plain name")
        src = os.path.join(a.dist, f)
        if not os.path.isfile(src):
            refuse(f"{src} does not exist")
        name = f"{f}-{a.goos}-{a.goarch}"
        dst = os.path.join(a.out, "files", name)
        shutil.copyfile(src, dst)
        entry = {"name": name, "sha256": sha256_of(dst), "bytes": os.path.getsize(dst),
                 "goos": a.goos, "goarch": a.goarch}
        if f in reported:
            entry["reportedSha"] = reported[f]
        entries.append(entry)
    with open(entries_path, "w") as out:
        json.dump(entries, out, indent=2)
        out.write("\n")
    print(f"staged {len(entries)} files for {a.goos}/{a.goarch}")


def cmd_manifest(a):
    check_sha(a.sha, "--sha")
    if a.channel not in CHANNELS:
        refuse(f"--channel must be one of {CHANNELS}, got {a.channel!r}")
    if a.channel == "release":
        if not VERSION_RE.fullmatch(a.version or ""):
            refuse(f"a release needs a version X.Y.Z or X.Y.Z-rc.N, got {a.version!r}")
        if a.tag != f"v{a.version}":
            refuse(f"a release's tag must be v{a.version}, got {a.tag!r}")
    elif a.version or a.tag:
        refuse("an edge build carries no version and no tag")
    if not re.match(r"^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}Z$", a.built_at or ""):
        refuse(f"--built-at must be ISO-8601 UTC, got {a.built_at!r}")
    if not re.match(r"^[0-9]+$", a.run_id or ""):
        refuse(f"--run-id must be numeric, got {a.run_id!r}")
    if a.short_sha != a.sha[:7]:  # exactly 7: the jar's Build-Sha is compared with it, git's own short form can be longer
        refuse(f"--short-sha {a.short_sha!r} is not the first 7 characters of {a.sha}")

    entries_dir = os.path.join(a.pkg, "entries")
    files_dir = os.path.join(a.pkg, "files")
    found = sorted(f[:-5] for f in os.listdir(entries_dir) if f.endswith(".json"))
    want = sorted(a.arch)
    if found != want:
        refuse(f"staged architectures {found} are not the required {want}")
    artifacts = []
    for arch in want:
        with open(os.path.join(entries_dir, f"{arch}.json")) as f:
            artifacts.extend(json.load(f))
    names = [e["name"] for e in artifacts]
    if len(set(names)) != len(names) or MANIFEST in names:
        refuse("artifact names collide")

    provides, settings = read_provides_settings(a.describe)
    if CLUSTER_JAR not in names:
        refuse(f"{CLUSTER_JAR} is not staged: it describes the package")
    check_member_aeron(os.path.join(files_dir, CLUSTER_JAR), provides)
    requires = read_requires(a.interfaces)

    m = {
        "contract": CONTRACT,
        "repo": a.repo,
        "sha": a.sha,
        "shortSha": a.short_sha,
        "ref": a.ref,
        "tag": a.tag,
        "channel": a.channel,
        "version": a.version,
        "builtAt": a.built_at,
        "runId": a.run_id,
    }
    m["provides"] = provides
    m["requires"] = requires
    # The money schema's sha256 sits beside money-wire only: the console compares it across the set.
    if "money-wire" in provides or "money-wire" in requires:
        if not re.match(r"^[0-9a-f]{64}$", a.money_sha256 or ""):
            refuse(f"money-wire needs --money-sha256 of 64 hex, got {a.money_sha256!r}")
        m["moneySchemaSha256"] = a.money_sha256
    elif a.money_sha256:
        refuse("--money-sha256 given but the package neither provides nor requires money-wire")
    m["settings"] = settings
    m["artifacts"] = artifacts

    path = os.path.join(files_dir, MANIFEST)
    if os.path.exists(path):
        refuse(f"{path} already exists")
    with open(path, "w") as f:
        json.dump(m, f, indent=2)
        f.write("\n")
    verify_dir(files_dir)
    print(open(path).read())


def verify_dir(d, sums=None):
    """Exactly the files the manifest lists plus manifest.json, each with its sha256 and size."""
    with open(os.path.join(d, MANIFEST)) as f:
        m = json.load(f)
    check_sha(m.get("sha"), "manifest sha")
    listed = {e["name"]: e for e in m["artifacts"]}
    if len(listed) != len(m["artifacts"]):
        refuse("manifest lists a name twice")
    present = set()
    for root, _dirs, files in os.walk(d):
        for f in files:
            present.add(os.path.relpath(os.path.join(root, f), d))
    expected = set(listed) | {MANIFEST}
    if present != expected:
        refuse(f"files {sorted(present)} do not match the manifest {sorted(expected)}")
    for name, e in listed.items():
        p = os.path.join(d, name)
        got_sum, got_bytes = sha256_of(p), os.path.getsize(p)
        if got_sum != e["sha256"] or got_bytes != e["bytes"]:
            refuse(f"{name}: sha256 {got_sum} bytes {got_bytes}, manifest says {e['sha256']} {e['bytes']}")
    if sums:
        lines = {}
        with open(sums) as f:
            for line in f:
                s, _, n = line.rstrip("\n").partition("  ")
                lines[n] = s
        if lines != {n: e["sha256"] for n, e in listed.items()}:
            refuse("SHA256SUMS does not match the manifest")
    print(f"verified {len(listed)} files of {m['repo']} {m['sha']} ({m.get('channel')}) against manifest.json")
    return m


def cmd_verify(a):
    verify_dir(a.dir, a.sums)


def cmd_sums(a):
    with open(os.path.join(a.dir, MANIFEST)) as f:
        m = json.load(f)
    with open(a.out, "w") as out:
        for e in sorted(m["artifacts"], key=lambda e: e["name"]):
            out.write(f"{e['sha256']}  {e['name']}\n")
    verify_dir(a.dir, a.out)


def oras(args, cwd=None):
    print("+ oras " + " ".join(args), flush=True)
    r = subprocess.run(["oras"] + args, cwd=cwd)
    if r.returncode != 0:
        refuse(f"oras {args[0]} exited {r.returncode}")


def target_args(a):
    if a.layout:
        return ["--oci-layout", f"{os.path.abspath(a.layout)}:{a.tag}"]
    return ["--registry-config", os.path.abspath(a.registry_config), f"{a.repository}:{a.tag}"]


def cmd_push(a):
    m = verify_dir(a.dir)
    if a.tag != m["sha"]:
        refuse(f"the OCI tag must be the manifest's sha {m['sha']}, got {a.tag}")
    files = [f"{e['name']}:{FILE_MEDIA_TYPE}" for e in m["artifacts"]] + [f"{MANIFEST}:{MANIFEST_MEDIA_TYPE}"]
    args = ["push"] + target_args(a) + [
        "--artifact-type", ARTIFACT_TYPE,
        "--annotation", f"{REVISION}={m['sha']}",
        "--annotation", f"{SOURCE}=https://github.com/openexch/{m['repo']}",
    ] + files
    oras(args, cwd=a.dir)


def cmd_pull(a):
    if os.path.exists(a.out) and os.listdir(a.out):
        refuse(f"{a.out} is not empty")
    os.makedirs(a.out, exist_ok=True)
    fetched = os.path.join(os.path.dirname(os.path.abspath(a.out)), "oci-manifest.json")
    oras(["manifest", "fetch", "--output", fetched] + target_args(a))
    with open(fetched) as f:
        oci = json.load(f)
    oras(["pull", "--output", os.path.abspath(a.out)] + target_args(a))
    m = verify_dir(a.out)
    if a.tag != m["sha"]:
        refuse(f"tag {a.tag} holds a manifest for {m['sha']}")
    if oci.get("artifactType") != ARTIFACT_TYPE:
        refuse(f"artifactType is {oci.get('artifactType')!r}")
    if oci.get("annotations", {}).get(REVISION) != m["sha"]:
        refuse(f"the revision annotation does not name {m['sha']}")
    layers = {}
    for layer in oci.get("layers", []):
        layers[layer.get("annotations", {}).get(TITLE)] = layer.get("mediaType")
    want = {e["name"]: FILE_MEDIA_TYPE for e in m["artifacts"]}
    want[MANIFEST] = MANIFEST_MEDIA_TYPE
    if layers != want or len(oci.get("layers", [])) != len(want):
        refuse(f"the OCI layers {layers} are not the manifest's files {want}")
    if a.expect_manifest:
        with open(a.expect_manifest, "rb") as x, open(os.path.join(a.out, MANIFEST), "rb") as y:
            if x.read() != y.read():
                refuse("the pulled manifest.json is not the one this job wrote")
    print(f"pulled {a.repository if not a.layout else a.layout}:{a.tag}: OCI manifest and every file verified")


def cmd_exists(a):
    r = subprocess.run(["oras", "manifest", "fetch", "--descriptor", "--registry-config",
                        os.path.abspath(a.registry_config), f"{a.repository}:{a.tag}"],
                       capture_output=True, text=True)
    if r.returncode == 0:
        print("present")
        return
    err = (r.stderr or "") + (r.stdout or "")
    if re.search(r"not found|name unknown|manifest unknown", err, re.IGNORECASE):
        print("absent")
        return
    refuse(f"cannot tell whether {a.repository}:{a.tag} exists: {err.strip()}")


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = p.add_subparsers(dest="cmd", required=True)

    s = sub.add_parser("stage")
    s.add_argument("--dist", required=True)
    s.add_argument("--out", required=True)
    s.add_argument("--files", required=True)
    s.add_argument("--goos", default="linux")
    s.add_argument("--goarch", required=True)
    s.add_argument("--reported", action="append", metavar="FILE=SHA")
    s.set_defaults(fn=cmd_stage)

    s = sub.add_parser("manifest")
    s.add_argument("--pkg", required=True)
    s.add_argument("--arch", action="append", required=True)
    s.add_argument("--repo", required=True)
    s.add_argument("--sha", required=True)
    s.add_argument("--short-sha", required=True)
    s.add_argument("--ref", required=True)
    s.add_argument("--tag", default="")
    s.add_argument("--channel", required=True)
    s.add_argument("--version", default="")
    s.add_argument("--built-at", required=True)
    s.add_argument("--run-id", required=True)
    s.add_argument("--describe", required=True, help="the jar's PackageInterfaces output: provides and settings")
    s.add_argument("--interfaces", required=True, help="interfaces.json of the packaged commit: requires")
    s.add_argument("--money-sha256", help="only when the package provides or requires money-wire")
    s.set_defaults(fn=cmd_manifest)

    s = sub.add_parser("verify")
    s.add_argument("dir")
    s.add_argument("--sums")
    s.set_defaults(fn=cmd_verify)

    s = sub.add_parser("sums")
    s.add_argument("dir")
    s.add_argument("--out", required=True)
    s.set_defaults(fn=cmd_sums)

    for name, fn in (("push", cmd_push), ("pull", cmd_pull), ("exists", cmd_exists)):
        s = sub.add_parser(name)
        s.add_argument("--repository", help="e.g. ghcr.io/openexch/gateway-package")
        s.add_argument("--layout", help="a local OCI layout directory instead of a registry")
        s.add_argument("--registry-config", help="credentials file; an empty one pulls anonymously")
        s.add_argument("--tag", required=True)
        if name == "push":
            s.add_argument("--dir", required=True)
        if name == "pull":
            s.add_argument("--out", required=True)
            s.add_argument("--expect-manifest")
        s.set_defaults(fn=fn)

    a = p.parse_args()
    if a.cmd in ("push", "pull", "exists"):
        if bool(a.layout) == bool(a.repository):
            refuse("give exactly one of --repository and --layout")
        if a.repository and not a.registry_config:
            refuse("--repository needs --registry-config")
        if a.cmd == "exists" and a.layout:
            refuse("exists is for a registry")
        check_sha(a.tag, "--tag")
    a.fn(a)


if __name__ == "__main__":
    main()
