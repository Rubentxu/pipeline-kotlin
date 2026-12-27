#!/usr/bin/env python3
"""Contract test of scripts/release/close-promotion.sh against a fake Portal.

Nothing leaves the machine: the Portal upload, status, deployments and
repository endpoints are one loopback server the test owns (the same double
the Central upload contract test drives), the uploader is the real
scripts/release/upload-sdk-bundle.sh copied into a fake layout with the
signing-trust reader and the bundle checker faked, and the cold consumer is
a counting double: it records every execution so the test can assert the
consumer ran exactly once per candidate and destination, and it can be
told to fail so a promotion interrupted after Central published can be
resumed.

The scenarios are the promotion's partial truths:

  - GitHub published, Central FAILED: NOT DONE, and the cold consumer is
    not run against a repository that does not serve the version.
  - GitHub published, Central verified, cold consumer passes: DONE — and a
    second run resumes from the receipt and the journal, posting nothing
    and running no consumer again.
  - Central verified, GitHub Packages mirror FAILED: DONE, with the mirror
    declared FAIL in the verdict — its own answer, deciding nothing.
  - GitHub not published: NOT DONE before Central is asked; nothing sent.
  - Interrupted after Central published, cold consumer failed: resume
    recovers the receipt without reposting, asks the consumer again, and
    closes DONE with exactly one successful consumer execution.
  - A receipt naming another candidate: CONFLICT, nothing sent — another
    publication's proof does not close this promotion.
  - The manifest naming the candidate in its canonical sha256:<hex> form:
    DONE — the producer's representation is the one the closure accepts.
  - A GitHub verdict for another GA tag, or for a release candidate: NOT
    DONE before Central is asked; nothing sent.
  - After a DONE promotion, the manifest changed or the admission
    withdrawn: NOT DONE on resume and nothing sent again — a receipt
    binds the exact manifest and the admission it was published under.
  - A bundle byte differing from the manifest: NOT DONE before Central
    is asked; nothing sent — a different byte prevents promotion.
  - Prepare mode, candidate authorized by its artifact (candidate,
    version and manifest digest bound): PREPARED with no GA consulted —
    and a following promote reuses the prepared receipt and consumer
    without posting again.
  - Prepare mode without a bound authorization (another candidate, or
    another manifest digest): NOT DONE before Central; nothing sent —
    and no GitHub verdict is accepted as its substitute.
  - Prepare mode against an ambiguous Portal answer: NOT PREPARED, the
    receipt stands UNCERTAIN, and a resume posts nothing again.

The cold consumer double measures the gate's journal, not a compilation:
the real consumer is scripts/release/verify-cold-consumer.sh, run by the
promotion against the real repository. This test starts nothing of the
product and publishes nothing real.
"""
import hashlib
import json
import os
import secrets
import shutil
import subprocess
import tempfile
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlsplit

REPO = Path(__file__).resolve().parent.parent
DEPLOYMENT_ID = "cbd880c2-ff22-400a-a116-55f1293caa21"
DEPLOYMENT_NAME = "pipelinek-0.0.0"
VERSION = "0.0.0"
CANDIDATE = "a" * 64
OTHER_CANDIDATE = "b" * 64
ARTIFACTS = {
    "dev/rubentxu/pipelinek/example/0.0.0/example-0.0.0.pom": b"<project/>\n",
    "dev/rubentxu/pipelinek/example/0.0.0/example-0.0.0.jar": b"fake jar bytes\n",
}


class FakePortal(ThreadingHTTPServer):
    daemon_threads = True

    def __init__(self, bundle_root):
        super().__init__(("127.0.0.1", 0), Handler)
        self.bundle_root = bundle_root
        self.posts = []
        self.status_plan = [(200, json.dumps(
            {"deploymentId": DEPLOYMENT_ID, "deploymentState": "PUBLISHED"}).encode())]
        self.status_calls = 0
        self.upload_body = DEPLOYMENT_ID.encode()
        self.lock = threading.Lock()

    def set_upload_body(self, body):
        with self.lock:
            self.upload_body = body

    def set_status_plan(self, plan):
        with self.lock:
            self.status_plan = plan
            self.status_calls = 0

    def next_status(self):
        with self.lock:
            index = min(self.status_calls, len(self.status_plan) - 1)
            self.status_calls += 1
            return self.status_plan[index]


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def _send(self, code, body, ctype="application/json"):
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        path = urlsplit(self.path)
        if path.path == "/api/v1/publisher/status":
            self._send(405, b'{"error":"POST required"}')
        elif path.path == "/api/v1/publisher/deployments":
            self._send(200, b"[]")
        elif path.path.startswith("/repo/"):
            target = self.server.bundle_root / path.path[len("/repo/"):]
            if target.is_file():
                self._send(200, target.read_bytes(), "application/octet-stream")
            else:
                self._send(404, b"no such artifact", "text/plain")
        else:
            self._send(404, b"no such route", "text/plain")

    def do_POST(self):
        path = urlsplit(self.path)
        if path.path == "/api/v1/publisher/status":
            code, body = self.server.next_status()
            self._send(code, body)
            return
        self.rfile.read(int(self.headers.get("Content-Length", 0)))
        self.server.posts.append({"path": path.path})
        self._send(201, self.server.upload_body, "text/plain")


def status_body(status):
    return json.dumps({"deploymentId": DEPLOYMENT_ID, "deploymentState": status}).encode()


FAKE_COLD_CONSUMER = """#!/usr/bin/env bash
set -Eeuo pipefail
printf 'invocation\\n' >> "$COLD_COUNTER_FILE"
repository="" expect_version="" out=""
while [[ $# -gt 0 ]]; do
    case "$1" in
        --repository) repository="$2"; shift 2 ;;
        --expect-version) expect_version="$2"; shift 2 ;;
        --out) out="$2"; shift 2 ;;
        *) printf 'fake cold consumer: unknown argument %s\\n' "$1" >&2; exit 2 ;;
    esac
done
if [[ "$(cat "$COLD_MODE_FILE")" != "PASS" ]]; then
    printf 'COLD-CONSUMER: FAIL\\n'
    exit 1
fi
mkdir -p -- "$(dirname -- "$out")"
{
    printf 'cold_consumer=1\\n'
    printf 'sdk_version=%s\\n' "$expect_version"
    printf 'sdk_requested_version=%s\\n' "$expect_version"
    printf 'repository=%s\\n' "$repository"
    printf 'artifacts_matched=3\\n'
    printf 'client_digest=%s\\n' "$(printf 'd%.0s' $(seq 64))"
} > "$out"
printf 'COLD-CONSUMER: PASS\\n'
"""


class PromotionClosureTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        root = Path(self.tmp.name)
        self.root = root
        release = root / "scripts/release"
        release.mkdir(parents=True)
        for name in ("close-promotion.sh", "upload-sdk-bundle.sh"):
            shutil.copyfile(REPO / "scripts/release" / name, release / name)
        (release / "read-signing-trust.sh").write_text(
            'signing_current_key() { echo "FAKE|local"; }\n')
        (release / "verify-cold-consumer.sh").write_text(FAKE_COLD_CONSUMER)
        (release / "verify-cold-consumer.sh").chmod(0o755)
        (root / "scripts").mkdir(exist_ok=True)
        (root / "scripts/check-sdk-bundle.py").write_text(
            'print("PASS 9 fake local proof")\n')

        self.bundle = root / "bundle"
        for rel, data in ARTIFACTS.items():
            target = self.bundle / rel
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(data)
        self.manifest = root / "maven-publication-manifest.json"
        self.manifest.write_text(json.dumps({
            "schema_version": "pipelinek-maven-publication-manifest-2",
            "candidate_id": CANDIDATE,
            "product_version": VERSION,
            "sdk_zip": {"name": f"pipelinek-{VERSION}.sdk.zip",
                        "sha256": "b" * 64},
            "artifacts": [
                {"path": rel, "kind": "POM" if rel.endswith(".pom") else "JAR",
                 "sha256": hashlib.sha256(data).hexdigest()}
                for rel, data in ARTIFACTS.items()
            ],
            "bundle_sha256": "c" * 64,
        }, indent=2) + "\n")
        self.verdict = root / "verdict.txt"
        self.verdict.write_text("maven publication ADMITTED: local fixture\n")
        self.github_verdict = root / "github-release.txt"
        self.github_verdict.write_text(
            "github-release: PUBLISHED tag=v0.0.0 prerelease=0 assets=2 remote=origin\n")
        self.mirror_verdict = root / "mirror.txt"
        self.central_receipt = root / "central-receipt.json"
        self.journal = root / "journal.txt"
        self.consumer_receipt = root / "cold-consumer.txt"
        self.out = root / "promotion-verdict.txt"
        self.scratch = root / "scratch"
        self.scratch.mkdir()
        self.counter = root / "cold-counter.txt"
        self.cold_mode = root / "cold-mode.txt"
        self.cold_mode.write_text("PASS")

        self.portal = FakePortal(self.bundle)
        self.thread = threading.Thread(target=self.portal.serve_forever,
                                       daemon=True)
        self.thread.start()
        self.addCleanup(self._stop_portal)
        self.base = f"http://127.0.0.1:{self.portal.server_port}"

    def _stop_portal(self):
        self.portal.shutdown()
        self.portal.server_close()
        self.thread.join()

    def run_gate(self, candidate=CANDIDATE, mirror=None, timeout=120):
        env = {
            "PATH": os.environ["PATH"],
            "HOME": self.tmp.name,
            "TMPDIR": str(self.scratch),
            "NO_PROXY": "*",
            "SONATYPE_USERNAME": "canary-user-" + secrets.token_hex(6),
            "SONATYPE_PASSWORD": secrets.token_hex(12),
            "COLD_COUNTER_FILE": str(self.counter),
            "COLD_MODE_FILE": str(self.cold_mode),
        }
        args = [
            "bash", str(self.root / "scripts/release/close-promotion.sh"),
            "--candidate-id", f"sha256:{candidate}",
            "--version", VERSION,
            "--github-verdict", str(self.github_verdict),
            "--bundle", str(self.bundle),
            "--verdict", str(self.verdict),
            "--manifest", str(self.manifest),
            "--url", f"{self.base}/api/v1/publisher/upload",
            "--repository", f"{self.base}/repo/",
            "--central-receipt", str(self.central_receipt),
            "--journal", str(self.journal),
            "--consumer-receipt", str(self.consumer_receipt),
            "--out", str(self.out),
            "--timeout-seconds", "10",
            "--poll-interval-seconds", "1",
            "--verify-timeout-seconds", "10",
        ]
        if mirror is not None:
            self.mirror_verdict.write_text(mirror)
            args += ["--mirror-verdict", str(self.mirror_verdict)]
        return subprocess.run(args, cwd=self.root, env=env,
                              capture_output=True, text=True, timeout=timeout)

    def write_prepare_authorization(self, candidate=CANDIDATE, manifest_digest=None):
        if manifest_digest is None:
            manifest_digest = hashlib.sha256(self.manifest.read_bytes()).hexdigest()
        self.prepare_authorization = self.root / "prepare-authorization.txt"
        self.prepare_authorization.write_text(
            f"prepare-authorization: AUTHORIZED candidate_id=sha256:{candidate} "
            f"version={VERSION} manifest_sha256={manifest_digest}\n")
        return self.prepare_authorization

    def run_prepare(self, candidate=CANDIDATE, with_github=False, timeout=120,
                    rewrite_auth=True):
        if rewrite_auth:
            authorization = self.write_prepare_authorization(candidate)
        else:
            authorization = self.prepare_authorization
        env = {
            "PATH": os.environ["PATH"],
            "HOME": self.tmp.name,
            "TMPDIR": str(self.scratch),
            "NO_PROXY": "*",
            "SONATYPE_USERNAME": "canary-user-" + secrets.token_hex(6),
            "SONATYPE_PASSWORD": secrets.token_hex(12),
            "COLD_COUNTER_FILE": str(self.counter),
            "COLD_MODE_FILE": str(self.cold_mode),
        }
        args = [
            "bash", str(self.root / "scripts/release/close-promotion.sh"),
            "--mode", "prepare",
            "--candidate-id", f"sha256:{candidate}",
            "--version", VERSION,
            "--prepare-authorization", str(authorization),
            "--bundle", str(self.bundle),
            "--verdict", str(self.verdict),
            "--manifest", str(self.manifest),
            "--url", f"{self.base}/api/v1/publisher/upload",
            "--repository", f"{self.base}/repo/",
            "--central-receipt", str(self.central_receipt),
            "--journal", str(self.journal),
            "--consumer-receipt", str(self.consumer_receipt),
            "--out", str(self.out),
            "--timeout-seconds", "10",
            "--poll-interval-seconds", "1",
            "--verify-timeout-seconds", "10",
        ]
        if with_github:
            args += ["--github-verdict", str(self.github_verdict)]
        return subprocess.run(args, cwd=self.root, env=env,
                              capture_output=True, text=True, timeout=timeout)

    def cold_invocations(self):
        if not self.counter.exists():
            return 0
        return len(self.counter.read_text().splitlines())

    def verdict_text(self):
        return self.out.read_text()

    def test_github_ok_central_failed_is_not_done_and_consumer_never_runs(self):
        self.portal.set_status_plan([(200, status_body("FAILED"))])
        result = self.run_gate()
        self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)
        verdict = self.verdict_text()
        self.assertIn("promotion: NOT DONE", verdict)
        self.assertIn("central: FAILED", verdict)
        self.assertIn("cold-consumer: NOT_RUN", verdict)
        self.assertEqual(len(self.portal.posts), 1)
        self.assertEqual(self.cold_invocations(), 0)

    def test_done_then_resume_reuses_receipt_and_consumer(self):
        self.portal.set_status_plan([(200, status_body("PUBLISHED"))])
        first = self.run_gate()
        self.assertEqual(first.returncode, 0, first.stdout + first.stderr)
        self.assertIn("promotion: DONE", self.verdict_text())
        self.assertIn("mirror: NOT_DECLARED", self.verdict_text())
        self.assertEqual(len(self.portal.posts), 1)
        self.assertEqual(self.cold_invocations(), 1)

        second = self.run_gate()
        self.assertEqual(second.returncode, 0, second.stdout + second.stderr)
        verdict = self.verdict_text()
        self.assertIn("promotion: DONE", verdict)
        self.assertIn("reused", verdict)
        self.assertEqual(len(self.portal.posts), 1,
                         "resume must not post to the Portal again")
        self.assertEqual(self.cold_invocations(), 1,
                         "the cold consumer runs once per candidate and destination")

    def test_central_ok_mirror_failed_done_with_mirror_declared(self):
        self.portal.set_status_plan([(200, status_body("PUBLISHED"))])
        result = self.run_gate(mirror="github-packages-mirror: FAIL\n")
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        verdict = self.verdict_text()
        self.assertIn("promotion: DONE", verdict)
        self.assertIn("mirror: FAIL", verdict)
        self.assertIn("central: PUBLISHED_VERIFIED", verdict)

    def test_github_not_published_is_not_done_before_central(self):
        self.github_verdict.write_text(
            "github-release: REFUSED tag=v0.0.0 (fixture)\n")
        result = self.run_gate()
        self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)
        verdict = self.verdict_text()
        self.assertIn("promotion: NOT DONE", verdict)
        self.assertIn("github-release: NOT_PUBLISHED", verdict)
        self.assertIn("central: NOT_RUN", verdict)
        self.assertEqual(self.portal.posts, [])
        self.assertEqual(self.cold_invocations(), 0)

    def test_resume_after_cold_failure_recovers_receipt_without_repost(self):
        self.portal.set_status_plan([(200, status_body("PUBLISHED"))])
        self.cold_mode.write_text("FAIL")
        first = self.run_gate()
        self.assertNotEqual(first.returncode, 0, first.stdout + first.stderr)
        self.assertIn("cold-consumer: FAIL", self.verdict_text())
        self.assertEqual(len(self.portal.posts), 1)
        receipt = json.loads(self.central_receipt.read_text())
        self.assertEqual(receipt["status"], "PUBLISHED_VERIFIED")

        self.cold_mode.write_text("PASS")
        second = self.run_gate()
        self.assertEqual(second.returncode, 0, second.stdout + second.stderr)
        self.assertIn("promotion: DONE", self.verdict_text())
        self.assertEqual(len(self.portal.posts), 1,
                         "resume recovers the receipt; it does not republish")
        journal = self.journal.read_text()
        self.assertEqual(journal.count("status=PASS"), 1,
                         "exactly one successful cold-consumer execution")
        self.assertEqual(self.cold_invocations(), 2,
                         "one failed attempt, then the resumed pass")

    def test_canonical_manifest_candidate_closes_done(self):
        self.portal.set_status_plan([(200, status_body("PUBLISHED"))])
        doc = json.loads(self.manifest.read_text())
        doc["candidate_id"] = f"sha256:{CANDIDATE}"
        self.manifest.write_text(json.dumps(doc, indent=2) + "\n")
        result = self.run_gate()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("promotion: DONE", self.verdict_text())
        self.assertEqual(len(self.portal.posts), 1)

    def test_other_ga_tag_is_not_done_before_central(self):
        self.github_verdict.write_text(
            "github-release: PUBLISHED tag=v9.9.9 prerelease=0 assets=2 remote=origin\n")
        result = self.run_gate()
        self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)
        verdict = self.verdict_text()
        self.assertIn("promotion: NOT DONE", verdict)
        self.assertIn("github-release: NOT_PUBLISHED", verdict)
        self.assertIn("central: NOT_RUN", verdict)
        self.assertEqual(self.portal.posts, [])
        self.assertEqual(self.cold_invocations(), 0)

    def test_rc_tag_is_not_done_before_central(self):
        self.github_verdict.write_text(
            "github-release: PUBLISHED tag=v0.0.0-rc1 prerelease=1 assets=2 remote=origin\n")
        result = self.run_gate()
        self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)
        verdict = self.verdict_text()
        self.assertIn("promotion: NOT DONE", verdict)
        self.assertIn("github-release: NOT_PUBLISHED", verdict)
        self.assertIn("central: NOT_RUN", verdict)
        self.assertEqual(self.portal.posts, [])
        self.assertEqual(self.cold_invocations(), 0)

    def test_manifest_changed_after_restart_is_not_done_without_new_upload(self):
        self.portal.set_status_plan([(200, status_body("PUBLISHED"))])
        first = self.run_gate()
        self.assertEqual(first.returncode, 0, first.stdout + first.stderr)
        self.assertIn("promotion: DONE", self.verdict_text())
        self.assertEqual(len(self.portal.posts), 1)

        doc = json.loads(self.manifest.read_text())
        doc["artifacts"][0]["sha256"] = "e" * 64
        self.manifest.write_text(json.dumps(doc, indent=2) + "\n")
        result = self.run_gate()
        self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)
        verdict = self.verdict_text()
        self.assertIn("promotion: NOT DONE", verdict)
        self.assertIn("central: CONFLICT", verdict)
        self.assertEqual(len(self.portal.posts), 1)

    def test_admission_withdrawn_after_restart_is_not_done_without_new_upload(self):
        self.portal.set_status_plan([(200, status_body("PUBLISHED"))])
        first = self.run_gate()
        self.assertEqual(first.returncode, 0, first.stdout + first.stderr)
        self.assertIn("promotion: DONE", self.verdict_text())
        self.assertEqual(len(self.portal.posts), 1)

        self.verdict.write_text("maven publication REFUSED: fixture\n")
        result = self.run_gate()
        self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("promotion: NOT DONE", self.verdict_text())
        self.assertEqual(len(self.portal.posts), 1)

    def test_receipt_of_another_candidate_is_a_conflict_without_post(self):
        self.portal.set_status_plan([(200, status_body("PUBLISHED"))])
        first = self.run_gate()
        self.assertEqual(first.returncode, 0, first.stdout + first.stderr)
        self.assertEqual(len(self.portal.posts), 1)

        conflict = self.run_gate(candidate=OTHER_CANDIDATE)
        self.assertNotEqual(conflict.returncode, 0,
                            conflict.stdout + conflict.stderr)
        verdict = self.verdict_text()
        self.assertIn("promotion: NOT DONE", verdict)
        self.assertIn("central: CONFLICT", verdict)
        self.assertEqual(len(self.portal.posts), 1)

    def test_prepare_authorized_prepares_without_ga(self):
        self.portal.set_status_plan([(200, status_body("PUBLISHED"))])
        result = self.run_prepare()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        verdict = self.verdict_text()
        self.assertIn("promotion: PREPARED", verdict)
        self.assertIn("mode: prepare", verdict)
        self.assertIn("github-release: NOT_REQUIRED", verdict)
        self.assertIn("prepare-authorization: AUTHORIZED", verdict)
        self.assertIn("central: PUBLISHED_VERIFIED", verdict)
        self.assertIn("cold-consumer: PASS", verdict)
        self.assertEqual(len(self.portal.posts), 1)
        self.assertEqual(self.cold_invocations(), 1)

    def test_prepare_then_promote_reuses_receipt_and_consumer(self):
        self.portal.set_status_plan([(200, status_body("PUBLISHED"))])
        prepared = self.run_prepare()
        self.assertEqual(prepared.returncode, 0, prepared.stdout + prepared.stderr)
        self.assertIn("promotion: PREPARED", self.verdict_text())
        self.assertEqual(len(self.portal.posts), 1)

        promoted = self.run_gate()
        self.assertEqual(promoted.returncode, 0, promoted.stdout + promoted.stderr)
        verdict = self.verdict_text()
        self.assertIn("promotion: DONE", verdict)
        self.assertIn("mode: promote", verdict)
        self.assertIn("github-release: PUBLISHED", verdict)
        self.assertIn("prepare-authorization: NOT_REQUIRED", verdict)
        self.assertEqual(len(self.portal.posts), 1,
                         "promoting reuses the prepared deployment; it never posts again")
        self.assertEqual(self.cold_invocations(), 1,
                         "the cold consumer ran once, at prepare time")

    def test_prepare_resume_reuses_deployment(self):
        self.portal.set_status_plan([(200, status_body("PUBLISHED"))])
        first = self.run_prepare()
        self.assertEqual(first.returncode, 0, first.stdout + first.stderr)
        second = self.run_prepare()
        self.assertEqual(second.returncode, 0, second.stdout + second.stderr)
        self.assertIn("promotion: PREPARED", self.verdict_text())
        self.assertEqual(len(self.portal.posts), 1,
                         "a resumed prepare reuses the same deployment")
        self.assertEqual(self.cold_invocations(), 1)

    def test_prepare_authorization_for_other_candidate_posts_nothing(self):
        self.portal.set_status_plan([(200, status_body("PUBLISHED"))])
        self.write_prepare_authorization(candidate=OTHER_CANDIDATE)
        result = self.run_prepare(rewrite_auth=False)
        self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)
        verdict = self.verdict_text()
        self.assertIn("promotion: NOT DONE", verdict)
        self.assertIn("prepare-authorization: REFUSED", verdict)
        self.assertIn("central: NOT_RUN", verdict)
        self.assertEqual(self.portal.posts, [])
        self.assertEqual(self.cold_invocations(), 0)

    def test_prepare_authorization_for_other_manifest_posts_nothing(self):
        self.portal.set_status_plan([(200, status_body("PUBLISHED"))])
        self.write_prepare_authorization(manifest_digest="e" * 64)
        result = self.run_prepare(rewrite_auth=False)
        self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)
        verdict = self.verdict_text()
        self.assertIn("prepare-authorization: REFUSED", verdict)
        self.assertIn("central: NOT_RUN", verdict)
        self.assertEqual(self.portal.posts, [])
        self.assertEqual(self.cold_invocations(), 0)

    def test_prepare_with_github_verdict_is_usage_error(self):
        result = self.run_prepare(with_github=True)
        self.assertEqual(result.returncode, 2, result.stdout + result.stderr)
        self.assertEqual(self.portal.posts, [])

    def test_promote_with_prepare_authorization_is_usage_error(self):
        authorization = self.write_prepare_authorization()
        result = self.run_gate()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        env = {
            "PATH": os.environ["PATH"],
            "HOME": self.tmp.name,
            "TMPDIR": str(self.scratch),
            "NO_PROXY": "*",
        }
        mixed = subprocess.run(
            ["bash", str(self.root / "scripts/release/close-promotion.sh"),
             "--candidate-id", f"sha256:{CANDIDATE}",
             "--version", VERSION,
             "--github-verdict", str(self.github_verdict),
             "--prepare-authorization", str(authorization),
             "--bundle", str(self.bundle),
             "--verdict", str(self.verdict),
             "--manifest", str(self.manifest),
             "--url", f"{self.base}/api/v1/publisher/upload",
             "--repository", f"{self.base}/repo/",
             "--central-receipt", str(self.root / "other-receipt.json"),
             "--journal", str(self.root / "other-journal.txt"),
             "--out", str(self.root / "other-out.txt")],
            cwd=self.root, env=env, capture_output=True, text=True, timeout=120)
        self.assertEqual(mixed.returncode, 2, mixed.stdout + mixed.stderr)
        self.assertEqual(len(self.portal.posts), 1)

    def test_prepare_ambiguous_answer_stands_uncertain_and_never_reposts(self):
        self.portal.set_status_plan([(200, status_body("PUBLISHED"))])
        self.portal.set_upload_body(b"")
        first = self.run_prepare()
        self.assertNotEqual(first.returncode, 0, first.stdout + first.stderr)
        verdict = self.verdict_text()
        self.assertIn("promotion: NOT DONE", verdict)
        self.assertEqual(len(self.portal.posts), 1)
        receipt = json.loads(self.central_receipt.read_text())
        self.assertEqual(receipt["status"], "UNCERTAIN")
        self.assertEqual(self.cold_invocations(), 0)

        second = self.run_prepare()
        self.assertNotEqual(second.returncode, 0, second.stdout + second.stderr)
        self.assertEqual(len(self.portal.posts), 1,
                         "an ambiguous answer forbids another automatic submission")

    def test_bundle_byte_differing_from_manifest_is_not_done_without_post(self):
        self.portal.set_status_plan([(200, status_body("PUBLISHED"))])
        jar = next(p for p in self.bundle.rglob("*.jar"))
        jar.write_bytes(b"different bytes\n")
        result = self.run_gate()
        self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)
        verdict = self.verdict_text()
        self.assertIn("promotion: NOT DONE", verdict)
        self.assertIn("central: CONFLICT", verdict)
        self.assertIn("a byte differs", verdict)
        self.assertEqual(self.portal.posts, [])
        self.assertEqual(self.cold_invocations(), 0)


if __name__ == "__main__":
    unittest.main(verbosity=2)
