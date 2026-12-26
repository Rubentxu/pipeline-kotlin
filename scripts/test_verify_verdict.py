#!/usr/bin/env python3
"""The verdict refuses the tests the reports declare failed.

A build can end successfully over reports that declare failed tests, and
the exit status of the build is then not the result: the reports are. Each
lane holds the cases apart: a failure and an error are reds, a partial
omission is not measured, and an absence or an all-omitted lane never
passes. The gate script is cut to its lanes over a build that always
succeeds, so only the law on the declared counters can move the verdict.

Run: python3 scripts/test_verify_verdict.py
"""

from __future__ import annotations

import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent


def lanes_only() -> str:
    script = (REPO / "scripts" / "verify-all.sh").read_text(encoding="utf-8")
    return script[: script.index("# --- Stage 1:")] + script[script.index("census_reports() {") :]


class VerdictLaw(unittest.TestCase):
    def run_case(self, lane, failures, errors, skipped, missing=False):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "scripts").mkdir()
            (root / "scripts" / "verify-all.sh").write_text(lanes_only(), encoding="utf-8")
            shutil.copy(REPO / "scripts" / "read-junit-reports.py", root / "scripts")
            module = root / "pipelinek" / "m"
            for source in ("test", "integrationTest"):
                place = module / "src" / source / "A.kt"
                place.parent.mkdir(parents=True, exist_ok=True)
                place.touch()
            build = root / "pipelinek" / "gradlew"
            build.write_text("#!/bin/sh\nexit 0\n", encoding="utf-8")
            build.chmod(0o755)
            subprocess.run(["git", "init", "-qb", "main"], cwd=directory, check=True)
            ident = ["-c", "user.name=Test", "-c", "user.email=test@example.invalid"]
            subprocess.run(["git", *ident, "commit", "-q", "--allow-empty", "-m", "test: synthetic"], cwd=directory, check=True)
            for other in ("test", "integrationTest"):
                report = module / "build" / "test-results" / other / "TEST-A.xml"
                report.parent.mkdir(parents=True, exist_ok=True)
                if other == lane and missing:
                    continue
                declared = (failures, errors, skipped) if other == lane else (0, 0, 0)
                report.write_text(
                    f'<testsuite tests="2" failures="{declared[0]}" errors="{declared[1]}" skipped="{declared[2]}"/>',
                    encoding="utf-8",
                )
            args = ["bash", "scripts/verify-all.sh", "--stage", "4"]
            return subprocess.run(args, cwd=directory, capture_output=True, text=True, timeout=60)

    def test_each_lane_holds_the_cases_apart(self):
        cases = [
            ("success", 0, 0, 0, False, 0, "PASS (subset)"),
            ("failure", 1, 0, 0, False, 1, "FAIL"),
            ("error", 0, 1, 0, False, 1, "FAIL"),
            ("skip", 0, 0, 1, False, 1, "NOT_MEASURED"),
            ("skipped_all", 0, 0, 2, False, 1, "FAIL"),
            ("missing", 0, 0, 0, True, 1, "FAIL"),
        ]
        for lane in ("test", "integrationTest"):
            for name, failures, errors, skipped, missing, want, word in cases:
                with self.subTest(lane=lane, case=name):
                    result = self.run_case(lane, failures, errors, skipped, missing)
                    output = result.stdout + result.stderr
                    self.assertEqual(want == 0, result.returncode == 0, output)
                    self.assertIn(word, output)
                    if name in ("failure", "error"):
                        stage = "3" if lane == "test" else "4"
                        self.assertIn(f"stage={stage}", output)
                    if name == "success":
                        self.assertIn("declared:2 executed:2 failed:0 skipped:0", output)
                        self.assertIn("unknown:", output)


class FilteredVerdictLaw(unittest.TestCase):
    """Guarantee: filtered runs never hide NOTHING_RAN or unaccredited missing reports."""

    def run_filtered(self, unit_xml: str | None, integration_xml: str | None, accredited_task: str | None = None):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "scripts").mkdir()
            (root / "scripts" / "verify-all.sh").write_text(lanes_only(), encoding="utf-8")
            shutil.copy(REPO / "scripts" / "read-junit-reports.py", root / "scripts")
            module = root / "pipelinek" / "m"
            for source in ("test", "integrationTest"):
                place = module / "src" / source / "A.kt"
                place.parent.mkdir(parents=True, exist_ok=True)
                place.touch()
            build = root / "pipelinek" / "gradlew"
            if accredited_task is not None:
                build.write_text(
                    "#!/bin/sh\n"
                    f'for arg in "$@"; do if [ "$arg" = "{accredited_task}" ]; then '
                    f'echo "PIPELINEK_EMPTY_SELECTION {accredited_task}"; fi; done\n'
                    "exit 0\n",
                    encoding="utf-8",
                )
            else:
                build.write_text("#!/bin/sh\nexit 0\n", encoding="utf-8")
            build.chmod(0o755)
            subprocess.run(["git", "init", "-qb", "main"], cwd=directory, check=True)
            ident = ["-c", "user.name=Test", "-c", "user.email=test@example.invalid"]
            subprocess.run(["git", *ident, "commit", "-q", "--allow-empty", "-m", "test: synthetic"], cwd=directory, check=True)
            for lane, body in (("test", unit_xml), ("integrationTest", integration_xml)):
                report = module / "build" / "test-results" / lane / "TEST-A.xml"
                report.parent.mkdir(parents=True, exist_ok=True)
                if body is not None:
                    report.write_text(body, encoding="utf-8")
            args = ["bash", "scripts/verify-all.sh", "--stage", "4", "--test", "Foo"]
            return subprocess.run(args, cwd=directory, capture_output=True, text=True, timeout=60)

    def test_filtered_nothing_ran_unit_is_refused(self):
        """A unit NOTHING_RAN report under --test must fail, never become selected-out."""
        result = self.run_filtered(
            unit_xml='<testsuite tests="0" failures="0" errors="0" skipped="0"/>',
            integration_xml='<testsuite tests="2" failures="0" errors="0" skipped="0"/>',
        )
        output = result.stdout + result.stderr
        self.assertEqual(1, result.returncode, output)
        self.assertIn("FAIL", output)
        self.assertIn("stage=3", output)

    def test_filtered_nothing_ran_integration_is_refused(self):
        """An all-skipped integration NOTHING_RAN report under --test must fail."""
        result = self.run_filtered(
            unit_xml='<testsuite tests="2" failures="0" errors="0" skipped="0"/>',
            integration_xml='<testsuite tests="2" failures="0" errors="0" skipped="2"/>',
        )
        output = result.stdout + result.stderr
        self.assertEqual(1, result.returncode, output)
        self.assertIn("FAIL", output)
        self.assertIn("stage=4", output)

    def test_filtered_unaccredited_missing_is_refused(self):
        """A missing report under --test without explicit accreditation must fail."""
        result = self.run_filtered(
            unit_xml='<testsuite tests="2" failures="0" errors="0" skipped="0"/>',
            integration_xml=None,
            accredited_task=None,
        )
        output = result.stdout + result.stderr
        self.assertEqual(1, result.returncode, output)
        self.assertIn("FAIL", output)
        self.assertIn("stage=4", output)

    def test_filtered_accredited_empty_selection_is_allowed(self):
        """A missing report under --test with explicit task accreditation is selected-out."""
        result = self.run_filtered(
            unit_xml='<testsuite tests="2" failures="0" errors="0" skipped="0"/>',
            integration_xml=None,
            accredited_task=":m:integrationTest",
        )
        output = result.stdout + result.stderr
        self.assertEqual(0, result.returncode, output)
        self.assertIn("PASS (subset)", output)
        self.assertIn("modules the filter selected out: unit=0 integration=1", output)

    def test_filtered_prefix_mismatch_accreditation_is_refused(self):
        """Accreditation for :m:integrationTest2 must not accredit :m:integrationTest."""
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "scripts").mkdir()
            (root / "scripts" / "verify-all.sh").write_text(lanes_only(), encoding="utf-8")
            shutil.copy(REPO / "scripts" / "read-junit-reports.py", root / "scripts")
            module = root / "pipelinek" / "m"
            for source in ("test", "integrationTest"):
                place = module / "src" / source / "A.kt"
                place.parent.mkdir(parents=True, exist_ok=True)
                place.touch()
            build = root / "pipelinek" / "gradlew"
            build.write_text(
                "#!/bin/sh\n"
                'echo "PIPELINEK_EMPTY_SELECTION :m:integrationTest2"\n'
                "exit 0\n",
                encoding="utf-8",
            )
            build.chmod(0o755)
            subprocess.run(["git", "init", "-qb", "main"], cwd=directory, check=True)
            ident = ["-c", "user.name=Test", "-c", "user.email=test@example.invalid"]
            subprocess.run(["git", *ident, "commit", "-q", "--allow-empty", "-m", "test: synthetic"], cwd=directory, check=True)
            unit_report = module / "build" / "test-results" / "test" / "TEST-A.xml"
            unit_report.parent.mkdir(parents=True, exist_ok=True)
            unit_report.write_text('<testsuite tests="2" failures="0" errors="0" skipped="0"/>', encoding="utf-8")
            (module / "build" / "test-results" / "integrationTest").mkdir(parents=True, exist_ok=True)
            result = subprocess.run(
                ["bash", "scripts/verify-all.sh", "--stage", "4", "--test", "Foo"],
                cwd=directory,
                capture_output=True,
                text=True,
                timeout=60,
            )
            output = result.stdout + result.stderr
            self.assertEqual(1, result.returncode, output)
            self.assertIn("FAIL", output)
            self.assertIn("stage=4", output)


if __name__ == "__main__":
    unittest.main()
