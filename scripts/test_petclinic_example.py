#!/usr/bin/env python3
"""Verify the native JUnit and JaCoCo verdict contracts of the worked-out PetClinic example.

Each test stage extracts the real shell blocks, step order, and DSL declarations
directly from `examples/ci-cd/petclinic/petclinic.pipeline.kts` (never from a
copied script), runs the extracted shell steps in isolated temp directories with
fake `./mvnw` / `docker` binaries, and models `CorePublishJUnitReportsStep`'s
XML-first verdict contract (capture first, red/zero/invalid fail, optional
no-match returns ABSENT). Standard library only, no network, no product boot.

Guarantees protected:
  * Provenance header stays `GENERATED-DIVERGENTE ... at 05b7237` and line 3
    retains the `// Minimum engine:` notice naming `0.110.0`, `failOnFailure`,
    and `verifyCoverage`.
  * Manual JaCoCo descendant counter parsing and manual Surefire root counter
    parsing with default zeros are absent from the script.
  * Each test stage stages XML into both `LAB_DIR/reports/<suite>/` and
    workspace-relative `surefire-reports/<suite>/` (even on Maven failure),
    isolates stale reports without deleting them, clears stale status files,
    calls native `publishJUnitReports(..., failOnFailure = true)`, and only
    then enforces the saved Maven status and copy health.
  * `containers` never declares `NOT_RUN` before optional publication captures
    and judges any present XML, and never treats a copy error, Maven failure, or
    missing XML with a probed engine as `NOT_RUN`.
  * `coverage` refuses missing/non-numeric/out-of-range `COVERAGE_MIN` without
    a silent fallback and copies `jacoco.xml` to workspace-relative
    `coverage-report/jacoco.xml` before calling native `verifyCoverage`.

Run: python3 scripts/test_petclinic_example.py
"""

from __future__ import annotations

import os
import re
import shutil
import stat
import subprocess
import sys
import tempfile
import textwrap
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
EXAMPLE = REPO / "examples" / "ci-cd" / "petclinic" / "petclinic.pipeline.kts"
SUITES = ("unit", "integration", "containers")

HEADER_RE = re.compile(
    r"^// GENERATED-DIVERGENTE from pipelinek-fabric-examples/pipelines/petclinic-maven\.pipeline\.kts at ([0-9a-f]{7,40}) — "
)

GREEN_XML = '<testsuite name="OkTest" tests="1" failures="0" errors="0" skipped="0"><testcase name="ok"/></testsuite>'
RED_XML = '<testsuite name="RedTest" tests="1" failures="1" errors="0" skipped="0"><testcase name="boom"><failure/></testcase></testsuite>'
SKIPPED_XML = '<testsuite name="SkipTest" tests="1" failures="0" errors="0" skipped="1"><testcase name="skip"><skipped/></testcase></testsuite>'
ZERO_XML = '<testsuite name="ZeroTest" tests="0" failures="0" errors="0" skipped="0"/>'
INVALID_XML = '<testsuite name="Broken"><unclosed>'


def extract_brace_block(text: str, marker: str) -> str:
    """Return the contents of the balanced `{ ... }` block starting at `marker`."""
    idx = text.find(marker)
    if idx < 0:
        raise AssertionError(f"marker not found in pipeline: {marker!r}")
    brace = text.find("{", idx + len(marker) - 1)
    if brace < 0:
        raise AssertionError(f"opening brace not found after: {marker!r}")
    depth = 0
    in_raw = False
    in_str = False
    in_comment = False
    i = brace
    n = len(text)
    while i < n:
        if in_comment:
            if text[i] == "\n":
                in_comment = False
            i += 1
            continue
        if in_raw:
            if text.startswith('"""', i):
                in_raw = False
                i += 3
                continue
            i += 1
            continue
        if in_str:
            if text[i] == "\\":
                i += 2
                continue
            if text[i] == '"':
                in_str = False
            i += 1
            continue
        if text.startswith("//", i):
            in_comment = True
            i += 2
            continue
        if text.startswith('"""', i):
            in_raw = True
            i += 3
            continue
        if text[i] == '"':
            in_str = True
            i += 1
            continue
        if text[i] == "{":
            depth += 1
        elif text[i] == "}":
            depth -= 1
            if depth == 0:
                return text[brace + 1 : i]
        i += 1
    raise AssertionError(f"unbalanced braces for marker: {marker!r}")


def unquote_kotlin_raw(raw: str, replacements: dict[str, str] | None = None) -> str:
    """Evaluate a Kotlin raw string `\"\"\"...\"\"\".trimIndent()` with substitutions."""
    body = textwrap.dedent(raw)
    if body.startswith("\n"):
        body = body[1:]
    body = body.replace("${'$'}", "$")
    if replacements:
        for key, value in replacements.items():
            if re.fullmatch(r"\$[A-Za-z_][A-Za-z0-9_]*", key):
                body = re.sub(re.escape(key) + r"(?![A-Za-z0-9_])", value, body)
            else:
                body = body.replace(key, value)
    return body


def extract_all_raw_strings(block: str) -> list[str]:
    result: list[str] = []
    pos = 0
    while True:
        start = block.find('"""', pos)
        if start < 0:
            break
        end = block.find('"""', start + 3)
        if end < 0:
            raise AssertionError("unterminated raw string in block")
        result.append(block[start + 3 : end])
        pos = end + 3
    return result


def extract_function_script(text: str, signature: str, replacements: dict[str, str] | None = None) -> str:
    idx = text.find(signature)
    if idx < 0:
        raise AssertionError(f"function not found: {signature!r}")
    raws = extract_all_raw_strings(text[idx:])
    if not raws:
        raise AssertionError(f"raw string not found for function: {signature!r}")
    return unquote_kotlin_raw(raws[0], replacements)


def extract_stage_execute_script(stage_block: str) -> str:
    raws = extract_all_raw_strings(stage_block)
    if not raws:
        raise AssertionError("raw string not found in stage block")
    return unquote_kotlin_raw(raws[0])


def native_publish_junit(
    workspace: Path,
    suite: str,
    required: bool,
    fail_on_failure: bool,
) -> tuple[str, list[dict[str, int]]]:
    """Mirror CorePublishJUnitReportsStep's XML-first contract on workspace-staged reports."""
    reports = sorted((workspace / "surefire-reports" / suite).glob("TEST-*.xml"))
    if not reports:
        if required:
            return "FAIL_MISSING", []
        return "ABSENT", []

    parsed: list[dict[str, int]] = []
    for path in reports:
        raw = path.read_bytes()
        if not raw:
            return "FAIL_INVALID", []
        try:
            root = ET.fromstring(raw)
        except ET.ParseError:
            return "FAIL_INVALID", []
        tag = root.tag.rsplit("}", 1)[-1]
        if tag not in ("testsuite", "testsuites"):
            return "FAIL_INVALID", []
        suites = [root] if tag == "testsuite" else [el for el in root.iter() if el.tag.rsplit("}", 1)[-1] == "testsuite"]
        if not suites:
            suites = [root]
        tests = failures = errors = skipped = 0
        for el in suites:
            try:
                tests += int(el.attrib.get("tests", "0"))
                failures += int(el.attrib.get("failures", "0"))
                errors += int(el.attrib.get("errors", "0"))
                skipped += int(el.attrib.get("skipped", "0"))
            except ValueError:
                return "FAIL_INVALID", []
        parsed.append({"tests": tests, "failures": failures, "errors": errors, "skipped": skipped})

    if fail_on_failure:
        total_tests = sum(item["tests"] for item in parsed)
        failed = sum(item["failures"] + item["errors"] for item in parsed)
        if failed > 0:
            return "FAIL_TESTS", parsed
        if total_tests == 0:
            return "FAIL_ZERO_TESTS", parsed
    return "PUBLISHED_OK", parsed


def write_executable(path: Path, body: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(body, encoding="utf-8")
    path.chmod(path.stat().st_mode | stat.S_IXUSR | stat.S_IXGRP | stat.S_IXOTH)


def make_env(
    tmp: Path,
    maven_exit: int,
    xml_files: dict[str, str] | None,
    docker_present: bool,
    docker_host: str = "",
    stale_xml: bool = False,
    stale_status: str | None = None,
) -> tuple[Path, Path, Path, dict[str, str]]:
    workspace = tmp / "ws"
    lab_dir = tmp / "lab"
    project = lab_dir / "project"
    fake_bin = tmp / "bin"
    workspace.mkdir(parents=True)
    project.mkdir(parents=True)
    fake_bin.mkdir(parents=True)

    # Provide only controlled utilities so host docker does not leak into the test.
    for cmd in ("sh", "mkdir", "mktemp", "mv", "rm", "cp", "printf", "readlink", "dirname", "basename", "cat", "ls"):
        found = shutil.which(cmd)
        if found:
            link = fake_bin / cmd
            if not link.exists():
                os.symlink(found, link)

    if docker_present:
        write_executable(fake_bin / "docker", "#!/bin/sh\nexit 0\n")

    if stale_xml:
        for stale_dir in (
            project / "target" / "surefire-reports",
            lab_dir / "reports" / "unit",
            lab_dir / "reports" / "integration",
            lab_dir / "reports" / "containers",
            workspace / "surefire-reports" / "unit",
            workspace / "surefire-reports" / "integration",
            workspace / "surefire-reports" / "containers",
        ):
            stale_dir.mkdir(parents=True, exist_ok=True)
            (stale_dir / "TEST-Stale.xml").write_text(RED_XML, encoding="utf-8")

    if stale_status is not None:
        verdict_dir = lab_dir / "verdicts"
        verdict_dir.mkdir(parents=True, exist_ok=True)
        for name in SUITES:
            (verdict_dir / f"{name}.status").write_text(stale_status + "\n", encoding="utf-8")

    (lab_dir / "env.sh").write_text(":\n", encoding="utf-8")

    xml_writer_lines = []
    if xml_files:
        xml_writer_lines.append("mkdir -p target/surefire-reports")
        for filename, content in xml_files.items():
            xml_writer_lines.append(f"cat > target/surefire-reports/{filename} <<'XML'\n{content}\nXML")
    mvnw_body = "#!/bin/sh\n" + "\n".join(xml_writer_lines) + f"\nexit {maven_exit}\n"
    write_executable(project / "mvnw", mvnw_body)

    env = {
        "PATH": str(fake_bin),
        "HOME": str(tmp),
        "LAB_DIR": str(lab_dir),
    }
    if docker_host:
        env["DOCKER_HOST"] = docker_host
    return workspace, lab_dir, project, env


def run_sh(script: str, cwd: Path, env: dict[str, str]) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        ["sh", "-c", script],
        cwd=str(cwd),
        env=env,
        capture_output=True,
        text=True,
        timeout=15,
    )


class PetclinicExampleContractTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.source = EXAMPLE.read_text(encoding="utf-8")
        cls.lines = cls.source.splitlines()

    def test_provenance_header_and_minimum_engine_notice_on_line_3(self) -> None:
        match = HEADER_RE.match(self.lines[0])
        self.assertIsNotNone(match, f"line 1 is not a valid GENERATED-DIVERGENTE header: {self.lines[0]!r}")
        self.assertEqual(match.group(1), "05b7237")
        self.assertTrue(
            self.lines[2].startswith("// Minimum engine:"),
            f"line 3 must hold the // Minimum engine: notice, got: {self.lines[2]!r}",
        )
        for token in ("0.110.0", "verifyCoverage", "failOnFailure"):
            self.assertIn(token, self.lines[2])

    def test_no_manual_xml_or_legacy_counter_parsing_remains(self) -> None:
        forbidden = [
            "xml.etree",
            "ElementTree",
            "last = counters[-1]",
            "counters = [e for e in root.iter('counter')",
            "root.attrib.get(name, '0')",
            "summary.sh",
            "junitResults",
            "grep -o '<counter",
            "<testsuite[^>]*",
        ]
        for needle in forbidden:
            with self.subTest(needle=needle):
                self.assertNotIn(needle, self.source)

    def test_coverage_uses_native_verify_coverage_and_fails_closed_on_invalid_floor(self) -> None:
        block = extract_brace_block(self.source, 'stage("coverage")')
        self.assertIn('verifyCoverage(report = "coverage-report/jacoco.xml", minPercent = coverageMin)', block)
        self.assertNotIn("scopeKind", block)
        self.assertNotIn("required = false", block)
        self.assertIn("takeIf { it in 0..100 }", block)
        self.assertNotIn("?: 0", block)
        self.assertNotIn("?: 60", block)

        raws = extract_all_raw_strings(block)
        self.assertEqual(len(raws), 2, "expected invalid-floor refusal script and jacoco copy script")
        refusal_script = unquote_kotlin_raw(raws[0])
        copy_script = unquote_kotlin_raw(raws[1])

        with tempfile.TemporaryDirectory(prefix="petclinic-cov-") as raw_tmp:
            tmp = Path(raw_tmp)
            ws, lab_dir, project, env = make_env(tmp, maven_exit=0, xml_files=None, docker_present=False)
            refuse_res = run_sh(refusal_script, ws, env)
            self.assertEqual(refuse_res.returncode, 2)
            self.assertIn("COVERAGE_MIN", refuse_res.stderr)

            jacoco = project / "target" / "site" / "jacoco" / "jacoco.xml"
            jacoco.parent.mkdir(parents=True)
            payload = '<report name="sample"><counter type="LINE" missed="2" covered="8"/></report>'
            jacoco.write_text(payload, encoding="utf-8")
            copy_res = run_sh(copy_script, ws, env)
            self.assertEqual(copy_res.returncode, 0, copy_res.stderr)
            self.assertEqual((ws / "coverage-report" / "jacoco.xml").read_text(encoding="utf-8"), payload)

    def test_stage_step_ordering_and_no_premature_exit_or_not_run(self) -> None:
        for suite in ("unit", "integration"):
            with self.subTest(suite=suite):
                block = extract_brace_block(self.source, f'stage("{suite}")')
                pub_needle = f'publishJUnitReports("surefire-reports/{suite}/TEST-*.xml", failOnFailure = true)'
                ver_needle = f'sh(requiredVerdictScript("{suite}"))'
                i_pub = block.find(pub_needle)
                i_ver = block.find(ver_needle)
                self.assertGreater(i_pub, 0)
                self.assertGreater(i_ver, i_pub)
                exec_script = extract_stage_execute_script(block)
                body = "\n".join(line for line in exec_script.splitlines() if not line.lstrip().startswith("#"))
                self.assertNotIn("NOT_RUN", body)
                self.assertIsNone(re.search(r"^\s*exit\s+[0-9]", body, re.MULTILINE))

        cont_block = extract_brace_block(self.source, 'stage("containers")')
        i_pub = cont_block.find(
            'publishJUnitReports("surefire-reports/containers/TEST-*.xml", required = false, failOnFailure = true)'
        )
        i_ver = cont_block.find("sh(containersVerdictScript())")
        self.assertGreater(i_pub, 0)
        self.assertGreater(i_ver, i_pub)
        exec_script = extract_stage_execute_script(cont_block)
        body = "\n".join(line for line in exec_script.splitlines() if not line.lstrip().startswith("#"))
        self.assertNotIn("NOT_RUN", body)
        self.assertIsNone(re.search(r"^\s*exit\s+[0-9]", body, re.MULTILINE))

    def _run_required_case(
        self,
        suite: str,
        maven_exit: int,
        xml_files: dict[str, str] | None,
        want_pub: str,
        want_verdict_rc: int | None,
        want_needle: str,
        stale_xml: bool = False,
        stale_status: str | None = None,
    ) -> None:
        block = extract_brace_block(self.source, f'stage("{suite}")')
        with tempfile.TemporaryDirectory(prefix=f"petclinic-{suite}-") as raw_tmp:
            tmp = Path(raw_tmp)
            ws, lab_dir, _, env = make_env(
                tmp,
                maven_exit=maven_exit,
                xml_files=xml_files,
                docker_present=False,
                stale_xml=stale_xml,
                stale_status=stale_status,
            )
            exec_script = extract_stage_execute_script(block)
            exec_res = run_sh(exec_script, ws, env)
            self.assertEqual(exec_res.returncode, 0, f"execute failed: {exec_res.stderr}")

            expected_files = sorted(xml_files.keys()) if xml_files else []
            lab_copied = sorted(p.name for p in (lab_dir / "reports" / suite).glob("TEST-*.xml"))
            ws_copied = sorted(p.name for p in (ws / "surefire-reports" / suite).glob("TEST-*.xml"))
            self.assertEqual(lab_copied, expected_files)
            self.assertEqual(ws_copied, expected_files)

            if stale_xml:
                moved_src = list((lab_dir / "stale-reports" / suite).glob("attempt.*/surefire-reports/TEST-Stale.xml"))
                moved_lab = list((lab_dir / "stale-reports" / suite).glob("attempt.*/destination-1/TEST-Stale.xml"))
                moved_ws = list((lab_dir / "stale-reports" / suite).glob("attempt.*/destination-2/TEST-Stale.xml"))
                self.assertTrue(moved_src, "stale source XML was not archived")
                self.assertTrue(moved_lab, "stale LAB_DIR XML was not archived")
                self.assertTrue(moved_ws, "stale workspace XML was not archived")

            pub_status, receipts = native_publish_junit(ws, suite, required=True, fail_on_failure=True)
            self.assertEqual(pub_status, want_pub, f"receipts={receipts}")

            if want_verdict_rc is None:
                self.assertIn(want_needle, exec_res.stdout + exec_res.stderr)
                return

            verdict_script = extract_function_script(
                self.source,
                "fun requiredVerdictScript(suite: String): String =",
                {"$suite": suite},
            )
            ver_res = run_sh(verdict_script, ws, env)
            combined = ver_res.stdout + ver_res.stderr
            self.assertEqual(ver_res.returncode, want_verdict_rc, combined)
            self.assertIn(want_needle, combined)

    def test_required_suites_xml_first_verdict_matrix(self) -> None:
        for suite in ("unit", "integration"):
            cases = [
                ("green_exit_0", 0, {"TEST-Ok.xml": GREEN_XML}, "PUBLISHED_OK", 0, f"{suite}-verdict=JUDGED_BY_XML", False, None),
                ("red_exit_1", 1, {"TEST-Red.xml": RED_XML}, "FAIL_TESTS", None, f"{suite}-maven-status=1 {suite}-xml=yes", False, None),
                ("red_exit_0", 0, {"TEST-Red.xml": RED_XML}, "FAIL_TESTS", None, f"{suite}-maven-status=0 {suite}-xml=yes", False, None),
                ("green_exit_1", 1, {"TEST-Ok.xml": GREEN_XML}, "PUBLISHED_OK", 1, "reason=maven-exit-contradicts-xml", False, None),
                ("all_skipped_exit_0", 0, {"TEST-Skip.xml": SKIPPED_XML}, "PUBLISHED_OK", 0, f"{suite}-verdict=JUDGED_BY_XML", False, None),
                ("zero_exit_0", 0, {"TEST-Zero.xml": ZERO_XML}, "FAIL_ZERO_TESTS", None, f"{suite}-maven-status=0 {suite}-xml=yes", False, None),
                ("invalid_exit_0", 0, {"TEST-Bad.xml": INVALID_XML}, "FAIL_INVALID", None, f"{suite}-maven-status=0 {suite}-xml=yes", False, None),
                ("missing_exit_0", 0, None, "FAIL_MISSING", None, f"{suite}-maven-status=0 {suite}-xml=no", False, None),
                ("missing_exit_1", 1, None, "FAIL_MISSING", None, f"{suite}-maven-status=1 {suite}-xml=no", False, None),
                ("stale_isolated", 1, {"TEST-Ok.xml": GREEN_XML}, "PUBLISHED_OK", 1, "reason=maven-exit-contradicts-xml", True, "0 yes 0"),
            ]
            for label, maven_exit, xml_files, want_pub, want_rc, needle, stale_xml, stale_status in cases:
                with self.subTest(suite=suite, case=label):
                    self._run_required_case(suite, maven_exit, xml_files, want_pub, want_rc, needle, stale_xml, stale_status)

    def test_required_suites_fail_closed_on_missing_or_corrupt_status(self) -> None:
        for suite in ("unit", "integration"):
            with tempfile.TemporaryDirectory(prefix=f"petclinic-{suite}-bad-") as raw_tmp:
                tmp = Path(raw_tmp)
                ws, lab_dir, _, env = make_env(tmp, maven_exit=0, xml_files=None, docker_present=False)
                verdict_script = extract_function_script(
                    self.source,
                    "fun requiredVerdictScript(suite: String): String =",
                    {"$suite": suite},
                )
                missing = run_sh(verdict_script, ws, env)
                self.assertEqual(missing.returncode, 1)
                self.assertIn("reason=missing-maven-status", missing.stderr)

                vfile = lab_dir / "verdicts" / f"{suite}.status"
                vfile.parent.mkdir(parents=True, exist_ok=True)
                for bad in ("0 yes 0 extra", "0 yes 2", "x yes 0", "0 maybe 0"):
                    with self.subTest(suite=suite, state=bad):
                        vfile.write_text(bad + "\n", encoding="utf-8")
                        res = run_sh(verdict_script, ws, env)
                        self.assertEqual(res.returncode, 1)
                        self.assertIn("reason=invalid-verdict-state", res.stderr)

    def _run_containers_case(
        self,
        maven_exit: int,
        xml_files: dict[str, str] | None,
        docker_present: bool,
        want_pub: str,
        want_verdict_rc: int | None,
        want_needle: str,
        forbid_verdict_not_run: bool = False,
        docker_host: str = "",
        stale_xml: bool = False,
        stale_status: str | None = None,
    ) -> None:
        block = extract_brace_block(self.source, 'stage("containers")')
        with tempfile.TemporaryDirectory(prefix="petclinic-containers-") as raw_tmp:
            tmp = Path(raw_tmp)
            ws, lab_dir, _, env = make_env(
                tmp,
                maven_exit=maven_exit,
                xml_files=xml_files,
                docker_present=docker_present,
                docker_host=docker_host,
                stale_xml=stale_xml,
                stale_status=stale_status,
            )
            exec_script = extract_stage_execute_script(block)
            exec_res = run_sh(exec_script, ws, env)
            self.assertEqual(exec_res.returncode, 0, f"execute failed: {exec_res.stderr}")
            self.assertNotIn("NOT_RUN", exec_res.stdout + exec_res.stderr)

            expected_files = sorted(xml_files.keys()) if xml_files else []
            self.assertEqual(sorted(p.name for p in (lab_dir / "reports" / "containers").glob("TEST-*.xml")), expected_files)
            self.assertEqual(sorted(p.name for p in (ws / "surefire-reports" / "containers").glob("TEST-*.xml")), expected_files)

            if stale_xml:
                self.assertTrue(list((lab_dir / "stale-reports" / "containers").glob("attempt.*/surefire-reports/TEST-Stale.xml")))
                self.assertTrue(list((lab_dir / "stale-reports" / "containers").glob("attempt.*/destination-1/TEST-Stale.xml")))
                self.assertTrue(list((lab_dir / "stale-reports" / "containers").glob("attempt.*/destination-2/TEST-Stale.xml")))

            pub_status, receipts = native_publish_junit(ws, "containers", required=False, fail_on_failure=True)
            self.assertEqual(pub_status, want_pub, f"receipts={receipts}")

            if want_verdict_rc is None:
                self.assertIn(want_needle, exec_res.stdout + exec_res.stderr)
                return

            verdict_script = extract_function_script(
                self.source,
                "fun containersVerdictScript(): String =",
            )
            ver_res = run_sh(verdict_script, ws, env)
            combined = ver_res.stdout + ver_res.stderr
            if forbid_verdict_not_run:
                self.assertNotIn("NOT_RUN", combined)
            self.assertEqual(ver_res.returncode, want_verdict_rc, combined)
            self.assertIn(want_needle, combined)

    def test_containers_xml_first_verdict_matrix(self) -> None:
        cases = [
            ("control_1a_no_xml_exit_1_absent", 1, None, False, "ABSENT", 1, "reason=maven-failed-without-xml", True, "", False, None),
            ("control_1b_no_xml_exit_1_present", 1, None, True, "ABSENT", 1, "reason=maven-failed-without-xml", True, "", False, None),
            ("control_2a_no_xml_exit_0_docker_present", 0, None, True, "ABSENT", 1, "reason=no-xml-report", True, "", False, None),
            ("control_2b_no_xml_exit_0_docker_host", 0, None, False, "ABSENT", 1, "reason=no-xml-report", True, "unix:///run/user/1000/podman/podman.sock", False, None),
            ("control_3_no_xml_exit_0_absent", 0, None, False, "ABSENT", 0, "containers=NOT_RUN reason=no-container-engine", False, "", False, None),
            ("surefire_1_pass", 0, {"TEST-MySql.xml": GREEN_XML}, True, "PUBLISHED_OK", 0, "containers-verdict=JUDGED_BY_XML", True, "", False, None),
            ("surefire_2_failure", 1, {"TEST-MySql.xml": RED_XML}, True, "FAIL_TESTS", None, "containers-maven-status=1 containers-xml=yes", False, "", False, None),
            ("surefire_3_failure_no_docker", 1, {"TEST-MySql.xml": RED_XML}, False, "FAIL_TESTS", None, "containers-maven-status=1 containers-xml=yes containers-copy-failed=0 containers-engine=absent", False, "", False, None),
            ("surefire_4_all_skipped", 0, {"TEST-MySql.xml": SKIPPED_XML}, False, "PUBLISHED_OK", 0, "containers-verdict=JUDGED_BY_XML", True, "", False, None),
            ("surefire_5_no_docker", 0, None, False, "ABSENT", 0, "containers=NOT_RUN reason=no-container-engine", False, "", False, None),
            ("contradiction_green_exit_1_present", 1, {"TEST-MySql.xml": GREEN_XML}, True, "PUBLISHED_OK", 1, "reason=maven-exit-contradicts-xml", True, "", False, None),
            ("contradiction_green_exit_1_absent", 1, {"TEST-MySql.xml": GREEN_XML}, False, "PUBLISHED_OK", 1, "reason=maven-exit-contradicts-xml", True, "", False, None),
            ("contradiction_green_exit_0_absent", 0, {"TEST-MySql.xml": GREEN_XML}, False, "PUBLISHED_OK", 0, "containers-verdict=JUDGED_BY_XML", True, "", False, None),
            ("contradiction_red_exit_0_absent", 0, {"TEST-MySql.xml": RED_XML}, False, "FAIL_TESTS", None, "containers-maven-status=0 containers-xml=yes containers-copy-failed=0 containers-engine=absent", False, "", False, None),
            ("invalid_zero_exit_0_absent", 0, {"TEST-MySql.xml": ZERO_XML}, False, "FAIL_ZERO_TESTS", None, "containers-maven-status=0 containers-xml=yes containers-copy-failed=0 containers-engine=absent", False, "", False, None),
            ("invalid_malformed_exit_0_absent", 0, {"TEST-MySql.xml": INVALID_XML}, False, "FAIL_INVALID", None, "containers-maven-status=0 containers-xml=yes containers-copy-failed=0 containers-engine=absent", False, "", False, None),
            ("stale_isolated", 1, {"TEST-MySql.xml": GREEN_XML}, False, "PUBLISHED_OK", 1, "reason=maven-exit-contradicts-xml", True, "", True, "0 no 0 absent"),
        ]
        for (
            label, maven_exit, xml_files, docker_present, want_pub, want_rc,
            needle, forbid_not_run, docker_host, stale_xml, stale_status,
        ) in cases:
            with self.subTest(case=label):
                self._run_containers_case(
                    maven_exit, xml_files, docker_present, want_pub, want_rc,
                    needle, forbid_not_run, docker_host, stale_xml, stale_status,
                )

    def test_containers_fail_closed_on_missing_or_corrupt_status(self) -> None:
        with tempfile.TemporaryDirectory(prefix="petclinic-containers-bad-") as raw_tmp:
            tmp = Path(raw_tmp)
            ws, lab_dir, _, env = make_env(tmp, maven_exit=0, xml_files=None, docker_present=False)
            verdict_script = extract_function_script(self.source, "fun containersVerdictScript(): String =")
            missing = run_sh(verdict_script, ws, env)
            self.assertEqual(missing.returncode, 1)
            self.assertIn("reason=missing-verdict-state", missing.stderr)

            vfile = lab_dir / "verdicts" / "containers.status"
            vfile.parent.mkdir(parents=True, exist_ok=True)
            for bad in ("0 no 0 maybe", "0 no 2 absent", "0 no 0 absent extra", "x no 0 absent"):
                with self.subTest(state=bad):
                    vfile.write_text(bad + "\n", encoding="utf-8")
                    res = run_sh(verdict_script, ws, env)
                    self.assertEqual(res.returncode, 1)
                    self.assertIn("reason=invalid-verdict-state", res.stderr)

    def test_copy_failure_fails_closed_without_false_not_run(self) -> None:
        if os.geteuid() == 0:
            self.skipTest("root bypasses chmod 0500 read-only directory check")
        for suite in ("unit", "containers"):
            for target_kind in ("lab", "workspace"):
                with self.subTest(suite=suite, target=target_kind):
                    block = extract_brace_block(self.source, f'stage("{suite}")')
                    with tempfile.TemporaryDirectory(prefix=f"petclinic-copy-{suite}-") as raw_tmp:
                        tmp = Path(raw_tmp)
                        ws, lab_dir, _, env = make_env(
                            tmp, maven_exit=0, xml_files={"TEST-Ok.xml": GREEN_XML}, docker_present=False
                        )
                        locked = (lab_dir / "reports" / suite) if target_kind == "lab" else (ws / "surefire-reports" / suite)
                        locked.mkdir(parents=True, exist_ok=True)
                        locked.chmod(0o500)
                        try:
                            exec_res = run_sh(extract_stage_execute_script(block), ws, env)
                        finally:
                            locked.chmod(0o700)
                        self.assertEqual(exec_res.returncode, 0, exec_res.stderr)
                        self.assertIn("JUnit copy failed", exec_res.stderr)
                        self.assertIn(f"{suite}-copy-failed=1", exec_res.stdout)

                        if suite == "unit":
                            verdict_script = extract_function_script(
                                self.source,
                                "fun requiredVerdictScript(suite: String): String =",
                                {"$suite": "unit"},
                            )
                        else:
                            verdict_script = extract_function_script(
                                self.source,
                                "fun containersVerdictScript(): String =",
                            )
                        ver_res = run_sh(verdict_script, ws, env)
                        self.assertEqual(ver_res.returncode, 1)
                        self.assertIn("reason=copy-failed", ver_res.stderr)
                        self.assertNotIn("NOT_RUN", ver_res.stdout + ver_res.stderr)


if __name__ == "__main__":
    unittest.main(verbosity=2)
