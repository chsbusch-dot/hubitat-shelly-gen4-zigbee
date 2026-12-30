#!/usr/bin/env bash
#
# Build every mutant (tests/mutation/mutants.py) and run the driver suite against each, PAR at a time,
# in the same groovy:4-alpine image as tests/groovy/run.sh. tests/mutation/judge.py then decides: the
# unmutated "base" must pass, and every mutant must run to the end and fail an expect(). A mutant that only
# made checks throw is reported as CRASHED and fails the run like a survivor. A container or compiler failure
# is reported on its own too and fails the run (exit 4). Neither counts as a killed mutant.
#
#   tests/mutation/run.sh            # all mutants
#   PAR=4 tests/mutation/run.sh M03  # some, with more parallelism; the base always runs too
#
# Per mutant: tests/mutation/out/<name>/result.txt and exit (out/ is gitignored). Not in CI, but
# tests/mutation/test_runner.py, which checks this script with a fake docker, is.
# Nothing here touches a hub or a plug.

set -euo pipefail
cd "$(dirname "$0")/../.."
PAR="${PAR:-3}"
export LIMIT="${LIMIT:-600}"   # seconds per mutant, so a mutant that loops for ever ends as a failure

if ! command -v docker >/dev/null 2>&1; then
    echo "docker is required to run the mutation check" >&2
    exit 2
fi

# On its own line: inside an array assignment a failure of mutants.py would be lost.
list="$(python3 tests/mutation/mutants.py "$@")"
read -r -d '' -a names <<<"$list" || true

run_one() {
    dir="tests/mutation/out/$1"
    rc=0
    docker run --rm -e LIMIT -v "$PWD:/w:ro" -w "/w/$dir" groovy:4-alpine sh -c '
        mkdir -p /tmp/h && groovyc -d /tmp/h $(find tests/groovy/stubs -name "*.groovy") tests/groovy/HubitatDriverStub.groovy tests/groovy/CheckHarness.groovy || exit 3
        timeout "$LIMIT" groovy -cp /tmp/h tests/groovy/driver_tests.groovy' > "$dir/result.txt" 2>&1 || rc=$?
    echo "$rc" > "$dir/exit"
}
export -f run_one

printf '%s\n' "${names[@]}" | xargs -P "$PAR" -I{} bash -c 'run_one {}'
python3 tests/mutation/judge.py tests/mutation/out "${names[@]}"
