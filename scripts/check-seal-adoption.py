#!/usr/bin/env python3
"""Adoption of the shared seal corpus by the gate book of this tree.

THE GUARANTEE
  An executed PASS is answered from the book only under the disposition
  the shared corpus fixes: complete and current coordinates with a
  measured step answer; every other class — a coordinate of another
  execution, a seal that contradicts or is absent, incomplete
  provenance, a key that does not correspond to its own coordinates —
  is a miss, and the caller measures again.

WHAT THIS CHECK DOES
  It reads the pin beside this script (the corpus identity, the digest
  of its manifest and the digest of every vector consumed), verifies
  the corpus it is pointed at is exactly the pinned one, translates
  each vector to the form this book reads — the gate seal and the full
  scope stand in for the SDK pair and its seal object — and asks the
  book, through its own read entrypoint, whether the translated entry
  answers for the current coordinates. The observed disposition is
  compared with the pin and with the normalized expectation of the
  corpus. Three coordinates bind only the other readers — the head,
  the base ref string and the invocation — so their vectors answer
  here exactly as the corpus declares for this book: the merge base
  and the tree are the coordinates, and a ref that moved without
  merging leaves both unchanged. Those three are named below as the
  only declared divergences; a hit anywhere else the corpus refuses
  is a failure.

USAGE
  python3 scripts/check-seal-adoption.py [CORPUS_DIR]

  The corpus directory is the argument when given, else the
  PIPELINEK_SEAL_CORPUS environment variable, else a sibling
  pipelinek-home corpus found by walking up from this tree. When no
  corpus is found the check prints NOT_RUN and exits 2: an unchecked
  adoption is never reported as a green.
"""

import hashlib
import json
import os
import subprocess
import sys
import tempfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent
PIN = HERE / "seal-corpus-pin.json"
BOOK_SCRIPT = HERE / "gate-book.sh"
REPO_ID = "seal-adoption"
SEAL_CURRENT = "seal-current"
SEAL_OTHER = "seal-other"
ENV_OTHER = "env-other"
# Coordinates that bind only the other readers of the corpus. The book
# of this tree keys on tree, base, seal, env and scope, so a vector
# that mutates only one of these three answers here by declaration.
DIVERGED = {"head-other", "base-ref-other", "invocation-other"}


def find_corpus(argv):
    if len(argv) > 1:
        return Path(argv[1])
    env = os.environ.get("PIPELINEK_SEAL_CORPUS")
    if env:
        return Path(env)
    ancestor = ROOT
    for _ in range(5):
        candidate = ancestor.parent / "pipelinek-home" / "corpus" / "seal"
        if (candidate / "manifest.json").is_file():
            return candidate
        ancestor = ancestor.parent
    return None


def book_key(tree, base, seal, env):
    joined = "".join("%s\n" % part for part in (tree, base, seal, env, "full"))
    return hashlib.sha256(joined.encode("utf-8")).hexdigest()


def translate(doc, vid, current):
    """One corpus vector as (entry lines, path key, request coordinates)."""
    reused_from = doc.get("reused_from") or {}
    request = {
        "tree": current["tree"],
        "base": current["base"],
        "seal": SEAL_CURRENT,
        "env": current["env"],
    }
    tree = doc.get("measured_tree")
    if vid == "reused-from-tree-other":
        # The provenance cites another tree: in this book the tree is
        # both coordinate and provenance, so the entry declares it.
        tree = reused_from.get("tree", tree)
    seal = SEAL_CURRENT
    if vid in ("sdk-other", "sdk-dist-other"):
        # The SDK pair has no counterpart here; its divergence lands
        # on the gate seal, the coordinate that stands in for it.
        seal = SEAL_OTHER
    if vid == "unsealed-sdk":
        seal = "unsealed"
        request["seal"] = "unsealed"
    env = doc.get("env")
    seals = doc.get("seals")
    if isinstance(seals, dict) and seals.get("ambient_matches_lock") == "false":
        # An ambient that does not match its lock lands on the
        # ambient coordinate of this book: the environment seal.
        env = ENV_OTHER

    lines = ["verdict=PASS", "locked=1"]
    if isinstance(seals, dict) and seals.get("verdict") not in (None, "PASS"):
        lines[0] = "verdict=FAIL"
    lines.append("tree=%s" % tree)
    lines.append("base=%s" % doc.get("base"))
    if seals is not None:
        lines.append("seal=%s" % seal)
    if env is not None:
        lines.append("env=%s" % env)
    provenance = ("measured_at", "commit", "tree", "book_key", "sdk", "env")
    incomplete = bool(reused_from) and any(k not in reused_from for k in provenance)
    if not incomplete:
        lines.append("commit=%s" % (reused_from.get("commit") or doc.get("head")))
        lines.append("measured_at=%s" % reused_from.get("measured_at", "2026-01-01T00:00:00Z"))
        lines.append("receipt=receipt.txt")
    for step in doc.get("steps") or []:
        lines.append("step=%s=%s" % (step.get("name"), step.get("verdict")))

    key_seal = seal if seals is not None else SEAL_CURRENT
    key_env = env if env is not None else current["env"]
    key = book_key(tree, doc.get("base"), key_seal, key_env)
    if vid == "book-key-contradiction":
        key = "0" * 64
    return lines, key, request


def main(argv):
    corpus = find_corpus(argv)
    if corpus is None or not (corpus / "manifest.json").is_file():
        print("seal-adoption: NOT_RUN — no seal corpus found")
        return 2
    pin = json.loads(PIN.read_text(encoding="utf-8"))
    manifest_bytes = (corpus / "manifest.json").read_bytes()
    failures = []
    if hashlib.sha256(manifest_bytes).hexdigest() != pin["manifest_sha256"]:
        failures.append("the corpus manifest does not match the pin")
    manifest = json.loads(manifest_bytes.decode("utf-8"))
    if manifest.get("corpus_id") != pin["corpus_id"]:
        failures.append("the corpus identity does not match the pin")
    pinned = {v["id"]: v for v in pin["vectors"]}
    if set(pinned) != {v["id"] for v in manifest["vectors"]}:
        failures.append("the pinned vector set differs from the corpus")
    current = manifest["current"]
    with tempfile.TemporaryDirectory() as tmp:
        book = Path(tmp) / "book"
        entry_dir = book / REPO_ID
        entry_dir.mkdir(parents=True)
        for vector in manifest["vectors"]:
            vid = vector["id"]
            path = corpus / vector["file"]
            digest = hashlib.sha256(path.read_bytes()).hexdigest() if path.is_file() else None
            if digest != vector["sha256"] or vid not in pinned or digest != pinned[vid]["sha256"]:
                failures.append("%s: vector digest does not match the pin" % vid)
                continue
            doc = json.loads(path.read_text(encoding="utf-8"))
            lines, key, request = translate(doc, vid, current)
            (entry_dir / key).write_text("".join("%s\n" % line for line in lines), encoding="utf-8")
            proc = subprocess.run(
                ["/bin/bash", str(BOOK_SCRIPT), "read", str(book), REPO_ID, key,
                 request["tree"], request["base"], request["seal"], request["env"]],
                capture_output=True, text=True, timeout=60,
            )
            hit = proc.returncode == 0 and proc.stdout.strip() != ""
            if (hit and pinned[vid]["kotlin"] == "miss") or (not hit and pinned[vid]["kotlin"] == "hit"):
                failures.append("%s: book answered %s, pin expects %s"
                                % (vid, "hit" if hit else "miss", pinned[vid]["kotlin"]))
            if vector["expected"]["exit"] == 0 and not hit:
                failures.append("%s: corpus expects eligible, book missed" % vid)
            if vector["expected"]["exit"] != 0 and hit and vid not in DIVERGED:
                failures.append("%s: corpus refuses but book answered" % vid)
            if vid in DIVERGED and not hit:
                failures.append("%s: declared divergence did not answer" % vid)
    if failures:
        for failure in failures:
            print("seal-adoption: FALLO %s" % failure, file=sys.stderr)
        return 1
    print("seal-adoption: OK %d vectores bajo pin, disposición contrastada" % len(manifest["vectors"]))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
