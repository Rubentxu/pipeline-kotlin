#!/usr/bin/env python3
"""Read the counters a JUnit report DECLARES, and refuse what it does not declare.

The gate publishes a number of tests that ran, and that number comes from the
JUnit XML the test lane wrote. This script is the reader that produces it, and
it reads the report by GRAMMAR: it parses the document and looks at the root
element and its attributes. A reader that looked for the attribute in the first
lines of the file would know only the shape the current producer writes, and
would report a run that nobody declared for every report whose root sits
elsewhere or declares nothing.

What it prints, one line per report:

    <path> tests=<n> failures=<n> errors=<n> skipped=<n>

What it refuses, with the reason on stderr and a nonzero exit status:

  - a report that is not well-formed XML, or that cannot be read;
  - a report whose root is not `<testsuite>` nor `<testsuites>`;
  - a report whose root does not declare one of the four counters;
  - a counter that is declared with a value that is not a whole number, or that
    is negative.

A counter that is ABSENT is an absence and not a zero: a zero is a claim about
the run, and an attribute that is not there makes no claim at all. So an
absent counter is refused, naming the file and the attribute, rather than read
as a zero.

The reader measures the reports of a build lane. The authority for a report a
user hands to the pipeline is the product's own parser, in the module that
publishes the JUnit capability; this one answers a narrower question, about
what the lane's own reports declare.

With `--census` the reader walks one lane's results directory itself, in this
one process, and prints the verdict the gate acts on instead of one line per
report. The gate used to enumerate the reports with `find`, ask the shell for
the modification time of every one of them with a process per report, and
then split the lines of this reader back into fields: a path that holds a
space was cut in two and the counters after it were read as the wrong fields.
In census mode no path is printed and read back, no process is started per
report, and the modification time is read in-process:

    read-junit-reports.py --census RESULTS_DIR SINCE MODULE

It prints exactly one verdict line and exits zero only for the first shape:

    OK <reports> <declared> <executed> <failed> <skipped> <rewritten> <unknown> <module>
    NO_REPORT <module>     the lane wrote no report at all
    NOTHING_RAN <module>   the reports declare no executed test
    NO_COUNTERS <module>   a report parses and declares no usable counter
    UNREADABLE <module>    a report is present and cannot be read

`declared` is the `tests` the reports declare; `executed` is declared minus
`skipped`, because a skipped row was declared but did not run and must not be
counted as executed. `failed` adds failures and errors (a subset of executed).
SINCE is the lane start in nanoseconds: a report after it was rewritten by
this run, before it was inherited, and exactly at it -- or inside the second
(or millisecond) a coarser SINCE names, or with no SINCE at all -- its
provenance is `unknown`, never guessed as rewritten on a temporal coincidence.
When several reports refuse, the first one in path order
decides between NO_COUNTERS and UNREADABLE, and every refusing report is
named on the error stream with its reason, so no refusal is hidden behind
another. A read failure is told apart from a missing report: the file is
there, and the verdict says it could not be read, naming the file and why.

Usage: read-junit-reports.py REPORT [REPORT ...]
       read-junit-reports.py --census RESULTS_DIR SINCE MODULE
"""

from __future__ import annotations

import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

# The counters a report's root declares. Every one of them is required: a
# report that leaves one out does not say how many of that kind it ran, and a
# missing number is not a number.
COUNTERS = ("tests", "failures", "errors", "skipped")

# The elements that can be the root of a JUnit report.
ROOTS = ("testsuite", "testsuites")

# A whole number, written as digits. The pattern is closed so that a value
# like "1_0" or "+3" is not accepted as a number by accident.
WHOLE = re.compile(r"[0-9]+")

# A count cannot be negative, and a negative one is told apart from a value
# that is not a number at all: the two say different things about the report.
NEGATIVE = re.compile(r"-[0-9]+")


# Why a report refused, in the two shapes the census tells apart. A report
# that cannot be read was present and its counters could not be obtained at
# all; a report that declares no usable counter was read, and what it
# declares is absent or is not a count. The two say different things about
# the lane that wrote them, and the census verdict names them apart.
UNREADABLE = "unreadable"
UNDECLARED = "undeclared"


def read_report_typed(
    path: str,
) -> tuple[dict[str, int] | None, str | None, str | None]:
    """The counters, or None, the reason, and the shape of the refusal."""
    try:
        root = ET.parse(path).getroot()
    except ET.ParseError as error:
        return None, f"the report is not well-formed XML: {error}", UNREADABLE
    except OSError as error:
        return None, f"the report cannot be read: {error}", UNREADABLE

    if root.tag not in ROOTS:
        return None, (
            "the root of a JUnit report must be <testsuite> or <testsuites>, "
            f"and this one is <{root.tag}>",
            UNDECLARED,
        )

    declared: dict[str, int] = {}
    for name in COUNTERS:
        raw = root.get(name)
        if raw is None:
            return None, f'the root declares no "{name}" counter', UNDECLARED
        text = raw.strip()
        if NEGATIVE.fullmatch(text):
            return (
                None,
                f'the root declares "{name}={raw}", which is negative',
                UNDECLARED,
            )
        if not WHOLE.fullmatch(text):
            return (
                None,
                f'the root declares "{name}={raw}", which is not a whole number',
                UNDECLARED,
            )
        declared[name] = int(text)

    if declared["skipped"] > declared["tests"]:
        return None, 'the root declares more "skipped" than "tests"', UNDECLARED
    if declared["failures"] + declared["errors"] > declared["tests"] - declared["skipped"]:
        return None, 'the root declares more failed than executed tests', UNDECLARED
    return declared, None, None


def read_report(path: str) -> tuple[dict[str, int] | None, str | None]:
    """The counters the root of the report declares, or None and the reason."""
    declared, reason, _kind = read_report_typed(path)
    return declared, reason


def census(results_dir: str, since: int, module: str) -> int:
    """The verdict of one lane, counted over its results directory in-process.

    The directory is walked once, the reports are taken in path order, and
    every report is read and timed where it lies: no path is printed and
    split back into fields, and no process is started per report. Every
    refusing report is named on the error stream; the first refusal in path
    order decides whether the verdict is NO_COUNTERS or UNREADABLE.
    """
    root = Path(results_dir)
    try:
        reports = sorted(root.rglob("TEST-*.xml"), key=lambda path: str(path))
    except OSError:
        reports = []

    # Provenance window [lo, hi): inside it the moment cannot tell whether
    # this run wrote the report. Ns SINCE is a 1ns window; a legacy seconds
    # (or ms) SINCE names a whole second (or ms); none names everything.
    if since <= 0:
        lo, hi = 0, sys.maxsize
    elif since < 10**11:
        lo, hi = since * 10**9, (since + 1) * 10**9
    elif since < 10**15:
        lo, hi = since * 10**6, (since + 1) * 10**6
    else:
        lo, hi = since, since + 1
    declared_total = executed = failed = skipped = rewritten = unknown = 0
    refusal: str | None = None
    for report in reports:
        try:
            moment = report.stat().st_mtime_ns
        except OSError as error:
            print(
                f"read-junit-reports: {report}: the report cannot be read: {error}",
                file=sys.stderr,
            )
            if refusal is None:
                refusal = UNREADABLE
            continue
        declared, reason, kind = read_report_typed(str(report))
        if declared is None:
            print(f"read-junit-reports: {report}: {reason}", file=sys.stderr)
            if refusal is None:
                refusal = kind
            continue
        if lo <= moment < hi:
            unknown += 1
        elif moment >= hi:
            rewritten += 1
        declared_total += declared["tests"]
        executed += declared["tests"] - declared["skipped"]
        failed += declared["failures"] + declared["errors"]
        skipped += declared["skipped"]

    if refusal == UNREADABLE:
        print(f"UNREADABLE {module}")
        return 1
    if refusal == UNDECLARED:
        print(f"NO_COUNTERS {module}")
        return 1
    if not reports:
        print(f"NO_REPORT {module}")
        return 1
    if executed == 0:
        print(f"NOTHING_RAN {module}")
        return 1
    print(f"OK {len(reports)} {declared_total} {executed} {failed} {skipped} {rewritten} {unknown} {module}")
    return 0


def main(argv: list[str]) -> int:
    if len(argv) >= 2 and argv[1] == "--census":
        if len(argv) != 5:
            print(
                "read-junit-reports: usage: "
                "read-junit-reports.py --census RESULTS_DIR SINCE MODULE",
                file=sys.stderr,
            )
            return 2
        try:
            since = int(argv[3])
        except ValueError:
            print(
                "read-junit-reports: usage: "
                "read-junit-reports.py --census RESULTS_DIR SINCE MODULE",
                file=sys.stderr,
            )
            return 2
        return census(argv[2], since, argv[4])

    if len(argv) < 2:
        print(
            "read-junit-reports: usage: read-junit-reports.py REPORT [REPORT ...]",
            file=sys.stderr,
        )
        return 2

    refused = 0
    for path in argv[1:]:
        declared, reason = read_report(path)
        if declared is None:
            refused += 1
            print(f"read-junit-reports: {path}: {reason}", file=sys.stderr)
            continue
        counters = " ".join(f"{name}={declared[name]}" for name in COUNTERS)
        print(f"{path} {counters}")

    return 1 if refused else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
