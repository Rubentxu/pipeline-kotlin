#!/usr/bin/env python3
"""Contract test of the per-candidate Maven archive and restore scripts.

The staging repository a release pipeline signs its bundle into is reusable:
the next candidate prepared on the same executor clears it. The guarantee
under test is that a candidate's signed bundle, publication manifest and
request, certification documents and fingerprints survive that reuse in a
restricted per-candidate archive, and that the GA promotion recovers the
original bytes from it — verified, never rebuilt.

The scenarios are the archive's partial truths:

  - Two candidates prepared over ONE staging directory: each is archived,
    the staging directory is then removed entirely, and the first candidate
    restores into another empty directory byte for byte — with the second
    candidate's evidence separate and different.
  - A byte changed inside the archive — in the bundle or in the manifest:
    the restore refuses and copies nothing.
  - A credential-shaped file in the bundle: the archive refuses and stores
    nothing for that candidate.
  - A bundle that disagrees with its manifest: the archive refuses.
  - The archive is restricted: owner-only directories and files.
  - Re-archiving the same bytes is an idempotent success; the same
    candidate with different bytes is refused and the original stands.
  - Restoring into a non-empty directory is refused.

Nothing leaves the machine and nothing of the product is started: the two
scripts under test are the real ones, run over fixture bundles.
"""
import hashlib
import json
import shutil
import stat
import subprocess
import tempfile
import unittest
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
ARCHIVE = REPO / "scripts/release/archive-maven-candidate.sh"
RESTORE = REPO / "scripts/release/restore-maven-candidate.sh"

CANDIDATE_A = "a" * 64
CANDIDATE_B = "b" * 64
GROUP = "dev/rubentxu/pipelinek/example"


def root_digest(files):
    lines = "".join(
        f"{hashlib.sha256(data).hexdigest()}  {rel}\n"
        for rel, data in sorted(files.items())
    )
    return hashlib.sha256(lines.encode("utf-8")).hexdigest()


def prepare(staging, docs, bare, version, jar_bytes):
    """Stage one candidate's bundle (clearing the reusable staging dir)
    and write its documents; return the expected bytes of each."""
    if staging.exists():
        shutil.rmtree(staging)
    prefix = f"{GROUP}/{version}/example-{version}"
    files = {
        f"{prefix}.pom": b"<project/>\n",
        f"{prefix}.jar": jar_bytes,
        f"{prefix}.jar.asc": b"fake detached signature\n",
        f"{prefix}.pom.sha256": b"fake checksum\n",
    }
    for rel, data in files.items():
        target = staging / rel
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(data)

    artifacts = [
        {
            "path": rel,
            "kind": "POM" if rel.endswith(".pom") else "JAR",
            "sha256": hashlib.sha256(data).hexdigest(),
        }
        for rel, data in sorted(files.items())
        if rel.endswith(".pom") or rel.endswith(".jar")
    ]
    manifest = {
        "schema_version": "pipelinek-maven-publication-manifest-2",
        "candidate_id": f"sha256:{bare}",
        "product_version": version,
        "sdk_zip": {"name": f"pipelinek-{version}.sdk.zip", "sha256": "d" * 64},
        "artifacts": artifacts,
        "bundle_sha256": root_digest(files),
    }
    manifest_bytes = (json.dumps(manifest, indent=2) + "\n").encode("utf-8")
    request = {
        "schema_version": "pipelinek-maven-publication-request-1",
        "candidate_id": f"sha256:{bare}",
        "product_version": version,
        "manifest_name": "maven-publication-manifest.json",
        "manifest_sha256": hashlib.sha256(manifest_bytes).hexdigest(),
    }
    receipt = (
        f"sdk_bundle=1\nversion={version}\nrepository={staging}\n"
        "signing_key=FAKE\nsigned_artifacts=4\n"
    ).encode("utf-8")
    cert_request = json.dumps(
        {"candidate_id": f"sha256:{bare}", "battery": "fixture"}).encode("utf-8")
    cert_receipt = json.dumps(
        {"candidate_id": bare, "status": "ADMITTED"}).encode("utf-8")

    docs.mkdir(parents=True, exist_ok=True)
    written = {
        "maven-publication-manifest.json": manifest_bytes,
        "maven-publication-request.json": (json.dumps(request, indent=2) + "\n").encode("utf-8"),
        "sdk-bundle.txt": receipt,
        "certification-request.json": cert_request,
        "certification.json": cert_receipt,
    }
    for name, data in written.items():
        (docs / name).write_bytes(data)
    return {"files": files, **written}


class MavenCandidateArchiveTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        # ONE reusable staging directory for every candidate, as in the
        # release pipeline: prepare() clears it, like stage-sdk-bundle.sh.
        self.staging = self.root / "sdk-repo-staging"
        self.archive_root = self.root / "maven-candidate-archive"
        self.docs_a = self.root / "evidence-a"
        self.docs_b = self.root / "evidence-b"

    def run_archive(self, bare, docs):
        return subprocess.run(
            [
                "bash", str(ARCHIVE),
                "--candidate-id", f"sha256:{bare}",
                "--bundle", str(self.staging),
                "--manifest", str(docs / "maven-publication-manifest.json"),
                "--request", str(docs / "maven-publication-request.json"),
                "--certification-request", str(docs / "certification-request.json"),
                "--certification-receipt", str(docs / "certification.json"),
                "--receipt", str(docs / "sdk-bundle.txt"),
                "--archive-root", str(self.archive_root),
            ],
            capture_output=True, text=True, timeout=60,
        )

    def run_restore(self, bare, out):
        return subprocess.run(
            [
                "bash", str(RESTORE),
                "--candidate-id", f"sha256:{bare}",
                "--archive-root", str(self.archive_root),
                "--out", str(out),
            ],
            capture_output=True, text=True, timeout=60,
        )

    def archived(self, bare):
        return self.archive_root / bare

    def test_two_candidates_over_one_staging_restore_first_without_rebuild(self):
        expected_a = prepare(self.staging, self.docs_a, CANDIDATE_A, "0.0.0", b"jar A\n")
        # The canonical identifier is recorded inside the archive.
        first = self.run_archive(CANDIDATE_A, self.docs_a)
        self.assertEqual(first.returncode, 0, first.stderr + first.stdout)
        self.assertEqual(
            (self.archived(CANDIDATE_A) / "candidate-id.txt").read_text().strip(),
            f"sha256:{CANDIDATE_A}",
        )

        # A second candidate reuses the same staging directory, which
        # prepare() clears — exactly what the next staging run does.
        expected_b = prepare(self.staging, self.docs_b, CANDIDATE_B, "0.0.1", b"jar B\n")
        second = self.run_archive(CANDIDATE_B, self.docs_b)
        self.assertEqual(second.returncode, 0, second.stderr + second.stdout)

        # The staging directory is gone entirely: only the archives remain.
        shutil.rmtree(self.staging)

        restored_a = self.root / "restored-a"
        result = self.run_restore(CANDIDATE_A, restored_a)
        self.assertEqual(result.returncode, 0, result.stderr + result.stdout)
        for rel, data in expected_a["files"].items():
            self.assertEqual((restored_a / "bundle" / rel).read_bytes(), data, rel)
        for name in ("maven-publication-manifest.json",
                     "maven-publication-request.json",
                     "certification-request.json", "certification.json",
                     "sdk-bundle.txt"):
            self.assertEqual((restored_a / name).read_bytes(), expected_a[name], name)
        self.assertTrue((restored_a / "SHA256SUMS").is_file())

        # The second candidate's evidence is separate: its own bytes, its
        # own version, nothing of the first candidate's.
        restored_b = self.root / "restored-b"
        result_b = self.run_restore(CANDIDATE_B, restored_b)
        self.assertEqual(result_b.returncode, 0, result_b.stderr + result_b.stdout)
        jar_b = next(p for p in restored_b.rglob("*.jar"))
        self.assertEqual(jar_b.read_bytes(), b"jar B\n")
        manifest_b = json.loads(
            (restored_b / "maven-publication-manifest.json").read_text())
        self.assertEqual(manifest_b["product_version"], "0.0.1")
        self.assertNotEqual(
            expected_a["maven-publication-manifest.json"],
            expected_b["maven-publication-manifest.json"],
        )

    def test_tampered_archived_byte_refuses_restore_and_copies_nothing(self):
        prepare(self.staging, self.docs_a, CANDIDATE_A, "0.0.0", b"jar A\n")
        self.assertEqual(self.run_archive(CANDIDATE_A, self.docs_a).returncode, 0)
        jar = next(p for p in self.archived(CANDIDATE_A).rglob("*.jar"))
        jar.write_bytes(b"jar X\n")
        out = self.root / "restored"
        result = self.run_restore(CANDIDATE_A, out)
        self.assertNotEqual(result.returncode, 0)
        self.assertFalse(out.exists())

    def test_tampered_archived_manifest_refuses_restore(self):
        prepare(self.staging, self.docs_a, CANDIDATE_A, "0.0.0", b"jar A\n")
        self.assertEqual(self.run_archive(CANDIDATE_A, self.docs_a).returncode, 0)
        manifest = self.archived(CANDIDATE_A) / "maven-publication-manifest.json"
        manifest.write_bytes(manifest.read_bytes().replace(b"0.0.0", b"0.0.9"))
        out = self.root / "restored"
        result = self.run_restore(CANDIDATE_A, out)
        self.assertNotEqual(result.returncode, 0)
        self.assertFalse(out.exists())

    def test_credential_shaped_file_refuses_archive(self):
        prepare(self.staging, self.docs_a, CANDIDATE_A, "0.0.0", b"jar A\n")
        (self.staging / "secret-token.txt").write_text("not a bundle file\n")
        result = self.run_archive(CANDIDATE_A, self.docs_a)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("credential", result.stderr)
        self.assertFalse(self.archived(CANDIDATE_A).exists())

    def test_bundle_disagreeing_with_manifest_refuses_archive(self):
        prepare(self.staging, self.docs_a, CANDIDATE_A, "0.0.0", b"jar A\n")
        jar = next(p for p in self.staging.rglob("*.jar"))
        jar.write_bytes(b"other bytes\n")
        result = self.run_archive(CANDIDATE_A, self.docs_a)
        self.assertNotEqual(result.returncode, 0)
        self.assertFalse(self.archived(CANDIDATE_A).exists())

    def test_archive_permissions_are_restricted(self):
        prepare(self.staging, self.docs_a, CANDIDATE_A, "0.0.0", b"jar A\n")
        self.assertEqual(self.run_archive(CANDIDATE_A, self.docs_a).returncode, 0)
        archive = self.archived(CANDIDATE_A)
        self.assertEqual(stat.S_IMODE(self.archive_root.stat().st_mode), 0o700)
        self.assertEqual(stat.S_IMODE(archive.stat().st_mode), 0o700)
        self.assertEqual(stat.S_IMODE((archive / "bundle").stat().st_mode), 0o700)
        for path in archive.rglob("*"):
            if path.is_file():
                self.assertEqual(stat.S_IMODE(path.stat().st_mode), 0o600, str(path))

    def test_rearchive_same_bytes_ok_different_bytes_refused(self):
        prepare(self.staging, self.docs_a, CANDIDATE_A, "0.0.0", b"jar A\n")
        self.assertEqual(self.run_archive(CANDIDATE_A, self.docs_a).returncode, 0)
        again = self.run_archive(CANDIDATE_A, self.docs_a)
        self.assertEqual(again.returncode, 0, again.stderr + again.stdout)
        self.assertIn("already archived", again.stdout)

        # Same candidate identifier, different (internally consistent)
        # bytes: refused, and the original archive stands untouched.
        prepare(self.staging, self.docs_a, CANDIDATE_A, "0.0.0", b"jar A2\n")
        conflict = self.run_archive(CANDIDATE_A, self.docs_a)
        self.assertNotEqual(conflict.returncode, 0)
        jar = next(p for p in self.archived(CANDIDATE_A).rglob("*.jar"))
        self.assertEqual(jar.read_bytes(), b"jar A\n")

    def test_restore_into_nonempty_out_refuses(self):
        prepare(self.staging, self.docs_a, CANDIDATE_A, "0.0.0", b"jar A\n")
        self.assertEqual(self.run_archive(CANDIDATE_A, self.docs_a).returncode, 0)
        out = self.root / "restored"
        out.mkdir()
        (out / "someone-elses.txt").write_text("occupied\n")
        result = self.run_restore(CANDIDATE_A, out)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual((out / "someone-elses.txt").read_text(), "occupied\n")
        self.assertFalse((out / "bundle").exists())

    def test_tampered_archived_document_refuses_restore(self):
        # The staging receipt is covered by no manifest digest: the
        # archive's SHA256SUMS is its only fingerprint, so this row is the
        # one that guard alone decides.
        prepare(self.staging, self.docs_a, CANDIDATE_A, "0.0.0", b"jar A\n")
        self.assertEqual(self.run_archive(CANDIDATE_A, self.docs_a).returncode, 0)
        receipt = self.archived(CANDIDATE_A) / "sdk-bundle.txt"
        receipt.write_bytes(receipt.read_bytes().replace(b"version=0.0.0", b"version=0.0.9"))
        out = self.root / "restored"
        result = self.run_restore(CANDIDATE_A, out)
        self.assertNotEqual(result.returncode, 0)
        self.assertFalse(out.exists())

    def test_restore_unknown_candidate_refuses(self):
        prepare(self.staging, self.docs_a, CANDIDATE_A, "0.0.0", b"jar A\n")
        self.assertEqual(self.run_archive(CANDIDATE_A, self.docs_a).returncode, 0)
        result = self.run_restore(CANDIDATE_B, self.root / "restored")
        self.assertNotEqual(result.returncode, 0)


if __name__ == "__main__":
    unittest.main()
