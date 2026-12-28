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

import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
READER = REPO / "scripts" / "read-junit-reports.py"
PIN = REPO / "scripts" / "junit-corpus-pin.json"
COUNTER_NAMES = ("tests", "failures", "errors", "skipped")


def locate_corpus() -> Path | None:
    """The common corpus beside this repository, or None when it is not there.

    The corpus lives in the home repository and is never copied into this
    one: this lookup only finds it, under the directory the caller names or
    beside whichever checkout of this repository holds the file. Absence is
    reported by the caller, never filled with a local copy.
    """
    override = os.environ.get("PIPELINEK_JUNIT_CORPUS")
    if override:
        return Path(override)
    for ancestor in REPO.parents:
        candidate = ancestor / "pipelinek-home" / "corpus" / "junit"
        if (candidate / "manifest.json").is_file():
            return candidate
    return None
VERIFY_ALL = REPO / "scripts" / "verify-all.sh"
SINCE = 1_700_000_000_000_000_000  # lane start, in nanoseconds


def counters(tests=3, failures=0, errors=0, skipped=0):
    return (
        f'tests="{tests}" failures="{failures}" '
        f'errors="{errors}" skipped="{skipped}"'
    )


def put(directory: Path, name: str, body: str, stamp_ns: int = SINCE + 5_000_000_000) -> Path:
    directory.mkdir(parents=True, exist_ok=True)
    report = directory / name
    report.write_text(body, encoding="utf-8")
    os.utime(report, ns=(stamp_ns, stamp_ns))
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
        self.assertEqual("OK 1 3 3 0 0 1 0 sample", result.stdout.strip())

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
        self.assertEqual("OK 1 3 2 0 1 1 0 sample", result.stdout.strip())

        directory = self.case("errors")
        put(directory, "TEST-A.xml", f"<testsuite {counters(failures=1, errors=1)}/>")
        result = census(directory)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual("OK 1 3 3 2 0 1 0 sample", result.stdout.strip())

    def test_name_with_spaces_is_one_report(self):
        directory = self.case("space")
        put(directory, "TEST-Two words.xml", f"<testsuite {counters()}/>")
        result = census(directory)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual("OK 1 3 3 0 0 1 0 sample", result.stdout.strip())

    def test_name_with_non_ascii_characters_is_one_report(self):
        directory = self.case("utf8")
        put(directory, "TEST-Café.xml", f"<testsuite {counters()}/>")
        result = census(directory)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual("OK 1 3 3 0 0 1 0 sample", result.stdout.strip())

    def test_unreadable_report_is_not_a_missing_report(self):
        directory = self.case("unreadable")
        put(directory, "TEST-A.xml", "<testsuite")
        result = census(directory)
        self.assertEqual(1, result.returncode)
        self.assertEqual("UNREADABLE sample", result.stdout.strip())
        self.assertIn("TEST-A.xml", result.stderr)

    def test_rewritten_is_recent_against_since(self):
        directory = self.case("rewritten")
        put(directory, "TEST-Old.xml", f"<testsuite {counters()}/>", stamp_ns=SINCE - 10_000_000_000)
        put(directory, "TEST-New.xml", f"<testsuite {counters()}/>", stamp_ns=SINCE + 10_000_000_000)
        result = census(directory)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual("OK 2 6 6 0 0 1 0 sample", result.stdout.strip())

    def test_provenance_distinguishes_temporal_coincidence(self):
        # Start at second+0.9s: a report 899999999ns before it, inside the
        # same second (the R14 case), is inherited -- not rewritten.
        directory = self.case("temporal")
        start = SINCE + 900_000_000
        put(directory, "TEST-Anterior.xml", f"<testsuite {counters()}/>", stamp_ns=start - 899_999_999)
        put(directory, "TEST-Simultaneo.xml", f"<testsuite {counters()}/>", stamp_ns=start)
        put(directory, "TEST-Intocable.xml", f"<testsuite {counters()}/>", stamp_ns=start - 10_000_000_000)
        put(directory, "TEST-Reescrito.xml", f"<testsuite {counters()}/>", stamp_ns=start + 5_000_000_000)
        result = census(directory, since=start)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual("OK 4 12 12 0 0 1 1 sample", result.stdout.strip())

    def test_coarse_since_marks_provenance_unknown(self):
        directory = self.case("coarse")
        put(directory, "TEST-SameSecond.xml", f"<testsuite {counters()}/>", stamp_ns=SINCE + 500_000_000)
        put(directory, "TEST-After.xml", f"<testsuite {counters()}/>", stamp_ns=SINCE + 2_000_000_000)
        put(directory, "TEST-Before.xml", f"<testsuite {counters()}/>", stamp_ns=SINCE - 1_000_000_000)
        result = census(directory, since=SINCE // 10**9)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual("OK 3 9 9 0 0 1 1 sample", result.stdout.strip())

    def test_all_skipped_declares_nothing_ran(self):
        directory = self.case("all-skipped")
        put(directory, "TEST-A.xml", f"<testsuite {counters(skipped=3)}/>")
        result = census(directory)
        self.assertEqual(1, result.returncode)
        self.assertEqual("NOTHING_RAN sample", result.stdout.strip())

    def test_more_skipped_than_declared_is_refused(self):
        directory = self.case("over-skipped")
        put(directory, "TEST-A.xml", f"<testsuite {counters(skipped=4)}/>")
        result = census(directory)
        self.assertEqual(1, result.returncode)
        self.assertEqual("NO_COUNTERS sample", result.stdout.strip())
        self.assertIn("skipped", result.stderr)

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
        self.assertEqual("OK 1 3 3 0 0 1 0 sample", result.stdout.strip())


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


class CoherenceLaw(unittest.TestCase):
    """Guarantee: declared counters can never hide contradicting testcase or suite detail."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.base = Path(self.tmp.name)

    def run_case(self, name: str, body: str):
        directory = self.base / name
        put(directory, "TEST-A.xml", body)
        return census(directory)

    def test_failure_with_header_zero_is_refused(self):
        """A <failure> testcase must never pass even when header failures=0."""
        result = self.run_case(
            "failure_header_zero",
            '<testsuite tests="2" failures="0" errors="0" skipped="0">'
            '<testcase name="a"><failure message="boom"/></testcase>'
            '<testcase name="b"/>'
            "</testsuite>",
        )
        self.assertEqual(1, result.returncode)
        self.assertEqual("NO_COUNTERS sample", result.stdout.strip())
        self.assertIn("failures=0", result.stderr)
        self.assertIn("failures=1", result.stderr)

    def test_error_with_header_zero_is_refused(self):
        """An <error> testcase must never pass even when header errors=0."""
        result = self.run_case(
            "error_header_zero",
            '<testsuite tests="2" failures="0" errors="0" skipped="0">'
            '<testcase name="a"><error message="crash"/></testcase>'
            '<testcase name="b"/>'
            "</testsuite>",
        )
        self.assertEqual(1, result.returncode)
        self.assertEqual("NO_COUNTERS sample", result.stdout.strip())
        self.assertIn("errors=0", result.stderr)
        self.assertIn("errors=1", result.stderr)

    def test_skipped_case_with_header_zero_is_refused(self):
        """A <skipped> testcase must contradict a header declaring skipped=0."""
        result = self.run_case(
            "skipped_header_zero",
            '<testsuite tests="2" failures="0" errors="0" skipped="0">'
            '<testcase name="a"><skipped/></testcase>'
            '<testcase name="b"/>'
            "</testsuite>",
        )
        self.assertEqual(1, result.returncode)
        self.assertEqual("NO_COUNTERS sample", result.stdout.strip())
        self.assertIn("skipped=0", result.stderr)
        self.assertIn("skipped=1", result.stderr)

    def test_header_skipped_without_skipped_case_is_refused(self):
        """A header declaring skipped=1 must contradict testcases with zero skipped."""
        result = self.run_case(
            "header_skipped_mismatch",
            '<testsuite tests="2" failures="0" errors="0" skipped="1">'
            '<testcase name="a"/>'
            '<testcase name="b"/>'
            "</testsuite>",
        )
        self.assertEqual(1, result.returncode)
        self.assertEqual("NO_COUNTERS sample", result.stdout.strip())
        self.assertIn("skipped=1", result.stderr)
        self.assertIn("skipped=0", result.stderr)

    def test_testcase_count_fewer_than_declared_is_refused(self):
        """Fewer <testcase> elements than declared tests must be refused."""
        result = self.run_case(
            "count_fewer",
            '<testsuite tests="3" failures="0" errors="0" skipped="0">'
            '<testcase name="a"/>'
            '<testcase name="b"/>'
            "</testsuite>",
        )
        self.assertEqual(1, result.returncode)
        self.assertEqual("NO_COUNTERS sample", result.stdout.strip())
        self.assertIn("tests=3", result.stderr)
        self.assertIn("tests=2", result.stderr)

    def test_testcase_count_more_than_declared_is_refused(self):
        """More <testcase> elements than declared tests must be refused."""
        result = self.run_case(
            "count_more",
            '<testsuite tests="1" failures="0" errors="0" skipped="0">'
            '<testcase name="a"/>'
            '<testcase name="b"/>'
            "</testsuite>",
        )
        self.assertEqual(1, result.returncode)
        self.assertEqual("NO_COUNTERS sample", result.stdout.strip())
        self.assertIn("tests=1", result.stderr)
        self.assertIn("tests=2", result.stderr)

    def test_nested_testsuites_outer_zero_inner_failure_is_refused(self):
        """Outer <testsuites failures=0> must not hide an inner failing <testsuite>."""
        result = self.run_case(
            "nested_outer_zero",
            '<testsuites tests="2" failures="0" errors="0" skipped="0">'
            '<testsuite name="s1" tests="2" failures="1" errors="0" skipped="0">'
            '<testcase name="a"><failure/></testcase>'
            '<testcase name="b"/>'
            "</testsuite>"
            "</testsuites>",
        )
        self.assertEqual(1, result.returncode)
        self.assertEqual("NO_COUNTERS sample", result.stdout.strip())
        self.assertIn("failures=0", result.stderr)
        self.assertIn("failures=1", result.stderr)

    def test_nested_testsuites_inner_zero_case_failure_is_refused(self):
        """Inner <testsuite failures=0> must not hide a failing <testcase> beneath it."""
        result = self.run_case(
            "nested_inner_zero",
            '<testsuites tests="2" failures="1" errors="0" skipped="0">'
            '<testsuite name="s1" tests="2" failures="0" errors="0" skipped="0">'
            '<testcase name="a"><failure/></testcase>'
            '<testcase name="b"/>'
            "</testsuite>"
            "</testsuites>",
        )
        self.assertEqual(1, result.returncode)
        self.assertEqual("NO_COUNTERS sample", result.stdout.strip())
        self.assertIn("failures=0", result.stderr)
        self.assertIn("failures=1", result.stderr)

    def test_nested_testsuites_consistent_is_accepted(self):
        """Consistent nested <testsuites> with matching <testcase> rows must pass."""
        result = self.run_case(
            "nested_consistent",
            '<testsuites tests="3" failures="0" errors="0" skipped="0">'
            '<testsuite name="s1" tests="2" failures="0" errors="0" skipped="0">'
            '<testcase name="a"/>'
            '<testcase name="b"/>'
            "</testsuite>"
            '<testsuite name="s2" tests="1" failures="0" errors="0" skipped="0">'
            '<testcase name="c"/>'
            "</testsuite>"
            "</testsuites>",
        )
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual("OK 1 3 3 0 0 1 0 sample", result.stdout.strip())

    def test_aggregate_only_testsuites_format_is_accepted(self):
        """Documented aggregate-only <testsuites> with no detail must remain accepted."""
        result = self.run_case(
            "aggregate_only_testsuites",
            '<testsuites tests="3" failures="0" errors="0" skipped="0"/>',
        )
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual("OK 1 3 3 0 0 1 0 sample", result.stdout.strip())

    def test_namespaced_failure_inside_testcase_is_refused(self):
        """A default-namespaced <failure xmlns=...> must not bypass outcome checks."""
        result = self.run_case(
            "ns_failure_case",
            '<testsuite tests="1" failures="0" errors="0" skipped="0">'
            '<testcase name="a"><failure xmlns="urn:x" message="hidden"/></testcase>'
            "</testsuite>",
        )
        self.assertEqual(1, result.returncode)
        self.assertEqual("NO_COUNTERS sample", result.stdout.strip())
        self.assertIn("namespaced", result.stderr)
        self.assertIn("failure", result.stderr)

    def test_namespaced_error_inside_testcase_is_refused(self):
        """A prefixed <j:error xmlns:j=...> must not bypass outcome checks."""
        result = self.run_case(
            "ns_error_case",
            '<testsuite tests="1" failures="0" errors="0" skipped="0">'
            '<testcase name="a"><j:error xmlns:j="urn:x" message="hidden"/></testcase>'
            "</testsuite>",
        )
        self.assertEqual(1, result.returncode)
        self.assertEqual("NO_COUNTERS sample", result.stdout.strip())
        self.assertIn("namespaced", result.stderr)
        self.assertIn("error", result.stderr)

    def test_namespaced_failure_inside_wrapper_is_refused(self):
        """A namespaced <j:failure> smuggled inside a wrapper tag must be refused."""
        result = self.run_case(
            "ns_failure_wrapper",
            '<testsuite tests="1" failures="0" errors="0" skipped="0">'
            '<wrapper><j:failure xmlns:j="urn:x"/></wrapper>'
            '<testcase name="a"/>'
            "</testsuite>",
        )
        self.assertEqual(1, result.returncode)
        self.assertEqual("NO_COUNTERS sample", result.stdout.strip())
        self.assertIn("namespaced", result.stderr)
        self.assertIn("failure", result.stderr)

    def test_namespaced_nested_testsuite_is_refused(self):
        """A namespaced nested <j:testsuite> must not hide failing suite counters."""
        result = self.run_case(
            "ns_nested_suite",
            '<testsuite tests="1" failures="0" errors="0" skipped="0">'
            '<j:testsuite xmlns:j="urn:x" tests="1" failures="1" errors="0" skipped="0"/>'
            "</testsuite>",
        )
        self.assertEqual(1, result.returncode)
        self.assertEqual("NO_COUNTERS sample", result.stdout.strip())
        self.assertIn("namespaced", result.stderr)
        self.assertIn("testsuite", result.stderr)

    def test_wrapped_failure_inside_testcase_is_refused(self):
        """A <failure> nested inside a wrapper element within <testcase> is counted as failure."""
        result = self.run_case(
            "wrapped_failure_in_case",
            '<testsuite tests="1" failures="0" errors="0" skipped="0">'
            '<testcase name="a"><wrapper><failure/></wrapper></testcase>'
            "</testsuite>",
        )
        self.assertEqual(1, result.returncode)
        self.assertEqual("NO_COUNTERS sample", result.stdout.strip())
        self.assertIn("failures=0", result.stderr)
        self.assertIn("failures=1", result.stderr)

    def test_smuggled_failure_inside_system_out_is_refused(self):
        """A <failure> element inside <system-out> under <testsuite> must be refused."""
        result = self.run_case(
            "smuggled_failure_sysout",
            '<testsuite tests="1" failures="0" errors="0" skipped="0">'
            "<system-out><failure/></system-out>"
            '<testcase name="a"/>'
            "</testsuite>",
        )
        self.assertEqual(1, result.returncode)
        self.assertEqual("NO_COUNTERS sample", result.stdout.strip())
        self.assertIn("<failure>", result.stderr)
        self.assertIn("<system-out>", result.stderr)

    def test_multiple_outcomes_on_single_testcase_is_refused(self):
        """A single <testcase> declaring more than one outcome element must be refused."""
        result = self.run_case(
            "multiple_outcomes_case",
            '<testsuite tests="1" failures="1" errors="0" skipped="0">'
            '<testcase name="a"><failure/><error/></testcase>'
            "</testsuite>",
        )
        self.assertEqual(1, result.returncode)
        self.assertEqual("NO_COUNTERS sample", result.stdout.strip())
        self.assertIn("more than one outcome", result.stderr)


class CorpusAdoptionLaw(unittest.TestCase):
    """Guarantee: this reader agrees with the common corpus under its pin."""

    def setUp(self):
        self.corpus = locate_corpus()
        if self.corpus is None:
            self.skipTest("common JUnit corpus not found beside this repository")
        manifest_path = self.corpus / "manifest.json"
        self.assertTrue(
            manifest_path.is_file(), f"named corpus holds no manifest: {self.corpus}"
        )
        self.pin = json.loads(PIN.read_text(encoding="utf-8"))
        self.manifest = json.loads(manifest_path.read_text(encoding="utf-8"))

    def test_pin_matches_the_corpus_it_names(self):
        manifest_path = self.corpus / "manifest.json"
        digest = hashlib.sha256(manifest_path.read_bytes()).hexdigest()
        self.assertEqual(self.pin["manifest_sha256"], digest)
        self.assertEqual(self.pin["corpus_id"], self.manifest["corpus_id"])
        pinned = {v["id"]: v["sha256"] for v in self.pin["vectors"]}
        declared = {v["id"]: v["sha256"] for v in self.manifest["vectors"]}
        self.assertEqual(pinned, declared)

    def test_reader_agrees_with_every_pinned_vector(self):
        pinned = {v["id"]: v["sha256"] for v in self.pin["vectors"]}
        for vector in self.manifest["vectors"]:
            with self.subTest(vector=vector["id"]):
                path = self.corpus / vector["file"]
                digest = hashlib.sha256(path.read_bytes()).hexdigest()
                self.assertEqual(pinned[vector["id"]], digest)
                self.assertEqual(vector["sha256"], digest)
                expected = vector["expected"]
                by_path = subprocess.run(
                    [sys.executable, str(READER), str(path)],
                    cwd=REPO,
                    capture_output=True,
                    text=True,
                    timeout=60,
                )
                if expected["disposition"] == "refused":
                    self.assertNotEqual(0, by_path.returncode, by_path.stdout)
                else:
                    self.assertEqual(0, by_path.returncode, by_path.stderr)
                    got = dict(re.findall(r"(\w+)=(\S*)", by_path.stdout))
                    counters = {name: int(got[name]) for name in COUNTER_NAMES}
                    self.assertEqual(expected["counters"], counters)
                    executed = counters["tests"] - counters["skipped"]
                    failed = counters["failures"] + counters["errors"]
                    self.assertEqual(expected["executed"], executed)
                    self.assertEqual(expected["failed"], failed)
                    self.assertEqual(expected["gate_credit"], executed > 0 and failed == 0)
                with tempfile.TemporaryDirectory() as tmp:
                    shutil.copyfile(path, Path(tmp) / "TEST-one.xml")
                    result = census(Path(tmp), since=0, module="corpus")
                want = vector["extensions"]["kotlin"]["census_alone_since_0"].replace(
                    "<module>", "corpus"
                )
                self.assertEqual(want, result.stdout.strip(), result.stderr)


if __name__ == "__main__":
    unittest.main()
