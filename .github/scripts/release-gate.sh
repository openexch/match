#!/usr/bin/env bash
# Verify the remote annotated version tag and the CI result for its exact main commit.
set -euo pipefail
ref=$1 sha=$2
refuse() { echo "::error::$*" >&2; exit 1; }
number='(0|[1-9][0-9]*)'
[[ $ref =~ ^refs/tags/v$number\.$number\.$number(-rc\.[1-9][0-9]*)?$ ]] || refuse "expected refs/tags/vX.Y.Z or vX.Y.Z-rc.N"
[[ $sha =~ ^[0-9a-f]{40}$ ]] || refuse "expected a full commit sha"
repo="repos/$GITHUB_REPOSITORY"
tag=${ref#refs/tags/}
object=$(gh api "$repo/git/ref/tags/$tag" | jq -er '.object | select(.type == "tag") | .sha') ||
    refuse "$tag must be an annotated tag"
[[ $object =~ ^[0-9a-f]{40}$ ]] || refuse "invalid tag object"
gh api "$repo/git/tags/$object" | jq -e --arg tag "$tag" --arg sha "$sha" \
    '.tag == $tag and .object.type == "commit" and .object.sha == $sha' >/dev/null ||
    refuse "$tag does not point to $sha"
gh api "$repo/compare/$sha...main?per_page=1" | jq -e --arg sha "$sha" \
    '.merge_base_commit.sha == $sha' >/dev/null || refuse "$sha is not on main"

workflow=ci.yml
gh api "$repo/actions/workflows/$workflow/runs?event=push&branch=main&head_sha=$sha&per_page=1" |
    jq -e --arg sha "$sha" '.workflow_runs[0] |
        .head_sha == $sha and .head_branch == "main" and .event == "push" and
        .status == "completed" and .conclusion == "success"' >/dev/null ||
    refuse "$workflow has no successful latest main push run for $sha"
echo "Verified $tag at $sha on main"
