#!/usr/bin/env bash
#
# Build every mutant (tests/mutation/mutants.py) and run the driver suite against each, PAR at a time,
# in the same groovy:4-alpine image as tests/groovy/run.sh. tests/mutation/judge.py then decides: the
# unmutated "base" must pass, and every mutant must run to the end and fail an expect(). A mutant that only
# made checks throw is reported as CRASHED and fails the run like a survivor. A container or compiler failure
# is reported on its own too and fails the run (exit 4). Neither counts as a killed mutant.
#
#   tests/mutation/run.sh              # all mutants
#   PAR=4 tests/mutation/run.sh M03    # some, with more parallelism; the base always runs too
#   MODE=direct tests/mutation/run.sh  # without docker, with the groovy, groovyc and timeout on PATH
#
# MODE=direct is for a machine that is a container already, such as a CI job. Both modes run the same commands.
# Direct mode gives each mutant its own classes and temp folder, removed afterwards, and docker's UTC clock.
# Use the Groovy and JDK versions of groovy:4-alpine there, or the two modes may disagree.
#
# Per mutant: tests/mutation/out/<name>/result.txt and exit (out/ is gitignored). Not in CI, but
# tests/mutation/test_runner.py, which checks this script with a fake docker and a fake groovy, is.
# Nothing here touches a hub or a plug.

set -euo pipefail
cd "$(dirname "$0")/../.."
PAR="${PAR:-3}"
export MODE="${MODE:-docker}"
export LIMIT="${LIMIT:-600}"   # seconds per mutant, so a mutant that loops for ever ends as a failure

case "$MODE" in
    docker) needs=(docker) ;;
    direct) needs=(groovy groovyc timeout) ;;
    *) echo "MODE is docker or direct, not '$MODE'" >&2; exit 2 ;;
esac
for tool in "${needs[@]}"; do
    if ! command -v "$tool" >/dev/null 2>&1; then
        echo "$tool is required to run the mutation check with MODE=$MODE" >&2
        exit 2
    fi
done

# On its own line: inside an array assignment a failure of mutants.py would be lost.
list="$(python3 tests/mutation/mutants.py "$@")"
read -r -d '' -a names <<<"$list" || true

# What one mutant runs, in its own folder. $H is an empty folder for the compiled stubs. Exit 3: they did not compile.
# shellcheck disable=SC2016  # expanded by the shell that runs it
export SUITE='
    mkdir -p "$H" && groovyc -d "$H" $(find tests/groovy/stubs -name "*.groovy") tests/groovy/HubitatDriverStub.groovy tests/groovy/CheckHarness.groovy || exit 3
    timeout "$LIMIT" groovy -cp "$H" tests/groovy/driver_tests.groovy'

in_docker() {
    docker run --rm -e LIMIT -e H=/tmp/h -v "$PWD:/w:ro" -w "/w/$1" groovy:4-alpine sh -c "$SUITE"
}

in_place() (
    # Exit 3 here too: without a folder of its own the mutant did not run.
    own="$(mktemp -d "${TMPDIR:-/tmp}/mutant.XXXXXX")" || exit 3
    trap 'rm -rf "$own"' EXIT
    cd "$1" || exit 3
    TZ=UTC TMPDIR="$own" H="$own/h" JAVA_OPTS="${JAVA_OPTS:-} -Djava.io.tmpdir=$own" sh -c "$SUITE"
)

run_one() {
    dir="tests/mutation/out/$1"
    rc=0
    if [ "$MODE" = direct ]; then
        in_place "$dir" > "$dir/result.txt" 2>&1 || rc=$?
    else
        in_docker "$dir" > "$dir/result.txt" 2>&1 || rc=$?
    fi
    echo "$rc" > "$dir/exit"
}
export -f in_docker in_place run_one

printf '%s\n' "${names[@]}" | xargs -P "$PAR" -I{} bash -c 'run_one {}'
python3 tests/mutation/judge.py tests/mutation/out "${names[@]}"
