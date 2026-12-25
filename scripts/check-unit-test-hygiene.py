#!/usr/bin/env python3
"""Unit tests sleep on nothing, start no process and read no real clock.

THE GUARANTEE
  No `src/test` source sleeps the test thread, constructs a process builder,
  or reads the clock of the machine. A unit test waits on the seams the
  product already signals -- a latch counted down, a future completed, a
  condition signalled, a thread joined -- and it reads time only from a
  clock the test itself injects and advances.

WHY A SCRIPT
  The rule is three token shapes over masked source. A linter rule against
  `Thread.sleep` cannot see `System.nanoTime` used as a deadline, and a
  file-granular exclusion cannot tell the test that waits on a latch from
  the test that polls a counter until morning. This guard reads the code
  only: comments and string contents are blanked first, because a law may
  legitimately NAME `Instant.now()` while forbidding its call, and a KDoc
  that promises "never by a sleep" is not a sleep.

WHAT COUNTS AS EACH OFFENCE
  Sleep: a `Thread.sleep(` call. A timed wait on a latch, a future or a
  thread is synchronisation on an event, not a sleep, and stays legal.
  Process: a `ProcessBuilder(` construction (or its `Redirect`): the
  builder is the seam, and the source set that starts real processes is
  `src/integrationTest`, where the tree's own boot rows are declared.
  Naming the type a production function returns is not constructing one,
  and a method whose name merely contains the word is not either.
  Real clock: a read of the machine's time -- `System.nanoTime`,
  `System.currentTimeMillis`, `Instant.now`, `Clock.system...`, or any
  `java.time` type's `now()`. Measuring an elapsed time with the machine's
  clock is the same offence with a subtraction: the answer then depends
  on the machine that ran the row, so the row waits on a latch with the
  margin as its timeout instead and aborts when the margin runs out.

WHAT IS SCANNED
  Every `*.kt` under a `src/test` directory of the working tree, build
  output excluded. `src/integrationTest` is not scanned: rows there may
  start the tree's own product, and they are declared to the product-boot
  guard instead.

Exit status is 0 when no offence is found, and 1 listing every offence
as `path:line: rule` when one is.
"""

from __future__ import annotations

import re
import sys
from pathlib import Path

# (pattern, why it is refused). Each pattern matches a CALL in masked code:
# comments and strings are already blanked, so a name inside prose or a
# literal never reaches these expressions.
OFFENCES = [
    (
        re.compile(r"\bThread\s*\.\s*sleep\s*\("),
        "sleeps on Thread.sleep; wait on the seam that signals instead",
    ),
    (
        re.compile(r"\bProcessBuilder\s*\(|\bProcessBuilder\s*\.\s*Redirect\b"),
        "constructs a process builder; real processes belong to src/integrationTest",
    ),
    (
        re.compile(
            r"\bSystem\s*\.\s*(?:nanoTime|currentTimeMillis)\s*\("
            r"|\bInstant\s*\.\s*now\s*\("
            r"|\bClock\s*\.\s*system\w*\s*\("
            r"|\b(?:LocalDateTime|LocalDate|LocalTime|ZonedDateTime|OffsetDateTime)\s*\.\s*now\s*\("
        ),
        "reads the real clock; inject a clock the test advances",
    ),
]


def blank(chars: list[str], start: int, end: int) -> None:
    """Replace [start, end) with spaces, keeping every newline in place."""
    for index in range(start, end):
        if chars[index] != "\n":
            chars[index] = " "


def mask_kotlin(source: str) -> str:
    """Return the source with comments and string contents blanked out.

    The offsets of the result match the offsets of the input, so a position
    found in the mask is the same position in the file. A template
    expression inside a string is code, not content, so it is left standing:
    `${System.nanoTime()}` in a name is a clock read like any other, and
    blanking the whole literal would let it pass unseen.
    """
    chars = list(source)
    i, n = 0, len(source)
    # Frames: ["code", brace_depth] (None at the top level, an int inside a
    # template expression) and ["string", triple]. A template expression
    # pushes a code frame over the string frame it came from.
    stack: list[list] = [["code", None]]
    while i < n:
        kind, depth = stack[-1]
        c = source[i]
        if kind == "string":
            if depth and source[i:i + 3] == '"""':
                blank(chars, i, i + 3)
                i += 3
                stack.pop()
            elif c == '"' and not depth:
                blank(chars, i, i + 1)
                i += 1
                stack.pop()
            elif c == "\\" and not depth:
                blank(chars, i, min(i + 2, n))
                i += 2
            elif source[i:i + 2] == "${":
                stack.append(["code", 1])
                i += 2
            else:
                blank(chars, i, i + 1)
                i += 1
        elif source[i:i + 3] == '"""':
            blank(chars, i, i + 3)
            i += 3
            stack.append(["string", True])
        elif c == '"':
            blank(chars, i, i + 1)
            i += 1
            stack.append(["string", False])
        elif c == "'":
            end = i + 1
            while end < n and source[end] != "'":
                end += 2 if source[end] == "\\" else 1
            end = min(end + 1, n)
            blank(chars, i, end)
            i = end
        elif source[i:i + 2] == "//":
            end = source.find("\n", i)
            end = n if end < 0 else end
            blank(chars, i, end)
            i = end
        elif source[i:i + 2] == "/*":
            comment_depth, end = 1, i + 2
            while end < n and comment_depth:
                if source[end:end + 2] == "/*":
                    comment_depth, end = comment_depth + 1, end + 2
                elif source[end:end + 2] == "*/":
                    comment_depth, end = comment_depth - 1, end + 2
                else:
                    end += 1
            blank(chars, i, end)
            i = end
        elif depth is not None and c == "{":
            stack[-1][1] = depth + 1
            i += 1
        elif depth is not None and c == "}":
            stack[-1][1] = depth - 1
            i += 1
            if depth == 1:
                stack.pop()
        else:
            i += 1
    return "".join(chars)


def unit_test_sources(root: Path) -> list[Path]:
    """Every Kotlin test source of the unit lane, build output excluded."""
    sources = []
    for path in root.rglob("*.kt"):
        parts = path.parts
        if "build" in parts:
            continue
        if any(parts[i] == "src" and parts[i + 1] == "test" for i in range(len(parts) - 1)):
            sources.append(path)
    return sorted(sources)


def main() -> int:
    root = Path(__file__).resolve().parent.parent
    sources = unit_test_sources(root)
    offences: list[str] = []
    for path in sources:
        masked = mask_kotlin(path.read_text(encoding="utf-8"))
        for pattern, why in OFFENCES:
            for match in pattern.finditer(masked):
                line = masked.count("\n", 0, match.start()) + 1
                offences.append(f"{path.relative_to(root)}:{line}: {why}")
    if offences:
        print("unit tests must not sleep, start processes or read the real clock:")
        for offence in offences:
            print(f"  {offence}")
        print(f"{len(offences)} offence(s) in {len(sources)} test sources scanned")
        return 1
    print(
        f"unit-test hygiene: {len(sources)} test sources scanned, "
        "no sleep, no process builder, no real clock read"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
