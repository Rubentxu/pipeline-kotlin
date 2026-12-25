#!/usr/bin/env python3
"""One SHA-256 authority, and one BouncyCastle pin pair.

THE GUARANTEE
  Every SHA-256 digest in the product is created by the canonical digest
  object in the domain module. No other production source asks the platform
  for a SHA-256 digest by name, directly or through the constant that names
  the algorithm. And the two BouncyCastle version keys of the catalog hold
  exactly the pair they are pinned to, referenced by the artifacts that
  consume them.

WHY THIS EXISTS
  A digest is an identity: a fingerprint written by one build is compared by
  another. If eighteen places each ask the platform for the algorithm by
  name, they agree today by coincidence, and the day the algorithm choice
  changes, the places that were not changed keep producing the old digest
  under the same name. The failure is silent and surfaces as a mismatch
  between two artifacts that hold the same bytes. Routing every creation
  through one object makes the algorithm a single decision.

  The same reasoning applies to the cryptographic library versions: two
  repositories that seal and read each other's credential artifacts must
  resolve the same library pair, or the bytes one side writes are read by a
  different implementation than the one that wrote them. The pair is pinned
  in the catalog, and this guard is what keeps the pin from drifting back.

HOW THE CALL SITE IS FOUND
  By reading the source with comments removed and string contents kept: the
  algorithm name lives inside a string literal, so blanking strings (the
  right move for other guards) would erase the very evidence this one
  reads. A mention inside a comment is not a call and does not fire. Raw
  strings are blanked whole, because their contents are data, not code.

WHAT IS SCANNED
  Every module's `src/main`, Kotlin and Java alike. Two exclusions, each
  with its reason stated here rather than discovered later:

  - The canonical digest object itself: it is the one place allowed to ask
    the platform for the algorithm by name.
  - The build-source tree: it is a separate plain-Java build that cannot
    depend on modules of the main build, and it already has a single
    primitive of its own shared by its consumers. Runtime code is what
    this guarantee is about.

  A second, deliberate non-target: a step that offers the caller a choice
  of algorithm (SHA-256 or SHA-1) keeps asking the platform for the digest
  it does not offer. The law here is about SHA-256 creation, which that
  step routes through the canonical object; the other algorithm has no
  canonical object to route through.

Exit status is 0 when no production source creates SHA-256 outside the
canonical object and the catalog holds the pinned pair, and 1 naming every
offender otherwise.
"""

from __future__ import annotations

import re
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
PIPELINEK = REPO / "pipelinek"
CATALOG = PIPELINEK / "gradle" / "libs.versions.toml"

CANONICAL = "pipeline-domain/src/main/kotlin/dev/rubentxu/pipeline/v2/domain/digest/Sha256.kt"

# The pinned pair. Provider and the rest are pinned separately because the
# provider artifact carries its own patch level.
PINNED = {"bouncycastle": "1.85", "bouncycastleProvider": "1.85.2"}

# Which version key each artifact must reference. A value that is right but
# wired to the wrong key is a drift the value check alone would miss.
EXPECTED_REFS = {
    "bouncycastle-bcprov": "bouncycastleProvider",
    "bouncycastle-bcpkix": "bouncycastle",
    "bouncycastle-bcutil": "bouncycastle",
}

SHA256_LITERAL = re.compile(r"getInstance\s*\(\s*[\"']SHA[-_ ]?256[\"']", re.IGNORECASE)
SHA256_INDIRECTION = re.compile(r"getInstance\s*\(\s*[A-Za-z0-9_.]*DEFAULT_ALGORITHM\b")
VERSION_KEY = re.compile(r"^([A-Za-z0-9_.-]+)\s*=\s*\"([^\"]+)\"")
LIBRARY_REF = re.compile(
    r"^(bouncycastle-[A-Za-z0-9_-]+)\s*=.*version\.ref\s*=\s*\"([^\"]+)\""
)


def strip_comments_and_raw(text: str) -> str:
    """Blank comments and raw-string bodies, preserving offsets and lines.

    Ordinary string contents stay: the algorithm name is read from them.
    Block comments nest in Kotlin, so depth is tracked rather than ended at
    the first closing marker.
    """
    out = list(text)
    i = 0
    n = len(text)
    state = "code"
    depth = 0
    while i < n:
        ch = text[i]
        nxt = text[i + 1] if i + 1 < n else ""
        if state == "code":
            if ch == "/" and nxt == "/":
                state = "line_comment"
                out[i] = out[i + 1] = " "
                i += 2
            elif ch == "/" and nxt == "*":
                state = "block_comment"
                depth = 1
                out[i] = out[i + 1] = " "
                i += 2
            elif text.startswith('"""', i):
                state = "raw_string"
                out[i] = out[i + 1] = out[i + 2] = " "
                i += 3
            elif ch == '"':
                state = "string"
                i += 1
            elif ch == "'":
                state = "char"
                i += 1
            else:
                i += 1
        elif state == "line_comment":
            if ch == "\n":
                state = "code"
            else:
                out[i] = " "
            i += 1
        elif state == "block_comment":
            if ch == "/" and nxt == "*":
                depth += 1
                out[i] = out[i + 1] = " "
                i += 2
            elif ch == "*" and nxt == "/":
                depth -= 1
                out[i] = out[i + 1] = " "
                i += 2
                if depth == 0:
                    state = "code"
            else:
                if ch != "\n":
                    out[i] = " "
                i += 1
        elif state == "raw_string":
            if text.startswith('"""', i):
                out[i] = out[i + 1] = out[i + 2] = " "
                i += 3
                state = "code"
            else:
                if ch != "\n":
                    out[i] = " "
                i += 1
        elif state == "string":
            if ch == "\\":
                i += 2
            elif ch == '"':
                state = "code"
                i += 1
            else:
                i += 1
        elif state == "char":
            if ch == "\\":
                i += 2
            elif ch == "'":
                state = "code"
                i += 1
            else:
                i += 1
    return "".join(out)


def line_of(text: str, offset: int) -> int:
    return text.count("\n", 0, offset) + 1


def scan_sources() -> list[str]:
    offenders: list[str] = []
    def under_src_main(path: Path) -> bool:
        parts = path.relative_to(PIPELINEK).parts
        return any(parts[i : i + 2] == ("src", "main") for i in range(len(parts) - 1))

    candidates = sorted(
        p
        for p in PIPELINEK.rglob("*")
        if p.is_file()
        and p.suffix in (".kt", ".java")
        and under_src_main(p)
        and "buildSrc" not in p.relative_to(PIPELINEK).parts
    )
    for path in candidates:
        rel = path.relative_to(PIPELINEK).as_posix()
        if rel == CANONICAL:
            continue
        stripped = strip_comments_and_raw(path.read_text(encoding="utf-8"))
        for pattern in (SHA256_LITERAL, SHA256_INDIRECTION):
            for match in pattern.finditer(stripped):
                offenders.append(
                    f"{rel}:{line_of(stripped, match.start())}: "
                    f"SHA-256 is created here instead of through the canonical digest object"
                )
    return offenders


def check_catalog() -> list[str]:
    offenders: list[str] = []
    if not CATALOG.is_file():
        return [f"gradle/libs.versions.toml: catalog missing, cannot read the BouncyCastle pins"]
    section = ""
    values: dict[str, str] = {}
    refs: dict[str, str] = {}
    for raw in CATALOG.read_text(encoding="utf-8").splitlines():
        line = raw.strip()
        if line.startswith("[") and line.endswith("]"):
            section = line.strip("[]")
            continue
        if section == "versions":
            match = VERSION_KEY.match(line)
            if match and match.group(1).startswith("bouncycastle"):
                values[match.group(1)] = match.group(2)
        elif section == "libraries":
            match = LIBRARY_REF.match(line)
            if match:
                refs[match.group(1)] = match.group(2)
    for key, expected in sorted(values.items()):
        if key not in PINNED:
            offenders.append(f"gradle/libs.versions.toml: version key '{key}' is not part of the pinned pair")
        elif PINNED[key] != expected:
            offenders.append(
                f"gradle/libs.versions.toml: {key} = \"{expected}\", pinned pair holds \"{PINNED[key]}\""
            )
    for key in sorted(PINNED):
        if key not in values:
            offenders.append(f"gradle/libs.versions.toml: version key '{key}' is missing")
    for artifact, expected_ref in sorted(EXPECTED_REFS.items()):
        actual = refs.get(artifact)
        if actual != expected_ref:
            offenders.append(
                f"gradle/libs.versions.toml: {artifact} references '{actual}', expected '{expected_ref}'"
            )
    return offenders


def main() -> int:
    offenders = scan_sources() + check_catalog()
    if offenders:
        print("SHA-256 authority guard: offenders found")
        for offender in offenders:
            print(f"  {offender}")
        return 1
    print(
        "SHA-256 authority guard: no production source creates SHA-256 "
        "outside the canonical digest object, and the catalog holds the pinned pair"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
