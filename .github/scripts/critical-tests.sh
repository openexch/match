#!/usr/bin/env bash
# Runs the classes of .github/critical-tests.txt and fails unless every one of them ran with no skipped case.
# Extra arguments go to Maven.
set -euo pipefail
classes=$(sed 's/#.*//' .github/critical-tests.txt | awk 'NF { print $1 }')
[ -n "$classes" ] || { echo "::error::.github/critical-tests.txt names no class"; exit 1; }
./test-mvn "$@" clean test -Djacoco.skip=true -Dtest="$(paste -sd, <<< "$classes")" \
    -Dsurefire.failIfNoSpecifiedTests=false
status=0
for class in $classes; do
    report=$(find . -path "*/target/surefire-reports/TEST-*.$class.xml")
    if [ "$(grep -c . <<< "$report")" != 1 ]; then
        echo "::error::$class: expected one test report, found: ${report:-none}"; status=1; continue
    fi
    python3 -I - "$report" "$class" <<'PY' || status=1
import sys, xml.etree.ElementTree as ET
suite, name = ET.parse(sys.argv[1]).getroot(), sys.argv[2]
cases = list(suite.iter("testcase"))
skipped = [c.get("name") for c in cases if c.find("skipped") is not None]
if not cases or skipped:
    sys.exit(f"::error::{name}: {len(cases)} cases, skipped: {', '.join(skipped) or 'none'}")
print(f"{name}: {len(cases)} cases in {suite.get('time')} s")
PY
done
exit "$status"
