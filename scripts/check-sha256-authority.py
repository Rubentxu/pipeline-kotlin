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


