#!/usr/bin/env python3
"""The census of the JUnit reports of a lane, counted in one process.

The gate refuses a green over nothing, and the census is what tells three
shapes of nothing apart: a lane that wrote no report, a lane whose reports
declare no executed test, and a report that is present but cannot be read or
declared. A read failure is not a missing report, and a counter the root does
not declare is not a zero. The census also says which reports the run rewrote
(recent against the moment the lane started) and which it inherited.

The paths of the reports are never split: a name that holds a space or a
non-ASCII character is one report, and the counters it declares are counted
whole. The census is therefore asked to walk the results directory itself in
one process instead of printing one line per report and reading it back.

Run: python3 scripts/test_read_junit_reports.py
"""

from __future__ import annotations

import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
READER = REPO / "scripts" / "read-junit-reports.py"
VERIFY_ALL = REPO / "scripts" / "verify-all.sh"
SINCE = 1_700_000_000


def counters(tests=3, failures=0, errors=0, skipped=0):
    return (
        f'tests="{tests}" failures="{failures}" '
        f'errors="{errors}" skipped="{skipped}"'
    )


def put(directory: Path, name: str, body: str, stamp: int = SINCE + 5) -> Path:
    directory.mkdir(parents=True, exist_ok=True)
    report = directory / name
    report.write_text(body, encoding="utf-8")
    os.utime(report, (stamp, stamp))
    return report


def census(directory: Path, since: int = SINCE, module: str = "sample"):
    return subprocess.run(
        [sys.executable, str(READER), "--census", str(directory), str(since), module],
        cwd=REPO,
        capture_output=True,
        text=True,
        timeout=60,
    )


class CensusLaw(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.base = Path(self.tmp.name)

    def case(self, name):
        directory = self.base / name
        directory.mkdir(parents=True, exist_ok=True)
        return directory

    def test_normal_report_is_counted(self):
        directory = self.case("normal")
        put(directory, "TEST-A.xml", f"<testsuite {counters()}/>")
        result = census(directory)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual("OK 1 3 0 0 1 sample", result.stdout.strip())

    def test_absent_report_is_omitted(self):
        result = census(self.base / "absent")
        self.assertEqual(1, result.returncode)
        self.assertEqual("NO_REPORT sample", result.stdout.strip())

    def test_empty_report_declares_nothing_ran(self):
        directory = self.case("empty")
        put(directory, "TEST-A.xml", f"<testsuite {counters(tests=0)}/>")
        result = census(directory)
        self.assertEqual(1, result.returncode)
        self.assertEqual("NOTHING_RAN sample", result.stdout.strip())

    def test_incomplete_report_declares_no_counters(self):
        directory = self.case("incomplete")
        put(directory, "TEST-A.xml", '<testsuite tests="5"/>')
        result = census(directory)
        self.assertEqual(1, result.returncode)
        self.assertEqual("NO_COUNTERS sample", result.stdout.strip())
        self.assertIn("TEST-A.xml", result.stderr)
        self.assertIn("failures", result.stderr)

    def test_skipped_and_failed_are_counted_apart(self):
        directory = self.case("skipped")
        put(directory, "TEST-A.xml", f"<testsuite {counters(skipped=1)}/>")
        result = census(directory)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual("OK 1 3 0 1 1 sample", result.stdout.strip())

        directory = self.case("errors")
        put(directory, "TEST-A.xml", f"<testsuite {counters(failures=1, errors=1)}/>")
        result = census(directory)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual("OK 1 3 2 0 1 sample", result.stdout.strip())

    def test_name_with_spaces_is_one_report(self):
        directory = self.case("space")
        put(directory, "TEST-Two words.xml", f"<testsuite {counters()}/>")
        result = census(directory)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual("OK 1 3 0 0 1 sample", result.stdout.strip())

    def test_name_with_non_ascii_characters_is_one_report(self):
        directory = self.case("utf8")
        put(directory, "TEST-Café.xml", f"<testsuite {counters()}/>")
        result = census(directory)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual("OK 1 3 0 0 1 sample", result.stdout.strip())

    def test_unreadable_report_is_not_a_missing_report(self):
        directory = self.case("unreadable")
        put(directory, "TEST-A.xml", "<testsuite")
        result = census(directory)
        self.assertEqual(1, result.returncode)
        self.assertEqual("UNREADABLE sample", result.stdout.strip())
        self.assertIn("TEST-A.xml", result.stderr)

    def test_rewritten_is_recent_against_since(self):
        directory = self.case("rewritten")
        put(directory, "TEST-Old.xml", f"<testsuite {counters()}/>", stamp=SINCE - 10)
        put(directory, "TEST-New.xml", f"<testsuite {counters()}/>", stamp=SINCE + 10)
        result = census(directory)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual("OK 2 6 0 0 1 sample", result.stdout.strip())

    def test_gate_routine_counts_the_spaced_name_whole(self):
        directory = self.case("routine")
        put(directory, "TEST-Two words.xml", f"<testsuite {counters()}/>")
        script = VERIFY_ALL.read_text(encoding="utf-8")
        start = script.index("census_reports() {")
        routine = script[start : script.index("\n}\n", start) + 3]
        result = subprocess.run(
            [
                "bash",
                "-c",
                'set -uo pipefail\n'
                + routine
                + 'census_reports sample unit "$1" "$2"',
                "census",
                str(directory),
                str(SINCE),
            ],
            cwd=REPO,
            capture_output=True,
            text=True,
            timeout=60,
        )
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual("OK 1 3 0 0 1 sample", result.stdout.strip())


class ReaderLaw(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.base = Path(self.tmp.name)

    def test_reader_by_path_still_names_the_missing_counter(self):
        report = self.base / "TEST-A.xml"
        report.write_text('<testsuite tests="5"/>', encoding="utf-8")
        result = subprocess.run(
            [sys.executable, str(READER), str(report)],
            cwd=REPO,
            capture_output=True,
            text=True,
            timeout=60,
        )
        self.assertEqual(1, result.returncode)
        self.assertIn(str(report), result.stderr)
        self.assertIn("failures", result.stderr)

    def test_reader_by_path_prints_the_declared_counters(self):
        report = self.base / "TEST-Two Café.xml"
        report.write_text(f"<testsuite {counters()}/>", encoding="utf-8")
        result = subprocess.run(
            [sys.executable, str(READER), str(report)],
            cwd=REPO,
            capture_output=True,
            text=True,
            timeout=60,
        )
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(
            f"{report} tests=3 failures=0 errors=0 skipped=0",
            result.stdout.strip(),
        )


if __name__ == "__main__":
    unittest.main()
