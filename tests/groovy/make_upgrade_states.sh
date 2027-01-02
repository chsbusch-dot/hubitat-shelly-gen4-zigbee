#!/usr/bin/env bash
# Makes tests/groovy/upgrade_states.json again from the released drivers (needs docker and the git history).
set -euo pipefail
cd "$(dirname "$0")/../.."
tmp=$(mktemp -d "$PWD/tests/groovy/.upgrade-states.XXXXXX")        # inside the repo: docker may not see the system temp folder
trap 'rm -rf "$tmp"' EXIT
file=drivers/Shelly-Plug-US-Gen4-Zigbee.groovy
git show "bf18219:$file" > "$tmp/v153.groovy"                        # 1.5.3
git show "23a67c4:$file" > "$tmp/v170.groovy"                        # 1.7.0
docker run --rm -v "$PWD:/w:ro" -v "$tmp:/t" -w /w groovy:4-alpine sh -euc '
    groovyc -d /tmp/classes $(find tests/groovy/stubs -name "*.groovy") tests/groovy/HubitatDriverStub.groovy
    groovy -cp /tmp/classes tests/groovy/make_upgrade_states.groovy /t/v153.groovy /t/v170.groovy /t/out.json'
cp "$tmp/out.json" tests/groovy/upgrade_states.json
