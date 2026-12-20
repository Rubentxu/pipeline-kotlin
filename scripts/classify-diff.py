#!/usr/bin/env python3
"""Decide, from the paths a diff touches, how much of the gate that diff has to pay.

The gate (`scripts/verify-all.sh`) is the unit of truth and the default. This
classifier exists for one question only: is every path of this diff one that
the gate can measure with LESS than the whole run, and with what?

It fails CLOSED. A path is reduced only when it is named here, below, by
exact path or by an exact directory prefix; everything else -- a script of the
gate itself, any other build file, any source under `src/`, a file the
declaration does not know, an untracked file, a deletion of a declared file,
and this classifier -- pays the complete gate. The classifier does not try to
understand what a path does: it recognises the few it was told about.

The three classes that pay less, and what each one still pays:

  docs             stage 1 (the guards that read the tree) and, when the
                   document is one that the drift laws read, those laws.
  contract         stage 1 and the law that reads the declared contract file.
  version-bump     stage 1, the proof that the diff changes the `version`
                   line and nothing but comments, and the lane that reads
                   the version out of the distribution.

Output, one record per line, tab separated, read by `verify-all.sh --by-diff`:

  FULL<TAB><reason>                 the whole gate is due
  REDUCED<TAB><base>                the diff is classified
  CLASS<TAB><name><TAB><path>       one per path
  RUN<TAB><gradle task and --tests arguments>
  NOT_MEASURED<TAB><what it does not measure and why>

Any failure of the instrument itself -- git cannot answer, the base does not
exist -- prints FULL: an instrument that cannot decide never decides "less".
"""

from __future__ import annotations

import re
import subprocess
import sys
from dataclasses import dataclass, field

# The contract files and the law that reads each of them. A file that is not in
# this table is not a contract file for this classifier.
CONTRACT_READERS: dict[str, list[str]] = {
    "pipelinek/contract/published-contract-exceptions.json": [
        ":pipeline-release:test --tests *PublishedContractLedgerFileTest",
    ],
    "pipelinek/contract/published-contract-maturity.json": [
        ":pipeline-application:test --tests *MaturityCatalogueDriftTest",
    ],
    "pipelinek/contract/reception-contract.json": [
        ":pipeline-release:test --tests *ReceptionContractTest",
    ],
}

# Documents the drift laws read: the unit lane compares them with the product.
DRIFT_DOCUMENTS = frozenset({"README.es.md", "AGENTS.md"})
DRIFT_LAW = (
    ":pipeline-application:test --tests *DocumentationDriftTest "
    "--tests *OciProfileTest --tests *MaturityCatalogueDriftTest"
)

# Documents that no law outside stage 1 reads.
DOCUMENTS = frozenset({"RELEASE-SIGNING.md", "README-INSTALL.md"})
DOCUMENT_DIRECTORY = "docs/"
DOCUMENT_SUFFIX = ".md"

VERSION_FILE = "pipelinek/build.gradle.kts"
VERSION_LAW = (
    ":pipeline-application:integrationTest --tests *DistributionArtifactIntegrationTest"
)
# `version = "X.Y.Z"` and nothing else: a candidate suffix is a different decision.
VERSION_LINE = re.compile(r'^version = "\d+\.\d+\.\d+"$')

NOT_MEASURED_BY_CLASS = {
    "docs": (
        "the unit, integration and mutant lanes: a document outside the drift laws "
        "is read by no row of them"
    ),
    "contract": (
        "the build, the static analysis, the API check, the whole unit and "
        "integration lanes and the mutants: only the law that reads the file ran, "
        "so a break of a published surface the file now authorizes is NOT compared "
        "against a published release here"
    ),
    "version-bump": (
        "the whole unit lane, the other integration rows and the mutants: only the "
        "lane that reads the version out of the distribution ran"
    ),
}
NOT_MEASURED_ALWAYS = (
    "the whole gate: this is the reduced run of a classified diff, not the "
    "complete gate, and it is not evidence about the whole tree"
)


@dataclass(frozen=True)
class Change:
    """One path of the diff and the single-letter status git gave it."""

    status: str
    path: str


@dataclass
class Plan:
    """The answer: either the whole gate, or the classes and what they pay."""

    full_reason: str | None = None
    classes: list[tuple[str, str]] = field(default_factory=list)
    runs: list[str] = field(default_factory=list)

    @property
    def is_full(self) -> bool:
        return self.full_reason is not None


def _is_declared_document(path: str) -> bool:
    if path in DOCUMENTS or path in DRIFT_DOCUMENTS:
        return True
    return path.startswith(DOCUMENT_DIRECTORY) and path.endswith(DOCUMENT_SUFFIX)


def version_bump_reason(diff_lines: list[str]) -> str | None:
    """Why `diff_lines` (a zero-context diff of the version file) is NOT a bump, or None.

    A bump rewrites exactly one `version = "X.Y.Z"` line to another value; the
    only other lines it may touch are whole-line comments, which the build does
    not read.
    """
    removed: list[str] = []
    added: list[str] = []
    in_hunk = False
    for line in diff_lines:
        if line.startswith("@@"):
            in_hunk = True
            continue
        if not in_hunk or not line or line[0] not in "+-":
            continue
        body = line[1:]
        if body.lstrip().startswith("//"):
            continue
        if VERSION_LINE.match(body):
            (added if line[0] == "+" else removed).append(body)
            continue
        return f"the diff of {VERSION_FILE} changes a line that is neither the version nor a comment"
    if len(removed) != 1 or len(added) != 1:
        return f"the diff of {VERSION_FILE} does not rewrite exactly one version line"
    if removed == added:
        return f"the diff of {VERSION_FILE} rewrites the version to itself"
    return None


def classify(changes: list[Change], version_diff: list[str] | None) -> Plan:
    """Classify the changes of a diff. `version_diff` is read only for the version file."""
    if not changes:
        return Plan(full_reason="the diff holds no path: nothing was classified")
    plan = Plan()
    runs: list[str] = []
    for change in changes:
        path, status = change.path, change.status
        if status not in ("M", "A"):
            return Plan(full_reason=f"{path}: status {status} is not one a class admits")
        if path in CONTRACT_READERS:
            if status != "M":
                return Plan(full_reason=f"{path}: a contract file is added or removed, not edited")
            plan.classes.append(("contract", path))
            runs.extend(CONTRACT_READERS[path])
        elif _is_declared_document(path):
            plan.classes.append(("docs", path))
            if path in DRIFT_DOCUMENTS:
                runs.append(DRIFT_LAW)
        elif path == VERSION_FILE and status == "M":
            reason = (
                version_bump_reason(version_diff)
                if version_diff is not None
                else f"the diff of {VERSION_FILE} could not be read"
            )
            if reason is not None:
                return Plan(full_reason=reason)
            plan.classes.append(("version-bump", path))
            runs.append(VERSION_LAW)
        else:
            return Plan(full_reason=f"{path}: no class names this path, so the whole gate is due")
    plan.runs = merge_runs(runs)
    return plan


def merge_runs(runs: list[str]) -> list[str]:
    """One entry per Gradle task, carrying the union of its `--tests` filters.

    The same task named twice on one command line would run once with one of
    the two filters, so the filters of a task are joined before anything runs.
    """
    patterns_by_task: dict[str, list[str]] = {}
    for run in runs:
        task, *rest = run.split(" --tests ")
        patterns_by_task.setdefault(task, [])
        for pattern in rest:
            if pattern not in patterns_by_task[task]:
                patterns_by_task[task].append(pattern)
    return [
        task + "".join(f" --tests {pattern}" for pattern in patterns)
        for task, patterns in patterns_by_task.items()
    ]


def _git(*args: str) -> str:
    return subprocess.run(
        ["git", *args], check=True, capture_output=True, text=True
    ).stdout


def changes_against(base: str) -> tuple[list[Change], list[str] | None, str]:
    """The paths of the working tree against the merge-base with `base`.

    The working tree is what the gate measures, so what is compared is the
    tree on disk and not the last commit: staged and unstaged edits are in,
    and an untracked file is a change no class admits.
    """
    merge_base = _git("merge-base", base, "HEAD").strip()
    raw = _git("diff", "--name-status", "--no-renames", "-z", merge_base)
    parts = raw.split("\0")
    changes = [
        Change(parts[i], parts[i + 1]) for i in range(0, len(parts) - 1, 2)
    ]
    for untracked in _git("ls-files", "--others", "--exclude-standard", "-z").split("\0"):
        if untracked:
            changes.append(Change("?", untracked))
    version_diff = None
    if any(c.path == VERSION_FILE for c in changes):
        version_diff = _git("diff", "-U0", "--no-renames", merge_base, "--", VERSION_FILE).splitlines()
    return changes, version_diff, merge_base


def render(plan: Plan, base: str) -> str:
    if plan.is_full:
        return f"FULL\t{plan.full_reason}\n"
    lines = [f"REDUCED\t{base}"]
    lines += [f"CLASS\t{name}\t{path}" for name, path in plan.classes]
    lines += [f"RUN\t{run}" for run in plan.runs]
    seen = list(dict.fromkeys(name for name, _ in plan.classes))
    lines += [f"NOT_MEASURED\t{NOT_MEASURED_BY_CLASS[name]}" for name in seen]
    lines.append(f"NOT_MEASURED\t{NOT_MEASURED_ALWAYS}")
    return "\n".join(lines) + "\n"


def main(argv: list[str]) -> int:
    if len(argv) != 2:
        print("usage: classify-diff.py <base-ref>", file=sys.stderr)
        return 2
    base = argv[1]
    try:
        changes, version_diff, _ = changes_against(base)
        plan = classify(changes, version_diff)
    except (subprocess.CalledProcessError, OSError) as error:
        plan = Plan(full_reason=f"the diff against {base} could not be read: {error}")
    sys.stdout.write(render(plan, base))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
