#!/usr/bin/env python3
"""The variant reader of check-sdk-bundle.py must refuse a substituted JAR.

Presence of the file a variant names is not enough: a JAR with one byte
changed is present and resolves. ``missing_variant_files`` therefore
recomputes the SHA-256 the Gradle module metadata declares and refuses a
variant that declares none, one that disagrees with the bytes, or a metadata
whose variants never name the main JAR. A POM-only BOM, which legitimately
publishes no JAR, is the one coordinate exempt from the last row.
"""
import copy
import hashlib
import importlib.util
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).resolve().parent / "check-sdk-bundle.py"
spec = importlib.util.spec_from_file_location("check_sdk_bundle", SCRIPT)
checker = importlib.util.module_from_spec(spec)
spec.loader.exec_module(checker)

ARTIFACT = "pipelinek-domain"
VERSION = "0.109.0"
JAR_BYTES = b"the main jar bytes"


def document_for(jar_bytes: bytes, with_hash: bool = True) -> dict:
    entry = {"name": f"{ARTIFACT}-{VERSION}.jar", "url": f"{ARTIFACT}-{VERSION}.jar", "size": len(jar_bytes)}
    if with_hash:
        entry["sha256"] = hashlib.sha256(jar_bytes).hexdigest()
    return {"variants": [{"name": "apiElements", "files": [entry]}]}


class MissingVariantFilesTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.version_dir = Path(self.tmp.name) / ARTIFACT / VERSION
        self.version_dir.mkdir(parents=True)
        self.jar = self.version_dir / f"{ARTIFACT}-{VERSION}.jar"
        self.jar.write_bytes(JAR_BYTES)

    def tearDown(self):
        self.tmp.cleanup()

    def problems(self, document):
        return checker.missing_variant_files(ARTIFACT, self.version_dir, document)

    def test_the_declared_bytes_pass(self):
        self.assertEqual([], self.problems(document_for(JAR_BYTES)))

    def test_a_substituted_jar_is_refused(self):
        self.jar.write_bytes(bytes([JAR_BYTES[0] ^ 1]) + JAR_BYTES[1:])
        problems = self.problems(document_for(JAR_BYTES))
        self.assertTrue(any("SHA-256" in problem for problem in problems), problems)

    def test_a_variant_without_a_digest_is_refused(self):
        problems = self.problems(document_for(JAR_BYTES, with_hash=False))
        self.assertTrue(any("SHA-256" in problem for problem in problems), problems)

    def test_variants_that_never_name_the_main_jar_are_refused(self):
        problems = self.problems({"variants": []})
        self.assertTrue(any("main JAR" in problem for problem in problems), problems)

    def test_a_pom_only_bom_without_a_jar_passes(self):
        self.jar.unlink()
        document = document_for(JAR_BYTES)
        document["variants"] = []
        self.assertEqual([], self.problems(document))

    def test_a_missing_file_is_still_refused_by_name(self):
        document = copy.deepcopy(document_for(JAR_BYTES))
        document["variants"][0]["files"][0]["url"] = "absent.jar"
        problems = self.problems(document)
        self.assertTrue(any("absent.jar" in problem for problem in problems), problems)


if __name__ == "__main__":
    unittest.main()
