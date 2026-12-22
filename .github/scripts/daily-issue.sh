#!/usr/bin/env bash
# Keeps one open issue per workflow while its full suite on main is red, and closes it on the next green run.
# Usage: RESULTS='<toJSON(needs)>' daily-issue.sh
set -euo pipefail
title="Full suite is red on main: $GITHUB_WORKFLOW"
run="$GITHUB_SERVER_URL/$GITHUB_REPOSITORY/actions/runs/$GITHUB_RUN_ID"
number=$(gh issue list --state open --limit 500 --json number,title |
    jq -r --arg title "$title" '[.[] | select(.title == $title)][0].number // empty')
summary=$(jq -r 'to_entries[] | "- \(.key): \(.value.result)"' <<< "$RESULTS")
# A job that did not run is not a pass. Only publish may be skipped: it is switched on per repository.
if jq -e 'del(.publish | select(.result == "skipped")) | length > 0 and all(.[]; . == null or .result == "success")' \
    <<< "$RESULTS" > /dev/null; then
    [ -z "$number" ] || gh issue close "$number" --comment "Green again at $GITHUB_SHA: $run"
    exit 0
fi
body=$(printf 'Commit %s: %s\n\n%s\n' "$GITHUB_SHA" "$run" "$summary")
if [ -n "$number" ]; then
    gh issue comment "$number" --body "$body"
else
    gh issue create --title "$title" --assignee emrebulutlar --body "$body"
fi
