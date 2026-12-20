#!/usr/bin/env python3
"""The law of the selection by diff, and the mutants that prove the law can fail.

`scripts/classify-diff.py` decides when a diff pays less than the whole gate,
and `scripts/verify-all.sh --by-diff` acts on that decision. Both fail CLOSED,
and a guard that has never been seen red certifies nothing, so this file holds:

  1. the law, against an oracle that does not share the classifier's code: it
     enumerates EVERY tracked path of the tree and states, from its own
     literal list, which ones may pay less. Nothing else in the tree may;
  2. the synthetic diffs, run through real git, that show a path no class
     names, a script of the gate, the classifier, an untracked file and an
     unreadable base each pay the complete gate;
  3. the same decisions through `verify-all.sh --by-diff --list` in a scratch
     repository, including a classifier that is missing or that contradicts
     itself;
  4. one mutant per branch the classifier and the script added. Each mutant
     is applied to a COPY of the file, the law runs against the copy, and a
     mutant the law does not kill fails this run.

Run: python3 scripts/test_classify_diff.py
"""

from __future__ import annotations

import contextlib
import importlib.util
import io
import os
import shutil
import subprocess
import sys
import tempfile
import unittest
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
CLASSIFIER = Path(os.environ.get("CLASSIFY_DIFF_UNDER_TEST", REPO / "scripts" / "classify-diff.py"))
VERIFY_ALL = Path(os.environ.get("VERIFY_ALL_UNDER_TEST", REPO / "scripts" / "verify-all.sh"))
UNDER_MUTATION = "CLASSIFY_DIFF_UNDER_TEST" in os.environ or "VERIFY_ALL_UNDER_TEST" in os.environ

# The oracle: what may pay less, written out by hand and not read from the
# classifier. A path is here because a human decided what reads it.
ORACLE_REDUCED_LITERAL = frozenset({
    "pipelinek/contract/published-contract-exceptions.json",
    "pipelinek/contract/published-contract-maturity.json",
    "pipelinek/contract/reception-contract.json",
    "RELEASE-SIGNING.md",
    "README-INSTALL.md",
    "README.es.md",
    "AGENTS.md",
})
ORACLE_REDUCED_DOCS_DIRECTORY = "docs/"

# The scratch repositories are made and read with the plain git binary: a
# commit-policy wrapper earlier in the PATH judges every call and costs more
# than the law does, and it has nothing to say about a repository that exists
# for a few seconds.
if Path("/usr/bin/git").exists():
    os.environ["PATH"] = "/usr/bin:" + os.environ.get("PATH", "")

GIT_ENV = {
    **os.environ,
    "GIT_AUTHOR_NAME": "law", "GIT_AUTHOR_EMAIL": "law@example.invalid",
    "GIT_COMMITTER_NAME": "law", "GIT_COMMITTER_EMAIL": "law@example.invalid",
}


def load_classifier():
    spec = importlib.util.spec_from_file_location("classify_diff_under_test", CLASSIFIER)
    module = importlib.util.module_from_spec(spec)
    # dataclasses resolves the class's module through sys.modules while the
    # module is still executing, so it must be registered before exec_module.
    sys.modules[spec.name] = module
    spec.loader.exec_module(module)
    return module


def git(cwd: Path, *args: str) -> str:
    return subprocess.run(
        ["git", "-C", str(cwd), "-c", "commit.gpgsign=false", *args],
        check=True, capture_output=True, text=True, env=GIT_ENV,
    ).stdout


def tracked_paths() -> list[str]:
    return [p for p in git(REPO, "ls-files").splitlines() if p]


def oracle_says_reduced(path: str) -> bool:
    if path in ORACLE_REDUCED_LITERAL:
        return True
    return path.startswith(ORACLE_REDUCED_DOCS_DIRECTORY) and path.endswith(".md")


class ClassifierLaw(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.c = load_classifier()

    def one(self, path: str, status: str = "M", version_diff=None):
        return self.c.classify([self.c.Change(status, path)], version_diff)

    # --- 1. the oracle over the whole tree -------------------------------------

    def test_only_the_oracle_paths_of_the_whole_tree_pay_less(self):
        paths = tracked_paths()
        self.assertGreater(len(paths), 500, "the tree enumeration is suspiciously small")
        wrong = []
        for path in paths:
            expected = oracle_says_reduced(path)
            got = not self.one(path).is_full
            if got != expected:
                wrong.append((path, "reduced" if got else "full"))
        self.assertEqual([], wrong[:10], f"{len(wrong)} paths disagree with the oracle")

    def test_every_declared_path_exists_and_its_reader_exists(self):
        tracked = set(tracked_paths())
        for path, runs in self.c.CONTRACT_READERS.items():
            self.assertIn(path, tracked, f"a declared contract file is not in the tree: {path}")
            for run in runs:
                for pattern in run.split(" --tests ")[1:]:
                    name = pattern.lstrip("*")
                    found = subprocess.run(
                        ["git", "-C", str(REPO), "grep", "-l", f"class {name}\\b", "--", "*.kt"],
                        capture_output=True, text=True,
                    ).stdout
                    self.assertTrue(found.strip(), f"{path} is read by {name}, which is not in the tree")
        for path in self.c.DRIFT_DOCUMENTS | self.c.DOCUMENTS:
            self.assertIn(path, tracked, f"a declared document is not in the tree: {path}")

    def test_the_contract_directory_holds_nothing_the_declaration_does_not_name(self):
        for path in tracked_paths():
            if path.startswith("pipelinek/contract/") and path not in ORACLE_REDUCED_LITERAL:
                self.assertTrue(self.one(path).is_full, f"{path} is a contract-looking path nobody declared")

    def test_the_readme_the_integration_lane_reads_pays_everything(self):
        self.assertTrue(self.one("README.md").is_full)

    # --- 2. fail closed, path by path ---------------------------------------------

    def test_the_gate_itself_and_the_classifier_pay_everything(self):
        for path in (
            "scripts/verify-all.sh", "scripts/classify-diff.py", "scripts/test_classify_diff.py",
            "scripts/release/publish-tag.sh", "scripts/check-budgets.py",
            "pipelinek/settings.gradle.kts", "pipelinek/pipeline-release/build.gradle.kts",
            "pipelinek/pipeline-domain/src/main/kotlin/A.kt", "pipelinek/gradle/wrapper/gradle-wrapper.properties",
            "docs/not-markdown.sh", "docs", "RELEASE-SIGNING.md.bak", "pipelinek/contract/other.json",
            "pipelinek/contract/reception-contract.json.orig",
        ):
            self.assertTrue(self.one(path).is_full, path)

    def test_one_unclassified_path_among_classified_ones_pays_everything(self):
        plan = self.c.classify([
            self.c.Change("M", "docs/local-automation.md"),
            self.c.Change("M", "pipelinek/contract/reception-contract.json"),
            self.c.Change("M", "pipelinek/pipeline-domain/src/main/kotlin/A.kt"),
        ], None)
        self.assertTrue(plan.is_full)
        self.assertIn("A.kt", plan.full_reason)

    def test_an_empty_diff_classifies_nothing(self):
        self.assertTrue(self.c.classify([], None).is_full)

    def test_only_edits_and_additions_of_declared_paths_are_admitted(self):
        for status in ("D", "R", "C", "T", "U", "?"):
            self.assertTrue(self.one("docs/local-automation.md", status).is_full, status)
        self.assertFalse(self.one("docs/local-automation.md", "A").is_full)

    def test_a_contract_file_added_or_removed_is_not_an_edit(self):
        for status in ("A", "D"):
            self.assertTrue(self.one("pipelinek/contract/reception-contract.json", status).is_full)

    def test_a_contract_edit_pays_the_law_that_reads_it(self):
        plan = self.one("pipelinek/contract/published-contract-exceptions.json")
        self.assertEqual([":pipeline-release:test --tests *PublishedContractLedgerFileTest"], plan.runs)
        self.assertEqual([("contract", "pipelinek/contract/published-contract-exceptions.json")], plan.classes)

    def test_a_document_the_drift_laws_read_pays_them_and_one_they_do_not_pays_none(self):
        self.assertEqual(1, len(self.one("AGENTS.md").runs))
        self.assertEqual([], self.one("docs/local-automation.md").runs)
        self.assertEqual([], self.one("RELEASE-SIGNING.md").runs)

    def test_the_runs_of_one_task_are_merged_and_not_repeated(self):
        plan = self.c.classify([
            self.c.Change("M", "AGENTS.md"),
            self.c.Change("M", "pipelinek/contract/published-contract-maturity.json"),
        ], None)
        tasks = [run.split(" ")[0] for run in plan.runs]
        self.assertEqual(len(tasks), len(set(tasks)), plan.runs)
        merged = plan.runs[0]
        self.assertEqual(1, merged.count("*MaturityCatalogueDriftTest"), merged)
        self.assertEqual(3, merged.count("--tests"), merged)

    # --- the version line ---------------------------------------------------------

    VERSION_FILE = "pipelinek/build.gradle.kts"

    def bump(self, *lines: str):
        return self.c.classify(
            [self.c.Change("M", self.VERSION_FILE)],
            ["--- a/x", "+++ b/x", "@@ -1 +1 @@", *lines],
        )

    def test_a_bump_of_the_version_line_pays_the_lane_that_reads_it(self):
        plan = self.bump('-version = "0.99.1"', '+version = "0.100.0"')
        self.assertFalse(plan.is_full)
        self.assertEqual([("version-bump", self.VERSION_FILE)], plan.classes)
        self.assertEqual(1, len(plan.runs))
        self.assertIn("DistributionArtifactIntegrationTest", plan.runs[0])

    def test_comment_lines_may_travel_with_the_bump(self):
        plan = self.bump(
            '-version = "0.99.1"',
            "+// The 0.100.0 train opens here.",
            '+version = "0.100.0"',
        )
        self.assertFalse(plan.is_full)

    def test_anything_else_in_the_version_file_pays_everything(self):
        for lines in (
            ('-version = "0.99.1"', '+version = "0.100.0"', '+val x = 1'),
            ('-version = "0.99.1"', '+version = "0.100.0-rc1"'),
            ('-version = "0.99.1"', '+version = "0.99.1"'),
            ('+version = "0.100.0"',),
            ('-version = "0.99.1"',),
            ('-version = "0.99.1"', '-version = "0.99.2"', '+version = "0.100.0"'),
            ('-  version = "0.99.1"', '+  version = "0.100.0"'),
            ('-version = "0.99.1"', '+version = "0.100.0" // sneaky'),
            ('+// only a comment',),
        ):
            self.assertTrue(self.bump(*lines).is_full, lines)

    def test_the_header_of_the_diff_is_not_a_changed_line(self):
        plan = self.c.classify(
            [self.c.Change("M", self.VERSION_FILE)],
            ["--- a/pipelinek/build.gradle.kts", "+++ b/pipelinek/build.gradle.kts", "@@ -1 +1 @@",
             '-version = "0.99.1"', '+version = "0.100.0"'],
        )
        self.assertFalse(plan.is_full)

    def test_an_unreadable_version_diff_pays_everything(self):
        self.assertTrue(self.c.classify([self.c.Change("M", self.VERSION_FILE)], None).is_full)

    def test_the_version_file_added_is_not_a_bump(self):
        plan = self.c.classify(
            [self.c.Change("A", self.VERSION_FILE)],
            ["@@ -1 +1 @@", '-version = "0.99.1"', '+version = "0.100.0"'],
        )
        self.assertTrue(plan.is_full)

    # --- the shape of the answer ---------------------------------------------------

    def test_a_reduced_answer_says_what_it_did_not_measure(self):
        text = self.c.render(self.one("docs/local-automation.md"), "origin/main")
        lines = text.splitlines()
        self.assertTrue(lines[0].startswith("REDUCED\t"))
        not_measured = [line for line in lines if line.startswith("NOT_MEASURED\t")]
        self.assertGreaterEqual(len(not_measured), 2)
        self.assertIn("not the complete gate", text)

    def test_a_full_answer_is_one_line_with_its_reason(self):
        text = self.c.render(self.one("scripts/verify-all.sh"), "origin/main")
        self.assertEqual(1, len(text.splitlines()))
        self.assertTrue(text.startswith("FULL\t"))
        self.assertIn("scripts/verify-all.sh", text)


class SyntheticDiffsThroughGit(unittest.TestCase):
    """The decisions over real git diffs, in a scratch repository."""

    @classmethod
    def setUpClass(cls):
        cls.root = Path(tempfile.mkdtemp(prefix="classify-diff-law."))
        git(cls.root, "init", "-q", "-b", "main")
        cls.write("docs/local-automation.md", "doc\n")
        cls.write("README.md", "readme\n")
        cls.write("pipelinek/contract/reception-contract.json", "{}\n")
        cls.write("pipelinek/build.gradle.kts", '// header\nversion = "0.99.1"\nval keep = 1\n')
        cls.write("scripts/verify-all.sh", "#!/bin/sh\n")
        cls.write("pipelinek/pipeline-domain/src/main/kotlin/A.kt", "class A\n")
        git(cls.root, "add", "-A")
        git(cls.root, "commit", "-q", "-m", "chore: base")
        git(cls.root, "update-ref", "refs/remotes/origin/main", "HEAD")

    @classmethod
    def tearDownClass(cls):
        shutil.rmtree(cls.root, ignore_errors=True)

    @classmethod
    def write(cls, rel: str, text: str):
        path = cls.root / rel
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text)

    def setUp(self):
        git(self.root, "reset", "-q", "--hard", "origin/main")
        git(self.root, "clean", "-fdq")

    def decide(self, base: str = "origin/main") -> str:
        """The first word of the answer `classify-diff.py <base>` gives in the scratch repository."""
        classifier = load_classifier()
        output = io.StringIO()
        previous = os.getcwd()
        os.chdir(self.root)
        try:
            with contextlib.redirect_stdout(output):
                self.assertEqual(0, classifier.main(["classify-diff.py", base]))
        finally:
            os.chdir(previous)
        return output.getvalue().splitlines()[0].split("\t")[0]

    def test_a_document_edit_is_reduced(self):
        self.write("docs/local-automation.md", "doc, edited\n")
        self.assertEqual("REDUCED", self.decide())

    def test_a_contract_edit_is_reduced(self):
        self.write("pipelinek/contract/reception-contract.json", '{"a": 1}\n')
        self.assertEqual("REDUCED", self.decide())

    def test_a_version_bump_with_its_comment_is_reduced(self):
        self.write("pipelinek/build.gradle.kts", '// header\n// new train\nversion = "0.100.0"\nval keep = 1\n')
        self.assertEqual("REDUCED", self.decide())

    def test_a_version_bump_that_also_touches_code_is_full(self):
        self.write("pipelinek/build.gradle.kts", '// header\nversion = "0.100.0"\nval keep = 2\n')
        self.assertEqual("FULL", self.decide())

    def test_a_source_edit_is_full(self):
        self.write("pipelinek/pipeline-domain/src/main/kotlin/A.kt", "class A2\n")
        self.assertEqual("FULL", self.decide())

    def test_the_script_of_the_gate_is_full(self):
        self.write("scripts/verify-all.sh", "#!/bin/sh\n# changed\n")
        self.assertEqual("FULL", self.decide())

    def test_an_untracked_file_is_full_even_next_to_a_document_edit(self):
        self.write("docs/local-automation.md", "doc, edited\n")
        self.write("docs/new-note.md", "untracked\n")
        self.assertEqual("FULL", self.decide())

    def test_a_deleted_document_is_full(self):
        (self.root / "docs/local-automation.md").unlink()
        self.assertEqual("FULL", self.decide())

    def test_a_staged_edit_counts_like_an_unstaged_one(self):
        self.write("pipelinek/pipeline-domain/src/main/kotlin/A.kt", "class A3\n")
        git(self.root, "add", "-A")
        self.assertEqual("FULL", self.decide())

    def test_a_committed_change_is_read_against_the_merge_base(self):
        self.write("docs/local-automation.md", "doc, committed\n")
        git(self.root, "commit", "-qam", "docs: edit")
        try:
            self.assertEqual("REDUCED", self.decide())
            self.write("scripts/verify-all.sh", "#!/bin/sh\n# changed\n")
            git(self.root, "commit", "-qam", "chore: gate")
            self.assertEqual("FULL", self.decide())
        finally:
            git(self.root, "reset", "-q", "--hard", "origin/main")

    def test_a_base_that_does_not_exist_is_full(self):
        self.write("docs/local-automation.md", "doc, edited\n")
        self.assertEqual("FULL", self.decide("origin/no-such-branch"))

    def test_an_unchanged_tree_is_full(self):
        self.assertEqual("FULL", self.decide())

    def test_a_directory_that_is_not_a_repository_is_full(self):
        with tempfile.TemporaryDirectory() as bare:
            result = subprocess.run(
                [sys.executable, str(CLASSIFIER), "origin/main"],
                cwd=bare, capture_output=True, text=True,
            )
        self.assertTrue(result.stdout.startswith("FULL\t"), result.stdout)

    def test_a_missing_argument_is_a_misuse_and_not_a_decision(self):
        result = subprocess.run([sys.executable, str(CLASSIFIER)], capture_output=True, text=True)
        self.assertEqual(2, result.returncode)
        self.assertEqual("", result.stdout)


class VerifyAllByDiff(unittest.TestCase):
    """What the gate script does with the decision, without running a stage."""

    FAKE_CLASSIFIERS = {
        "contradicts": "REDUCED\torigin/main\nCLASS\tdocs\tx.md\nFULL\tthe classifier disagrees with itself\n",
        "names no path": "REDUCED\torigin/main\n",
        "not understood": "SOMETHING\telse\n",
    }

    @classmethod
    def setUpClass(cls):
        cls.root = Path(tempfile.mkdtemp(prefix="verify-all-law."))
        git(cls.root, "init", "-q", "-b", "main")
        (cls.root / "scripts").mkdir()
        shutil.copy(VERIFY_ALL, cls.root / "scripts" / "verify-all.sh")
        shutil.copy(CLASSIFIER, cls.root / "scripts" / "classify-diff.py")
        (cls.root / "docs").mkdir()
        (cls.root / "docs" / "note.md").write_text("doc\n")
        (cls.root / "pipelinek").mkdir()
        (cls.root / "pipelinek" / "A.txt").write_text("a\n")
        git(cls.root, "add", "-A")
        git(cls.root, "commit", "-q", "-m", "chore: base")
        git(cls.root, "update-ref", "refs/remotes/origin/main", "HEAD")

    @classmethod
    def tearDownClass(cls):
        shutil.rmtree(cls.root, ignore_errors=True)

    def setUp(self):
        git(self.root, "reset", "-q", "--hard", "origin/main")
        git(self.root, "clean", "-fdq")
        shutil.copy(CLASSIFIER, self.root / "scripts" / "classify-diff.py")

    def run_gate(self, *args: str):
        return subprocess.run(
            ["bash", str(self.root / "scripts" / "verify-all.sh"), *args],
            cwd=self.root, capture_output=True, text=True,
        )

    def decision_line(self, *extra: str) -> str:
        result = self.run_gate("--by-diff", "origin/main", "--list", *extra)
        self.assertEqual(0, result.returncode, result.stderr)
        return next(line for line in result.stdout.splitlines() if line.startswith("by-diff: base="))

    def test_a_document_edit_is_reduced_and_the_list_names_it(self):
        (self.root / "docs" / "note.md").write_text("doc, edited\n")
        line = self.decision_line()
        self.assertIn("decision=REDUCED", line)
        self.assertIn("classes=docs", line)

    def test_a_source_edit_is_the_complete_gate(self):
        (self.root / "pipelinek" / "A.txt").write_text("b\n")
        line = self.decision_line()
        self.assertIn("decision=FULL", line)
        self.assertIn("pipelinek/A.txt", line)

    def test_a_classifier_that_is_missing_is_the_complete_gate_with_a_reason(self):
        (self.root / "docs" / "note.md").write_text("doc, edited\n")
        (self.root / "scripts" / "classify-diff.py").unlink()
        line = self.decision_line()
        self.assertIn("decision=FULL", line)
        self.assertNotIn('reason=""', line)

    def test_a_classifier_that_contradicts_itself_or_is_not_understood_is_the_complete_gate(self):
        for name, answer in self.FAKE_CLASSIFIERS.items():
            (self.root / "scripts" / "classify-diff.py").write_text(
                f"import sys\nsys.stdout.write({answer!r})\n"
            )
            self.assertIn("decision=FULL", self.decision_line(), name)

    def test_by_diff_takes_no_other_selection(self):
        for extra in (("--stage", "1"), ("--module", ":x"), ("--test", "*X")):
            result = self.run_gate("--by-diff", "origin/main", *extra)
            self.assertEqual(2, result.returncode, extra)
            self.assertIn("--by-diff chooses the selection itself", result.stderr)

    def test_by_diff_without_a_base_is_a_misuse(self):
        self.assertEqual(2, self.run_gate("--by-diff").returncode)


@unittest.skipIf(UNDER_MUTATION, "a mutant is judged by the law, not by the mutants")
class MutantsAreKilled(unittest.TestCase):
    """One mutant per branch this change added. A mutant the law does not kill fails."""

    CLASSIFIER_MUTANTS = [
        ("an empty diff is reduced", "    if not changes:\n", "    if False:\n"),
        ("deletions are admitted", 'if status not in ("M", "A"):', 'if status not in ("M", "A", "D"):'),
        ("a contract file may be added", 'if status != "M":\n                return Plan(full_reason=f"{path}: a contract', 'if False:\n                return Plan(full_reason=f"{path}: a contract'),
        ("any markdown under any name is a document", "return path.startswith(DOCUMENT_DIRECTORY) and path.endswith(DOCUMENT_SUFFIX)", "return path.startswith(DOCUMENT_DIRECTORY) or path.endswith(DOCUMENT_SUFFIX)"),
        ("the drift laws are not paid", "            if path in DRIFT_DOCUMENTS:\n                runs.append(DRIFT_LAW)", "            if False:\n                runs.append(DRIFT_LAW)"),
        ("the unclassified path is let through", 'return Plan(full_reason=f"{path}: no class names this path, so the whole gate is due")', "continue"),
        ("a candidate suffix is a version", 'VERSION_LINE = re.compile(r\'^version = "\\d+\\.\\d+\\.\\d+"$\')', 'VERSION_LINE = re.compile(r\'^version = ".*"$\')'),
        ("one removed or one added is enough", "if len(removed) != 1 or len(added) != 1:", "if len(removed) != 1 and len(added) != 1:"),
        ("a bump to the same value", "if removed == added:", "if False:"),
        ("a non-comment line is skipped", "        return f\"the diff of {VERSION_FILE} changes a line that is neither the version nor a comment\"", "        continue"),
        ("the diff header counts as hunk", "        if not in_hunk or not line or line[0] not in \"+-\":", "        if not line or line[0] not in \"+-\":"),
        ("the version file added is a bump", 'elif path == VERSION_FILE and status == "M":', "elif path == VERSION_FILE:"),
        ("an unreadable version diff is a bump", 'else f"the diff of {VERSION_FILE} could not be read"', "else None"),
        ("an untracked file is not a change", 'changes.append(Change("?", untracked))', "pass"),
        ("a failing git is a reduced run", 'plan = Plan(full_reason=f"the diff against {base} could not be read: {error}")', "plan = Plan()"),
        ("a task is run twice", "if pattern not in patterns_by_task[task]:", "if True:"),
        ("the answer hides what it did not measure", '    lines.append(f"NOT_MEASURED\\t{NOT_MEASURED_ALWAYS}")\n', ""),
        ("the contract run is not named", '":pipeline-release:test --tests *PublishedContractLedgerFileTest",', '":pipeline-release:test --tests *ReceptionContractTest",'),
        ("the staged diff is not read", '"diff", "--name-status", "--no-renames", "-z", merge_base)', '"diff", "--name-status", "--no-renames", "-z", merge_base + "..HEAD")'),
    ]

    VERIFY_MUTANTS = [
        ("the classifier is not asked for what it did not say", 'elif [[ -z "$by_diff_full_reason" ]]; then', "elif false; then"),
        ("a contradiction is reduced", 'by_diff_first" == REDUCED$\'\\t\'* && -z "$by_diff_full_reason" && "$by_diff_paths" -gt 0', 'by_diff_first" == REDUCED$\'\\t\'* && "$by_diff_paths" -gt 0'),
        ("a reduced run without a path", '-z "$by_diff_full_reason" && "$by_diff_paths" -gt 0', '-z "$by_diff_full_reason"'),
        ("by-diff takes other filters", "exit 2\nfi\n\n# --- The state of this run", "true\nfi\n\n# --- The state of this run"),
        ("by-diff takes no base", "--by-diff takes the base ref of the diff\\n' >&2\n                exit 2", "--by-diff takes the base ref of the diff\\n' >&2\n                true"),
    ]

    def judge(self, name: str, source: Path, old: str, new: str, variable: str, laws: list[str]) -> bool:
        """Whether the law, run over the mutated COPY, fails. The cheap laws go first."""
        text = source.read_text()
        self.assertEqual(1, text.count(old), f"mutant {name!r}: the text it mutates is not there exactly once")
        if not laws:
            raise RuntimeError(f"{name}: did not measure (no law was run)")
        with tempfile.TemporaryDirectory() as scratch:
            mutated = Path(scratch) / source.name
            mutated.write_text(text.replace(old, new))
            for law in laws:
                result = subprocess.run(
                    [sys.executable, str(Path(__file__).resolve()), law],
                    env={**GIT_ENV, variable: str(mutated)}, capture_output=True, text=True,
                )
                # Only a failed assertion kills: under mutation the runner
                # answers 3 for that alone, and any other non-zero answer --
                # a copy that does not load, an executor error, a selection
                # that ran no case -- measured nothing and earns no credit.
                if result.returncode == 3:
                    return True
                if result.returncode != 0:
                    raise RuntimeError(f"{name}: {law} did not measure (exit {result.returncode})")
        return False

    def survivors(self, mutants, source: Path, variable: str, laws: list[str]) -> list[str]:
        with ThreadPoolExecutor(max_workers=4) as pool:
            verdicts = list(pool.map(
                lambda m: self.judge(m[0], source, m[1], m[2], variable, laws), mutants,
            ))
        return [m[0] for m, killed in zip(mutants, verdicts) if not killed]

    def test_an_unchanged_copy_is_not_a_kill(self):
        source = CLASSIFIER.read_text()
        self.assertFalse(self.judge(
            "an unchanged copy", CLASSIFIER, source, source,
            "CLASSIFY_DIFF_UNDER_TEST", ["ClassifierLaw", "SyntheticDiffsThroughGit"],
        ))

    def test_a_copy_that_does_not_load_is_not_measured_not_killed(self):
        source = CLASSIFIER.read_text()
        with self.assertRaisesRegex(RuntimeError, "did not measure"):
            self.judge(
                "a copy that does not load", CLASSIFIER, source,
                'raise ImportError("diagnostic")\n',
                "CLASSIFY_DIFF_UNDER_TEST", ["ClassifierLaw"],
            )

    def test_a_selection_that_measures_nothing_is_not_measured(self):
        # Under mutation this class is skipped as a whole, so selecting only
        # it runs cases that measure nothing: no credit may come out of it.
        source = CLASSIFIER.read_text()
        with self.assertRaisesRegex(RuntimeError, "did not measure"):
            self.judge(
                "a selection that measures nothing", CLASSIFIER, source, source,
                "CLASSIFY_DIFF_UNDER_TEST", ["MutantsAreKilled"],
            )

    def test_every_mutant_of_the_classifier_is_killed(self):
        self.assertEqual([], self.survivors(
            self.CLASSIFIER_MUTANTS, CLASSIFIER, "CLASSIFY_DIFF_UNDER_TEST",
            ["ClassifierLaw", "SyntheticDiffsThroughGit"],
        ), "mutants the law did not kill")

    def test_every_mutant_of_the_script_is_killed(self):
        self.assertEqual([], self.survivors(
            self.VERIFY_MUTANTS, VERIFY_ALL, "VERIFY_ALL_UNDER_TEST", ["VerifyAllByDiff"],
        ), "mutants the law did not kill")


if __name__ == "__main__":
    # No argument: the law, which stage 1 pays. `--mutants`: the mutants, which
    # stage 5 pays. A class name selects that class (the mutation judge asks
    # for the law and nothing else, so a mutant is never judged by mutants).
    arguments = sys.argv[1:]
    if arguments == ["--mutants"]:
        selected = [MutantsAreKilled]
    elif arguments:
        selected = [globals()[name] for name in arguments]
    else:
        selected = [ClassifierLaw, SyntheticDiffsThroughGit, VerifyAllByDiff]
    suite = unittest.TestSuite(unittest.defaultTestLoader.loadTestsFromTestCase(c) for c in selected)
    result = unittest.TextTestRunner(verbosity=0, stream=sys.stdout).run(suite)
    if result.wasSuccessful() and arguments == ["--mutants"]:
        count = len(MutantsAreKilled.CLASSIFIER_MUTANTS) + len(MutantsAreKilled.VERIFY_MUTANTS)
        print(f"selection by diff: {count} mutants, every one killed by the law")
    elif result.wasSuccessful() and not arguments:
        print(f"selection by diff: {result.testsRun} laws held")
    if UNDER_MUTATION:
        # The judge reads these codes: 3 is a failed assertion and nothing
        # else; 2 is a run that measured nothing (an error, a skipped case
        # or no case at all), so it can neither kill nor spare a mutant.
        if result.errors or result.skipped or not result.testsRun:
            sys.exit(2)
        if result.failures:
            sys.exit(3)
    sys.exit(0 if result.wasSuccessful() else 1)
