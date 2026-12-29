#!/usr/bin/env python3
"""Judge a mutation run from what each container left behind. Used by tests/mutation/run.sh.

    python3 tests/mutation/judge.py OUT_DIR NAME [NAME ...]

For every name it reads OUT_DIR/<name>/exit (the container's exit code) and OUT_DIR/<name>/result.txt.
Only a suite that ran to its summary proves anything:

    passed     exit 0 and "N/N checks passed"
    KILLED     exit 1, a summary with as many checks as the base ran, and a failed check that is an assertion
    SURVIVED   a mutant with a passing suite
    INFRA      anything else: docker or compiler failure, timeout, no summary, a summary that does not fit the
               exit code or the FAIL lines, or a mutant that only broke the code (missing method or property)

Exit codes: 0 all as expected, 1 the base failed or a mutant survived, 4 an infrastructure failure (it wins
over 1, because the run then proves nothing either way).
"""
from __future__ import annotations

import pathlib
import re
import sys

SUMMARY = re.compile(r"^\s*result  : (\d+)/(\d+) checks passed\s*$", re.M)
FAIL = re.compile(r"^FAIL  (.*)\n?(.*)$", re.M)
# A mutant that calls something that does not exist fails tests without showing a behaviour.
BROKEN_CODE = re.compile(r"No signature of method|No such property|Cannot find matching method|unable to resolve")


def judge(folder: pathlib.Path, base_total: int | None = None) -> tuple[str, str]:
    """(verdict, detail) for one container; base_total is None when judging the base itself."""
    try:
        code = int((folder / "exit").read_text().strip())
    except (OSError, ValueError):
        return "INFRA", "no exit code: the container never ran"
    try:
        text = (folder / "result.txt").read_text(errors="replace")
    except OSError:
        return "INFRA", f"exit {code}, no output file"
    if code not in (0, 1):
        return "INFRA", f"exit {code}: container, compiler or timeout failure"
    found = SUMMARY.findall(text)
    if len(found) != 1:
        return "INFRA", f"exit {code} with {len(found)} result summaries, expected one"
    passed, total = (int(n) for n in found[0])
    fails = [(name.strip(), why.strip()) for name, why in FAIL.findall(text)]
    if total == 0 or total - passed != len(fails) or (code == 0) != (passed == total):
        return "INFRA", f"exit {code}, {passed}/{total} passed and {len(fails)} FAIL lines do not fit together"
    if base_total is not None and total != base_total:
        return "INFRA", f"ran {total} checks, the base ran {base_total}"
    if code == 0:
        return ("passed" if base_total is None else "SURVIVED"), f"{passed}/{total}"
    genuine = [name for name, why in fails if not BROKEN_CODE.search(why)]
    if base_total is not None and not genuine:
        return "INFRA", f"{passed}/{total}: the mutant only broke the code: {fails[0][1]}"
    return ("FAILED" if base_total is None else "KILLED"), f"{passed}/{total} {' | '.join(genuine[:2])}"


def total_of(folder: pathlib.Path) -> int:
    found = SUMMARY.findall((folder / "result.txt").read_text(errors="replace"))
    return int(found[0][1])


def main(argv: list[str]) -> int:
    if len(argv) < 2:
        print(__doc__, file=sys.stderr)
        return 4
    out, names = pathlib.Path(argv[0]), argv[1:]
    verdict, detail = judge(out / "base")
    print(f"{'base':<5} {verdict:<9} {detail}")
    if verdict == "INFRA":
        print("INFRASTRUCTURE FAILURE: the unmutated base did not run, so no mutant can be judged", file=sys.stderr)
        return 4
    base_total = total_of(out / "base")
    seen: dict[str, list[str]] = {"KILLED": [], "SURVIVED": [], "INFRA": []}
    for name in sorted(set(names) - {"base"}, key=lambda n: (len(n), n)):
        result, why = judge(out / name, base_total)
        seen[result].append(name)
        print(f"{name:<5} {result:<9} {why}")
    print(f"killed {len(seen['KILLED'])}, survived {len(seen['SURVIVED'])}, "
          f"infrastructure failures {len(seen['INFRA'])}, base {verdict}")
    if seen["INFRA"]:
        print("INFRASTRUCTURE FAILURE, these prove nothing: " + " ".join(seen["INFRA"]), file=sys.stderr)
        return 4
    if verdict != "passed":
        print("CONTROL FAILED: the unmutated base does not pass", file=sys.stderr)
        return 1
    if seen["SURVIVED"]:
        print("SURVIVED: " + " ".join(seen["SURVIVED"]), file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
