#!/usr/bin/env python3
"""Checks of the mutation runner itself: run.sh with a fake docker, so no container and no Groovy.

    python3 tests/mutation/test_runner.py

The fake docker answers per mutant with a given exit code and output. The runner used to call a mutant
killed whenever the exit code was neither 0 nor 3, so a container that never started (125) or a script that
did not compile (1, no summary) counted as proof.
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


def suite(passed: int, total: int, *fails: str) -> str:
    return "".join(f"FAIL  {f}\n        expected something else\n" for f in fails) + \
        f"\n  result  : {passed}/{total} checks passed\n"


PASS = (0, suite(5, 5))
KILL = (1, suite(4, 5, "a behaviour"))


class Runner(unittest.TestCase):
    def setUp(self):
        self.tmp = pathlib.Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.tmp)
        # A copy, so the test never disturbs the results of a real run.
        self.repo = self.tmp / "repo"
        shutil.copytree(ROOT / "drivers", self.repo / "drivers")
        shutil.copytree(ROOT / "tests", self.repo / "tests", ignore=shutil.ignore_patterns("out", "__pycache__"))
        docker = self.tmp / "bin/docker"
        docker.parent.mkdir()
        docker.write_text(FAKE)
        docker.chmod(0o755)
        self.ids = self.buildable()

    def buildable(self) -> list[str]:
        """Two mutants whose anchors fit, so these checks do not depend on which ids exist."""
        text = (ROOT / mutants.DRIVER).read_text()
        return [n for n, (_, anchor, _r) in mutants.MUTANTS.items() if text.count(anchor) == 1][:2]

    def run_with(self, *results, args=None, base=PASS):
        plan = {"base": base, **dict(zip(self.ids, results))}
        (self.tmp / "plan.json").write_text(json.dumps(plan))
        env = {**os.environ, "PATH": f"{self.tmp / 'bin'}:{os.environ['PATH']}", "FAKE_PLAN": str(self.tmp / "plan.json")}
        done = subprocess.run(["bash", str(self.repo / "tests/mutation/run.sh"),
                               *(self.ids[:len(results)] if args is None else args)],
                              env=env, capture_output=True, text=True)
        return done.returncode, done.stdout + done.stderr

    def test_every_mutant_killed(self):
        code, out = self.run_with(KILL, KILL)
        self.assertEqual(code, 0, out)
        self.assertIn("killed 2, survived 0, infrastructure failures 0, base passed", out)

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
            "only broken code": (1, "FAIL  a\n        No signature of method: x.y() is applicable\n" + suite(4, 5)),
        }
        for what, result in cases.items():
            with self.subTest(what):
                code, out = self.run_with(KILL, result)
                self.assertEqual(code, 4, out)
                self.assertIn(f"prove nothing: {self.ids[1]}", out)
                self.assertIn("killed 1, survived 0, infrastructure failures 1", out)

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


if __name__ == "__main__":
    unittest.main()
