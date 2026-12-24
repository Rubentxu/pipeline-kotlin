#!/usr/bin/env python3
"""Contract test of scripts/install-pipelinek.sh.

Two guarantees, both security-shaped: a base URL without TLS is refused
(cleartext http only ever for a loopback host, and only with the explicit
PIPELINEK_ALLOW_INSECURE_HTTP=1 permission, printed as a warning), and the
GitHub token never travels in curl's argv -- it reaches curl as stdin
configuration, the form scripts/release/sdkman-publish.sh already used.

Nothing real is installed and nothing leaves the machine: the happy path
runs against a loopback HTTP server, and the token path runs against a
curl stub first in PATH that records its argv and its --config stdin and
answers the direct road with a 500 so the REST API road is the one taken.
A canary token stands in for the credentials.
"""
import hashlib
import http.server
import json
import os
import secrets
import subprocess
import tempfile
import threading
import unittest
import zipfile
from pathlib import Path

SCRIPT = Path(__file__).resolve().parent / "install-pipelinek.sh"
# Random per run so no other process (a shell echoing this file, say) carries it.
CANARY_TOKEN = "canary-token-" + secrets.token_hex(8)
VERSION = "0.99.0"
TAG = "v" + VERSION
ASSET = f"pipelinek-{VERSION}.zip"
CANONICAL_BASE = "https://github.com/Rubentxu/pipeline-kotlin/releases/download"

FAKE_CURL = r'''#!/usr/bin/env python3
import json, os, sys
from pathlib import Path
argv = sys.argv[1:]
log = os.environ.get("FAKE_CURL_ARGV_LOG", "")
if log:
    Path(log).open("a").write("\x1f".join(argv) + "\n---\n")
if "--config" in argv:
    data = sys.stdin.read()
    cfg = os.environ.get("FAKE_CURL_CONFIG_LOG", "")
    if cfg:
        Path(cfg).open("a").write(data)
url = argv[-1] if argv else ""
dest = fmt = None
for i, a in enumerate(argv):
    if a == "-o" and i + 1 < len(argv):
        dest = argv[i + 1]
    if a == "-w" and i + 1 < len(argv):
        fmt = argv[i + 1]
fixtures = Path(os.environ["FAKE_CURL_FIXTURES"])
if "api.github.com" in url:
    names = [p.name for p in sorted(fixtures.iterdir()) if p.is_file()]
    assets = [{"name": n, "url": "https://assets.example/" + n} for n in names]
    sys.stdout.write(json.dumps({"assets": assets}))
elif "assets.example" in url:
    body = (fixtures / url.rsplit("/", 1)[-1]).read_bytes()
    if dest:
        Path(dest).write_bytes(body)
    else:
        sys.stdout.buffer.write(body)
else:
    # The direct road is closed: the installer must fall back to the API.
    if fmt:
        sys.stdout.write("500")
    sys.exit(22)
'''


def make_fixtures(directory):
    """Stage manifest, SHA256SUMS and ZIP for VERSION; return the ZIP digest."""
    directory = Path(directory)
    directory.mkdir(parents=True, exist_ok=True)
    binary = ("#!/bin/sh\n" f'echo "pipeline {VERSION}"\n').encode()
    zip_path = directory / ASSET
    with zipfile.ZipFile(zip_path, "w") as zf:
        info = zipfile.ZipInfo(f"{ASSET[:-4]}/bin/pipelinek")
        info.external_attr = 0o755 << 16
        zf.writestr(info, binary)
    digest = hashlib.sha256(zip_path.read_bytes()).hexdigest()
    manifest = {
        "schema_version": "pipelinek-release-manifest-1",
        "release_tag": TAG,
        "version": VERSION,
        "contents": {ASSET: {"sha256": digest}},
    }
    (directory / "manifest.json").write_text(json.dumps(manifest), encoding="utf-8")
    (directory / "SHA256SUMS").write_text(f"{digest}  {ASSET}\n", encoding="utf-8")
    return digest


def run_installer(script, extra_env, shell_args=(), fake_curl_dir=None):
    """Run `install VERSION` under a controlled env in a fresh temp tree.

    The tree is removed before returning; what a caller may assert on is
    the process, the stub logs and the two existence booleans.
    """
    with tempfile.TemporaryDirectory() as tmp_name:
        tmp = Path(tmp_name)
        fixtures = tmp / "fixtures"
        make_fixtures(fixtures)
        argv_log = tmp / "curl-argv.log"
        config_log = tmp / "curl-config.log"
        env = {
            "PATH": os.environ["PATH"],
            "HOME": str(tmp),
            "TMPDIR": str(tmp),
            "PIPELINEK_HOME": str(tmp / "home"),
            "GITHUB_TOKEN": "",
            "GH_TOKEN": "",
        }
        if fake_curl_dir is not None:
            env["PATH"] = f"{fake_curl_dir}:{os.environ['PATH']}"
            env["FAKE_CURL_FIXTURES"] = str(fixtures)
            env["FAKE_CURL_ARGV_LOG"] = str(argv_log)
            env["FAKE_CURL_CONFIG_LOG"] = str(config_log)
        env.update(extra_env)
        proc = subprocess.run(
            ["bash", *shell_args, str(script), "install", VERSION],
            env=env, capture_output=True, text=True, timeout=60,
        )
        installed = tmp / "home" / "versions" / VERSION
        return {
            "proc": proc,
            "argv_log": argv_log.read_text(encoding="utf-8") if argv_log.exists() else "",
            "config_log": config_log.read_text(encoding="utf-8") if config_log.exists() else "",
            "installed_exists": installed.is_dir(),
            "installed_binary_exists": (installed / "bin" / "pipelinek").is_file(),
        }


def write_fake_curl(directory):
    directory = Path(directory)
    directory.mkdir(parents=True, exist_ok=True)
    stub = directory / "curl"
    stub.write_text(FAKE_CURL, encoding="utf-8")
    stub.chmod(0o755)
    return directory


class InstallerBaseUrlTest(unittest.TestCase):
    def assert_rejected_without_curl(self, extra_env, needle):
        with tempfile.TemporaryDirectory() as fake_dir:
            result = run_installer(SCRIPT, extra_env, fake_curl_dir=write_fake_curl(fake_dir))
            proc = result["proc"]
            self.assertNotEqual(0, proc.returncode, proc.stderr)
            self.assertIn(needle, proc.stderr)
            self.assertEqual("", result["argv_log"],
                             "curl ran for a base the installer must refuse")
            self.assertFalse(result["installed_exists"])

    def test_cleartext_http_for_a_remote_host_is_refused(self):
        self.assert_rejected_without_curl(
            {"PIPELINEK_RELEASE_BASE_URL": CANONICAL_BASE.replace("https://", "http://")},
            "without TLS")

    def test_the_loopback_permission_does_not_rescue_a_remote_host(self):
        self.assert_rejected_without_curl(
            {"PIPELINEK_RELEASE_BASE_URL": CANONICAL_BASE.replace("https://", "http://"),
             "PIPELINEK_ALLOW_INSECURE_HTTP": "1"},
            "without TLS")

    def test_loopback_http_needs_the_explicit_permission(self):
        self.assert_rejected_without_curl(
            {"PIPELINEK_MIRROR_BASE_URL": "http://127.0.0.1:9/mirror"},
            "PIPELINEK_ALLOW_INSECURE_HTTP=1")

    def test_a_non_tls_scheme_is_refused(self):
        self.assert_rejected_without_curl(
            {"PIPELINEK_RELEASE_BASE_URL": CANONICAL_BASE.replace("https://", "ftp://")},
            "not https")

    def test_a_base_without_scheme_is_refused(self):
        self.assert_rejected_without_curl(
            {"PIPELINEK_RELEASE_BASE_URL": CANONICAL_BASE[len("https://"):]},
            "no scheme")


class InstallerTokenAndHappyPathTest(unittest.TestCase):
    def assert_no_canary_in_output(self, result):
        for stream in (result["proc"].stdout, result["proc"].stderr):
            self.assertNotIn(CANARY_TOKEN, stream)
        self.assertNotIn(CANARY_TOKEN, result["argv_log"])

    def test_token_reaches_curl_on_stdin_and_never_in_argv(self):
        with tempfile.TemporaryDirectory() as fake_dir:
            result = run_installer(SCRIPT, {"GITHUB_TOKEN": CANARY_TOKEN},
                                   fake_curl_dir=write_fake_curl(fake_dir))
            self.assertEqual(0, result["proc"].returncode, result["proc"].stderr)
            self.assertTrue(result["installed_exists"])
            self.assert_no_canary_in_output(result)
            # The header really travelled: on the stdin configuration.
            self.assertIn(f'header = "Authorization: token {CANARY_TOKEN}"',
                          result["config_log"])
            self.assertIn("--config", result["argv_log"])
            self.assertIn("api.github.com", result["argv_log"])

    def test_xtrace_does_not_print_the_token(self):
        with tempfile.TemporaryDirectory() as fake_dir:
            result = run_installer(SCRIPT, {"GITHUB_TOKEN": CANARY_TOKEN},
                                   shell_args=("-x",),
                                   fake_curl_dir=write_fake_curl(fake_dir))
            self.assertEqual(0, result["proc"].returncode, result["proc"].stderr)
            self.assert_no_canary_in_output(result)

    def test_a_token_that_cannot_travel_safely_is_refused(self):
        bad = 'bad"token'
        with tempfile.TemporaryDirectory() as fake_dir:
            result = run_installer(SCRIPT, {"GITHUB_TOKEN": bad},
                                   fake_curl_dir=write_fake_curl(fake_dir))
            proc = result["proc"]
            self.assertNotEqual(0, proc.returncode)
            self.assertIn("cannot be sent safely", proc.stderr)
            self.assertNotIn(bad, proc.stdout + proc.stderr)
            self.assertNotIn(bad, result["argv_log"] + result["config_log"])
            self.assertFalse(result["installed_exists"])

    def test_mutant_with_token_in_argv_is_detected(self):
        """The oracle must see the leak it claims to guard against."""
        text = SCRIPT.read_text(encoding="utf-8")
        config_form = '| curl --config - "$@"'
        self.assertIn(config_form, text, "the script no longer has the stdin-config form")
        argv_form = '| curl -H "Authorization: token ${token}" "$@"'
        with tempfile.TemporaryDirectory() as tmp:
            mutant = Path(tmp) / "install-pipelinek.sh"
            mutant.write_text(text.replace(config_form, argv_form), encoding="utf-8")
            result = run_installer(mutant, {"GITHUB_TOKEN": CANARY_TOKEN},
                                   fake_curl_dir=write_fake_curl(Path(tmp) / "bin"))
            self.assertEqual(0, result["proc"].returncode, result["proc"].stderr)
            self.assertIn(CANARY_TOKEN, result["argv_log"],
                          "the canary was not seen in argv: the oracle is blind")

    def test_loopback_http_with_permission_installs_and_warns(self):
        """The happy path against a real loopback server and real curl."""
        tmp_obj = tempfile.TemporaryDirectory()
        self.addCleanup(tmp_obj.cleanup)
        fixtures = Path(tmp_obj.name) / "fixtures"
        make_fixtures(fixtures)

        class Handler(http.server.BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_GET(self):
                name = self.path.rsplit("/", 1)[-1]
                body_path = fixtures / name
                if not body_path.is_file():
                    self.send_response(404)
                    self.end_headers()
                    return
                body = body_path.read_bytes()
                self.send_response(200)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

        server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.addCleanup(server.server_close)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        self.addCleanup(server.shutdown)
        base = f"http://127.0.0.1:{server.server_port}"
        result = run_installer(SCRIPT, {
            "PIPELINEK_MIRROR_BASE_URL": base,
            "PIPELINEK_ALLOW_INSECURE_HTTP": "1",
        })
        # The mirror base names no path, so the URLs are
        # <base>/v0.99.0/<name> and the handler answers by basename.
        self.assertEqual(0, result["proc"].returncode, result["proc"].stderr)
        self.assertIn("cleartext http://", result["proc"].stderr)
        self.assertTrue(result["installed_binary_exists"])


if __name__ == "__main__":
    unittest.main()
