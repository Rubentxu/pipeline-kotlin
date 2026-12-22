#!/usr/bin/env python3
"""Contract test of scripts/release/upload-sdk-bundle.sh against a fake Portal.

Nothing leaves the machine: the upload, status, deployments and repository
endpoints are one loopback server the test owns, the signing-trust reader and
the bundle checker are the local fakes the copied script layout provides,
and the credentials are a canary pair the test asserts on — present where
they must travel (the Authorization header), absent everywhere else.

The scenarios are the ones an interrupted publication can actually hit:
credentials missing (nothing sent), a transient 404 while consulting the
deployment status (consult again, never re-upload, never declare success),
an upload response that names no deployment (uncertain until the deployments
list adopts it, never a success on its own), and a rerun after an
interruption (resumes from the receipt, uploads exactly once in total).
"""
import base64
import hashlib
import json
import os
import secrets
import shutil
import subprocess
import tempfile
import threading
import unittest
from email.parser import BytesParser
from email.policy import default
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlsplit

REPO = Path(__file__).resolve().parent.parent
DEPLOYMENT_ID = "cbd880c2-ff22-400a-a116-55f1293caa21"
OTHER_DEPLOYMENT_ID = "11223344-2222-4111-8000-222222222222"
DEPLOYMENT_NAME = "pipelinek-0.0.0"
VERSION = "0.0.0"
CANARY_USER = "canary-user-" + secrets.token_hex(6)
CANARY_PASSWORD = secrets.token_hex(12)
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
        self.upload_response = (201, DEPLOYMENT_ID.encode())
        self.status_plan = [(200, json.dumps(
            {"deploymentId": DEPLOYMENT_ID, "deploymentState": "PUBLISHED"}).encode())]
        self.status_calls = 0
        self.deployments_body = b"[]"
        self.lock = threading.Lock()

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
            self._send(200, self.server.deployments_body)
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
            query = parse_qs(path.query)
            if query.get("id") != [DEPLOYMENT_ID]:
                self._send(400, b'{"error": "no deployment id"}')
                return
            self._send(code, body)
            return
        raw = self.rfile.read(int(self.headers.get("Content-Length", 0)))
        mime = b"Content-Type: " + self.headers["Content-Type"].encode() + b"\r\n\r\n"
        message = BytesParser(policy=default).parsebytes(mime + raw)
        parts = list(message.iter_parts())
        fields = [p.get_param("name", header="content-disposition") for p in parts]
        bundles = [p for p, label in zip(parts, fields) if label == "bundle"]
        bundle = bundles[0] if bundles else None
        self.server.posts.append({
            "path": path.path,
            "query": parse_qs(path.query, keep_blank_values=True),
            "parts": fields,
            "sha": hashlib.sha256(bundle.get_payload(decode=True)).hexdigest() if bundle else None,
            "authorization": self.headers.get("Authorization", ""),
        })
        code, body = self.server.upload_response
        self._send(code, body, "text/plain")


def status_body(status, deployment_id=DEPLOYMENT_ID):
    doc = {"deploymentState": status}
    if deployment_id:
        doc["deploymentId"] = deployment_id
    return json.dumps(doc).encode()


class CentralPublishTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        root = Path(self.tmp.name)
        self.root = root
        script = root / "scripts/release/upload-sdk-bundle.sh"
        script.parent.mkdir(parents=True)
        shutil.copyfile(REPO / "scripts/release/upload-sdk-bundle.sh", script)
        (script.parent / "read-signing-trust.sh").write_text(
            'signing_current_key() { echo "FAKE|local"; }\n')
        (root / "scripts/check-sdk-bundle.py").write_text('print("PASS 9 fake local proof")\n')
        self.bundle = root / "bundle"
        for rel, data in ARTIFACTS.items():
            target = self.bundle / rel
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(data)
        self.manifest = root / "maven-publication-manifest.json"
        self.manifest.write_text(json.dumps({
            "schema_version": "pipelinek-maven-publication-manifest-2",
            "candidate_id": "a" * 64,
            "product_version": VERSION,
            "sdk_zip": {"name": f"pipelinek-{VERSION}.sdk.zip", "sha256": "b" * 64},
            "artifacts": [
                {"path": rel, "kind": "POM" if rel.endswith(".pom") else "JAR",
                 "sha256": hashlib.sha256(data).hexdigest()}
                for rel, data in ARTIFACTS.items()
            ],
            "bundle_sha256": "c" * 64,
        }, indent=2) + "\n")
        self.verdict = root / "verdict.txt"
        self.verdict.write_text("maven publication ADMITTED: local fixture\n")
        self.receipt = root / "receipt.json"
        self.scratch = root / "scratch"
        self.scratch.mkdir()
        self.portal = FakePortal(self.bundle)
        self.thread = threading.Thread(target=self.portal.serve_forever, daemon=True)
        self.thread.start()
        self.addCleanup(self._stop_portal)
        self.base = f"http://127.0.0.1:{self.portal.server_port}"

    def _stop_portal(self):
        self.portal.shutdown()
        self.portal.server_close()
        self.thread.join()

    def run_script(self, credentials=True, timeout_seconds=10):
        env = {
            "PATH": os.environ["PATH"],
            "HOME": self.tmp.name,
            "TMPDIR": str(self.scratch),
            "NO_PROXY": "*",
        }
        if credentials:
            env["SONATYPE_USERNAME"] = CANARY_USER
            env["SONATYPE_PASSWORD"] = CANARY_PASSWORD
        return subprocess.run(
            ["bash", str(self.root / "scripts/release/upload-sdk-bundle.sh"),
             "--bundle", str(self.bundle),
             "--verdict", str(self.verdict),
             "--url", f"{self.base}/api/v1/publisher/upload",
             "--deployment", DEPLOYMENT_NAME,
             "--out", str(self.receipt),
             "--manifest", str(self.manifest),
             "--repository", f"{self.base}/repo/",
             "--timeout-seconds", str(timeout_seconds),
             "--poll-interval-seconds", "1",
             "--verify-timeout-seconds", "10"],
            cwd=self.root, env=env, capture_output=True, text=True, timeout=120)

    def read_receipt(self):
        return json.loads(self.receipt.read_text())

    def test_missing_credentials_sends_nothing(self):
        result = self.run_script(credentials=False)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("missing credentials", result.stderr)
        self.assertEqual(self.portal.posts, [])
        self.assertFalse(self.receipt.exists())

    def test_admission_refused_sends_nothing(self):
        self.verdict.write_text("maven publication REFUSED: local fixture\n")
        result = self.run_script()
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(self.portal.posts, [])
        self.assertFalse(self.receipt.exists())

    def test_refused_upload_does_not_echo_the_remote_body(self):
        self.portal.upload_response = (400, b"remote-refusal-canary\n")
        result = self.run_script()
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(len(self.portal.posts), 1)
        self.assertNotIn("remote-refusal-canary", result.stdout + result.stderr)
        self.assertNotIn(CANARY_PASSWORD, result.stdout + result.stderr)
        receipt = self.read_receipt()
        self.assertEqual(receipt["status"], "FAILED")
        self.assertNotIn("remote-refusal-canary", self.receipt.read_text())
        self.assertNotIn(CANARY_PASSWORD, self.receipt.read_text())

    def test_transient_404_and_validated_then_published_verified(self):
        self.portal.set_status_plan([
            (404, b"not indexed yet"),
            (404, b"not indexed yet"),
            (200, status_body("PENDING")),
            (200, status_body("VALIDATED")),
            (200, status_body("PUBLISHED")),
        ])
        result = self.run_script()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual(len(self.portal.posts), 1)
        post = self.portal.posts[0]
        self.assertEqual(post["path"], "/api/v1/publisher/upload")
        self.assertEqual(post["query"], {"name": [DEPLOYMENT_NAME],
                                         "publishingType": ["AUTOMATIC"]})
        self.assertEqual(post["parts"], ["bundle"])
        expected_auth = "Bearer " + base64.b64encode(
            f"{CANARY_USER}:{CANARY_PASSWORD}".encode()).decode()
        self.assertEqual(post["authorization"], expected_auth)
        receipt = self.read_receipt()
        self.assertEqual(receipt["status"], "PUBLISHED_VERIFIED")
        self.assertEqual(receipt["deploymentId"], DEPLOYMENT_ID)
        self.assertEqual(receipt["candidateId"], "a" * 64)
        self.assertEqual(receipt["productVersion"], VERSION)
        self.assertEqual(receipt["zipSha256"], post["sha"])
        self.assertNotIn(CANARY_PASSWORD, result.stdout + result.stderr)
        self.assertNotIn(CANARY_PASSWORD, self.receipt.read_text())

    def test_response_without_identifier_is_uncertain_and_never_reposts(self):
        self.portal.upload_response = (200, b"{}")
        self.portal.deployments_body = b"[]"
        result = self.run_script()
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(len(self.portal.posts), 1)
        receipt = self.read_receipt()
        self.assertEqual(receipt["status"], "UNCERTAIN")
        self.assertIsNone(receipt["deploymentId"])
        again = self.run_script()
        self.assertNotEqual(again.returncode, 0)
        self.assertEqual(len(self.portal.posts), 1)

    def test_response_without_identifier_adopted_from_list(self):
        self.portal.upload_response = (200, b"{}")
        self.portal.deployments_body = json.dumps(
            [{"name": DEPLOYMENT_NAME, "deploymentId": DEPLOYMENT_ID}]).encode()
        result = self.run_script()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual(len(self.portal.posts), 1)
        receipt = self.read_receipt()
        self.assertEqual(receipt["deploymentId"], DEPLOYMENT_ID)
        self.assertEqual(receipt["status"], "PUBLISHED_VERIFIED")

    def test_resume_after_interruption_does_not_repost(self):
        self.portal.set_status_plan([(200, status_body("PENDING"))])
        first = self.run_script(timeout_seconds=3)
        self.assertNotEqual(first.returncode, 0)
        self.assertEqual(len(self.portal.posts), 1)
        receipt = self.read_receipt()
        self.assertEqual(receipt["status"], "SUBMITTED")
        self.assertEqual(receipt["deploymentId"], DEPLOYMENT_ID)
        self.portal.set_status_plan([(200, status_body("PUBLISHED"))])
        second = self.run_script()
        self.assertEqual(second.returncode, 0, second.stdout + second.stderr)
        self.assertEqual(len(self.portal.posts), 1)
        self.assertEqual(self.read_receipt()["status"], "PUBLISHED_VERIFIED")

    def test_status_echoing_the_queried_deployment_is_verified(self):
        self.portal.set_status_plan([(200, json.dumps({
            "deploymentId": DEPLOYMENT_ID,
            "deploymentName": DEPLOYMENT_NAME,
            "deploymentState": "PUBLISHED"}).encode())])
        result = self.run_script()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual(len(self.portal.posts), 1)
        receipt = self.read_receipt()
        self.assertEqual(receipt["status"], "PUBLISHED_VERIFIED")
        self.assertEqual(receipt["deploymentId"], DEPLOYMENT_ID)

    def test_status_naming_a_different_deployment_is_uncertain_and_never_reposts(self):
        self.portal.set_status_plan([(200, json.dumps({
            "deploymentId": OTHER_DEPLOYMENT_ID,
            "deploymentName": DEPLOYMENT_NAME,
            "deploymentState": "PUBLISHED"}).encode())])
        result = self.run_script()
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(len(self.portal.posts), 1)
        receipt = self.read_receipt()
        self.assertEqual(receipt["status"], "UNCERTAIN")
        self.assertEqual(receipt["deploymentId"], DEPLOYMENT_ID)
        again = self.run_script()
        self.assertNotEqual(again.returncode, 0)
        self.assertEqual(len(self.portal.posts), 1)
        self.assertEqual(self.read_receipt()["status"], "UNCERTAIN")

    def test_status_without_echo_stays_pending_and_never_reposts(self):
        self.portal.set_status_plan([(200, b'{"deploymentState": "PUBLISHED"}')])
        result = self.run_script(timeout_seconds=3)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(len(self.portal.posts), 1)
        receipt = self.read_receipt()
        self.assertEqual(receipt["status"], "SUBMITTED")
        self.assertEqual(receipt["deploymentId"], DEPLOYMENT_ID)
        self.portal.set_status_plan([(200, status_body("PUBLISHED"))])
        again = self.run_script()
        self.assertEqual(again.returncode, 0, again.stdout + again.stderr)
        self.assertEqual(len(self.portal.posts), 1)
        self.assertEqual(self.read_receipt()["status"], "PUBLISHED_VERIFIED")

    def test_status_naming_two_deployments_is_uncertain_and_never_reposts(self):
        self.portal.set_status_plan([(200, json.dumps({
            "deploymentId": DEPLOYMENT_ID, "id": OTHER_DEPLOYMENT_ID,
            "deploymentState": "PUBLISHED"}).encode())])
        result = self.run_script()
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(len(self.portal.posts), 1)
        self.assertEqual(self.read_receipt()["status"], "UNCERTAIN")

    def test_download_disagreeing_with_manifest_is_not_verified(self):
        doc = json.loads(self.manifest.read_text())
        doc["artifacts"][1]["sha256"] = "0" * 64
        self.manifest.write_text(json.dumps(doc) + "\n")
        result = self.run_script()
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(len(self.portal.posts), 1)
        self.assertEqual(self.read_receipt()["status"], "PUBLISHED_UNVERIFIED")

    def test_two_same_name_deployments_are_ambiguous_and_never_repost(self):
        self.portal.upload_response = (201, b"")
        self.portal.deployments_body = json.dumps([
            {"deploymentName": DEPLOYMENT_NAME, "deploymentId": DEPLOYMENT_ID},
            {"deploymentName": DEPLOYMENT_NAME, "deploymentId": OTHER_DEPLOYMENT_ID},
        ]).encode()
        self.portal.set_status_plan([(200, json.dumps({
            "deploymentId": DEPLOYMENT_ID,
            "deploymentName": DEPLOYMENT_NAME,
            "deploymentState": "PUBLISHED"}).encode())])
        result = self.run_script()
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(len(self.portal.posts), 1)
        receipt = self.read_receipt()
        self.assertEqual(receipt["status"], "UNCERTAIN")
        self.assertIsNone(receipt["deploymentId"])
        again = self.run_script()
        self.assertNotEqual(again.returncode, 0)
        self.assertEqual(len(self.portal.posts), 1)
        self.assertEqual(self.read_receipt()["status"], "UNCERTAIN")
        self.assertIsNone(self.read_receipt()["deploymentId"])

    def test_upload_response_naming_two_deployments_is_uncertain_and_never_reposts(self):
        self.portal.upload_response = (201, json.dumps({
            "deploymentId": DEPLOYMENT_ID,
            "id": OTHER_DEPLOYMENT_ID}).encode())
        self.portal.deployments_body = b"[]"
        result = self.run_script()
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(len(self.portal.posts), 1)
        receipt = self.read_receipt()
        self.assertEqual(receipt["status"], "UNCERTAIN")
        self.assertIsNone(receipt["deploymentId"])

    def test_conflict_different_bytes_refused_without_repost(self):
        result = self.run_script()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        jar = self.bundle / "dev/rubentxu/pipelinek/example/0.0.0/example-0.0.0.jar"
        jar.write_bytes(b"other bytes\n")
        again = self.run_script()
        self.assertNotEqual(again.returncode, 0)
        self.assertIn("different publication", again.stderr)
        self.assertEqual(len(self.portal.posts), 1)


if __name__ == "__main__":
    unittest.main(verbosity=2)
