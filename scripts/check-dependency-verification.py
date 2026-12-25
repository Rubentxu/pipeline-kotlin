#!/usr/bin/env python3
"""The bytes the build runs on are the ones that were measured.

Two pins hold that claim. The wrapper properties pin the Gradle distribution
by digest, so the JVM that compiles and runs the build cannot be swapped on
the way down without the wrapper refusing to install it. The verification
metadata pins every artifact the build resolves, so a jar that changed after
it was measured stops the build instead of joining it.

Either pin can be switched off quietly: delete the metadata file, drop the
digest, or loosen the verification mode in the Gradle properties, and the
build stays green while measuring nothing. This guard reads the tree and
asks whether all three switches are still on:

  1. the verification metadata exists, parses, and pins at least one
     component with metadata verification enabled;
  2. the wrapper properties declare a distribution digest;
  3. the Gradle properties do not loosen dependency verification.

A missing pin is never read as a passing pin: an absent file, an empty
component set, or a loosened mode is a failure that names what is missing.
"""

import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
METADATA = REPO / "pipelinek" / "gradle" / "verification-metadata.xml"
WRAPPER_PROPERTIES = REPO / "pipelinek" / "gradle" / "wrapper" / "gradle-wrapper.properties"
GRADLE_PROPERTIES = REPO / "pipelinek" / "gradle.properties"

DIGEST = re.compile(r"^[0-9a-fA-F]{64}$")


def local_name(tag):
    return tag.rsplit("}", 1)[-1]


def read_properties(path):
    properties = {}
    if not path.is_file():
        return properties
    for raw in path.read_text(encoding="utf-8").splitlines():
        line = raw.strip()
        if not line or line.startswith("#") or line.startswith("!"):
            continue
        key, separator, value = line.partition("=")
        if separator:
            properties[key.strip()] = value.strip()
    return properties


def main():
    failures = []

    if not METADATA.is_file():
        failures.append("gradle/verification-metadata.xml is missing")
    else:
        try:
            root = ET.parse(METADATA).getroot()
        except ET.ParseError as error:
            failures.append(f"gradle/verification-metadata.xml does not parse: {error}")
            root = None
        if root is not None:
            components = [e for e in root.iter() if local_name(e.tag) == "component"]
            if not components:
                failures.append("gradle/verification-metadata.xml pins no component")
            verify_metadata = [
                (e.text or "").strip().lower()
                for e in root.iter()
                if local_name(e.tag) == "verify-metadata"
            ]
            if verify_metadata and all(value == "false" for value in verify_metadata):
                failures.append("gradle/verification-metadata.xml disables metadata verification")

    wrapper = read_properties(WRAPPER_PROPERTIES)
    digest = wrapper.get("distributionSha256Sum", "")
    if not DIGEST.fullmatch(digest):
        failures.append(
            "gradle/wrapper/gradle-wrapper.properties declares no distributionSha256Sum digest"
        )

    gradle_properties = read_properties(GRADLE_PROPERTIES)
    mode = gradle_properties.get("org.gradle.dependency.verification", "strict").lower()
    if mode != "strict":
        failures.append(
            f"gradle.properties loosens dependency verification to '{mode}' (expected 'strict')"
        )

    if failures:
        for failure in failures:
            print(f"dependency verification: FAIL {failure}")
        return 1

    print(
        "dependency verification: distribution digest pinned, "
        f"{len(components)} component(s) pinned, mode strict"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
