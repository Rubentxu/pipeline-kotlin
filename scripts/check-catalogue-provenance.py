#!/usr/bin/env python3
"""The provenance of the harness-paired bodies of the catalogue of examples.

The catalogue this tree carries is a generated view: the release harness owns
the scenarios, and this tree ships the copy a reader can open without
installing anything. A generated copy that nobody pins drifts in silence, so
the consumer side declares every paired body once, in
`scripts/catalogue-provenance.pin.json`: the canonical path with its
repository, pinned commit and sha256, the derived path in this tree with its
sha256, and the one difference the generation is allowed to make between
them. Today that difference is either none (byte-identical) or whole-line
comments collapsed to their first line; nothing else may differ.

This guard checks what this tree can check by itself, and says what it
cannot:

  1. every derived body the pin names is present here and hashes to the
     pinned sha256 -- a body edited or regenerated without re-pinning fails
     by name, with no sibling clone needed;
  2. the pin is internally true: case names and derived paths are unique,
     and a case declared identical hashes the same on both sides;
  3. when a sibling harness clone is present, the canonical body at the
     pinned commit hashes to the pinned sha256 and carries the same code
     as the derived body under the declared difference: byte equality for
     an identical case, and equality with whole-line `//` comments removed
     for a collapsed one -- a code difference in either direction fails,
     and a comment-only difference in a collapsed case does not;
  4. a sibling clone that is not present is SKIP for the canonical half
     only, never a failure and never a green for it: the derived half in
     law 1 still ran. A present clone that lacks the pinned commit fails,
     unless it is shallow, in which case its working tree is read.

The negative catalogue cases are not a difference to declare: they are
synthetic fixtures of the catalogue itself, preserved as they are. This
guard pins their bytes like every other paired case and never treats a
failure case as a mutated canonical body.

Exit 0 when every measured record matches the pin, 1 otherwise;
`self-test` plants a defect for each law and demands that `check` fails.

Usage: check-catalogue-provenance.py [--repo ROOT] [check|self-test]
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

PIN_NAME = "catalogue-provenance.pin.json"
SIBLING_ENV = "CATALOGUE_SIBLING_HARNESS"
CLONE_DIRS = ("pipelinek-release-harness",)


def sha256_hex(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def code_lines(data: bytes) -> list[str]:
    """The code of a pipeline with whole-line `//` comments removed.

    Only a line whose first non-blank characters are `//` is a comment here;
    a `//` inside a string or a shell fragment is code and stays.
    """
    lines = [
        line.rstrip()
        for line in data.decode("utf-8").splitlines()
        if not line.lstrip().startswith("//")
    ]
    while lines and not lines[0].strip():
        lines.pop(0)
    while lines and not lines[-1].strip():
        lines.pop()
    return lines


def git_ok(root: Path, *args: str) -> tuple[bool, bytes]:
    try:
        result = subprocess.run(
            ["git", "-C", str(root), *args],
            capture_output=True,
            timeout=30,
        )
    except (OSError, subprocess.SubprocessError):
        return False, b""
    return result.returncode == 0, result.stdout


def sibling_root(repo_root: Path) -> tuple[Path | None, list[Path]]:
    tried: list[Path] = []
    override = os.environ.get(SIBLING_ENV, "")
    if override:
        candidate = Path(override).expanduser()
        tried.append(candidate)
        if candidate.is_dir():
            return candidate, tried
    for parent in (repo_root.parent, repo_root.parent.parent, repo_root.parent.parent.parent):
        for name in CLONE_DIRS:
            candidate = parent / name
            tried.append(candidate)
            if candidate.is_dir():
                return candidate, tried
    return None, tried


def load_pin(root: Path) -> dict:
    return json.loads((root / "scripts" / PIN_NAME).read_text(encoding="utf-8"))


def canonical_bytes(
    sibling: Path | None, commit: str, rel_path: str
) -> tuple[bytes | None, str | None]:
    """The pinned canonical bytes, or the reason they cannot be read."""
    if sibling is None:
        return None, "absent"
    is_repo, _ = git_ok(sibling, "rev-parse", "--git-dir")
    if is_repo:
        present, _ = git_ok(sibling, "rev-parse", "--verify", f"{commit}^{{commit}}")
        if present:
            ok, blob = git_ok(sibling, "show", f"{commit}:{rel_path}")
            if not ok:
                return None, f"pinned commit {commit[:12]} does not contain the file"
            return blob, None
        _, shallow_raw = git_ok(sibling, "rev-parse", "--is-shallow-repository")
        if shallow_raw.strip() != b"true":
            return None, f"pinned commit {commit[:12]} is not present in this clone"
    path = sibling / rel_path
    if not path.is_file():
        return None, "file missing in the sibling clone"
    return path.read_bytes(), None


def verify(root: Path) -> list[str]:
    pin_path = root / "scripts" / PIN_NAME
    if not pin_path.is_file():
        return [f"FAIL {PIN_NAME}: pin file is missing"]
    pin = load_pin(root)
    lines: list[str] = []
    cases = pin.get("cases", [])
    sibling, tried = sibling_root(root)
    if sibling is None:
        where = ", ".join(str(p) for p in tried)
        lines.append(
            f"SKIP canonical side: sibling harness clone not present "
            f"(tried: {where}; set {SIBLING_ENV} to point at it)"
        )
    seen_cases: set[str] = set()
    seen_paths: set[str] = set()
    for case in cases:
        name = case["case"]
        derived = case["derived"]
        canonical = case["canonical"]
        if name in seen_cases:
            lines.append(f"FAIL {name}: case declared twice in the pin")
        seen_cases.add(name)
        if derived["path"] in seen_paths:
            lines.append(f"FAIL {name}: derived path {derived['path']} declared twice in the pin")
        seen_paths.add(derived["path"])
        if case["relation"] == "identical" and canonical["sha256"] != derived["sha256"]:
            lines.append(
                f"FAIL {name}: declared identical but the pin hashes differ "
                f"(canonical {canonical['sha256'][:12]}, derived {derived['sha256'][:12]})"
            )
        target = root / derived["path"]
        if not target.is_file():
            lines.append(f"FAIL {name} {derived['path']}: derived body is missing")
            continue
        body = target.read_bytes()
        actual = sha256_hex(body)
        if actual != derived["sha256"]:
            lines.append(
                f"FAIL {name} {derived['path']}: sha256 {actual[:12]} "
                f"does not match the pin {derived['sha256'][:12]}"
            )
        else:
            lines.append(f"OK {name} {derived['path']}: sha256 matches the pin")
        if sibling is None:
            continue
        blob, problem = canonical_bytes(sibling, canonical["commit"], canonical["path"])
        if blob is None:
            lines.append(f"FAIL {name} {canonical['path']}: {problem}")
            continue
        canonical_actual = sha256_hex(blob)
        if canonical_actual != canonical["sha256"]:
            lines.append(
                f"FAIL {name} {canonical['path']}: sha256 at pinned commit "
                f"{canonical['commit'][:12]} is {canonical_actual[:12]}, "
                f"pin states {canonical['sha256'][:12]}"
            )
            continue
        if case["relation"] == "identical":
            same = blob == body
            law = "byte-identical to the canonical body"
        else:
            same = code_lines(blob) == code_lines(body)
            law = "same code as the canonical body with whole-line comments removed"
        if same:
            lines.append(f"OK {name}: derived body is {law}")
        else:
            lines.append(
                f"FAIL {name}: derived body is not {law}; "
                f"the declared difference is {case.get('difference', 'none')}"
            )
    uncovered = 0
    catalogue = root / "examples" / "catalogue"
    if catalogue.is_dir():
        for pipeline in sorted(catalogue.rglob("*.pipeline.kts")):
            if str(pipeline.relative_to(root)) not in seen_paths:
                uncovered += 1
    lines.append(
        f"INFO the pin covers {len(cases)} harness-paired cases; "
        f"{uncovered} catalogue pipelines have no harness pair and are not covered by this pin"
    )
    return lines


def failures_of(lines: list[str]) -> int:
    return sum(1 for line in lines if line.startswith("FAIL"))


def self_test(repo_root: Path) -> int:
    failures = 0
    saved = os.environ.get(SIBLING_ENV)
    os.environ.pop(SIBLING_ENV, None)
    script = Path(__file__).resolve()

    def fresh_tree() -> Path:
        scratch = Path(tempfile.mkdtemp(prefix="catalogue-provenance-selftest-"))
        tree = scratch / "tree"
        (tree / "scripts").mkdir(parents=True)
        shutil.copy2(script, tree / "scripts" / script.name)
        shutil.copy2(repo_root / "scripts" / PIN_NAME, tree / "scripts" / PIN_NAME)
        pin = load_pin(repo_root)
        for case in pin["cases"]:
            source = repo_root / case["derived"]["path"]
            target = tree / case["derived"]["path"]
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(source, target)
        return tree

    def expect_red(name: str, mutate, needle: str) -> None:
        nonlocal failures
        tree = fresh_tree()
        try:
            mutate(tree)
            said = verify(tree)
            if not any(needle in line and line.startswith("FAIL") for line in said):
                print(f"FAIL the law of {name} did not see its defect (said: {[l for l in said if l.startswith('FAIL')][:2]})")
                failures += 1
        finally:
            shutil.rmtree(tree.parent, ignore_errors=True)

    try:
        base = fresh_tree()
        try:
            said = verify(base)
            if failures_of(said):
                print(f"FAIL the catalogue as it stands is not whole: {[l for l in said if l.startswith('FAIL')][:2]}")
                failures += 1
        finally:
            shutil.rmtree(base.parent, ignore_errors=True)

        def tamper_derived(tree: Path) -> None:
            target = tree / "examples/catalogue/features/plugins/body-slots/body-slots.pipeline.kts"
            target.write_bytes(target.read_bytes() + b"// extra code line\n")

        expect_red("a derived body is never edited silently", tamper_derived, "body-slots")

        def tamper_pin(tree: Path) -> None:
            pin_file = tree / "scripts" / PIN_NAME
            pin = json.loads(pin_file.read_text(encoding="utf-8"))
            pin["cases"][0]["derived"]["sha256"] = "0" * 64
            pin_file.write_text(json.dumps(pin, indent=2) + "\n", encoding="utf-8")

        expect_red("the pin names the bytes it claims", tamper_pin, "body-slots")

        def one_case_tree(canonical_body: bytes) -> Path:
            """A one-case tree whose pin names the fabricated canonical bytes.

            The canonical half of a law cannot be forged against the real
            pin (its sha256 is the real body's), so the fabricated case
            carries its own pin: the derived body is the real one and the
            canonical sha256 is the fabricated body's, which isolates the
            code law from the hash law.
            """
            tree = fresh_tree()
            pin_file = tree / "scripts" / PIN_NAME
            pin = json.loads(pin_file.read_text(encoding="utf-8"))
            case = next(c for c in pin["cases"] if c["case"] == "branch-failure-reported")
            case["canonical"]["sha256"] = sha256_hex(canonical_body)
            pin["cases"] = [case]
            pin_file.write_text(json.dumps(pin, indent=2) + "\n", encoding="utf-8")
            fake = tree.parent / "fake-harness"
            target = fake / case["canonical"]["path"]
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(canonical_body)
            os.environ[SIBLING_ENV] = str(fake)
            return tree

        derived_body = (
            repo_root
            / "examples/catalogue/regressions/canary/branch-failure-reported/branch-failure-reported.pipeline.kts"
        ).read_bytes()

        tree = one_case_tree(derived_body + b'stage("extra") {}\n')
        try:
            said = verify(tree)
            if not any("branch-failure-reported" in line and line.startswith("FAIL") for line in said):
                print(f"FAIL the law of a code difference behind the pin did not see its defect (said: {[l for l in said if l.startswith('FAIL')][:2]})")
                failures += 1
        finally:
            shutil.rmtree(tree.parent, ignore_errors=True)
            os.environ.pop(SIBLING_ENV, None)

        tree = one_case_tree(b"// a long comment\n// spread over lines\n//\n" + derived_body)
        try:
            said = verify(tree)
            if failures_of(said) or not any("branch-failure-reported" in line and line.startswith("OK") for line in said):
                print(f"FAIL the law of a comment-only difference refused a body it must admit (said: {[l for l in said if l.startswith('FAIL')][:2]})")
                failures += 1
        finally:
            shutil.rmtree(tree.parent, ignore_errors=True)
            os.environ.pop(SIBLING_ENV, None)
    finally:
        if saved is None:
            os.environ.pop(SIBLING_ENV, None)
        else:
            os.environ[SIBLING_ENV] = saved
    print("the proof of the catalogue provenance laws:", "every defect was seen" if failures == 0 else f"{failures} defect(s) went unseen")
    return 0 if failures == 0 else 1


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--repo", default=str(Path(__file__).resolve().parent.parent),
                        help="repository root (default: this script's repository)")
    parser.add_argument("command", nargs="?", default="check", choices=("check", "self-test"))
    args = parser.parse_args(argv)
    root = Path(args.repo)
    if args.command == "self-test":
        return self_test(root)
    lines = verify(root)
    for line in lines:
        print(line)
    failed = failures_of(lines)
    skipped = sum(1 for line in lines if line.startswith("SKIP"))
    print(f"catalogue provenance: {len(lines)} records, {failed} failures, {skipped} skipped")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
