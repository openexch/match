#!/usr/bin/env bash
# Check again just before writing the public SHA tag. Never resolve a moving ref here.
set -euo pipefail
refuse() { echo "::error::$*" >&2; exit 1; }
sha=$1 run=$2
[[ ${GITHUB_EVENT_NAME:-} == workflow_dispatch && ${GITHUB_REF:-} == refs/heads/main &&
   ${DRY_RUN:-} == false ]] || refuse "Edge publication requires a manual non-dry run on main"
[[ $sha =~ ^[0-9a-f]{40}$ && ${INPUT_REF:-} == "$sha" ]] || refuse "Use the full requested commit SHA for Edge"
[[ $run =~ ^[1-9][0-9]*$ ]] || refuse "Expected the CI run ID"
repo="repos/$GITHUB_REPOSITORY"
gh api "$repo/compare/$sha...main?per_page=1" | jq -e --arg sha "$sha" \
    '.merge_base_commit.sha == $sha' >/dev/null || refuse "$sha is not on main"
# A push to main runs only the quick checks: the full suite is the daily run or a manual one on main.
gh api "$repo/actions/workflows/ci.yml/runs?branch=main&head_sha=$sha&per_page=100" |
    jq -e --arg sha "$sha" --arg run "$run" '[.workflow_runs[] | select(.event == "schedule" or .event == "workflow_dispatch")] |
        max_by(.id) |
        (.id | tostring) == $run and .head_sha == $sha and .head_branch == "main" and
        .status == "completed" and .conclusion == "success"' >/dev/null ||
    refuse "The latest full suite run on main for $sha must be successful and match run $run"
