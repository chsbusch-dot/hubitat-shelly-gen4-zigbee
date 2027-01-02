#!/usr/bin/env python3
"""Checks of the mutation runner itself: run.sh with a fake docker or a fake groovy, so no container and no Groovy.

    python3 tests/mutation/test_runner.py

The fakes answer per mutant with a given exit code and output, and every check runs in both modes. The runner used to call a mutant
killed whenever the exit code was neither 0 nor 3, so a container that never started (125) or a script that
did not compile (1, no summary) counted as proof. Later a check that only threw a NullPointerException did.
"""
from __future__ import annotations

import json
import os
import pathlib
import shutil
import subprocess
import sys
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "tests/mutation"))
import mutants  # noqa: E402

FAKE = """#!/usr/bin/env python3
import json, os, sys
name = sys.argv[sys.argv.index("-w") + 1].rsplit("/", 1)[1]
code, text = json.load(open(os.environ["FAKE_PLAN"]))[name]
sys.stdout.write(text)
sys.exit(code)
"""

# MODE=direct. The mutant is the current folder. Exit 3 in the plan means that the stubs do not compile, 124 that
# the suite never ends. Each call leaves a line in $FAKE_CALLS.
FAKE_GROOVY = """#!/usr/bin/env python3
import json, os, pathlib, sys, time
tool, here = pathlib.Path(sys.argv[0]).name, pathlib.Path.cwd()
classes = sys.argv[sys.argv.index("-d" if tool == "groovyc" else "-cp") + 1]
with open(os.environ["FAKE_CALLS"], "a") as calls:
    calls.write(json.dumps({"tool": tool, "mutant": here.name, "classes": classes, "tmp": os.environ["TMPDIR"],
                            "java": os.environ["JAVA_OPTS"], "tz": os.environ["TZ"],
                            "found": sorted(os.listdir(classes))}) + "\\n")
code, text = json.load(open(os.environ["FAKE_PLAN"]))[here.name]
if tool == "groovyc":
    pathlib.Path(classes, here.name + ".class").touch()
    if code != 3:
        sys.exit(0)
if code == 124:
    time.sleep(60)
sys.stdout.write(text)
sys.exit(code)
"""


def failure(check: str, thrown: str = "BehaviourFailure", message: str = "expected something else") -> str:
    """One failed check as tests/groovy/CheckHarness.groovy prints it."""
    kind = "assertion" if thrown == "BehaviourFailure" else "exception"
    shown = message if kind == "assertion" else f"[{thrown}] {message}"
    report = {"check": check, "kind": kind, "type": thrown, "message": message, "at": "driver_tests.groovy:1"}
    return f"FAIL  {check}\n        {shown}\n@@FAIL {json.dumps(report)}\n"


def suite(passed: int, total: int, *fails: str) -> str:
    return "".join(f if "@@FAIL" in f else failure(f) for f in fails) + \
        f"\n  result  : {passed}/{total} checks passed\n"


PASS = (0, suite(5, 5))
KILL = (1, suite(4, 5, "a behaviour"))
NPE = failure("a behaviour", "java.lang.NullPointerException", "Cannot get property 'change' on null object")


class Runner(unittest.TestCase):
    MODE = "docker"
    FAKES = {"docker": FAKE}

    def setUp(self):
        self.tmp = pathlib.Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.tmp)
        # A copy, so the test never disturbs the results of a real run.
        self.repo = self.tmp / "repo"
        shutil.copytree(ROOT / "drivers", self.repo / "drivers")
        shutil.copytree(ROOT / "tests", self.repo / "tests", ignore=shutil.ignore_patterns("out", "__pycache__"))
        (self.tmp / "bin").mkdir()
        for name, text in self.FAKES.items():
            tool = self.tmp / "bin" / name
            tool.write_text(text)
            tool.chmod(0o755)
        self.ids = self.buildable()

    def buildable(self) -> list[str]:
        """Two mutants whose anchors fit, so these checks do not depend on which ids exist."""
        text = (ROOT / mutants.DRIVER).read_text()
        return [n for n, (_, anchor, _r) in mutants.MUTANTS.items() if text.count(anchor) == 1][:2]

    def run_with(self, *results, args=None, base=PASS, **extra):
        plan = {"base": base, **dict(zip(self.ids, results))}
        (self.tmp / "plan.json").write_text(json.dumps(plan))
        env = {**os.environ, "PATH": f"{self.tmp / 'bin'}:{os.environ['PATH']}", "MODE": self.MODE,
               "FAKE_PLAN": str(self.tmp / "plan.json"), "FAKE_CALLS": str(self.tmp / "calls"), **extra}
        done = subprocess.run(["bash", str(self.repo / "tests/mutation/run.sh"),
                               *(self.ids[:len(results)] if args is None else args)],
                              env=env, capture_output=True, text=True)
        return done.returncode, done.stdout + done.stderr

    def test_every_mutant_killed(self):
        code, out = self.run_with(KILL, KILL)
        self.assertEqual(code, 0, out)
        self.assertIn("generated 2, killed 2, survived 0, crashed 0, infrastructure failures 0, base passed", out)

    def test_survivor(self):
        code, out = self.run_with(KILL, PASS)
        self.assertEqual(code, 1, out)
        self.assertIn(f"SURVIVED: {self.ids[1]}", out)

    def test_infrastructure_failures_are_not_kills(self):
        cases = {
            "docker could not start the container": (125, "docker: Error response from daemon\n"),
            "container killed": (137, ""),
            "stub did not compile": (3, "startup failed:\n1 error\n"),
            "test script did not compile": (1, "startup failed:\n1 error\n"),
            "timed out": (143, "FAIL  a behaviour\n        x\n"),
            "failures but no summary": (1, "FAIL  a behaviour\n        x\n"),
            "exit 0 but no summary": (0, ""),
            "exit 0 with failures": (0, suite(4, 5, "a behaviour")),
            "exit 1 with a passing summary": (1, suite(5, 5)),
            "failure without a FAIL line": (1, suite(4, 5)),
            "fewer checks than the base": (1, suite(2, 3, "a behaviour")),
            "two summaries": (1, suite(4, 5, "a behaviour") + suite(5, 5)),
            "no checks at all": (0, suite(0, 0)),
            "a failure without its report line": (1, "FAIL  a behaviour\n        x\n" + suite(4, 5)),
            "a report line cut short": (1, suite(4, 5, "a behaviour").replace('"}\n', "\n")),
            "a report without a class": (1, 'FAIL  a\n        x\n@@FAIL {"check": "a", "kind": "assertion"}\n' + suite(4, 5)),
            "an exception reported as an assertion": (1, suite(4, 5, NPE.replace('"exception"', '"assertion"'))),
        }
        for what, result in cases.items():
            with self.subTest(what):
                code, out = self.run_with(KILL, result)
                self.assertEqual(code, 4, out)
                self.assertIn(f"prove nothing: {self.ids[1]}", out)
                self.assertIn("killed 1, survived 0, crashed 0, infrastructure failures 1", out)

    def test_an_exception_is_not_a_kill(self):
        cases = {
            "NullPointerException": "java.lang.NullPointerException",
            "IndexOutOfBoundsException": "java.lang.IndexOutOfBoundsException",
            "MissingMethodException": "groovy.lang.MissingMethodException",
            "GroovyCastException": "org.codehaus.groovy.runtime.typehandling.GroovyCastException",
            "PowerAssertionError": "org.codehaus.groovy.runtime.powerassert.PowerAssertionError",
            "AssertionError": "java.lang.AssertionError",
            "StackOverflowError": "java.lang.StackOverflowError",
        }
        for short, thrown in cases.items():
            with self.subTest(short):
                code, out = self.run_with(KILL, (1, suite(3, 5, failure("a", thrown), failure("b", thrown))))
                self.assertEqual(code, 1, out)
                self.assertIn(f"CRASHED, no expect() failed: {self.ids[1]}", out)
                self.assertIn(f"only exceptions: 2 x {short} in a", out)
                self.assertIn("killed 1, survived 0, crashed 1, infrastructure failures 0", out)

    def test_an_assertion_next_to_exceptions_is_a_kill(self):
        code, out = self.run_with((1, suite(3, 5, NPE, "the real one")))
        self.assertEqual(code, 0, out)
        self.assertIn("1 by assertion (1 x NullPointerException): the real one", out)

    def test_the_message_does_not_decide(self):
        """An expect() may quote an exception, and an exception may read like an expect()."""
        quoted = failure("a", message="No signature of method: x.y()\nNullPointerException\n[java.lang.Error] x")
        code, out = self.run_with((1, suite(4, 5, quoted)), (1, suite(4, 5, failure("b", "java.lang.Error", "expected 1"))))
        self.assertEqual(code, 1, out)
        self.assertIn("killed 1, survived 0, crashed 1", out)

    def test_a_base_with_only_exceptions_fails(self):
        code, out = self.run_with(KILL, base=(1, suite(4, 5, NPE)))
        self.assertEqual(code, 1, out)
        self.assertIn("CONTROL FAILED", out)

    def test_infrastructure_outranks_survivors_and_crashes(self):
        code, out = self.run_with(PASS, (125, "docker: Error\n"))
        self.assertEqual(code, 4, out)
        self.assertIn(f"SURVIVED: {self.ids[0]}", out)

    def test_the_suite_reports_through_the_harness(self):
        """The judge reads what CheckHarness prints; harness_tests.groovy checks that class with real exceptions."""
        text = (ROOT / "tests/groovy/driver_tests.groovy").read_text()
        self.assertIn("new CheckHarness()", text)
        self.assertNotIn("catch (Throwable", text)
        self.assertIn('"@@FAIL "', (ROOT / "tests/groovy/CheckHarness.groovy").read_text())
        self.assertIn("harness_tests.groovy", (ROOT / "tests/groovy/run.sh").read_text())

    def test_base_must_pass(self):
        code, out = self.run_with(KILL, base=KILL)
        self.assertEqual(code, 1, out)
        self.assertIn("CONTROL FAILED", out)

    def test_base_must_run(self):
        code, out = self.run_with(KILL, base=(125, "docker: Error\n"))
        self.assertEqual(code, 4, out)

    def test_targeted_run_includes_the_base(self):
        code, out = self.run_with(KILL, args=[self.ids[0]], base=KILL)
        self.assertEqual(code, 1, "a failing base must fail a run of one mutant: " + out)

    def test_unknown_mutant(self):
        code, out = self.run_with(args=["M99999"])
        self.assertNotEqual(code, 0, out)
        self.assertIn("no mutant named M99999", out)

    def test_stale_anchor(self):
        driver = self.repo / mutants.DRIVER
        anchor = mutants.MUTANTS[self.ids[0]][1]
        driver.write_text(driver.read_text().replace(anchor, "gone"))
        code, out = self.run_with(KILL)
        self.assertNotEqual(code, 0, out)
        self.assertIn("re-anchor it", out)

    def test_relay_in_configure_is_still_a_mutant(self):
        self.assertIn("configure cycles the relay", mutants.MUTANTS["M03"][0])

    def test_missing_tools_and_unknown_modes_stop_the_run(self):
        empty = self.tmp / "empty"
        empty.mkdir()
        for tool in ("bash", "dirname"):
            (empty / tool).symlink_to(shutil.which(tool))
        code, out = self.run_with(KILL, PATH=str(empty))
        self.assertEqual(code, 2, out)
        self.assertIn(f"{next(iter(self.FAKES))} is required", out)
        code, out = self.run_with(KILL, MODE="dockr")
        self.assertEqual(code, 2, out)
        self.assertFalse((self.repo / "tests/mutation/out").exists())


@unittest.skipUnless(shutil.which("timeout"), "MODE=direct needs the timeout command")
class DirectRunner(Runner):
    """Every check above again without docker, and what the container gave each mutant."""
    MODE = "direct"
    # A docker that is called anyway answers like a container that did not start.
    FAKES = {"groovy": FAKE_GROOVY, "groovyc": FAKE_GROOVY, "docker": "#!/bin/sh\nexit 125\n"}

    def calls(self) -> list[dict]:
        return [json.loads(line) for line in (self.tmp / "calls").read_text().splitlines()]

    def test_every_mutant_has_its_own_folders(self):
        code, out = self.run_with(KILL, KILL, PAR="3", JAVA_OPTS="-Xmx300m")
        self.assertEqual(code, 0, out)
        names, calls = ["base", *self.ids], self.calls()
        self.assertEqual(sorted((c["mutant"], c["tool"]) for c in calls),
                         sorted((n, t) for n in names for t in ("groovy", "groovyc")))
        self.assertEqual(len({c["classes"] for c in calls}), 3)
        self.assertEqual(len({c["tmp"] for c in calls}), 3)
        for call in calls:
            # The suite sees the classes of its own mutant, and the compiler starts with an empty folder.
            self.assertEqual(call["found"], [] if call["tool"] == "groovyc" else [call["mutant"] + ".class"])
            self.assertEqual(call["java"], f"-Xmx300m -Djava.io.tmpdir={call['tmp']}")
            self.assertEqual(call["tz"], "UTC")
            self.assertFalse(os.path.exists(call["tmp"]), "left behind")

    def test_a_mutant_that_never_ends_is_stopped_and_is_not_a_kill(self):
        code, out = self.run_with(KILL, (124, ""), LIMIT="2")
        self.assertEqual(code, 4, out)
        self.assertIn("exit 124", out)
        self.assertIn(f"prove nothing: {self.ids[1]}", out)

    def test_no_temp_folder_is_not_a_kill(self):
        code, out = self.run_with(KILL, TMPDIR=str(self.tmp / "missing"))
        self.assertEqual(code, 4, out)
        self.assertFalse((self.tmp / "calls").exists())


if __name__ == "__main__":
    unittest.main()
