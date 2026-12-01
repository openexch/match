#!/usr/bin/env python3
"""Splits the cluster test classes into CI shards, deterministically.

The CI's tests run as two kinds of job:

  * unit     every test class EXCEPT the cluster ones (one job, all modules);
  * cluster  the cluster test classes, split over N parallel shards.

A cluster test class is any test source named *ClusterTest.java or
*ProcessTest.java in any module. The same two patterns are the unit job's
surefire excludes (see `excludes`), so the two sets partition the suite by
construction: a class is in exactly one of them, whatever its name.

Shards are balanced by runtime: TIMINGS holds each class's seconds from a
green CI run, and a class not in it (a new test) is discovered by scanning
src/test and weighted DEFAULT_SECONDS. The split is greedy longest-first with
ties broken by class name, so the same tree and timings give the same shards
on every runner.

Commands:
  plan     N               print every shard and check they partition the set
  shard    INDEX N OUT     write shard INDEX (1-based) of N as a surefire
                           includesFile
  excludes OUT             write the unit job's surefire excludesFile
  timings  LOG...          print a new TIMINGS file from CI job logs (the
                           surefire "Tests run: ... -- in <class>" lines)
"""
import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
TIMINGS = os.path.join(os.path.dirname(os.path.abspath(__file__)), "cluster-test-timings.tsv")
PATTERNS = ("ClusterTest.java", "ProcessTest.java")
DEFAULT_SECONDS = 30.0
TEST_SRC = os.path.join("src", "test", "java")


def discover():
    """{fqcn: path relative to the module's src/test/java}, every module."""
    found = {}
    for module in sorted(os.listdir(ROOT)):
        src = os.path.join(ROOT, module, TEST_SRC)
        if not os.path.isdir(src):
            continue
        for d, _, files in os.walk(src):
            for f in files:
                if f.endswith(PATTERNS):
                    rel = os.path.relpath(os.path.join(d, f), src).replace(os.sep, "/")
                    fqcn = rel[: -len(".java")].replace("/", ".")
                    if fqcn in found:
                        sys.exit(f"{fqcn} exists in two modules; an includes path cannot tell them apart")
                    found[fqcn] = rel
    if not found:
        sys.exit("no cluster test classes found; the scan or the patterns are wrong")
    return found


def timings():
    t = {}
    with open(TIMINGS) as fh:
        for line in fh:
            line = line.strip()
            if not line or line.startswith("#"):
                continue
            fqcn, secs = line.split("\t")
            t[fqcn] = float(secs)
    return t


def split(total):
    classes = discover()
    t = timings()
    weight = {c: t.get(c, DEFAULT_SECONDS) for c in classes}
    shards = [[0.0, i, []] for i in range(total)]
    for c in sorted(classes, key=lambda c: (-weight[c], c)):
        s = min(shards, key=lambda s: (s[0], s[1]))
        s[0] += weight[c]
        s[2].append(c)
    return classes, weight, shards


def cmd_plan(total):
    classes, weight, shards = split(total)
    seen = [c for s in shards for c in s[2]]
    if sorted(seen) != sorted(classes) or len(seen) != len(set(seen)):
        sys.exit("shards do not partition the cluster test set")
    for load, i, cs in shards:
        print(f"shard {i + 1}/{total}: {len(cs)} classes, ~{load:.0f}s")
        for c in cs:
            mark = "" if c in timings() else "  (no timing, default weight)"
            print(f"    {weight[c]:7.1f}s  {c}{mark}")
    print(f"{len(classes)} cluster test classes in {total} shards")


def cmd_shard(index, total, out):
    if not 1 <= index <= total:
        sys.exit(f"shard {index} is not in 1..{total}")
    classes, _, shards = split(total)
    with open(out, "w") as fh:
        for c in shards[index - 1][2]:
            fh.write(classes[c] + "\n")


def cmd_excludes(out):
    # An excludesFile replaces surefire's default excludes, so the default (nested classes) is restated.
    with open(out, "w") as fh:
        fh.write("**/*$*\n")
        for p in PATTERNS:
            fh.write("**/*" + p + "\n")


LINE = re.compile(r"Tests run: \d+.*Time elapsed: ([0-9.]+) s.* -- in ([\w.$]+)")


def cmd_timings(logs):
    t = {}
    for log in logs:
        with open(log, errors="replace") as fh:
            for line in fh:
                m = LINE.search(line)
                if m and m.group(2).rsplit(".", 1)[-1].endswith(tuple(p[:-5] for p in PATTERNS)):
                    t[m.group(2)] = float(m.group(1))
    print("# Seconds per cluster test class, from the surefire lines of a green CI run.")
    print("# Regenerate: .github/ci/test-shards.py timings <job logs...> > this file")
    for c in sorted(t):
        print(f"{c}\t{t[c]:.2f}")


def main(argv):
    if len(argv) >= 2 and argv[0] == "plan":
        return cmd_plan(int(argv[1]))
    if len(argv) == 4 and argv[0] == "shard":
        return cmd_shard(int(argv[1]), int(argv[2]), argv[3])
    if len(argv) == 2 and argv[0] == "excludes":
        return cmd_excludes(argv[1])
    if len(argv) >= 2 and argv[0] == "timings":
        return cmd_timings(argv[1:])
    sys.exit(__doc__)


if __name__ == "__main__":
    main(sys.argv[1:])
