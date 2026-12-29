#!/usr/bin/env python3
"""The plan of the gate and its executor cannot disagree.

The gate resolves what will run before anything runs, `--list` prints that
resolution, and the executor applies the same resolution. This law holds
the three apart with a fake executor: a synthetic tree where every guard
script and the build tool only record that they ran, so the executed
selection and the number of processes can be compared with the printed
plan, option by option, change by change and unknown by unknown.

Run: python3 scripts/test_verify_plan.py
"""

from __future__ import annotations

import os
import re
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
VERIFY_ALL = REPO / "scripts" / "verify-all.sh"
REAL_COPIES = ("read-junit-reports.py", "list-skipped-rows.py", "classify-diff.py")
UNIT_MODULES = ("alpha", "beta")
INTEGRATION_MODULES = ("alpha", "gamma")
MUTANT_MODULES = ("alpha",)
SCRIPT_RE = re.compile(r"scripts/([A-Za-z0-9_-]+\.py)")
RECORD_RE = re.compile(r'plan_stage1_guards\+=\("[^"]*\|scripts/([A-Za-z0-9_-]+\.py)\|')
SEAL_GUARD = "check-seal-adoption.py"
CENSUS_GUARD = "check-budgets.py"

GUARD_STUB = """#!/usr/bin/env python3
import os, sys
with open(os.environ["PLAN_RECORD"], "a", encoding="utf-8") as fh:
    fh.write("guard scripts/NAME " + " ".join(sys.argv[1:]) + "\\n")
EXTRA
"""

GRADLE_STUB = '''#!/usr/bin/env python3
import os, sys
from pathlib import Path

with open(os.environ["PLAN_RECORD"], "a", encoding="utf-8") as fh:
    fh.write("gradle " + " ".join(sys.argv[1:]) + "\\n")

XML = '<testsuite tests="2" failures="0" errors="0" skipped="0"/>'
MUTATIONS = "<mutations><mutation status='KILLED'/></mutations>"
for arg in sys.argv[1:]:
    if not arg.startswith(":"):
        continue
    task, _, lane = arg.rpartition(":")
    module = Path("pipelinek") / task[1:].replace(":", "/")
    if lane in ("test", "integrationTest"):
        results = module / "build" / "test-results" / lane
        results.mkdir(parents=True, exist_ok=True)
        (results / "TEST-A.xml").write_text(XML, encoding="utf-8")
    elif lane == "pitest":
        report = module / "build" / "reports" / "pitest" / "mutations.xml"
        report.parent.mkdir(parents=True, exist_ok=True)
        report.write_text(MUTATIONS, encoding="utf-8")
'''


def git(root, *args):
    subprocess.run(["git", *args], cwd=root, check=True, capture_output=True, text=True)


def build_tree(root: Path) -> None:
    scripts = root / "scripts"
    scripts.mkdir(parents=True)
    shutil.copy(VERIFY_ALL, scripts / "verify-all.sh")
    for name in REAL_COPIES:
        shutil.copy(REPO / "scripts" / name, scripts / name)
    for name in sorted(set(SCRIPT_RE.findall(VERIFY_ALL.read_text(encoding="utf-8"))) - set(REAL_COPIES)):
        stub = GUARD_STUB.replace("NAME", name)
        extra = 'print("reference=contracts:1 unresolved:0")' if name == "check-published-reference.py" else ""
        (scripts / name).write_text(stub.replace("EXTRA", extra), encoding="utf-8")
        (scripts / name).chmod(0o755)
    gradle = root / "pipelinek" / "gradlew"
    gradle.parent.mkdir(parents=True, exist_ok=True)
    gradle.write_text(GRADLE_STUB, encoding="utf-8")
    gradle.chmod(0o755)
    for module in ("alpha", "beta", "gamma"):
        build_file = root / "pipelinek" / module / "build.gradle.kts"
        build_file.parent.mkdir(parents=True, exist_ok=True)
        body = 'plugins { id("info.solidsoft.pitest") }\n' if module in MUTANT_MODULES else "// synthetic\n"
        build_file.write_text(body, encoding="utf-8")
    for module, lane in (("alpha", "test"), ("beta", "test"), ("alpha", "integrationTest"), ("gamma", "integrationTest")):
        source = root / "pipelinek" / module / "src" / lane / "A.kt"
        source.parent.mkdir(parents=True, exist_ok=True)
        source.write_text("package synthetic\n", encoding="utf-8")
    (root / "AGENTS.md").write_text("synthetic\n", encoding="utf-8")
    (root / "docs").mkdir()
    (root / "docs" / "note.md").write_text("doc\n", encoding="utf-8")
    git(root, "init", "-q", "-b", "main")
    ident = ["-c", "user.name=Test", "-c", "user.email=test@example.invalid"]
    git(root, *ident, "add", "-A")
    git(root, *ident, "commit", "-q", "-m", "test: synthetic")
    git(root, "update-ref", "refs/remotes/origin/main", "HEAD")


def run_gate(root: Path, *args: str):
    for name in ("tmp", "state", "runtime"):
        (root / name).mkdir(exist_ok=True)
    env = dict(os.environ)
    env.update(
        PLAN_RECORD=str(root / "record.txt"),
        TMPDIR=str(root / "tmp"),
        XDG_STATE_HOME=str(root / "state"),
        XDG_RUNTIME_DIR=str(root / "runtime"),
    )
    for inherited in ("PIPELINEK_GATE_LOCKED", "PIPELINEK_GATE_BOOK", "PIPELINEK_SEAL_CORPUS"):
        env.pop(inherited, None)
    return subprocess.run(
        ["bash", "scripts/verify-all.sh", *args], cwd=root, env=env,
        capture_output=True, text=True, timeout=180,
    )


def records(root: Path) -> list:
    path = root / "record.txt"
    return path.read_text(encoding="utf-8").splitlines() if path.exists() else []


def guard_names(lines) -> list:
    return sorted(line.split()[1].removeprefix("scripts/") for line in lines if line.startswith("guard "))


def gradle_lines(lines) -> list:
    return [line for line in lines if line.startswith("gradle ")]


def gradle_tasks(lines) -> set:
    return {tok for line in gradle_lines(lines) for tok in line.split() if tok.startswith(":")}


def planned_guards(no_budget: bool = False) -> list:
    names = []
    for line in VERIFY_ALL.read_text(encoding="utf-8").splitlines():
        names.extend(RECORD_RE.findall(line))
    names = [name for name in names if name != SEAL_GUARD]
    if no_budget:
        names = [name for name in names if name != CENSUS_GUARD]
    return names


def parse_plan(stdout: str) -> dict:
    plan = {"stages": [], "counts": {}, "checks": None, "processes": None, "filters": None}
    for line in stdout.splitlines():
        match = re.match(r"  (\d)\. the .* of (\d+) module\(s\)", line)
        if match:
            plan["stages"].append(int(match.group(1)))
            plan["counts"][int(match.group(1))] = int(match.group(2))
            continue
        match = re.match(r"  (\d)\. the checks .* \((\d+) checks\)", line)
        if match:
            plan["stages"].append(int(match.group(1)))
            plan["checks"] = int(match.group(2))
            continue
        match = re.match(r"  (\d)\. ", line)
        if match:
            plan["stages"].append(int(match.group(1)))
            continue
        match = re.match(r"planned processes: (\d+)", line)
        if match:
            plan["processes"] = int(match.group(1))
            continue
        if line.startswith("filters in effect:"):
            plan["filters"] = line
    return plan


def expected_processes(plan: dict, reduced_runs: int = 0) -> int:
    # One build invocation and one reference review for stage 2, one
    # invocation per lane that holds a task, and one process for the mutants
    # of the selection by diff when no module was asked for.
    total = plan["checks"] or 0
    if plan["stages"] == [1]:
        return total + reduced_runs
    if 2 in plan["stages"]:
        total += 2
    for stage in (3, 4):
        if plan["counts"].get(stage, 0) > 0:
            total += 1
    if 5 in plan["stages"]:
        if plan["counts"].get(5, 0) > 0:
            total += 1
        if plan["filters"] is None or "module=none" in plan["filters"]:
            total += 1
    return total


def classifier_runs(root: Path) -> list:
    answer = subprocess.run(
        ["python3", "scripts/classify-diff.py", "origin/main"], cwd=root,
        capture_output=True, text=True, check=True,
    ).stdout
    return [line.split("\t", 1)[1] for line in answer.splitlines() if line.startswith("RUN\t")]


class SyntheticTree(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.root = Path(tempfile.mkdtemp(prefix="verify-plan."))
        build_tree(cls.root)

    @classmethod
    def tearDownClass(cls):
        shutil.rmtree(cls.root, ignore_errors=True)

    def setUp(self):
        git(self.root, "reset", "-q", "--hard", "origin/main")
        git(self.root, "clean", "-fdq")
        shutil.copy(REPO / "scripts" / "classify-diff.py", self.root / "scripts" / "classify-diff.py")
        (self.root / "record.txt").unlink(missing_ok=True)

    def list_plan(self, *args):
        result = run_gate(self.root, *args, "--list")
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        return result, parse_plan(result.stdout)


class PlanListLaw(SyntheticTree):
    def test_plain_list_is_the_whole_plan(self):
        _, plan = self.list_plan()
        self.assertEqual([1, 2, 3, 4, 5], plan["stages"])
        self.assertEqual({3: 2, 4: 2, 5: 1}, plan["counts"])
        self.assertEqual(len(planned_guards()), plan["checks"])
        self.assertEqual(expected_processes(plan), plan["processes"])
        self.assertIsNone(plan["filters"])

    def test_stage_filter_narrows_the_list(self):
        _, plan = self.list_plan("--stage", "1")
        self.assertEqual([1], plan["stages"])
        self.assertEqual(plan["checks"], plan["processes"])
        _, plan = self.list_plan("--stage", "3")
        self.assertEqual([1, 2, 3], plan["stages"])
        self.assertEqual(expected_processes(plan), plan["processes"])

    def test_module_filter_narrows_the_list(self):
        _, plan = self.list_plan("--stage", "5", "--module", ":alpha")
        self.assertEqual({3: 1, 4: 1, 5: 1}, plan["counts"])
        _, plan = self.list_plan("--stage", "5", "--module", ":beta")
        self.assertEqual({3: 1, 4: 0, 5: 0}, plan["counts"])
        self.assertEqual(expected_processes(plan), plan["processes"])

    def test_unknown_module_plans_zero(self):
        _, plan = self.list_plan("--stage", "5", "--module", ":nope")
        self.assertEqual({3: 0, 4: 0, 5: 0}, plan["counts"])
        self.assertEqual(expected_processes(plan), plan["processes"])
        self.assertIn("module=:nope", plan["filters"])

    def test_no_budget_removes_exactly_one_check(self):
        _, plain = self.list_plan()
        _, plan = self.list_plan("--no-budget")
        self.assertEqual(len(planned_guards(no_budget=True)), plan["checks"])
        self.assertEqual(plain["checks"] - 1, plan["checks"])
        self.assertEqual(plain["processes"] - 1, plan["processes"])

    def test_test_filter_is_named_and_keeps_every_module_task(self):
        _, plan = self.list_plan("--stage", "3", "--test", "*AMatched*", "--test", "*BOther*")
        self.assertEqual([1, 2, 3], plan["stages"])
        self.assertEqual(2, plan["counts"][3])
        self.assertIn("*AMatched*", plan["filters"])
        self.assertIn("*BOther*", plan["filters"])

    def test_the_list_runs_nothing_and_passes_nothing(self):
        for args in ((), ("--stage", "1"), ("--stage", "5", "--module", ":nope")):
            result = run_gate(self.root, *args, "--list")
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertEqual([], records(self.root))
            for line in result.stdout.splitlines():
                self.assertFalse(line.startswith(("PASS", "FAIL", "REUSED", "REDUCED")), line)

    def test_an_unknown_option_is_a_misuse(self):
        result = run_gate(self.root, "--bogus", "--list")
        self.assertEqual(2, result.returncode)
        self.assertIn("unknown option", result.stderr)


class PlanByDiffLaw(SyntheticTree):
    def test_plain_document_pays_stage_one_only(self):
        (self.root / "docs" / "note.md").write_text("doc, edited\n", encoding="utf-8")
        self.assertEqual([], classifier_runs(self.root))
        result, plan = self.list_plan("--by-diff", "origin/main")
        self.assertIn("decision=REDUCED", result.stdout)
        self.assertEqual([1], plan["stages"])
        self.assertEqual(len(planned_guards()), plan["checks"])
        self.assertEqual(plan["checks"], plan["processes"])

    def test_drift_document_names_the_reads_it_will_pay(self):
        (self.root / "AGENTS.md").write_text("edited\n", encoding="utf-8")
        runs = classifier_runs(self.root)
        self.assertTrue(runs)
        result, plan = self.list_plan("--by-diff", "origin/main")
        self.assertIn("decision=REDUCED", result.stdout)
        self.assertEqual([1], plan["stages"])
        for run in runs:
            self.assertIn(run, result.stdout)
        self.assertEqual(expected_processes(plan, reduced_runs=1), plan["processes"])

    def test_source_edit_pays_the_whole_plan(self):
        source = self.root / "pipelinek" / "alpha" / "src" / "test" / "A.kt"
        source.write_text("package synthetic\n// edited\n", encoding="utf-8")
        result, plan = self.list_plan("--by-diff", "origin/main")
        self.assertIn("decision=FULL", result.stdout)
        self.assertEqual([1, 2, 3, 4, 5], plan["stages"])
        self.assertEqual({3: 2, 4: 2, 5: 1}, plan["counts"])
        self.assertEqual(expected_processes(plan), plan["processes"])

    def test_missing_classifier_pays_the_whole_plan(self):
        (self.root / "scripts" / "classify-diff.py").unlink()
        (self.root / "docs" / "note.md").write_text("doc, edited\n", encoding="utf-8")
        result, plan = self.list_plan("--by-diff", "origin/main")
        self.assertIn("decision=FULL", result.stdout)
        self.assertEqual([1, 2, 3, 4, 5], plan["stages"])
        self.assertEqual(expected_processes(plan), plan["processes"])

    def test_unreadable_classifier_pays_the_whole_plan(self):
        (self.root / "scripts" / "classify-diff.py").write_text(
            "import sys\nsys.stdout.write('SOMETHING\\telse\\n')\n", encoding="utf-8")
        (self.root / "docs" / "note.md").write_text("doc, edited\n", encoding="utf-8")
        result, plan = self.list_plan("--by-diff", "origin/main")
        self.assertIn("decision=FULL", result.stdout)
        self.assertEqual([1, 2, 3, 4, 5], plan["stages"])

    def test_empty_diff_pays_the_whole_plan(self):
        result, plan = self.list_plan("--by-diff", "origin/main")
        self.assertIn("decision=FULL", result.stdout)
        self.assertEqual([1, 2, 3, 4, 5], plan["stages"])
        self.assertEqual(expected_processes(plan), plan["processes"])


class PlanExecutionLaw(SyntheticTree):
    def test_full_run_executes_the_plan_it_printed(self):
        _, plan = self.list_plan()
        result = run_gate(self.root)
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        lines = records(self.root)
        executed = sorted(planned_guards() + ["check-published-reference.py", "test_classify_diff.py"])
        self.assertEqual(executed, guard_names(lines))
        self.assertEqual(plan["processes"], len(lines))
        self.assertEqual(4, len(gradle_lines(lines)))
        self.assertTrue(
            {":alpha:test", ":beta:test", ":alpha:integrationTest", ":gamma:integrationTest",
             ":alpha:pitest", ":pipeline-application:installDist"} <= gradle_tasks(lines))
        verdict = next(line for line in result.stdout.splitlines() if line.startswith("PASS "))
        self.assertIn("tests=declared:4 executed:4 failed:0 skipped:0", verdict)
        self.assertIn("integration=declared:4 executed:4 failed:0 skipped:0", verdict)
        self.assertIn("mutants=run:1 killed:1 survived:0", verdict)

    def test_module_subset_executes_only_its_tasks(self):
        _, plan = self.list_plan("--stage", "5", "--module", ":alpha")
        result = run_gate(self.root, "--stage", "5", "--module", ":alpha")
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        lines = records(self.root)
        self.assertEqual(sorted(planned_guards() + ["check-published-reference.py"]), guard_names(lines))
        self.assertEqual(plan["processes"], len(lines))
        self.assertEqual(
            {":alpha:test", ":alpha:integrationTest", ":alpha:pitest", ":pipeline-application:installDist"},
            gradle_tasks(lines),
        )
        self.assertTrue(any(line.startswith("PASS (subset)") for line in result.stdout.splitlines()))

    def test_an_unselected_lane_never_passes(self):
        result = run_gate(self.root, "--stage", "4", "--module", ":beta")
        self.assertEqual(1, result.returncode, result.stdout)
        self.assertFalse(any(line.startswith("PASS") for line in result.stdout.splitlines()))
        self.assertIn("stage=4", result.stdout)
        lines = records(self.root)
        self.assertIn(":beta:test", gradle_tasks(lines))
        self.assertNotIn(":alpha:integrationTest", gradle_tasks(lines))
        self.assertIn("tests=declared:2 executed:2 failed:0 skipped:0", result.stdout)

    def test_reduced_by_diff_executes_the_reads_it_listed(self):
        (self.root / "AGENTS.md").write_text("edited\n", encoding="utf-8")
        runs = classifier_runs(self.root)
        self.assertTrue(runs)
        _, plan = self.list_plan("--by-diff", "origin/main")
        result = run_gate(self.root, "--by-diff", "origin/main")
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertIn("REDUCED_PASS (by-diff, NOT the gate)", result.stdout)
        lines = records(self.root)
        self.assertEqual(sorted(planned_guards()), guard_names(lines))
        self.assertEqual(plan["processes"], len(lines))
        self.assertEqual(1, len(gradle_lines(lines)))
        for run in runs:
            self.assertIn(run.split()[0], gradle_lines(lines)[0])


if __name__ == "__main__":
    unittest.main()





