#!/usr/bin/env python3
"""The plan of the gate and its executor cannot disagree.

The gate resolves what will run before anything runs, `--list` prints that
resolution, and the executor applies the same resolution. This law holds
the three apart with a fake executor: a synthetic tree where every guard
script and the build tool only record that they ran, so the executed
selection and the number of processes can be compared with the printed
plan, option by option, change by change and unknown by unknown.

Run: python3 scripts/test_verify_plan.py
"""

from __future__ import annotations

import os
import re
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
VERIFY_ALL = REPO / "scripts" / "verify-all.sh"
REAL_COPIES = ("read-junit-reports.py", "list-skipped-rows.py", "classify-diff.py")
UNIT_MODULES = ("alpha", "beta")
INTEGRATION_MODULES = ("alpha", "gamma")
MUTANT_MODULES = ("alpha",)
SCRIPT_RE = re.compile(r"scripts/([A-Za-z0-9_]+\.py)")
RECORD_RE = re.compile(r'plan_stage1_guards\+=\("[^"]*\|scripts/([A-Za-z0-9_]+\.py)\|')
SEAL_GUARD = "check-seal-adoption.py"
CENSUS_GUARD = "check-budgets.py"

GUARD_STUB = """#!/usr/bin/env python3
import os, sys
with open(os.environ["PLAN_RECORD"], "a", encoding="utf-8") as fh:
    fh.write("guard scripts/NAME " + " ".join(sys.argv[1:]) + "\\n")
EXTRA
"""

GRADLE_STUB = '''#!/usr/bin/env python3
import os, sys
from pathlib import Path

with open(os.environ["PLAN_RECORD"], "a", encoding="utf-8") as fh:
    fh.write("gradle " + " ".join(sys.argv[1:]) + "\\n")

XML = '<testsuite tests="2" failures="0" errors="0" skipped="0"/>'
MUTATIONS = "<mutations><mutation status='KILLED'/></mutations>"
for arg in sys.argv[1:]:
    if not arg.startswith(":"):
        continue
    task, _, lane = arg.rpartition(":")
    module = Path("pipelinek") / task[1:].replace(":", "/")
    if lane in ("test", "integrationTest"):
        results = module / "build" / "test-results" / lane
        results.mkdir(parents=True, exist_ok=True)
        (results / "TEST-A.xml").write_text(XML, encoding="utf-8")
    elif lane == "pitest":
        report = module / "build" / "reports" / "pitest" / "mutations.xml"
        report.parent.mkdir(parents=True, exist_ok=True)
        report.write_text(MUTATIONS, encoding="utf-8")
'''
