#!/usr/bin/env bash
# In-memory GitHub responses only.
set -euo pipefail
export GITHUB_REPOSITORY=example/component
export commit=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa
export objectID=bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb
export fixture_tag=v1.2.3
gh() {
    [[ $1 == api && $2 == repos/example/component/* ]] || return 2
    case "$2" in
        */git/ref/tags/"$fixture_tag")
            echo "{\"object\":{\"type\":\"${kind:-tag}\",\"sha\":\"$objectID\"}}" ;;
        */git/tags/"$objectID")
            echo "{\"tag\":\"$fixture_tag\",\"object\":{\"type\":\"commit\",\"sha\":\"${target:-$commit}\"}}" ;;
        */compare/"$commit"...main\?per_page=1)
            echo "{\"merge_base_commit\":{\"sha\":\"${base:-$commit}\"}}" ;;
        */actions/workflows/*.yml/runs\?branch=main\&head_sha="$commit"\&per_page=100)
            [[ $2 != *"/${missing:-none}.yml/"* ]] || return 1
            echo "{\"workflow_runs\":[${older:-}{\"id\":123,\"event\":\"${trigger:-schedule}\",\"display_title\":\"${title:-CI}\",\"head_branch\":\"${branch:-main}\",\"head_sha\":\"${built:-$commit}\",\"status\":\"${state:-completed}\",\"conclusion\":\"${result:-success}\"}]}" ;;
        *) return 2 ;;
    esac
}
export -f gh
gate() { bash .github/scripts/release-gate.sh "${1:-refs/tags/v1.2.3}" "$commit"; }
reject() { if gate "$@" >/dev/null 2>&1; then echo "unexpected release approval on line ${BASH_LINENO[0]}"; exit 1; fi; }
gate
reject refs/heads/main
reject refs/tags/v01.2.3
reject refs/tags/v1.2.3-rc1
kind=commit reject
target=$objectID reject
base=$objectID reject
built=$objectID reject
result=failure reject
missing=ci reject
# The quick run of a push never counts, alone or after a red full suite.
trigger=push reject
trigger=pull_request reject
older='{"id":1,"event":"schedule","head_branch":"main","head_sha":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","status":"completed","conclusion":"failure"},' trigger=push reject
older='{"id":1,"event":"schedule","head_branch":"main","head_sha":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","status":"completed","conclusion":"failure"},' gate
trigger=workflow_dispatch gate

# Keep the mock ref, tag object and event consistent even for malformed
# tags so an unrelated lookup failure cannot hide a parser regression.
for fixture_tag in v1.0.0-rc.1 v1.2.3-rc.10 v1.2.3-rc.0 v1.2.3-rc.01 v1.2.3-rc. v1.2.3-rc.1.extra v1.2.3-nightly.1 v1.2.3-rc1; do
    case "$fixture_tag" in
        v1.0.0-rc.1|v1.2.3-rc.10)
            gate "refs/tags/$fixture_tag"
            kind=commit reject "refs/tags/$fixture_tag"
            result=failure reject "refs/tags/$fixture_tag" ;;
        *) reject "refs/tags/$fixture_tag" ;;
    esac
done
python3 -I - <<'PYTEST'
import runpy
pattern = runpy.run_path(".github/scripts/package.py")["VERSION_RE"]
for version in ("1.2.3", "1.0.0-rc.1", "1.2.3-rc.10"):
    assert pattern.fullmatch(version), version
for version in ("1.2.3-rc1", "1.2.3-rc.0", "1.2.3-rc.01", "1.2.3-rc.1.extra", "1.2.3-nightly.1"):
    assert not pattern.fullmatch(version), version
PYTEST

# Manual Edge publication uses a different gate and never accepts a tag or a PR.
export GITHUB_EVENT_NAME=workflow_dispatch GITHUB_REF=refs/heads/main DRY_RUN=false INPUT_REF="$commit"
edge() { bash .github/scripts/edge-gate.sh "$commit" "${1:-123}"; }
deny_edge() { if edge "$@" >/dev/null 2>&1; then echo "unexpected Edge approval on line ${BASH_LINENO[0]}"; exit 1; fi; }
edge
GITHUB_EVENT_NAME=pull_request deny_edge
GITHUB_EVENT_NAME=workflow_run deny_edge
GITHUB_REF=refs/heads/other deny_edge
DRY_RUN=true deny_edge
DRY_RUN='' deny_edge
INPUT_REF=main deny_edge
INPUT_REF=v1.0.0-rc.1 deny_edge
INPUT_REF="${commit:0:7}" deny_edge
INPUT_REF=$objectID deny_edge
base=$objectID deny_edge
built=$objectID deny_edge
trigger=workflow_dispatch edge
trigger=push deny_edge
trigger=pull_request deny_edge
branch=other deny_edge
state=in_progress deny_edge
result=failure deny_edge
missing=ci deny_edge
deny_edge 124
