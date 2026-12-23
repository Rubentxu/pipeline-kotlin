#!/usr/bin/env python3
"""A failing suite of the worked-out example keeps its reports openable.

Each test stage of the example runs under an interpreter that exits on the
first error. A red suite used to die at the Maven line: the report sat in the
project's results directory and never reached the directory the build serves,
so the failure could not be opened. The stage now captures the command
status, keeps the counts it prints, copies whatever reports the attempt
produced, and only then propagates the failure.

The cases hold the shapes apart: a failure with a report, a failure with no
report at all, a failure whose log carries no counts line, a retry over the
files of an earlier attempt, a copy that cannot be made, and a suite that
ran no test because the machine holds no container engine. The last two are
different absences and the stage must not confuse them: a report that is
present and cannot be copied is an incidence, while a suite that produced
nothing copies nothing and says so by its own line.

The stage fragments are the ones the example declares, extracted as text and
run with a substituted build tool, so the law measures the shell the example
ships and not a copy of it. Nothing here starts the product.

Run: python3 scripts/test_petclinic_example.py
"""

from __future__ import annotations

import os
import subprocess
import sys
import tempfile
import textwrap
import unittest
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
EXAMPLE = REPO / "examples" / "ci-cd" / "petclinic" / "petclinic.pipeline.kts"
SUITES = ("unit", "integration", "containers")

STUB = """#!/bin/bash
case "$STUB_CASE" in
  fail_xml)
    mkdir -p target/surefire-reports
    printf '<testsuite name="Sample" tests="1" failures="1" errors="0" skipped="0"><testcase name="sample"><failure message="boom"/></testcase></testsuite>' > target/surefire-reports/TEST-Sample.xml
    echo OK_Sample
    echo ERR_Sample >&2
    echo "[INFO] Tests run: 1, Failures: 1, Errors: 0, Skipped: 0"
    exit 1
    ;;
  fail_xml_errorlog)
    mkdir -p target/surefire-reports
    printf '<testsuite name="Sample"><testcase name="sample"><failure message="boom"/></testcase></testsuite>' > target/surefire-reports/TEST-Sample.xml
    echo OK_Sample
    echo ERR_Sample >&2
    echo "[ERROR] Tests run: 1, Failures: 1, Errors: 0, Skipped: 0"
    exit 1
    ;;
  fail_no_xml)
    echo OK_Sample
    echo ERR_Sample >&2
    echo "[INFO] Tests run: 1, Failures: 1, Errors: 0, Skipped: 0"
    exit 1
    ;;
  fail_no_counts)
    echo "BUILD FAILURE"
    exit 1
    ;;
  pass_xml)
    mkdir -p target/surefire-reports
    printf '<testsuite name="Sample" tests="1" failures="0" errors="0" skipped="0"><testcase name="sample"/></testsuite>' > target/surefire-reports/TEST-Sample.xml
    echo OK_Sample
    echo ERR_Sample >&2
    echo "[INFO] Tests run: 1, Failures: 0, Errors: 0, Skipped: 0"
    exit 0
    ;;
  skip_no_engine_xml)
    mkdir -p target/surefire-reports
    printf '<testsuite name="Sample" tests="1" failures="0" errors="0" skipped="1"><testcase name="sample"><skipped/></testcase></testsuite>' > target/surefire-reports/TEST-Sample.xml
    echo "Could not find a valid Docker environment. Please check configuration."
    echo "[INFO] Tests run: 1, Failures: 0, Errors: 0, Skipped: 1"
    exit 0
    ;;
  skip_no_engine_no_xml)
    echo "Could not find a valid Docker environment. Please check configuration."
    echo "[INFO] Tests run: 1, Failures: 0, Errors: 0, Skipped: 1"
    exit 0
    ;;
  skip_warning_xml)
    mkdir -p target/surefire-reports
    printf '<testsuite name="Sample" tests="1" failures="0" errors="0" skipped="1"><testcase name="sample"><skipped/></testcase></testsuite>' > target/surefire-reports/TEST-Sample.xml
    echo "[WARNING] Tests run: 1, Failures: 0, Errors: 0, Skipped: 1"
    exit 0
    ;;
  skip_warning_docker_xml)
    mkdir -p target/surefire-reports
    printf '<testsuite name="Sample" tests="1" failures="0" errors="0" skipped="1"><testcase name="sample"><skipped/></testcase></testsuite>' > target/surefire-reports/TEST-Sample.xml
    echo "Could not find a valid Docker environment. Please check configuration."
    echo "[WARNING] Tests run: 1, Failures: 0, Errors: 0, Skipped: 1"
    exit 0
    ;;
  fail_docker_xml)
    mkdir -p target/surefire-reports
    printf '<testsuite name="Sample" tests="1" failures="1" errors="0" skipped="0"><testcase name="sample"><failure message="boom"/></testcase></testsuite>' > target/surefire-reports/TEST-Sample.xml
    echo "Could not find a valid Docker environment. Please check configuration."
    echo "[ERROR] Tests run: 1, Failures: 1, Errors: 0, Skipped: 0"
    exit 1
    ;;
  skip_warning_no_xml)
    echo "[WARNING] Tests run: 1, Failures: 0, Errors: 0, Skipped: 1"
    exit 0
    ;;
  pass_no_xml)
    echo "[INFO] Tests run: 1, Failures: 0, Errors: 0, Skipped: 0"
    exit 0
    ;;
  fail_multiline_docker)
    mkdir -p target/surefire-reports
    printf '<testsuite name="Sample" tests="1"\n failures="1" errors="0" skipped="0"><testcase name="sample"><failure message="boom"/></testcase></testsuite>' > target/surefire-reports/TEST-Sample.xml
    echo "Could not find a valid Docker environment. Please check configuration."
    echo "[ERROR] Tests run: 1, Failures: 1, Errors: 0, Skipped: 0"
    exit 0
    ;;
  fail_red_summary_docker_no_xml)
    echo "Could not find a valid Docker environment. Please check configuration."
    echo "[ERROR] Tests run: 1, Failures: 1, Errors: 0, Skipped: 0"
    exit 0
    ;;
  unparseable_xml)
    mkdir -p target/surefire-reports
    printf '<testsuite name="Sample" tests=' > target/surefire-reports/TEST-Sample.xml
    echo "[INFO] Tests run: 1, Failures: 0, Errors: 0, Skipped: 0"
    exit 0
    ;;
esac
echo "unknown stub case" >&2
exit 2
"""


def stage_fragment(source: str, suite: str) -> str:
    raw = source.split(f'stage("{suite}") {{', 1)[1].split('"""', 2)[1]
    raw = raw.replace("${'$'}", "$")
    return textwrap.dedent(raw)


def summary_helper(source: str) -> str:
    helper = source.split('/summary.sh" <<\'HELPER\'\n', 1)[1].split("HELPER", 1)[0]
    return textwrap.dedent(helper).replace("${'$'}", "$")


class PetclinicExampleLaw(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.source = EXAMPLE.read_text(encoding="utf-8")

    def run_stage(self, suite, case, before=None):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            lab = root / "lab"
            project = lab / "project"
            project.mkdir(parents=True)
            (lab / "env.sh").write_text(":\n", encoding="utf-8")
            (lab / "summary.sh").write_text(summary_helper(self.source), encoding="utf-8")
            wrapper = project / "mvnw"
            wrapper.write_text(STUB, encoding="utf-8")
            wrapper.chmod(0o755)
            if before is not None:
                before(lab, project)
            env = {
                "HOME": tmp,
                "PATH": os.environ["PATH"],
                "TMPDIR": tmp,
                "LAB_DIR": str(lab),
                "STUB_CASE": case,
            }
            result = subprocess.run(
                ["bash", "-c", stage_fragment(self.source, suite)],
                env=env,
                cwd=root,
                stdout=subprocess.PIPE,
                stderr=subprocess.STDOUT,
                text=True,
                timeout=60,
            )
            dest = lab / "reports" / suite
            copied = sorted(p.name for p in dest.glob("TEST-*.xml")) if dest.is_dir() else []
            stale = sorted(
                p.name for p in (lab / "stale-reports" / suite).rglob("TEST-*.xml")
            )
            return result.returncode, result.stdout, copied, stale

    def test_failure_with_report_keeps_it_openable(self):
        for suite in SUITES:
            with self.subTest(suite=suite):
                code, out, copied, _ = self.run_stage(suite, "fail_xml")
                self.assertNotEqual(code, 0)
                self.assertEqual(copied, ["TEST-Sample.xml"])
                self.assertIn(f"{suite}-tests=1", out)
                self.assertIn(f"{suite}-failures=1", out)
                self.assertEqual(out.count("OK_Sample"), 1)
                self.assertEqual(out.count("ERR_Sample"), 1)
                self.assertNotIn("JUnit copy failed", out)

    def test_failure_totals_logged_at_error_level_still_count(self):
        code, out, copied, _ = self.run_stage("unit", "fail_xml_errorlog")
        self.assertNotEqual(code, 0)
        self.assertEqual(copied, ["TEST-Sample.xml"])
        self.assertIn("unit-tests=1", out)
        self.assertIn("unit-failures=1", out)

    def test_failure_without_report_is_absence_not_copy_incidence(self):
        for suite in SUITES:
            with self.subTest(suite=suite):
                code, out, copied, _ = self.run_stage(suite, "fail_no_xml")
                self.assertNotEqual(code, 0)
                self.assertEqual(copied, [])
                self.assertIn(f"{suite}-failures=1", out)
                self.assertNotIn("JUnit copy failed", out)

    def test_failure_without_counts_line_still_propagates(self):
        code, out, copied, _ = self.run_stage("unit", "fail_no_counts")
        self.assertNotEqual(code, 0)
        self.assertEqual(copied, [])
        self.assertIn("the log says nothing about the tests", out)
        self.assertNotIn("JUnit copy failed", out)
        self.assertNotIn("unit-tests=", out)

    def test_passing_suite_copies_and_stays_green(self):
        for suite in SUITES:
            with self.subTest(suite=suite):
                code, out, copied, _ = self.run_stage(suite, "pass_xml")
                self.assertEqual(code, 0)
                self.assertEqual(copied, ["TEST-Sample.xml"])
                self.assertIn(f"{suite}-tests=1", out)

    def test_retry_over_earlier_files_counts_only_this_attempt(self):
        def before(lab, project):
            old_dest = lab / "reports" / "unit"
            old_dest.mkdir(parents=True)
            (old_dest / "TEST-Antiguo.xml").write_text("<testsuite/>", encoding="utf-8")
            old_source = project / "target" / "surefire-reports"
            old_source.mkdir(parents=True)
            (old_source / "TEST-Viejo.xml").write_text("<testsuite/>", encoding="utf-8")

        code, out, copied, stale = self.run_stage("unit", "fail_xml", before)
        self.assertNotEqual(code, 0)
        self.assertEqual(copied, ["TEST-Sample.xml"])
        self.assertEqual(stale, ["TEST-Antiguo.xml", "TEST-Viejo.xml"])

    def test_present_report_that_cannot_be_copied_is_an_incidence(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            lab = root / "lab"
            project = lab / "project"
            project.mkdir(parents=True)
            (lab / "env.sh").write_text(":\n", encoding="utf-8")
            (lab / "summary.sh").write_text(summary_helper(self.source), encoding="utf-8")
            wrapper = project / "mvnw"
            wrapper.write_text(STUB, encoding="utf-8")
            wrapper.chmod(0o755)
            dest = lab / "reports" / "unit"
            dest.mkdir(parents=True)
            dest.chmod(0o500)
            try:
                env = {
                    "HOME": tmp,
                    "PATH": os.environ["PATH"],
                    "TMPDIR": tmp,
                    "LAB_DIR": str(lab),
                    "STUB_CASE": "pass_xml",
                }
                result = subprocess.run(
                    ["bash", "-c", stage_fragment(self.source, "unit")],
                    env=env,
                    cwd=root,
                    stdout=subprocess.PIPE,
                    stderr=subprocess.STDOUT,
                    text=True,
                    timeout=60,
                )
            finally:
                dest.chmod(0o700)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("JUnit copy failed", result.stdout)
            self.assertIn("unit-tests=1", result.stdout)

    def test_no_container_engine_is_absence_with_its_reason(self):
        code, out, copied, _ = self.run_stage("containers", "skip_no_engine_xml")
        self.assertEqual(code, 0)
        self.assertEqual(copied, ["TEST-Sample.xml"])
        self.assertIn("containers-suite=NOT_RUN containers-reason=no-container-engine", out)
        self.assertNotIn("JUnit copy failed", out)

        code, out, copied, _ = self.run_stage("containers", "skip_no_engine_no_xml")
        self.assertEqual(code, 0)
        self.assertEqual(copied, [])
        self.assertIn("containers-suite=NOT_RUN containers-reason=no-container-engine", out)
        self.assertNotIn("JUnit copy failed", out)

    def test_warning_omission_verdict_matches_the_canonical_recipe(self):
        # PKH-926: a fully skipped suite logs its totals at WARNING; the Docker
        # phrase never annuls a red attempt, and a green run with no XML fails.
        cases = [
            ("skip_warning_xml", "containers-suite=NOT_RUN containers-reason=the-suite-skipped-its-tests"),
            ("skip_warning_docker_xml", "containers-suite=NOT_RUN containers-reason=no-container-engine"),
            ("fail_docker_xml", "containers-suite=FAILED containers-reason=suite-failed"),
            ("pass_no_xml", "containers-suite=FAILED containers-reason=no-xml-report"),
            ("skip_warning_no_xml", "containers-suite=NOT_RUN containers-reason=the-suite-skipped-its-tests"),
            ("fail_multiline_docker", "containers-suite=FAILED containers-reason=suite-failed"),
            ("fail_red_summary_docker_no_xml", "containers-suite=FAILED containers-reason=suite-failed"),
            ("unparseable_xml", "containers-suite=FAILED containers-reason=unparseable-xml-report"),
        ]
        for case, verdict in cases:
            with self.subTest(case=case):
                code, out, _, _ = self.run_stage("containers", case)
                self.assertEqual(code == 0, "NOT_RUN" in verdict)
                self.assertIn(verdict, out)
        code, out, copied, _ = self.run_stage("containers", "skip_warning_xml")
        self.assertIn("containers-skipped=1", out)
        self.assertEqual(copied, ["TEST-Sample.xml"])
        _, out, _, _ = self.run_stage("containers", "pass_no_xml")
        self.assertIn("containers-xml=no containers-xml-valid=yes", out)
        _, out, _, _ = self.run_stage("containers", "fail_multiline_docker")
        self.assertIn("containers-xml-valid=yes", out)
        self.assertIn("containers-failures=1", out)
        _, out, _, _ = self.run_stage("containers", "unparseable_xml")
        self.assertIn("containers-xml-valid=no", out)
        self.assertIn("unparseable surefire report", out)
        for suite in ("unit", "integration"):
            with self.subTest(suite=suite):
                code, _, _, _ = self.run_stage(suite, "skip_warning_xml")
                self.assertNotEqual(code, 0)


if __name__ == "__main__":
    unittest.main(verbosity=2)
