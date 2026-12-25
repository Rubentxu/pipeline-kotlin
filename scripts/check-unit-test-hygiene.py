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
