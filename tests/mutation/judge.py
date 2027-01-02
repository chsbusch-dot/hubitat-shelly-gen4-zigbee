#!/usr/bin/env python3
"""Judge the results in tests/mutation/out: which mutants were killed, and which results prove nothing.

Each result is a folder with `exit` (the container's exit code) and `result.txt` (its output). A failed check
is one line "@@FAIL {json}", written by tests/groovy/CheckHarness.groovy, with the class of what was thrown.

  exit 0, every check passed                       base: passed; a mutant: SURVIVED
  exit 1, an expect() was false                    base: FAILED; a mutant: KILLED
  exit 1, checks failed only by an exception       base: FAILED; a mutant: CRASHED
  anything else                                    INFRASTRUCTURE FAILURE

A kill needs an expect() that was false: the driver ran and did something else than the test asks for. A
mutant whose only failures are exceptions (a NullPointerException in the driver or in the test itself, a
missing method, an index out of bounds) never got as far as the behaviour, so it is no proof that a test
guards it. "Anything else" is a compile error, docker trouble, a timeout (124 or 137), output without its
summary, a count that does not add up, a failure without its report line, or a run that did not do every check
the base run does.

Usage: judge.py <out folder> <name>...   ("base" is judged as the control, every other name as a mutant)
Exit:  0 every mutant killed and the base passed; 1 a mutant survived or crashed, or the base failed;
       4 infrastructure failure
"""
import collections
import json
import pathlib
import re
import sys

SUMMARY = re.compile(r"^  result  : (\d+)/(\d+) checks passed\s*$", re.M)
FAIL = re.compile(r"^FAIL  ", re.M)
REPORT = re.compile(r"^@@FAIL (.*)$", re.M)
FIELDS = ("check", "kind", "type", "message")


def reports(text: str) -> list[dict] | None:
    """The failed checks, or None if one of the report lines cannot be read."""
    found = []
    for line in REPORT.findall(text):
        try:
            report = json.loads(line)
        except ValueError:
            return None
        if not isinstance(report, dict) or not all(isinstance(report.get(f), str) for f in FIELDS):
            return None
        # The kind and the class must agree: only expect() throws a BehaviourFailure.
        if report["kind"] != ("assertion" if report["type"] == "BehaviourFailure" else "exception"):
            return None
        found.append(report)
    return found


def judge(folder: pathlib.Path, base_total: int | None = None) -> tuple[str, str]:
    """(verdict, detail) of one result folder."""
    infra = "INFRASTRUCTURE FAILURE"
    code_file, text_file = folder / "exit", folder / "result.txt"
    if not code_file.is_file() or not code_file.read_text().strip():
        return infra, "no exit code"
    code = code_file.read_text().strip()
    text = text_file.read_text(errors="replace") if text_file.is_file() else ""
    if code not in ("0", "1"):
        last = next((line.strip() for line in reversed(text.splitlines()) if line.strip()), "no output")
        return infra, f"exit {code}: {last[:160]}"
    if not text.strip():
        return infra, f"exit {code} without output"
    summaries = SUMMARY.findall(text)
    if len(summaries) != 1:
        return infra, f"exit {code} with {len(summaries)} summaries"
    passed, total = map(int, summaries[0])
    fails = reports(text)
    if fails is None:
        return infra, "a failure report that cannot be read"
    if (total == 0 or total - passed != len(fails) or len(FAIL.findall(text)) < len(fails)
            or (code == "0") != (passed == total)):
        return infra, f"exit {code}, {passed}/{total} passed and {len(fails)} reported failures do not add up"
    if base_total is not None and total != base_total:
        return infra, f"{total} checks ran, the base runs {base_total}"
    base = folder.name == "base"
    if code == "0":
        return ("passed" if base else "SURVIVED"), f"{passed}/{total} checks"
    assertions = [f["check"] for f in fails if f["kind"] == "assertion"]
    thrown = collections.Counter(f["type"].rsplit(".", 1)[-1] for f in fails if f["kind"] == "exception")
    also = ", ".join(f"{n} x {name}" for name, n in thrown.most_common())
    if not assertions:
        return ("FAILED" if base else "CRASHED"), f"only exceptions: {also} in {fails[0]['check'][:110]}"
    names = "; ".join(name[:110] for name in assertions[:2])
    return ("FAILED" if base else "KILLED"), f"{len(assertions)} by assertion{f' ({also})' if also else ''}: {names}"


def total_of(folder: pathlib.Path) -> int | None:
    text_file = folder / "result.txt"
    found = SUMMARY.findall(text_file.read_text(errors="replace")) if text_file.is_file() else []
    return int(found[0][1]) if len(found) == 1 else None


def main(argv: list[str]) -> int:
    out, names = pathlib.Path(argv[0]), argv[1:]
    base_total = total_of(out / "base") if "base" in names else None
    verdicts = {}
    for name in names:
        result, why = judge(out / name, base_total)
        verdicts[name] = result
        print(f"{name:<5} {result:<9} {why}")
    mutants = [n for n in names if n != "base"]
    of = lambda verdict: [n for n in mutants if verdicts[n] == verdict]
    broken = [n for n in names if verdicts[n].startswith("INFRA")]
    survived, crashed = of("SURVIVED"), of("CRASHED")
    print(f"generated {len(mutants)}, killed {len(of('KILLED'))}, survived {len(survived)}, "
          f"crashed {len(crashed)}, infrastructure failures {len([n for n in broken if n != 'base'])}, "
          f"base {verdicts.get('base', 'not run')}")
    if broken:
        print(f"INFRASTRUCTURE FAILURE, these prove nothing: {' '.join(broken)}", file=sys.stderr)
    if verdicts.get("base") == "FAILED":
        print("CONTROL FAILED: the unmutated base does not pass", file=sys.stderr)
    if survived:
        print(f"SURVIVED: {' '.join(survived)}", file=sys.stderr)
    if crashed:
        print(f"CRASHED, no expect() failed: {' '.join(crashed)}", file=sys.stderr)
    if broken:
        return 4
    return 1 if survived or crashed or verdicts.get("base") == "FAILED" else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
