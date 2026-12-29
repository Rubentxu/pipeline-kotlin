#!/usr/bin/env bash
# verify-all.sh — THE single local verification entrypoint (AGENTS.md section 4).
#
# It runs, in one process and on purpose no other:
#   1. the checks that read only the tree: the comment-provenance guard, the
#      process-exit guard, the unit-test hygiene guard, the durable-path cost guard, the product-boot-layer
#      guard, the compatibility comparison selection guard, the census of
#      Kotlin source sets, and the LOC census;
#   2. the build with its static analysis, its public-API compatibility check,
#      the development distribution, and the reference of the published
#      contracts with the review of the links it does not resolve;
#   3. the permanent unit tests of every module that has any;
#   4. the integration tests of every module that has any;
#   5. the mutants, over the seams the mutated modules declare;
#   6. the wall clock of each stage.
#
# It is not a test framework and it has no registry, no service, no database
# and no tests-of-tests. It runs named commands in a fixed order, and it stops
# at the first failing stage so a red run names the stage that is red.
#
# THE LAYER THIS GATE DOES NOT CALL. The layer that boots a product lives in
# a harness repository: it certifies the published artifact against the
# contract of the product and keeps the record of what it certified in its own
# board. This gate calls none of it, and the tree it certifies holds none of
# it: the first stage refuses a scenario suite, a launcher, a family map or an
# init script that belongs to that layer. The one executable program that does
# start the product is the compatibility gate of the publication, which
# compares the published artifact against the last published one; it is named
# in the declaration of that guard, and it does not run here.
#
# THE ORDER IS PART OF THE GATE, not a detail of it. The checks that read only
# the tree cost seconds between them, and the checks that RUN the product cost
# minutes. A tree that breaks one of the cheap rules is therefore told so
# BEFORE the build, the unit tests, the integration tests and the mutants have
# spent the time, instead of after the whole run has already been paid for:
# the same defect, found minutes later.
#
#   scripts/verify-all.sh                     # the whole gate
#   scripts/verify-all.sh --no-budget         # skip only the LOC census
#   scripts/verify-all.sh --list              # resolve the plan, run nothing
#
# SCOPED RUNS. The gate above is the unit of truth and always the default. For
# the inner loop there are filters, and they are deliberately subordinate: any
# filter switches the run to SUBSET mode, which prints its verdict in a
# different shape and says which parts it did NOT measure. That is not
# pedantry. A filtered run that ends with the same line as the full gate is a
# line that gets quoted as "the gate passed" while having measured, say, one
# module. A subset is a legitimate and cheap instrument; it is never evidence
# about the whole.
#
# A change that only touches the documentation is certified by the stage that
# carries the review of the documentation, and by no other: it does not pay
# the three legs.
#
#   scripts/verify-all.sh --stage 1           # the checks that read the tree
#   scripts/verify-all.sh --stage 2           # + the build and the reference
#   scripts/verify-all.sh --stage 3           # + the unit tests
#   scripts/verify-all.sh --stage 4           # + the integration tests
#   scripts/verify-all.sh --stage 5           # + the mutants
#   scripts/verify-all.sh --stage 3 --module ':pipeline-domain'
#   scripts/verify-all.sh --stage 3 --test '*ResolveTest' --test '*RejectTest'
#
# SELECTION BY DIFF. `--by-diff <base>` is for the flow of a pull request and is
# never the default, never what a round of main or a candidate runs: the complete
# gate stays the default. `scripts/classify-diff.py` reads the paths of the tree
# against the merge-base with <base> and FAILS CLOSED: only documents, the
# declared contract files and the version line of `pipelinek/build.gradle.kts`
# pay less, and any other path, any script of this gate and the classifier
# itself pay the COMPLETE gate, whose verdict is the plain PASS. A reduced run
# prints `REDUCED_PASS (by-diff)` and lists what it did NOT measure; it is never
# "the gate passed". `--by-diff` takes no other filter.
#
#   scripts/verify-all.sh --by-diff origin/main
#   scripts/verify-all.sh --by-diff origin/main --list   # the decision, no run
#
# THE BOOK OF EXECUTED PASSES. A complete gate that passes records its
# verdict in a book kept outside every worktree
# (`scripts/gate-book.sh`), keyed by the tree measured, the merge base
# the scope was computed against, the seal of the gate's own inputs and
# the fingerprint of the ambient JVM. A later complete run over the
# same content answers from the book in seconds — naming the run that
# earned the verdict — instead of paying the gate again, provided the
# machine lock is already held when the book is consulted: the book is
# read after the lock is taken, never instead of taking it. Moving the
# base ref forward without merging it does not move the merge base, so
# it does not move the key. Any other difference — another tree, another
# seal, another ambient JVM, a dirty working tree, an entry whose
# declared coordinates do not agree with the request — and the run
# measures again. Only an executed PASS enters the book: a failed
# attempt is never stored there, and its cost stays in the durable
# receipt of that run. A subset run is never answered from the book and
# never enters it, because a subset is not the gate. The book is off
# for one run with `PIPELINEK_GATE_BOOK=off`, which neither reads nor
# writes it. The base a plain run is keyed against is `origin/main`,
# or `PIPELINEK_GATE_BASE_REF` when set; a by-diff run is keyed against
# the base it was given. The book holds verdicts, not measurements: the
# stage clock of a reused answer is the earning run's, cited as such.
#
# Filters compose; --list never invokes Gradle; a filter that selects nothing is
# an error rather than a green, for the same reason an empty census is not zero.
#
# A --test filter reaches BOTH test lanes, the unit one and the integration one,
# because the affected test is as often an integration test as a unit one. A
# module the filter does not reach is counted APART and not refused: it was
# asked, it holds no test the filter names, and it contributed nothing. That is
# not a green over nothing, and it is not hidden either: the run says how many
# modules the filter selected out.

set -uo pipefail

# --- The identity of what THIS run verifies -----------------------------------
# A verdict is evidence about a commit, so the identifier it prints has to BE
# the content that was compiled. A commit is not the working tree: on a tree
# with changes, HEAD names a commit whose tree does not contain the code that
# ran, and a verdict that names it claims that commit passed when it was never
# built. A clean tree is named by its commit; a tree with changes is named by
# its content, which is a tree object and NOT a commit.

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$repo_root" || exit 1

# The invocation as given, kept whole: re-taking the machine lock below
# re-enters this script, and the re-entered run must be the same run.
declare -a gate_invocation_args=("$@")

gate_head_id() {
    git -C "$1" rev-parse HEAD 2>/dev/null || printf 'unknown'
}

# Whether the working tree of $1 IS HEAD's tree, without hashing anything.
working_tree_is_head() {
    git -C "$1" diff --quiet HEAD -- >/dev/null 2>&1 || return 1
    [[ -z "$(git -C "$1" ls-files --others --exclude-standard 2>/dev/null)" ]] || return 1
    return 0
}

# The tree object of what is on disk, staged or not.
working_tree_id() {
    local repo="$1" index_file tree
    # The temporary index lives inside the repository's own directory: the
    # shared temporary directory of the machine is watched by the residue
    # census, and a file that appears there for a few milliseconds is a
    # question the census would have to answer.
    index_file="$(mktemp "${repo}/.git/pipelinek-gate-index.XXXXXX" 2>/dev/null || true)"
    if [[ -z "$index_file" ]]; then
        index_file="$(mktemp "${TMPDIR:-/tmp}/pipelinek-gate-index.XXXXXX")" || return 1
    fi
    rm -f "$index_file"
    if ! GIT_INDEX_FILE="$index_file" git -C "$repo" read-tree HEAD >/dev/null 2>&1; then
        rm -f "$index_file"
        return 1
    fi
    if ! GIT_INDEX_FILE="$index_file" git -C "$repo" add -A -- . >/dev/null 2>&1; then
        rm -f "$index_file"
        return 1
    fi
    tree="$(GIT_INDEX_FILE="$index_file" git -C "$repo" write-tree 2>/dev/null || true)"
    rm -f "$index_file"
    [[ -n "$tree" ]] || return 1
    printf '%s' "$tree"
}

# The identifier of the content of $1.
gate_content_id() {
    local repo="$1" head tree
    head="$(git -C "$repo" rev-parse HEAD 2>/dev/null || true)"
    if [[ -z "$head" ]]; then
        printf 'unknown'
        return 0
    fi
    if working_tree_is_head "$repo"; then
        printf '%s' "$head"
        return 0
    fi
    tree="$(working_tree_id "$repo" || true)"
    if [[ -z "$tree" ]]; then
        # The content cannot be named. The commit is what the gate can still
        # say, and saying it is better than a silent substitution.
        printf '%s' "$head"
        return 0
    fi
    printf '%s' "$tree"
}

# The identity fields of a verdict line.
#
# The commit is printed beside the content only when they differ: the common
# case, a clean tree, has ONE identity, and two copies of it would be noise.
identity_fields() {
    if [[ "$gate_content_sha" == "$gate_head_sha" ]]; then
        printf 'sha=%s' "$gate_content_sha"
    else
        printf 'sha=%s  head=%s' "$gate_content_sha" "$gate_head_sha"
    fi
}

gate_head_sha="$(gate_head_id "$repo_root")"
gate_content_sha="$(gate_content_id "$repo_root")"

if [[ "$gate_head_sha" == "unknown" ]]; then
    gate_content_kind="unknown"
elif [[ "$gate_content_sha" == "$gate_head_sha" ]]; then
    gate_content_kind="commit"
else
    gate_content_kind="tree"
fi

# --- The options ---------------------------------------------------------------

skip_budget=0
want_stage_upto=5
module_filter=""
declare -a test_filters=()
list_only=0
by_diff_base=""

usage() { awk 'NR > 1 { if ($0 !~ /^#/) exit; sub(/^# ?/, ""); print }' "$0"; }

while [[ $# -gt 0 ]]; do
    case "$1" in
        --no-budget) skip_budget=1 ;;
        --list) list_only=1 ;;
        --stage)
            shift
            stage_value="${1:-}"
            case "$stage_value" in
                1|2|3|4|5) want_stage_upto="$stage_value" ;;
                up-to-*)
                    stage_value="${stage_value#up-to-}"
                    case "$stage_value" in
                        1|2|3|4|5) want_stage_upto="$stage_value" ;;
                        *) printf 'verify-all: --stage up-to-N takes 1..5\n' >&2; exit 2 ;;
                    esac
                    ;;
                *) printf 'verify-all: --stage takes 1..5 or up-to-N\n' >&2; exit 2 ;;
            esac
            ;;
        --by-diff)
            shift
            by_diff_base="${1:-}"
            if [[ -z "$by_diff_base" ]]; then
                printf 'verify-all: --by-diff takes the base ref of the diff\n' >&2
                exit 2
            fi
            ;;
        --module)
            shift
            module_filter="${1:-}"
            ;;
        --test)
            shift
            test_filters+=("${1:-}")
            ;;
        -h|--help)
            usage
            exit 0
            ;;
        *)
            printf 'verify-all: unknown option %s\n' "$1" >&2
            usage >&2
            exit 2
            ;;
    esac
    shift
done

if [[ -n "$by_diff_base" && ( -n "$module_filter" || ${#test_filters[@]} -gt 0 || "$want_stage_upto" -lt 5 ) ]]; then
    printf 'verify-all: --by-diff chooses the selection itself and takes no --stage, --module or --test\n' >&2
    exit 2
fi

# --- The state of this run -------------------------------------------------------
#
# Every counter the verdict reports is declared HERE, before the first stage
# runs, and not next to the stage that fills it. A red run prints its verdict
# too, and a verdict that asks for a counter the run never reached reads an
# unset name as a missing value.

stage1_ran=0; stage2_ran=0; stage3_ran=0; stage4_ran=0; stage5_ran=0
stage1_wall_ms=0; stage2_wall_ms=0; stage3_wall_ms=0; stage4_wall_ms=0; stage5_wall_ms=0
stage1_started_ms=0; stage2_started_ms=0; stage3_started_ms=0
stage4_started_ms=0; stage5_started_ms=0

unit_tests_ran=0; unit_reports=0; unit_declared=0; unit_executed=0; unit_failed=0; unit_skipped=0
unit_rewritten=0; unit_unknown=0; unit_read=0
integration_tests_ran=0; integration_reports=0; integration_declared=0; integration_executed=0
integration_failed=0; integration_skipped=0; integration_rewritten=0; integration_unknown=0; integration_read=0
# The modules a filter SELECTED OUT: they were asked, they hold no test that
# the filter names, and they contributed nothing. They are counted apart from
# the modules that were refused, because "nothing to run here" and "the run
# that should have happened did not happen" are different facts.
unit_selected_out=0; integration_selected_out=0
mutants_ran=0; mutants_killed=0; mutants_survived=0; mutants_no_coverage=0
mutants_equivalent=0; mutants_timeout=0; mutants_memory=0; mutants_run=0
mutants_rewritten=0; mutants_read=0

reference_ran=0
reference_summary=""

# The stage and the reason of the failure, when there is one.
gate_failed_stage=""
gate_failed_reason=""
# Whether the run ended because a row did not measure. A run that did not
# measure is not a green and it is not a red stage either: the lane ran, it
# measured what it could, and it says in its receipt how many rows it could
# not measure.
gate_not_measured=0

# The wait for the machine lock, in seconds, as measured by the lock tool
# of the re-entered run. Zero until the lock block below has read it.
gate_lock_wait_s=0
gate_lock_path="${GATE_LOCK_FILE:-${XDG_RUNTIME_DIR:-/tmp}/pipelinek/gate.lock}"

# The coordinates of this run in the book of executed passes, as the
# plan read them after the machine lock was taken. Empty until the plan
# has run: a run the book was not consulted for declares no key, and a
# receipt that invented one would be a verdict about another run.
gate_book_eligible=0
gate_book_dir=""
gate_book_repo_id=""
gate_book_tree=""
gate_book_base=""
gate_book_seal=""
gate_book_env=""
gate_book_key=""
gate_book_entry=""
gate_receipt_last=""
# The earning run a reused answer is credited to, read from its entry:
# the commit that earned the verdict, when it was measured, the receipt
# it left, and the stage clock it paid. Empty on an executed run.
gate_reused_commit=""
gate_reused_measured_at=""
gate_reused_receipt=""
gate_reused_stages=""

# Whether this run measured less than the whole gate. A stage filter measures
# less than the whole just as a module filter does, and a run that measured
# less says so in the same words. The plan below resolves it once, from the
# filters and from the selection by diff, before anything runs.
gate_is_subset=0

# --- The helpers ---------------------------------------------------------------

now_ms() { date +%s%3N; }
now_ns() { date +%s%N; }

log()  { printf '\n=== %s\n' "$*"; }
elapsed() { printf '%s' "$(( $(date +%s) - $1 ))"; }

# The verdict of a run, on one line.
#
# One line, and every number on it is a number THIS run earned. A leg that did
# not run says NOT_RUN, because a silent field reads like a zero: a gate that
# skipped its tests and printed nothing about them is the same line as a gate
# that ran none and found none.
#
# A red run prints a verdict as well. The line that names the stage that is
# red, with the evidence of that stage, says more than a message that says
# something failed and leaves the reader to guess which: the stage that names
# the failure is the stage the reader has to open.
#
# A stage that did not run says NOT_RUN and not zero seconds. A stage that
# never started cost nothing, and a zero there reads as a stage that ran and
# was quick.

reference_field() {
    if [[ "$reference_ran" == 1 && -n "$reference_summary" ]]; then
        printf '%s' "$reference_summary"
    else
        printf 'reference=NOT_RUN'
    fi
}

tests_field() {
    if [[ "$gate_failed_stage" == "3" && "$gate_not_measured" != "1" ]]; then
        printf 'tests=FAILED'
    elif [[ "$unit_tests_ran" == 1 ]]; then
        printf 'tests=declared:%d executed:%d failed:%d skipped:%d rewritten:%d read:%d unknown:%d' \
            "$unit_declared" "$unit_executed" "$unit_failed" "$unit_skipped" "$unit_rewritten" "$unit_read" "$unit_unknown"
    else
        printf 'tests=NOT_RUN'
    fi
}

integration_field() {
    if [[ "$gate_failed_stage" == "4" && "$gate_not_measured" != "1" ]]; then
        printf 'integration=FAILED'
    elif [[ "$integration_tests_ran" == 1 ]]; then
        printf 'integration=declared:%d executed:%d failed:%d skipped:%d rewritten:%d read:%d unknown:%d' \
            "$integration_declared" "$integration_executed" "$integration_failed" "$integration_skipped" \
            "$integration_rewritten" "$integration_read" "$integration_unknown"
    else
        printf 'integration=NOT_RUN'
    fi
}

mutants_field() {
    if [[ "$gate_failed_stage" == "5" ]]; then
        printf 'mutants=FAILED'
    elif [[ "$mutants_ran" == 1 ]]; then
        printf 'mutants=run:%d killed:%d survived:%d rewritten:%d read:%d' \
            "$mutants_run" "$mutants_killed" "$mutants_survived" \
            "$mutants_rewritten" "$mutants_read"
    else
        printf 'mutants=NOT_RUN'
    fi
}

stages_field() {
    local parts="" n ran ms
    for n in 1 2 3 4 5; do
        case "$n" in
            1) ran=$stage1_ran; ms=$stage1_wall_ms ;;
            2) ran=$stage2_ran; ms=$stage2_wall_ms ;;
            3) ran=$stage3_ran; ms=$stage3_wall_ms ;;
            4) ran=$stage4_ran; ms=$stage4_wall_ms ;;
            5) ran=$stage5_ran; ms=$stage5_wall_ms ;;
        esac
        if [[ "$ran" == 1 ]]; then
            parts+=" $n:$(( ms / 1000 ))"
        else
            parts+=" $n:NOT_RUN"
        fi
    done
    printf 'stages=%s' "${parts# }"
}

# The durable receipt of this run: the clock of every stage, the wait for
# the machine lock and the counters the verdict printed, in one file that
# outlives the run's own log directory. The log directory is deleted when
# the run ends; the receipt is not, so the run that paid for the gate can
# be cited long after its logs are gone. A receipt that cannot be written
# is reported and never turns the run's verdict either way.
gate_receipt_dir="${PIPELINEK_GATE_RECEIPT_DIR:-${XDG_STATE_HOME:-$HOME/.local/state}/pipelinek/gate-receipts}"

stage_seconds() {
    local n="$1" ran ms
    case "$n" in
        1) ran=$stage1_ran; ms=$stage1_wall_ms ;;
        2) ran=$stage2_ran; ms=$stage2_wall_ms ;;
        3) ran=$stage3_ran; ms=$stage3_wall_ms ;;
        4) ran=$stage4_ran; ms=$stage4_wall_ms ;;
        5) ran=$stage5_ran; ms=$stage5_wall_ms ;;
    esac
    if [[ "$ran" == 1 ]]; then printf '%s' "$(( ms / 1000 ))"; else printf 'NOT_RUN'; fi
}

write_gate_receipt() {
    local status="$1" dominant="none" dominant_ms=-1 n ran ms receipt_path
    for n in 1 2 3 4 5; do
        case "$n" in
            1) ran=$stage1_ran; ms=$stage1_wall_ms ;;
            2) ran=$stage2_ran; ms=$stage2_wall_ms ;;
            3) ran=$stage3_ran; ms=$stage3_wall_ms ;;
            4) ran=$stage4_ran; ms=$stage4_wall_ms ;;
            5) ran=$stage5_ran; ms=$stage5_wall_ms ;;
        esac
        if [[ "$ran" == 1 && "$ms" -gt "$dominant_ms" ]]; then
            dominant_ms=$ms; dominant="$n"
        fi
    done
    if ! mkdir -p "$gate_receipt_dir" 2>/dev/null; then
        printf 'verify-all: the receipt directory %s is not writable; no receipt was kept\n' "$gate_receipt_dir" >&2
        return 0
    fi
    receipt_path="$gate_receipt_dir/gate-$(date +%Y%m%dT%H%M%S)-$$-${gate_content_sha:0:12}.txt"
    if ! {
        printf 'status=%s\n' "$status"
        printf 'sha=%s head=%s content=%s subset=%s stage_upto=%s\n' \
            "$gate_content_sha" "$gate_head_sha" "$gate_content_kind" "$gate_is_subset" "$plan_stage_upto"
        printf 'lock_wait_s=%s lock_file=%s\n' "$gate_lock_wait_s" "$gate_lock_path"
        if [[ -n "$gate_book_key" ]]; then
            printf 'book_key=%s book_base=%s book_tree=%s\n' "$gate_book_key" "$gate_book_base" "$gate_book_tree"
        fi
        if [[ -n "$gate_reused_commit" ]]; then
            printf 'reused_from_commit=%s reused_measured_at=%s reused_receipt=%s\n' \
                "$gate_reused_commit" "$gate_reused_measured_at" "$gate_reused_receipt"
            printf 'reused_origin_stages=%s\n' "$gate_reused_stages"
        fi
        printf 'stages_s=1:%s 2:%s 3:%s 4:%s 5:%s\n' \
            "$(stage_seconds 1)" "$(stage_seconds 2)" "$(stage_seconds 3)" "$(stage_seconds 4)" "$(stage_seconds 5)"
        printf 'stages_ms=1:%s 2:%s 3:%s 4:%s 5:%s\n' \
            "$stage1_wall_ms" "$stage2_wall_ms" "$stage3_wall_ms" "$stage4_wall_ms" "$stage5_wall_ms"
        printf 'dominant_stage=%s\n' "$dominant"
        printf '%s\n' "$(reference_field)"
        printf '%s\n' "$(tests_field)"
        printf '%s\n' "$(integration_field)"
        printf '%s\n' "$(mutants_field)"
    } > "$receipt_path" 2>/dev/null; then
        printf 'verify-all: the receipt %s could not be written\n' "$receipt_path" >&2
        return 0
    fi
    gate_receipt_last="$receipt_path"
    printf 'receipt: %s\n' "$receipt_path"
}

print_verdict() {
    local status="$1"
    printf '\n'
    if [[ "$status" == "FAIL" || "$status" == "NOT_MEASURED" ]]; then
        printf '%s %s stage=%s reason="%s" %s %s %s %s %s\n' \
            "$status" "$(identity_fields)" "$gate_failed_stage" "$gate_failed_reason" \
            "$(reference_field)" "$(tests_field)" "$(integration_field)" \
            "$(mutants_field)" "$(stages_field)"
        write_gate_receipt "$status"
        return
    fi
    if [[ "$gate_is_subset" == 1 ]]; then
        printf 'PASS (subset) %s %s %s %s %s %s\n' \
            "$(identity_fields)" "$(reference_field)" "$(tests_field)" \
            "$(integration_field)" "$(mutants_field)" "$(stages_field)"
        printf 'filters in effect: module=%s test=%s stage=%s\n' \
            "${module_filter:-none}" "${test_filters[*]:-none}" "$plan_stage_upto"
        if [[ ${#test_filters[@]} -gt 0 ]]; then
            printf 'modules the filter selected out: unit=%d integration=%d\n' \
                "$unit_selected_out" "$integration_selected_out"
        fi
        write_gate_receipt "$status"
    else
        printf 'PASS %s %s %s %s %s %s\n' \
            "$(identity_fields)" "$(reference_field)" "$(tests_field)" \
            "$(integration_field)" "$(mutants_field)" "$(stages_field)"
        write_gate_receipt "$status"
        # Only this branch — an executed PASS of the complete gate —
        # enters the book. A failed or unmeasured run keeps its cost in
        # its own receipt, apart from the book of greens, and a subset
        # PASS is not the gate and enters nothing.
        store_gate_book_pass
    fi
}

# The stage that is red and the reason of the failure, recorded once.
#
# The stage is the FIRST word of the message, so it can be read back from it:
# the verdict says which stage failed without the caller having to say it
# twice.
record_failure() {
    local rest="${1#stage }"
    gate_failed_stage="${rest%%[^0-9]*}"
    if [[ "$rest" == *": "* ]]; then
        gate_failed_reason="${rest#*: }"
    else
        gate_failed_reason="${rest#* }"
    fi
    case "$gate_failed_stage" in
        1) stage1_wall_ms=$(( $(now_ms) - stage1_started_ms )); stage1_ran=1 ;;
        2) stage2_wall_ms=$(( $(now_ms) - stage2_started_ms )); stage2_ran=1 ;;
        3) stage3_wall_ms=$(( $(now_ms) - stage3_started_ms )); stage3_ran=1 ;;
        4) stage4_wall_ms=$(( $(now_ms) - stage4_started_ms )); stage4_ran=1 ;;
        5) stage5_wall_ms=$(( $(now_ms) - stage5_started_ms )); stage5_ran=1 ;;
    esac
}

fail() {
    record_failure "$1"
    printf 'verify-all: FAILED at %s\n' "$1" >&2
    print_verdict FAIL
    exit 1
}

# A run that did not measure everything it asked is not a green.
#
# The run names the stage whose rows did not measure and the COUNT of those
# rows, and the receipt of that lane keeps its counters: a reader of the
# receipt has to be able to tell a run that measured everything from a run
# that did not, and a field that reads FAILED says nothing about the rows.
not_measured() {
    record_failure "$1"
    gate_not_measured=1
    printf 'verify-all: NOT MEASURED at %s\n' "$1" >&2
    print_verdict NOT_MEASURED
    exit 1
}

# Whether the stage $1 is part of this run, as the plan resolved it.
want_stage() {
    [[ "$1" -le "$plan_stage_upto" ]]
}

# Whether the module $1 is asked for by the filter.
#
# An EMPTY filter asks for every module. A filter that names no module is a
# mistake in the invocation and not a green, and the stage says so.
module_selected() {
    local module="$1"
    if [[ -z "$module_filter" ]]; then
        return 0
    fi
    local pattern="${module_filter#:}"
    [[ "$module" == ":${pattern}" || "$module" == *":${pattern}" ]]
}

# The Gradle project path of a module directory.
gradle_path_of() { local p="${1#pipelinek/}"; printf ':%s' "${p//\//:}"; }

# The modules that have a test source, and the modules that have an
# integration-test source. The discovery is read from the filesystem, not
# assumed: a module is asked only if its source set holds a .kt file.
#
# A module with a test source that produces no JUnit XML fails the gate, so
# the enumeration here and the census below have to agree about which modules
# were asked for.
modules_with_unit_tests=()
modules_with_integration_tests=()
modules_with_mutants=()

discover_modules() {
    [[ "$modules_discovered" == 1 ]] && return 0
    modules_discovered=1
    modules_with_unit_tests=()
    modules_with_integration_tests=()
    modules_with_mutants=()

    local kt mod
    while IFS= read -r kt; do
        mod="${kt%%/src/test/*}"
        modules_with_unit_tests+=("$mod")
    done < <(find pipelinek -path '*/src/test/*' -name '*.kt' -not -path '*/build/*' \
        | LC_ALL=C sort | awk -F'/src/test/' '!seen[$1]++')

    while IFS= read -r kt; do
        mod="${kt%%/src/integrationTest/*}"
        modules_with_integration_tests+=("$mod")
    done < <(find pipelinek -path '*/src/integrationTest/*' -name '*.kt' -not -path '*/build/*' \
        | LC_ALL=C sort | awk -F'/src/integrationTest/' '!seen[$1]++')

    # The modules that DECLARE the mutation tool. The declaration is the
    # module's own build script, and it is the only authority: a module that
    # names no target mutates nothing, and a module that names one is asked
    # for it.
    while IFS= read -r build_file; do
        mod="${build_file%/build.gradle.kts}"
        if grep -q 'id("info.solidsoft.pitest")' "$build_file"; then
            modules_with_mutants+=("$mod")
        fi
    done < <(find pipelinek -name 'build.gradle.kts' -not -path '*/build/*' \
        | LC_ALL=C sort)
}
modules_discovered=0

# --- The selection by diff --------------------------------------------------------
#
# The classifier answers FULL or REDUCED, and anything this script does not
# understand in its answer is FULL: the instrument that cannot decide never
# decides "less". A FULL answer changes nothing about the run: it IS the
# complete gate, and its verdict is the plain PASS. Only a REDUCED answer
# narrows the run, to stage 1 plus the reads the classifier named, and its
# verdict has its own first word.
by_diff_reduced=0
by_diff_full_reason=""
by_diff_classes=()
by_diff_paths=0
by_diff_runs=()
by_diff_unmeasured=()
if [[ -n "$by_diff_base" ]]; then
    by_diff_answer="$(python3 scripts/classify-diff.py "$by_diff_base" 2>/dev/null)" || by_diff_answer=""
    by_diff_first="${by_diff_answer%%$'\n'*}"
    while IFS=$'\t' read -r by_diff_kind by_diff_a by_diff_b; do
        case "$by_diff_kind" in
            FULL) by_diff_full_reason="${by_diff_a:-no reason given}" ;;
            CLASS) by_diff_classes+=("$by_diff_a"); by_diff_paths=$((by_diff_paths + 1)) ;;
            RUN) by_diff_runs+=("$by_diff_a") ;;
            NOT_MEASURED) by_diff_unmeasured+=("$by_diff_a") ;;
        esac
    done <<< "$by_diff_answer"
    if [[ "$by_diff_first" == REDUCED$'\t'* && -z "$by_diff_full_reason" && "$by_diff_paths" -gt 0 ]]; then
        by_diff_reduced=1
    elif [[ -z "$by_diff_full_reason" ]]; then
        by_diff_full_reason="the classifier gave no answer this gate understands"
    fi
    if [[ "$by_diff_reduced" == 1 ]]; then
        printf 'by-diff: base=%s decision=REDUCED classes=%s paths=%d\n' \
            "$by_diff_base" "$(printf '%s\n' "${by_diff_classes[@]}" | LC_ALL=C sort -u | paste -sd,)" "$by_diff_paths"
    else
        printf 'by-diff: base=%s decision=FULL reason="%s"\n' "$by_diff_base" "$by_diff_full_reason"
    fi
fi

# The checks of stage 1, in the order their verdicts are read.
#
# Each record is: <log title>|<script>|<log file>|<why the run fails>. An
# empty title is a check whose output prints without a heading of its own.
# This table is the plan's share of stage 1: the executor runs every record
# here and reads the verdicts back in this order, so the first red check in
# the table is still the check the run names.
collect_stage1_guards() {
    # --- The LOC census -------------------------------------------------------
    # AGENTS.md section 4's contract: VERIFY_LOC <= 2 * PRODUCT_LOC. The census
    # reads the Git index and the tracked files, so it needs no build output
    # and it measures the tree that is about to be built.
    #
    # The census is the one record that the --no-budget option removes, and
    # the stage says so on the output, so a reader of this run knows that it
    # measured no lines.
    if [[ "$skip_budget" != 1 ]]; then
        plan_stage1_guards+=("|scripts/check-budgets.py|budget.out|stage 1: the LOC census")
    fi

    # --- The words a comment uses ---------------------------------------------
    # A comment that names its ticket, its document section, or its commit is
    # the comment that anchors the code to a process, not to its behaviour. The
    # guard reads Kotlin, Java and proto sources, the pipeline entrypoints at
    # the root, `.kts` and `.sh` files, and walks the comment stream
    # tokenised by hand so a `//` inside a string literal stays a string.
    #
    # It does NOT go with the LOC census, and `--no-budget` does not skip it: a
    # budget is a contract, and the guard is a check on the words the source
    # says. Skipping it because the operator did not want the census of lines
    # would be the wrong reason to stop saying what the code does.
    plan_stage1_guards+=("comment provenance|scripts/check-comment-provenance.py|comments.out|stage 1: the comment provenance guard")

    # --- The serializer the static analysis can see ----------------------------
    # The `kotlinx.serialization` plugin generates a `serializer()` function in
    # the companion of every `@Serializable` class, and the static analysis
    # (detekt 2.x) resolves types in a standalone session that never registers
    # the plugin's services. So a `T.serializer()` on a type the analysed
    # module declares is invisible to the analysis, and an analysis that
    # cannot resolve a type cannot tell a real finding from an invented one.
    #
    # The repository therefore obtains the serializer of a type it declares
    # through the reified lookup, which the analysis resolves and which the
    # plugin rewrites into the very same generated serializer. This guard
    # reads the tree to ask whether that rule still holds: a module that calls
    # `T.serializer()` on a type of its own would blind the analysis again,
    # and the gate would go on reporting findings it can no longer judge.
    plan_stage1_guards+=("the serializer the static analysis can see|scripts/check-serializer-visibility.py|serializer-visibility.out|stage 1: the serializer-visibility guard")

    # --- The wire a codec already owns ---------------------------------------
    # A wire format that a Step owns is written by ONE object: the codec. The
    # DSL compiler used to write some of those envelopes by hand, which made it
    # a SECOND producer of a format that already had an owner -- and two
    # producers drift: the reader ends up carrying aliases nobody declared, or
    # a field is silently defaulted, and the run does something the author
    # never asked for.
    #
    # The drift is not theoretical. The `archiveArtifacts` format hides three
    # defaults on the read side, so a producer that forgets one of them does
    # not fail -- it archives something else. The `deleteDir` format read an
    # absent `path` as the stage root, and the step deleted the wrong
    # directory without saying so.
    #
    # This guard reads the tree and asks BOTH questions: does the compiler name
    # a `kind` that a codec owns, and does it still delegate to that codec? A
    # one-sided question can be satisfied by doing nothing.
    plan_stage1_guards+=("the wire a codec already owns|scripts/check-compiler-wire-authority.py|compiler-wire-authority.out|stage 1: the compiler-wire-authority guard")

    # --- The set of the signing keys -----------------------------------------
    # The release path signs the release tags with a key this repository
    # declares, and the declaration names a SET: the key that signs now and
    # the keys that signed the tags already published. The shape of that set
    # is a contract, and the guard reads the tree to ask whether the current
    # key can be attributed at all. A key that claims a domain reserved for
    # documentation belongs to nobody, so no consumer is able to place it.
    plan_stage1_guards+=("the trust set of the signing keys|scripts/check-signing-key-trust.py|signing-trust.out|stage 1: the trust set of the signing keys")

    # --- The bytes the build runs on are the ones that were measured ----------
    # The wrapper distribution is pinned by digest and every resolved
    # artifact is pinned in the verification metadata, so neither the JVM
    # that runs the build nor a jar it resolves can change unnoticed. The
    # guard reads only the tree and refuses all three quiet ways of
    # switching that off: a missing pin, an empty pin set, or a loosened
    # verification mode in the Gradle properties.
    plan_stage1_guards+=("the pinned distribution and verified dependencies|scripts/check-dependency-verification.py|dependency-verification.out|stage 1: the dependency verification guard")

    # --- The published contracts carry their contract -------------------------
    # The `.api` files are the authority of the public surface, and a type
    # that a consumer can program against is a type whose contract a consumer
    # has to be able to read. The guard locates every type the seven
    # published contracts name in the sources of the module that publishes it
    # and asks whether a KDoc block states it; the types the compiler writes
    # (the file facades, the `DefaultImpls` holders, the companion the
    # serialization plugin adds) are listed and measured by nobody.
    #
    # The number is the point: a coverage that nobody re-reads is a
    # sentiment, and a receipt that only the author can reproduce is a
    # receipt that cannot be checked. The guard prints it per contract, and
    # the floor is the whole surface.
    plan_stage1_guards+=("contract KDoc coverage|scripts/check-kdoc-coverage.py|kdoc.out|stage 1: the contract KDoc coverage guard")

    # --- The KDoc names the exception the code throws --------------------------
    # A `@throws` is part of the contract of a function: it is what a consumer
    # reads to know which exception to expect and to catch. A `@throws` that
    # names an exception the code never produces is a promise the product does
    # not keep — the catcher waits for a class that never arrives, and the
    # exception that does arrive goes uncaught.
    #
    # The guard reads the tree and resolves the calls BY RECEIVER, so it can
    # tell a promise the code keeps from one it does not: a receiver it cannot
    # type resolves to nothing, because `connection.close()` is not the
    # project's `close()`. A promise it cannot check is COUNTED and not called
    # broken: a guard that accused the exceptions of the JDK of being false
    # would be a guard nobody reads.
    plan_stage1_guards+=("the exceptions the KDoc promises|scripts/check-kdoc-throws.py|throws.out|stage 1: the exception-promise guard")

    # --- Only the entry point may end the process ------------------------------
    # A helper that ends the process takes a decision that belongs to somebody
    # else, and the price is paid in the places that cannot be tested: the
    # helper cannot be called, so the code around it cannot be exercised, and
    # the exit code it invents is a literal rather than a case of the taxonomy
    # the CLI already declares. The guard reads the product sources, resolves
    # the function that holds each exit call, and fails when that function is
    # not the entry point.
    plan_stage1_guards+=("process exits|scripts/check-process-exits.py|exits.out|stage 1: the process-exit guard")

    # --- One authority creates every SHA-256 digest ----------------------------
    # A digest is an identity that travels between builds, so the place that
    # asks the platform for the algorithm is a decision that must exist once:
    # a second place agrees today by coincidence and keeps the old answer on
    # the day the choice changes. The guard reads the production sources with
    # comments removed and string contents kept, because the algorithm name
    # lives in a string, and it also reads the catalog, where the two
    # BouncyCastle version keys must hold the pinned pair, wired to the
    # artifacts that consume them.
    plan_stage1_guards+=("the one SHA-256 authority|scripts/check-sha256-authority.py|sha256-authority.out|stage 1: the SHA-256 authority guard")

    # --- A unit test sleeps on nothing and reads no real clock -----------------
    # A unit test that sleeps, starts a process or reads the clock of the
    # machine measures the machine instead of the tree: it costs seconds on
    # every run and its verdict depends on how busy the host was. The unit
    # lane waits on the seams the product signals and reads an injected
    # clock; the lane that starts real processes is the integration lane,
    # whose boot rows the product-boot guard declares. The guard reads the
    # unit sources with comments and strings blanked, so naming an offence
    # in prose is not one.
    plan_stage1_guards+=("unit-test hygiene|scripts/check-unit-test-hygiene.py|unit-hygiene.out|stage 1: the unit-test hygiene guard")

    # --- The durable path spends no probe and no fixed wait --------------------
    # The durable shell used to establish the child's detachment with an
    # auxiliary process whose only object was to ask the platform whether
    # `setsid` was there, and then with a fixed hundred milliseconds whose
    # only object was to let the answer be inferred from a file's absence.
    # Both cost every execution a process and a wait, and the wait could
    # report a wrapper that was merely slow to start as a wrapper that never
    # started at all.
    #
    # The guard is a census, not a linter: every process the durable path
    # creates and every wait it makes is DECLARED, with the purpose it
    # serves. A cost that is not in the table fails, a row that the code no
    # longer has fails too, and a cost whose purpose is a probe or a fixed
    # wait is refused by name.
    plan_stage1_guards+=("the durable path's costs|scripts/check-durable-shell-cost.py|durable.out|stage 1: the durable-path cost guard")

    # --- The tree holds no layer that boots a product -------------------------
    # A layer that starts the product to certify it lives in a harness
    # repository, which certifies the published artifact and keeps the record
    # of that certification in its own board. This tree certifies itself with
    # three legs -- unit tests, integration tests with mocks and mutants -- so
    # it holds no scenario suite, no acceptance harness, no launcher of the
    # product under test, no receipt of a booted run and no executable
    # end-to-end program.
    #
    # The guard reads the tree and compares it with a closed declaration: an
    # executable program that the declaration does not name is a failure, and a
    # declared program that is no longer there is a failure too, so the list
    # cannot rot into a set of names that would allow whatever arrives next.
    # The one executable program that starts the product is the compatibility
    # gate of the publication, and the declaration says so with its reason.
    plan_stage1_guards+=("the layer that boots a product|scripts/check-product-boot-layer.py|boot-layer.out|stage 1: the product-boot layer guard")

    # --- The shape of the catalogue of examples ------------------------------
    # The catalogue of examples is a DECLARED documentation root: the boot
    # layer guard admits its pipelines as documentation instead of as a layer
    # that boots the product. What enters through that door is watched by a
    # guard of its own: an example directory holds its pipeline and its two
    # READMEs, nothing more and nothing less; its name says what the example
    # is about; and every index declares the examples there are. The guard
    # does not reimplement the catalogue --it does not know what an example
    # expects-- because that is the harness's business and the harness's
    # authority.
    plan_stage1_guards+=("the shape of the catalogue of examples|scripts/check-catalogue-shape.py|catalogue-shape.out|stage 1: the catalogue-shape guard")

    # --- The provenance of the harness-paired catalogue bodies ---------------
    # The shape guard says what a catalogue directory holds; it cannot say
    # whether the body inside is still the body the harness generated. The
    # consumer pin in scripts/catalogue-provenance.pin.json names every
    # harness-paired body with its canonical commit and hash and the one
    # difference generation may make, and this guard fails by name when a
    # body drifts from that pin. A sibling harness clone that is not there
    # leaves the canonical half skipped, never green, while the derived
    # half is still measured against the pin.
    plan_stage1_guards+=("the provenance of the harness-paired catalogue bodies|scripts/check-catalogue-provenance.py|catalogue-provenance.out|stage 1: the catalogue-provenance guard")

    # --- The table of equivalences with Jenkins --------------------------------
    # The catalogue publishes, for every entry, the step of Jenkins it
    # corresponds to and the divergence it has with it, and those facts are
    # DECLARED in the code that describes the step. So the guard reads the
    # code, and it checks four failures the tree can see by itself: an
    # equivalent that names something Jenkins does not publish; a step whose
    # contract carries no descriptor, or carries one that describes another
    # step, so the catalogue publishes nothing for a step the tree offers; a
    # row that declares no fact at all, so the table says nothing about an
    # entry; and a README whose sample drifts from the tree.
    #
    # The dictionary of Jenkins the guard carries cites the source it was read
    # from, so the check is auditable and not a second opinion of this
    # product about the other one. The guard does not run the product to ask
    # it what it supports: it reads the tree, and it starts nothing.
    plan_stage1_guards+=("the table of equivalences with Jenkins|scripts/check-jenkins-surface.py|jenkins-surface.out|stage 1: the Jenkins-surface guard")

    # --- The releases the compatibility gate compares against ----------------
    # The external-consumer gate of the publication compares the candidate
    # against PUBLISHED releases, and which release fills each of the three
    # roles is a rule of its own: the baseline is a published SDK of the same
    # LINE, the older side is a published SDK of an OLDER LINE, and the
    # previous side is the last release published before them.
    #
    # The rule used to compare TRAINS there, and the two are the same thing
    # only while every release opens a new minor. The first patch train broke
    # it, and the break was invisible until a release was refused by it: the
    # gate measured a plugin the candidate admits and called it a refusal that
    # never happened. Measured 2026-11-08 against v0.94.1-rc1.
    #
    # The guard runs the gate's own selection against a FIXED published
    # history, so the authority stays the gate that publishes and the guard
    # never reaches the network.
    plan_stage1_guards+=("the releases the compatibility gate compares against|scripts/check-compat-comparison-selection.py|compat-selection.out|stage 1: the compatibility comparison selection guard")

    # --- The book adopts the shared seal corpus ------------------------------
    # The meaning of the seal and of a reused verdict is fixed once, in
    # the corpus of the home workspace, and this book is one of its
    # readers. The pin beside the guard names the corpus revision and
    # the digest of every vector consumed; the guard translates each
    # vector to this book's form and compares the disposition. A tree
    # cloned without the home workspace holds no corpus to adopt
    # against, and says NOT_RUN instead of a green it did not measure:
    # the book still measures every run, only the adoption is unchecked.
    plan_seal_adoption=0
    seal_corpus_dir="${PIPELINEK_SEAL_CORPUS:-}"
    if [[ -z "$seal_corpus_dir" ]]; then
        seal_ancestor="$repo_root"
        for _ in 1 2 3 4 5; do
            if [[ -f "$seal_ancestor/../pipelinek-home/corpus/seal/manifest.json" ]]; then
                seal_corpus_dir="$seal_ancestor/../pipelinek-home/corpus/seal"
                break
            fi
            seal_ancestor="$(dirname "$seal_ancestor")"
        done
    fi
    if [[ -n "$seal_corpus_dir" && -f "$seal_corpus_dir/manifest.json" ]]; then
        export PIPELINEK_SEAL_CORPUS="$seal_corpus_dir"
        plan_seal_adoption=1
        plan_stage1_guards+=("the seal corpus the book adopts|scripts/check-seal-adoption.py|seal-adoption.out|stage 1: the seal corpus adoption guard")
    fi

    # --- The selection by diff fails closed ----------------------------------
    # `--by-diff` lets a diff of documents, declared contract files or the
    # version line pay less than the whole gate. The law compares the classifier
    # with an oracle that enumerates every tracked path, and shows through real
    # git diffs that anything else pays the complete gate. Its mutants are paid
    # by stage 5.
    plan_stage1_guards+=("the selection by diff fails closed|scripts/test_classify_diff.py|selection-by-diff.out|stage 1: the selection-by-diff law")

    # --- The census of the JUnit reports counts in one process -----------------
    # The reader walks a lane's results directory itself and prints the
    # verdict, so a report is never priced by a process of its own and never
    # cut in two by the shell. The law holds the control cases apart: a lane
    # that wrote nothing, a lane whose reports declare nothing executed, a
    # report that declares no counter, a report that cannot be read, and a
    # report whose name holds a space or a character outside ASCII.
    plan_stage1_guards+=("the census of the JUnit reports|scripts/test_read_junit_reports.py|junit-census.out|stage 1: the JUnit census law")

    # --- The verdict refuses the tests the reports declare failed ----------
    # A build that succeeds over reports declaring failures is not a green.
    plan_stage1_guards+=("the verdict refuses failed tests|scripts/test_verify_verdict.py|verdict.out|stage 1: the verdict failed-tests law")

    # --- The plan the executor applies is the plan the list prints ----------
    # The gate resolves what will run before anything runs, and the executor
    # below applies that one resolution. The law runs the real script over a
    # synthetic tree whose guards and build tool only record that they ran,
    # and holds the executed selection and the process count against the
    # printed plan: every option, every change by diff, and every unknown
    # the invocation can name.
    plan_stage1_guards+=("the plan and its executor agree|scripts/test_verify_plan.py|plan.out|stage 1: the plan and executor law")

    # --- A failing suite of the worked-out example keeps its reports ---------
    # Each test stage runs under an interpreter that exits on the first error,
    # so the stage captures the build status, copies whatever reports the
    # attempt produced, and only then propagates the failure. The law runs
    # the declared fragments with a substituted build tool and holds the
    # shapes apart: a failure with a report, a failure with none, a copy that
    # cannot be made, and a suite the machine cannot run at all.
    plan_stage1_guards+=("a failing suite of the worked-out example keeps its reports|scripts/test_petclinic_example.py|petclinic-example.out|stage 1: the worked-out example reports law")

    # --- The installer refuses a cleartext base and keeps the token out of argv ---
    # The base URL is decided on its scheme before the scheme is stripped for
    # host parsing: https for a remote host, cleartext http only for a
    # loopback host with PIPELINEK_ALLOW_INSECURE_HTTP=1 printed as a warning.
    # The GitHub token reaches curl as stdin configuration (--config -), never
    # as an -H argument, so /proc/*/cmdline and xtrace never carry it. The law
    # runs the real installer against a curl stub that records argv and stdin
    # and against a loopback server for the happy path, and proves its oracle
    # sees a mutant that puts the token back in argv.
    plan_stage1_guards+=("the installer refuses a cleartext base and keeps the token out of argv|scripts/test_install_pipelinek.py|installer.out|stage 1: the installer credential law")
}

# --- The plan of this run -----------------------------------------------------
#
# The plan is resolved once, here, and nothing below decides again what runs:
# the executor applies these arrays, and `--list` prints them and exits. The
# resolution reads the options and the tree and spawns no process of the gate:
# which stages run, which modules each lane asks for, and whether the
# selection by diff narrows the run are all settled before the machine lock
# is taken. A reader can therefore check the decision a run will execute
# without executing any of it, and a printed plan that names a stage the
# executor would skip -- or the reverse -- cannot happen: there is one
# resolution and two readers of it.
plan_stage_upto="$want_stage_upto"
if [[ "$by_diff_reduced" == 1 ]]; then
    plan_stage_upto=1
fi
if [[ -n "$module_filter" || ${#test_filters[@]} -gt 0 || "$want_stage_upto" -lt 5 || "$by_diff_reduced" == 1 ]]; then
    gate_is_subset=1
fi

plan_stage2_tasks=(detektMain detektTest detektIntegrationTest apiCheck :pipeline-application:installDist)

discover_modules
plan_unit_tasks=()
for m in "${modules_with_unit_tests[@]}"; do
    module_selected "$(gradle_path_of "$m")" || continue
    plan_unit_tasks+=("$(gradle_path_of "$m"):test")
done
plan_integration_tasks=()
for m in "${modules_with_integration_tests[@]}"; do
    module_selected "$(gradle_path_of "$m")" || continue
    plan_integration_tasks+=("$(gradle_path_of "$m"):integrationTest")
done
plan_mutant_tasks=()
for m in "${modules_with_mutants[@]}"; do
    module_selected "$(gradle_path_of "$m")" || continue
    plan_mutant_tasks+=("$(gradle_path_of "$m"):pitest")
done

# The mutants of the selection by diff are not a module: a module filter asks
# for a module, and those files are not one, so the filter leaves them out.
plan_diff_mutants=0
if [[ -z "$module_filter" ]]; then
    plan_diff_mutants=1
fi

plan_stage1_guards=()
collect_stage1_guards

# The processes the plan spawns to measure: every stage 1 check, one Gradle
# invocation per lane that holds a task, the reference review beside the
# build, and the mutants of the selection by diff when the plan keeps them.
# The census readers that count the reports a lane wrote are not processes
# of the plan: they measure, they do not decide.
plan_processes=0
if [[ "$plan_stage_upto" -ge 1 ]]; then
    plan_processes=$((plan_processes + ${#plan_stage1_guards[@]}))
fi
if [[ "$by_diff_reduced" == 1 ]]; then
    if [[ ${#by_diff_runs[@]} -gt 0 ]]; then
        plan_processes=$((plan_processes + 1))
    fi
else
    if [[ "$plan_stage_upto" -ge 2 ]]; then
        plan_processes=$((plan_processes + 2))
    fi
    if [[ "$plan_stage_upto" -ge 3 && ${#plan_unit_tasks[@]} -gt 0 ]]; then
        plan_processes=$((plan_processes + 1))
    fi
    if [[ "$plan_stage_upto" -ge 4 && ${#plan_integration_tasks[@]} -gt 0 ]]; then
        plan_processes=$((plan_processes + 1))
    fi
    if [[ "$plan_stage_upto" -ge 5 ]]; then
        if [[ "$plan_diff_mutants" == 1 ]]; then
            plan_processes=$((plan_processes + 1))
        fi
        if [[ ${#plan_mutant_tasks[@]} -gt 0 ]]; then
            plan_processes=$((plan_processes + 1))
        fi
    fi
fi

# `--list` answers what the gate WOULD run and runs nothing: the same plan
# the executor applies below, printed before the first stage so the answer
# costs no build and no test run.
if [[ "$list_only" == 1 ]]; then
    printf 'the gate would run, in this order:\n'
    printf '  1. the checks that read only the tree (%d checks)\n' "${#plan_stage1_guards[@]}"
    if [[ "$by_diff_reduced" == 1 ]]; then
        printf 'by-diff: instead of stages 2 to 5 this diff would pay stage 1 and:\n'
        printf '    %s\n' "${by_diff_runs[@]}"
    else
        if [[ "$plan_stage_upto" -ge 2 ]]; then
            printf '  2. the build, the static analysis, the API check and the published reference\n'
        fi
        if [[ "$plan_stage_upto" -ge 3 ]]; then
            printf '  3. the unit tests of %d module(s)\n' "${#plan_unit_tasks[@]}"
        fi
        if [[ "$plan_stage_upto" -ge 4 ]]; then
            printf '  4. the integration tests of %d module(s)\n' "${#plan_integration_tasks[@]}"
        fi
        if [[ "$plan_stage_upto" -ge 5 ]]; then
            printf '  5. the mutants of %d module(s)\n' "${#plan_mutant_tasks[@]}"
        fi
        if [[ "$gate_is_subset" == 1 ]]; then
            printf 'filters in effect: module=%s test=%s stage=%s\n' \
                "${module_filter:-none}" "${test_filters[*]:-none}" "$plan_stage_upto"
        fi
    fi
    printf 'planned processes: %d\n' "$plan_processes"
    exit 0
fi

# --- The machine lock -----------------------------------------------------
#
# A whole gate holds the machine's lock, through this script's own lock
# tool and the same lock file the other repository's gate uses, so an SDK
# gate and a gate of that repository never measure the same busy machine
# at once. Taking it is a re-entry: this block runs only in the first
# process, hands the lock tool the invocation exactly as it was given,
# and the re-entered run — marked by the environment — carries on from
# here without taking it again. The seconds the re-entered run waited
# arrive in the file the lock tool was handed and are read back into the
# receipt. A tree without the lock tool runs unlocked and says so: the
# tool is part of this tree, and its absence is a defect of the tree,
# not a reason to refuse a verdict the tree can still earn.
if [[ "${PIPELINEK_GATE_LOCKED:-0}" != "1" ]]; then
    if [[ -x "$repo_root/scripts/gate-lock.sh" ]]; then
        gate_lock_wait_file="$(mktemp "${TMPDIR:-/tmp}/pipelinek-gate-lockwait.XXXXXX")" || exit 1
        export PIPELINEK_GATE_LOCKED=1
        export GATE_LOCK_WAIT_FILE="$gate_lock_wait_file"
        exec "$repo_root/scripts/gate-lock.sh" -- /bin/bash "$repo_root/scripts/verify-all.sh" "${gate_invocation_args[@]}"
    fi
    printf 'verify-all: scripts/gate-lock.sh is missing; running without the machine lock\n' >&2
fi
if [[ -n "${GATE_LOCK_WAIT_FILE:-}" ]]; then
    gate_lock_wait_s="$(cat "$GATE_LOCK_WAIT_FILE" 2>/dev/null || printf '0')"
    rm -f "$GATE_LOCK_WAIT_FILE"
    unset GATE_LOCK_WAIT_FILE
fi

# The log directory of this run. It lives under the state's own directory so
# two runs on the same machine cannot collide, and it is deleted when the run
# ends.
run_dir="$(mktemp -d "${XDG_STATE_HOME:-$HOME/.local/state}/pipelinek/gate.XXXXXX" 2>/dev/null || true)"
if [[ -z "$run_dir" ]]; then
    run_dir="$(mktemp -d "${TMPDIR:-/tmp}/pipelinek-gate.XXXXXX")" || exit 1
fi
log_dir="$run_dir/logs"
mkdir -p "$log_dir"

cleanup_run_dir() {
    [[ -n "${run_dir:-}" && -d "$run_dir" ]] && rm -rf "$run_dir"
}
trap cleanup_run_dir EXIT

# --- The book of executed PASS verdicts -------------------------------------
#
# The book is consulted here and nowhere else: after `--list` has had
# its chance to answer without running anything, and after the machine
# lock above has been taken, so a reused answer is earned under the
# same lock an executed one would be, and the wait for it is already
# measured. A run that measures less than the whole gate — a subset, a
# reduced by-diff run, a run without its census — is never answered
# from the book and never enters it: its verdict is about less than
# the gate, and the book holds verdicts about the gate.
#
# Storing is the mirror of reading: only the executed PASS of the
# complete gate calls the store, from the verdict that prints it. The
# store itself refuses every other verdict, so a caller that asked
# wrong still cannot put a failure in the book of greens.

store_gate_book_pass() {
    [[ "$gate_book_eligible" == 1 ]] || return 0
    [[ -x "$repo_root/scripts/gate-book.sh" ]] || return 0
    local receipt_name="none"
    if [[ -n "$gate_receipt_last" ]]; then
        receipt_name="$(basename "$gate_receipt_last")"
    fi
    if "$repo_root/scripts/gate-book.sh" store \
        "$gate_book_dir" "$gate_book_repo_id" "$gate_book_key" \
        "$gate_book_tree" "$gate_book_base" "$gate_book_seal" "$gate_book_env" \
        "$gate_head_sha" "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$receipt_name" PASS \
        "$(reference_field)" "$(tests_field)" "$(integration_field)" \
        "$(mutants_field)" "$(stages_field)"; then
        printf 'gate book: this executed PASS entered the book (key %s) — a rerun over this content answers from it in seconds.\n' "$gate_book_key"
    else
        printf 'verify-all: the executed PASS could not be written to the book (%s); the verdict of this run stands and the next one measures again.\n' "$gate_book_dir" >&2
    fi
}

gate_book_base_ref="${PIPELINEK_GATE_BASE_REF:-origin/main}"
if [[ -n "$by_diff_base" ]]; then
    gate_book_base_ref="$by_diff_base"
fi

if [[ "${PIPELINEK_GATE_BOOK:-}" == "off" ]]; then
    printf 'verify-all: the gate book is off for this run (PIPELINEK_GATE_BOOK=off); measuring.\n'
elif [[ "$gate_is_subset" == 1 || "$by_diff_reduced" == 1 || "$skip_budget" == 1 ]]; then
    printf 'verify-all: this run measures less than the whole gate; the book is not consulted.\n'
elif [[ ! -x "$repo_root/scripts/gate-book.sh" ]]; then
    printf 'verify-all: scripts/gate-book.sh is missing; running without the book.\n' >&2
elif [[ "${PIPELINEK_GATE_LOCKED:-0}" != "1" ]]; then
    printf 'verify-all: the machine lock is not held by this run; the book is not consulted.\n' >&2
else
    # A refusal is an answer too: the plan prints its reason and exits
    # non-zero, and discarding its output on that exit would lose the
    # reason the book was not consulted.
    gate_book_plan_out="$("$repo_root/scripts/gate-book.sh" plan "$repo_root" "$gate_book_base_ref" 2>/dev/null)"
    gate_book_key="$(printf '%s\n' "$gate_book_plan_out" | sed -n 's/^key=//p' | head -1)"
    if [[ -z "$gate_book_key" ]]; then
        gate_book_reason="$(printf '%s\n' "$gate_book_plan_out" | sed -n 's/^reason=//p' | head -1)"
        printf 'verify-all: the gate book was not consulted: %s; measuring.\n' "${gate_book_reason:-the plan gave no key}"
    else
        gate_book_repo_id="$(printf '%s\n' "$gate_book_plan_out" | sed -n 's/^repo_id=//p' | head -1)"
        gate_book_tree="$(printf '%s\n' "$gate_book_plan_out" | sed -n 's/^tree=//p' | head -1)"
        gate_book_base="$(printf '%s\n' "$gate_book_plan_out" | sed -n 's/^base=//p' | head -1)"
        gate_book_seal="$(printf '%s\n' "$gate_book_plan_out" | sed -n 's/^seal=//p' | head -1)"
        gate_book_env="$(printf '%s\n' "$gate_book_plan_out" | sed -n 's/^env=//p' | head -1)"
        gate_book_dir="$("$repo_root/scripts/gate-book.sh" dir)"
        gate_book_eligible=1
        gate_book_entry="$("$repo_root/scripts/gate-book.sh" read \
            "$gate_book_dir" "$gate_book_repo_id" "$gate_book_key" \
            "$gate_book_tree" "$gate_book_base" "$gate_book_seal" "$gate_book_env" 2>/dev/null)" || gate_book_entry=""
        if [[ -n "$gate_book_entry" ]]; then
            gate_reused_commit="$(sed -n 's/^commit=//p' "$gate_book_entry" | head -1)"
            gate_reused_measured_at="$(sed -n 's/^measured_at=//p' "$gate_book_entry" | head -1)"
            gate_reused_receipt="$(sed -n 's/^receipt=//p' "$gate_book_entry" | head -1)"
            gate_reused_steps=()
            while IFS= read -r gate_reused_step; do
                gate_reused_steps+=("${gate_reused_step#step=}")
            done < <(grep '^step=' "$gate_book_entry" 2>/dev/null || true)
            gate_reused_stages="${gate_reused_steps[4]:-stages=NOT_RUN}"
            printf '\nREUSED %s origin_commit=%s measured_at=%s book_key=%s origin_receipt=%s lock_wait_s=%s %s %s %s %s %s\n' \
                "$(identity_fields)" "$gate_reused_commit" "$gate_reused_measured_at" \
                "$gate_book_key" "$gate_reused_receipt" "$gate_lock_wait_s" \
                "${gate_reused_steps[0]:-reference=NOT_RUN}" "${gate_reused_steps[1]:-tests=NOT_RUN}" \
                "${gate_reused_steps[2]:-integration=NOT_RUN}" "${gate_reused_steps[3]:-mutants=NOT_RUN}" \
                "$gate_reused_stages"
            printf 'verify-all: REUSED — this content was measured by an earlier executed run; the tree, the merge base, the seal of the gate and the ambient JVM agree, the machine lock was held, and Gradle was not invoked. The stage clock below is that run'\''s, cited in the receipt.\n'
            write_gate_receipt "REUSED"
            exit 0
        fi
        printf 'verify-all: the book holds no executed PASS for this content (key %s); measuring.\n' "$gate_book_key"
    fi
fi

# --- Stage 1: the checks that read only the tree --------------------------------
#
# The stage runs the checks that read ONLY the tree, and only then the Gradle
# invocation that builds the product and analyses it. The order is the point,
# and it is the reason this stage exists at all.
#
# The checks cost seconds between them and the work that RUNS the product
# costs minutes. A tree that breaks one of the cheap rules used to be told so
# only after all of that had been paid for -- the same defect, found minutes
# later, in a run that had already spent its time. A guard that reports late is
# a guard nobody waits for.

stage1_started_ms="$(now_ms)"

if want_stage 1; then
    stage1_ran=1
    log "stage 1/5  the checks that read only the tree"

    # --- The checks of this stage, and the order their verdicts are read in ---
    #
    # The plan resolved the checks above; this stage runs them all before the
    # build starts, so a tree that breaks a cheap rule is told so in seconds
    # instead of after the minutes the build and the tests cost. Every check
    # reads the tree and writes its own output, and no one of them reads what
    # another one wrote.
    #
    # They ran one after another, and the stage paid the SUM of them: the ten
    # of them together take more than twice what the slowest one takes, and
    # every one of those seconds is a second the stage spends waiting for a
    # check that has nothing to do with the one that is running. The stage
    # publishes its own seconds, so that waiting is visible: it is the
    # distance between the sum and the slowest.
    #
    # They run together now, and their verdicts are read afterwards, in the
    # order of the plan's table. That order is the contract: the first red
    # check in the table is still the check the run names, the output still
    # prints in the order it always printed, and a red run still says which
    # check was red. Only the waiting changed.
    stage1_guards=("${plan_stage1_guards[@]}")

    if [[ "$skip_budget" == 1 ]]; then
        log "stage 1/5  LOC census SKIPPED by --no-budget"
    fi

    if [[ "$plan_seal_adoption" != "1" ]]; then
        log "stage 1/5  seal corpus adoption NOT_RUN (no corpus found; the book still measures)"
    fi

    # The checks run together, and every one of them is waited for before any
    # verdict is read, so a run that stops leaves no check running behind it.
    stage1_guard_titles=()
    stage1_guard_logs=()
    stage1_guard_reasons=()
    stage1_guard_pids=()
    for stage1_record in "${stage1_guards[@]}"; do
        stage1_title="${stage1_record%%|*}"
        stage1_record="${stage1_record#*|}"
        stage1_script="${stage1_record%%|*}"
        stage1_record="${stage1_record#*|}"
        stage1_logfile="${stage1_record%%|*}"
        stage1_reason="${stage1_record#*|}"

        python3 "$stage1_script" > "$log_dir/$stage1_logfile" 2>&1 &
        stage1_guard_titles+=("$stage1_title")
        stage1_guard_logs+=("$stage1_logfile")
        stage1_guard_reasons+=("$stage1_reason")
        stage1_guard_pids+=("$!")
    done

    stage1_guard_status=()
    for stage1_pid in "${stage1_guard_pids[@]}"; do
        stage1_status=0
        wait "$stage1_pid" || stage1_status=$?
        stage1_guard_status+=("$stage1_status")
    done

    # The verdicts are read in the order of the table, so the run names the
    # first check that is red and prints what every check said.
    for stage1_index in "${!stage1_guard_titles[@]}"; do
        if [[ "${stage1_guard_status[$stage1_index]}" != "0" ]]; then
            cat "$log_dir/${stage1_guard_logs[$stage1_index]}" >&2
            fail "${stage1_guard_reasons[$stage1_index]}"
        fi
        if [[ -n "${stage1_guard_titles[$stage1_index]}" ]]; then
            log "stage 1/5  ${stage1_guard_titles[$stage1_index]}"
        fi
        cat "$log_dir/${stage1_guard_logs[$stage1_index]}"
    done

    # --- Only src/main, src/test and src/integrationTest may hold Kotlin -------
    # AGENTS.md section 2 allows the unit lane and the integration lane and
    # forbids the rest. A bespoke lane named anything else is exactly that
    # rest: it is either dead code or a lane no gate enumerates, and an
    # earlier census looked only for `src/test`, so a seven-file
    # `src/pluginContractTest` source set sat in the tree for a whole cycle
    # with no gate noticing and no task compiling it. Enumerating only the
    # permitted names would repeat the blindness; so the forbidden names are
    # searched for by name instead.
    stray_lanes=()
    while IFS= read -r stray; do
        stray_lanes+=("$stray")
    done < <(find pipelinek -path '*/src/*' -name '*.kt' -not -path '*/build/*' \
             -not -path 'pipelinek/buildSrc/*' -not -path 'examples/*' \
             -not -path '*/src/main/*' -not -path '*/src/test/*' \
             -not -path '*/src/integrationTest/*' \
         | LC_ALL=C sort)
    if [[ ${#stray_lanes[@]} -gt 0 ]]; then
        printf '    a Kotlin source set exists outside src/test and src/integrationTest,\n' >&2
        printf '    which AGENTS.md section 2 forbids: it is either dead code or a\n' >&2
        printf '    lane no gate enumerates.\n' >&2
        printf '  %s\n' "${stray_lanes[@]}" >&2
        fail "stage 1: forbidden Kotlin source set"
    fi
    log "stage 1/5  forbidden Kotlin source sets"
fi

stage1_wall_ms=$(( $(now_ms) - stage1_started_ms ))

# --- Stage 2: the build, its static analysis, its API check and the reference ---
#
# ONE Gradle invocation, so the distribution is assembled exactly once and the
# static analysis and the API compatibility check see the same compiled bytes
# the tests will exercise.
#
# `detektTest` sits beside `detektMain` because they are the same analysis
# over two source sets, and it has to NAME them: detekt 2.x does not attach
# itself to `check`, and the bare `detekt` task carries no default source set,
# so it analyses zero files and reports success. The same reasoning applies to
# `detektIntegrationTest` for the integration lane.
#
# `apiCheck` is the public-API compatibility check, and it is wired into each
# published module's own `check`, so it is named here to run in the same
# invocation as the rest of the build.
#
# The review of the published reference comes AFTER that invocation, in a
# second one, and the reason is the measurement: the reference has to be
# generated again for this tree, and the generation has to be forced, because
# a generation the build holds emits no warning at all. Sharing the
# invocation would put the review's warnings in the build's log, where the
# count of them is one more number among many, and the cost of the review
# would be a difference between two runs instead of a number this run
# measured.

stage2_started_ms="$(now_ms)"

if want_stage 2; then
    stage2_ran=1
    log "stage 2/5  the build, the static analysis and the API check"

    gradle_tasks=("${plan_stage2_tasks[@]}")

    if ! ./pipelinek/gradlew -p pipelinek "${gradle_tasks[@]}" \
        > "$log_dir/stage2.log" 2>&1; then
        tail -40 "$log_dir/stage2.log" >&2
        fail "stage 2 (the tail of the stage log is above)"
    fi
    log "stage 2/5  the build, the static analysis and the API check"

    # --- The published reference: does every link resolve? --------------------
    # A published contract is read through its reference, and a link in that
    # reference which names a symbol the reader cannot open is a promise the
    # artifact does not keep. The generator emits a warning for each of those
    # links, and this check counts them and fails when there is one.
    #
    # The reference is the ONLY document a third party reads to learn the API,
    # so a broken link in it is a broken link in the product's own words. It
    # is here, in the gate that already reads the tree, and not in a review
    # somebody has to remember to run.
    if python3 scripts/check-published-reference.py > "$log_dir/reference.out" 2>&1; then
        reference_ran=1
        reference_summary="$(grep -m1 '^reference=' "$log_dir/reference.out" || true)"
        log "stage 2/5  the published reference"
        cat "$log_dir/reference.out"
    else
        reference_ran=1
        reference_summary="$(grep -m1 '^reference=' "$log_dir/reference.out" || true)"
        cat "$log_dir/reference.out" >&2
        fail "stage 2: the published reference"
    fi
fi

stage2_wall_ms=$(( $(now_ms) - stage2_started_ms ))

# --- The census of the JUnit XML reports ----------------------------------------
#
# Gradle's exit status is not the result. A Test task can report success with
# its classes skipped or absent, so the executed/failed/skipped counts are
# read from the JUnit XML that the task wrote.
#
# The census is scoped to the modules just asked for, deliberately. A global
# `find pipelinek -path '*/build/test-results/*'` also collects the XML that a
# suite deleted left behind, and a count whose set cannot be attributed to a
# requested task is not a measurement.
#
# The XML is written where the lane says it goes, so the unit reports and the
# integration reports cannot be counted as one another.
#
# The census does NOT force the lane to re-run. A Test task whose inputs have
# not changed is UP TO DATE, and the report it leaves behind is the report of
# that same run over those same inputs: re-running it would spend the
# delivery's time and would measure nothing new. What the census does instead
# is SAY which reports this run wrote and which it read from disk, so a reader
# knows what was measured now and what was inherited.
#
# A report whose test class no longer exists cannot be counted: any change to
# the sources changes the task's inputs, the task re-runs, and the task clears
# its own results directory before it writes.
#
# The counters are read by GRAMMAR, not by shape. The reader parses the report
# and looks at its root element, so a report whose root sits anywhere in the
# file is read the same way as one whose root opens it. A report that declares
# no counter is REFUSED, because a counter that is absent declares nothing and
# a zero is a claim about the run: reading the absence as a zero would publish
# a run that nobody declared.
#
# The census answers with a VERDICT, and the verdict names which of the
# shapes it found:
#
#   OK <reports> <declared> <executed> <failed> <skipped> <rewritten> <unknown> <module>
#   NO_REPORT    the lane wrote no report at all
#   NO_COUNTERS  a report declares no counter, so the run cannot be counted
#   UNREADABLE   a report is there and cannot be read
#   NOTHING_RAN  the reports are there and declare no executed test
#
# All but the first are refusals, and they are refusals of the MEASURE, not
# of the presence of files: a green over nothing has several shapes and all
# of them are refused here. A report that cannot be read is not a report
# that is missing, and a counter that is absent is not a zero: each shape
# names the file and the reason on the error stream of the run.
#
# The census is counted in ONE process. The reader walks the results
# directory itself, reads the moment of every report where it lies and
# parses it there, so no process is started per report and no path is
# printed and split back into fields by the shell: a report whose name
# holds a space is counted whole, with the counters it declares. The reader
# is asked over every report there is: a report it refuses is a report
# whose counters cannot be measured, and the census does not measure the
# rest of them and call that a count.
census_reports() {
    local module="$1" lane="$2" results_dir="$3" since="$4"
    local verdict
    verdict="$(python3 scripts/read-junit-reports.py --census "$results_dir" "$since" "$module")" || {
        [[ -n "$verdict" ]] || verdict="UNREADABLE $module"
        printf '%s\n' "$verdict"
        return 1
    }
    printf '%s\n' "$verdict"
}

# Whether a filtered lane log explicitly accredits an empty selection for the
# given Gradle task path (for example `:module:test`). An absent report is
# allowed only when the filtered run itself recorded zero matched tests for
# that exact task; NOTHING_RAN is never treated as an empty selection.
task_empty_selection_accredited() {
    local task_path="$1" stage_log="$2"
    [[ -f "$stage_log" ]] && grep -Fxq "PIPELINEK_EMPTY_SELECTION $task_path" "$stage_log"
}

# The rows of a lane that did not measure, named by the class and the name the
# report gives them.
#
# The reader is asked only when the census counted a row that did not measure,
# so a run that measured everything pays nothing for the naming. A run whose
# reports cannot be read names nothing and says so: the law is armed on the
# COUNT the census read, and the naming is what makes the count actionable.
name_unmeasured_rows() {
    local results_dir="$1"
    local paths=()
    local xml
    while IFS= read -r xml; do
        [[ -n "$xml" ]] || continue
        paths+=("$xml")
    done < <(find "$results_dir" -name 'TEST-*.xml' 2>/dev/null | LC_ALL=C sort)
    if [[ ${#paths[@]} -eq 0 ]]; then
        return 0
    fi
    python3 scripts/list-skipped-rows.py "${paths[@]}"
}

# --- The instrument of a FILTERED run --------------------------------------------
#
# A filter that matches nothing is not a defect of the tree: it is a fact
# about the filter. Gradle's own Test task refuses that fact — "No tests
# found for given includes" — and that refusal would turn the local cycle
# into a red run for every module that does not hold the named test, which
# is most of them.
#
# The gate writes the ONE script that says otherwise and hands it to Gradle,
# so the module that holds no matching test contributes NOTHING instead of
# failing the run. Each task that executes with zero matched tests prints an
# explicit accreditation line so the gate can tell a proven empty selection
# apart from a missing report. A task with no JUnit XML on disk is not reused
# as UP-TO-DATE so the current run emits its own accreditation line.
# The guarantee that a lane which ran nothing is a failure stays in the gate:
# NOTHING_RAN is always refused, and a filtered run that ran nothing at all is
# refused with the reason.
filter_init_script=""
if [[ ${#test_filters[@]} -gt 0 ]]; then
    filter_init_script="$log_dir/filter.init.gradle"
    cat > "$filter_init_script" <<'GRADLE'
import org.gradle.api.tasks.testing.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

gradle.allprojects { project ->
    project.tasks.withType(Test).configureEach { test ->
        test.filter.failOnNoMatchingTests = false
        def sawSuite = new AtomicBoolean(false)
        def sawTests = new AtomicLong(0L)
        def taskPath = test.path
        test.outputs.upToDateWhen {
            def out = test.reports.junitXml.outputLocation.asFile.orNull
            out != null && out.isDirectory() && out.listFiles()?.any { it.name.startsWith("TEST-") && it.name.endsWith(".xml") }
        }
        test.afterSuite { desc, result ->
            if (desc.parent == null) {
                sawSuite.set(true)
                sawTests.set(result.testCount)
            }
        }
        test.doLast {
            if (!sawSuite.get() || sawTests.get() == 0L) {
                println("PIPELINEK_EMPTY_SELECTION ${taskPath}")
            }
        }
    }
}
GRADLE
fi

# --- Stage 3: the permanent unit tests ------------------------------------------
#
# Every module runs its own :test. A module with no test source has nothing to
# prove, and Gradle reports a Test task over an empty source set as GREEN, so
# the modules that are actually asked are enumerated from the filesystem
# instead of assumed.

stage3_started_ms="$(now_ms)"
stage3_started_ns="$(now_ns)"
silent_modules=()
undeclared_modules=()
unreadable_modules=()
empty_modules=()
selected_out_unit_modules=()
unmeasured_unit_modules=()

if want_stage 3; then
    stage3_ran=1
    log "stage 3/5  the permanent unit tests"

    unit_tasks=("${plan_unit_tasks[@]}")

    if [[ ${#unit_tasks[@]} -eq 0 ]]; then
        if [[ ${#modules_with_unit_tests[@]} -eq 0 ]]; then
            echo "    no module has a unit test yet; nothing to run (NOT_RUN, not PASS)"
        else
            echo "    the module filter selected no module with a unit test" >&2
            fail "stage 3: the module filter selected nothing"
        fi
    else
        unit_tests_ran=1
        # The lane is NOT forced to re-run. Gradle already knows which test
        # tasks have to run because their inputs changed, and forcing the rest
        # would spend the delivery's time to measure what it already knows.
        # The census says which reports this run wrote and which it read.
        # The gate calls no row that starts the product: the property is how it
        # says so, and the build excludes the rows that carry the tag. The rows
        # are declared in `scripts/check-product-boot-layer.py`, and they are
        # run on demand by whoever asks for them without the property.
        if [[ ${#test_filters[@]} -gt 0 ]]; then
            gradle_args=("-Ppipelinek.excludeBootChecks" "-I" "$filter_init_script")
            for t in "${unit_tasks[@]}"; do
                gradle_args+=("$t")
                for p in "${test_filters[@]}"; do gradle_args+=(--tests "$p"); done
            done
        else
            gradle_args=("-Ppipelinek.excludeBootChecks" "${unit_tasks[@]}")
        fi

        if ! ./pipelinek/gradlew -p pipelinek "${gradle_args[@]}" \
            > "$log_dir/stage3.log" 2>&1; then
            tail -40 "$log_dir/stage3.log" >&2
            fail "stage 3 (the tail of the stage log is above)"
        fi

        for m in "${modules_with_unit_tests[@]}"; do
            module_selected "$(gradle_path_of "$m")" || continue
            census_verdict="$(census_reports "$m" unit "$m/build/test-results/test" "$stage3_started_ns")" || {
                # A filter that matches no test in this module leaves NO report
                # behind, and absence is allowed ONLY when the filtered run
                # explicitly accredited that exact task as an empty selection.
                # NOTHING_RAN means reports exist and executed no test, which
                # is never an empty selection and is always refused below.
                if [[ ${#test_filters[@]} -gt 0 && "$census_verdict" == NO_REPORT* ]] \
                    && task_empty_selection_accredited "$(gradle_path_of "$m"):test" "$log_dir/stage3.log"; then
                    selected_out_unit_modules+=("$m")
                    continue
                fi
                case "$census_verdict" in
                    NO_COUNTERS*) undeclared_modules+=("$m") ;;
                    UNREADABLE*) unreadable_modules+=("$m") ;;
                    NOTHING_RAN*) empty_modules+=("$m") ;;
                    *) silent_modules+=("$m") ;;
                esac
                continue
            }
            read -r _ reports declared executed failed skipped rewritten unknown _ <<< "$census_verdict"
            unit_reports=$((unit_reports + reports))
            unit_declared=$((unit_declared + declared))
            unit_executed=$((unit_executed + executed))
            unit_failed=$((unit_failed + failed))
            unit_skipped=$((unit_skipped + skipped))
            unit_rewritten=$((unit_rewritten + rewritten))
            unit_unknown=$((unit_unknown + unknown))
            unit_read=$((unit_read + reports - rewritten - unknown))
            if [[ "$skipped" -gt 0 ]]; then
                unmeasured_unit_modules+=("$m")
            fi
        done

        if [[ ${#silent_modules[@]} -gt 0 ]]; then
            printf '    a module with a unit test source produced no JUnit XML, so the\n' >&2
            printf '    tests in it did NOT run. Gradle reports SUCCESS over an empty\n' >&2
            printf '    result set, and a green over nothing is not a green.\n' >&2
            printf '  %s\n' "${silent_modules[@]}" >&2
            fail "stage 3: a module with tests executed none of them"
        fi

        if [[ ${#undeclared_modules[@]} -gt 0 ]]; then
            printf '    a module with a unit test source produced a JUnit report that\n' >&2
            printf '    declares no counter, so the run it describes cannot be counted.\n' >&2
            printf '    A counter that is absent is not a zero, and the reader named the\n' >&2
            printf '    file and the attribute above.\n' >&2
            printf '  %s\n' "${undeclared_modules[@]}" >&2
            fail "stage 3: a JUnit report does not declare its counters"
        fi

        if [[ ${#unreadable_modules[@]} -gt 0 ]]; then
            printf '    a module with a unit test source produced a JUnit report that\n' >&2
            printf '    is present and cannot be read, so the run it describes cannot\n' >&2
            printf '    be counted. An unreadable report is not a missing one, and\n' >&2
            printf '    the reader named the file and the reason above.\n' >&2
            printf '  %s\n' "${unreadable_modules[@]}" >&2
            fail "stage 3: a JUnit report cannot be read"
        fi

        # The other half of the same green: the reports are there and they
        # declare no executed test. The guard is armed on the MEASURED count,
        # because a report that exists is not evidence that a test ran.
        if [[ ${#empty_modules[@]} -gt 0 ]]; then
            printf '    a module with a unit test source produced JUnit XML that declares\n' >&2
            printf '    no executed test, so the tests in it did NOT run. A report that\n' >&2
            printf '    exists is not evidence that a test ran.\n' >&2
            printf '  %s\n' "${empty_modules[@]}" >&2
            fail "stage 3: a module with tests executed none of them"
        fi

        log "stage 3/5  the permanent unit tests"
        printf '    %d reports, %d declared, %d executed, %d failed, %d skipped, %d rewritten, %d read, %d unknown\n' \
            "$unit_reports" "$unit_declared" "$unit_executed" "$unit_failed" "$unit_skipped" \
            "$unit_rewritten" "$unit_read" "$unit_unknown"
        if [[ ${#selected_out_unit_modules[@]} -gt 0 ]]; then
            unit_selected_out=${#selected_out_unit_modules[@]}
            printf '    %d modules the filter selected out (they hold no test it names)\n' \
                "$unit_selected_out"
            printf '  %s\n' "${selected_out_unit_modules[@]}"
        fi

        # A row that did not measure is not a pass.
        #
        # The census counted the rows the reports declare as skipped, and the
        # COUNT is what this law is armed on: the message of a row is the row's
        # own prose and it changes with the platform, while the count is what
        # the reports DECLARE. A lane that declares a row that did not measure
        # is NOT MEASURED, and the gate says so instead of saying PASS.
        #
        # The rows are named below, because a reader who is told that a row did
        # not measure has to know which one to pay again, and the reader pays
        # it with the lane of its module and a FREE machine.
        if [[ "$unit_failed" -gt 0 ]]; then
            fail "stage 3: unit reports declare $unit_failed failed tests"
        fi
        if [[ "$unit_skipped" -gt 0 ]]; then
            printf '    the unit lane declares rows that did NOT measure (skipped:%d).\n' \
                "$unit_skipped" >&2
            printf '    A row that did not measure is an absence and not a pass: the\n' >&2
            printf '    gate refuses the run instead of saying PASS, and the reader\n' >&2
            printf '    repays each of them with the lane of its module and a FREE\n' >&2
            printf '    machine.\n' >&2
            for m in "${unmeasured_unit_modules[@]}"; do
                printf '  %s\n' "$m" >&2
                name_unmeasured_rows "$m/build/test-results/test" >&2
            done
            not_measured "stage 3: the unit lane did not measure $unit_skipped of its rows (skipped:$unit_skipped); repay the lane of the module with a free machine"
        fi
    fi
fi

stage3_wall_ms=$(( $(now_ms) - stage3_started_ms ))

# --- Stage 4: the integration tests ----------------------------------------------
#
# The integration lane composes two or more real modules with the world
# outside them faked. It is a lane of its own and it is reported as one: a
# number that merges the two would hide which leg produced it.

stage4_started_ms="$(now_ms)"
stage4_started_ns="$(now_ns)"
silent_integration_modules=()
undeclared_integration_modules=()
unreadable_integration_modules=()
empty_integration_modules=()
selected_out_integration_modules=()
unmeasured_integration_modules=()

if want_stage 4; then
    stage4_ran=1
    log "stage 4/5  the integration tests"

    integration_tasks=("${plan_integration_tasks[@]}")

    if [[ ${#integration_tasks[@]} -eq 0 ]]; then
        if [[ ${#modules_with_integration_tests[@]} -eq 0 ]]; then
            echo "    no module has an integration test yet; nothing to run (NOT_RUN, not PASS)"
        else
            echo "    the module filter selected no module with an integration test" >&2
            fail "stage 4: the module filter selected nothing"
        fi
    else
        integration_tests_ran=1
        # The integration lane answers to the SAME filter as the unit lane:
        # the affected test is as often an integration test as a unit one, and
        # a filter that reaches only the unit lane would send the operator
        # back to the whole gate to find the other half of the answer.
        # The same door for the integration lane: the gate calls no row that
        # starts the product, and the rows that do are the ones the tag names.
        if [[ ${#test_filters[@]} -gt 0 ]]; then
            gradle_args=("-Ppipelinek.excludeBootChecks" "-I" "$filter_init_script")
            for t in "${integration_tasks[@]}"; do
                gradle_args+=("$t")
                for p in "${test_filters[@]}"; do gradle_args+=(--tests "$p"); done
            done
        else
            gradle_args=("-Ppipelinek.excludeBootChecks" "${integration_tasks[@]}")
        fi

        if ! ./pipelinek/gradlew -p pipelinek "${gradle_args[@]}" \
            > "$log_dir/stage4.log" 2>&1; then
            tail -40 "$log_dir/stage4.log" >&2
            fail "stage 4 (the tail of the stage log is above)"
        fi

        for m in "${modules_with_integration_tests[@]}"; do
            module_selected "$(gradle_path_of "$m")" || continue
            census_verdict="$(census_reports "$m" integration "$m/build/test-results/integrationTest" "$stage4_started_ns")" || {
                # The same reading as the unit lane: absence under a filter is
                # allowed ONLY when the filtered run explicitly accredited that
                # exact task as an empty selection. NOTHING_RAN is never an
                # empty selection and is always refused below.
                if [[ ${#test_filters[@]} -gt 0 && "$census_verdict" == NO_REPORT* ]] \
                    && task_empty_selection_accredited "$(gradle_path_of "$m"):integrationTest" "$log_dir/stage4.log"; then
                    selected_out_integration_modules+=("$m")
                    continue
                fi
                case "$census_verdict" in
                    NO_COUNTERS*) undeclared_integration_modules+=("$m") ;;
                    UNREADABLE*) unreadable_integration_modules+=("$m") ;;
                    NOTHING_RAN*) empty_integration_modules+=("$m") ;;
                    *) silent_integration_modules+=("$m") ;;
                esac
                continue
            }
            read -r _ reports declared executed failed skipped rewritten unknown _ <<< "$census_verdict"
            integration_reports=$((integration_reports + reports))
            integration_declared=$((integration_declared + declared))
            integration_executed=$((integration_executed + executed))
            integration_failed=$((integration_failed + failed))
            integration_skipped=$((integration_skipped + skipped))
            integration_rewritten=$((integration_rewritten + rewritten))
            integration_unknown=$((integration_unknown + unknown))
            integration_read=$((integration_read + reports - rewritten - unknown))
            if [[ "$skipped" -gt 0 ]]; then
                unmeasured_integration_modules+=("$m")
            fi
        done

        if [[ ${#silent_integration_modules[@]} -gt 0 ]]; then
            printf '    a module with an integration-test source produced no JUnit XML,\n' >&2
            printf '    so the tests in it did NOT run.\n' >&2
            printf '  %s\n' "${silent_integration_modules[@]}" >&2
            fail "stage 4: a module with integration tests executed none of them"
        fi

        if [[ ${#undeclared_integration_modules[@]} -gt 0 ]]; then
            printf '    a module with an integration-test source produced a JUnit report\n' >&2
            printf '    that declares no counter, so the run it describes cannot be\n' >&2
            printf '    counted. A counter that is absent is not a zero, and the reader\n' >&2
            printf '    named the file and the attribute above.\n' >&2
            printf '  %s\n' "${undeclared_integration_modules[@]}" >&2
            fail "stage 4: a JUnit report does not declare its counters"
        fi

        if [[ ${#unreadable_integration_modules[@]} -gt 0 ]]; then
            printf '    a module with an integration-test source produced a JUnit\n' >&2
            printf '    report that is present and cannot be read, so the run it\n' >&2
            printf '    describes cannot be counted. An unreadable report is not a\n' >&2
            printf '    missing one, and the reader named the file and the reason\n' >&2
            printf '    above.\n' >&2
            printf '  %s\n' "${unreadable_integration_modules[@]}" >&2
            fail "stage 4: a JUnit report cannot be read"
        fi

        # The other half of the same green: the reports are there and they
        # declare no executed test. The guard is armed on the MEASURED count,
        # because a report that exists is not evidence that a test ran.
        if [[ ${#empty_integration_modules[@]} -gt 0 ]]; then
            printf '    a module with an integration-test source produced JUnit XML that\n' >&2
            printf '    declares no executed test, so the tests in it did NOT run.\n' >&2
            printf '  %s\n' "${empty_integration_modules[@]}" >&2
            fail "stage 4: a module with integration tests executed none of them"
        fi

        log "stage 4/5  the integration tests"
        printf '    %d reports, %d declared, %d executed, %d failed, %d skipped, %d rewritten, %d read, %d unknown\n' \
            "$integration_reports" "$integration_declared" "$integration_executed" "$integration_failed" \
            "$integration_skipped" "$integration_rewritten" "$integration_read" "$integration_unknown"
        if [[ ${#selected_out_integration_modules[@]} -gt 0 ]]; then
            integration_selected_out=${#selected_out_integration_modules[@]}
            printf '    %d modules the filter selected out (they hold no test it names)\n' \
                "$integration_selected_out"
            printf '  %s\n' "${selected_out_integration_modules[@]}"
        fi

        # The same law as the unit lane, on the same shape: the COUNT of the
        # rows the reports declare as skipped, and the rows named for the
        # reader who has to repay them.
        if [[ "$integration_failed" -gt 0 ]]; then
            fail "stage 4: integration reports declare $integration_failed failed tests"
        fi
        if [[ "$integration_skipped" -gt 0 ]]; then
            printf '    the integration lane declares rows that did NOT measure\n' >&2
            printf '    (skipped:%d). A row that did not measure is an absence and not\n' \
                "$integration_skipped" >&2
            printf '    a pass: the gate refuses the run instead of saying PASS, and the\n' >&2
            printf '    reader repays each of them with the lane of its module and a\n' >&2
            printf '    FREE machine.\n' >&2
            for m in "${unmeasured_integration_modules[@]}"; do
                printf '  %s\n' "$m" >&2
                name_unmeasured_rows "$m/build/test-results/integrationTest" >&2
            done
            not_measured "stage 4: the integration lane did not measure $integration_skipped of its rows (skipped:$integration_skipped); repay the lane of the module with a free machine"
        fi
    fi
fi

stage4_wall_ms=$(( $(now_ms) - stage4_started_ms ))

# --- The verdict of a FILTERED run ------------------------------------------------
#
# A filter that matches nothing is not a green: it is a run that measured
# nothing and said PASS.
#
# Gradle's own refusal used to be the guard, and the guard was wrong: it fired
# for every module that does not hold the named test, which is most of them,
# so the filter could not be used at all. The guard that is right is the
# AGGREGATE one: the lanes that ran must have executed SOMETHING. A run that
# executed nothing has measured nothing, and the operator who asked for a
# subset deserves to be told that the subset is empty instead of a PASS over
# zero tests.
#
# The check lives HERE, after the two lanes and before the mutants, so an
# empty subset is refused before the most expensive leg of the gate runs.
#
# It is armed only when a lane RAN. A run that asked for a stage with no test
# lane in it (the build, say) has no lane in which the filter could have
# selected anything, and a filter with nothing to select is not a failure of
# the tree: the lanes that were asked are reported as NOT_RUN, which is what
# they are.
if [[ ${#test_filters[@]} -gt 0 && ( "$unit_tests_ran" == 1 || "$integration_tests_ran" == 1 ) ]]; then
    filtered_executed=$(( unit_executed + integration_executed ))
    if [[ "$filtered_executed" -eq 0 ]]; then
        printf '    the filter matched NO test in the lanes that ran, so the run\n' >&2
        printf '    measured nothing. A PASS over zero tests is not a PASS.\n' >&2
        printf '    filters in effect: test=%s\n' "${test_filters[*]}" >&2
        if [[ "$integration_tests_ran" == 1 ]]; then
            fail "stage 4: the filter matched no test in the lanes that ran"
        else
            fail "stage 3: the filter matched no test in the lanes that ran"
        fi
    fi
fi

# --- Stage 5: the mutants ---------------------------------------------------------
#
# The mutation leg is SELECTIVE: it runs over the seams the mutated modules
# declare, and it is not a global sweep. A surviving mutant is a hole in the
# test, not a defect in the product, so the gate REPORTS them rather than
# failing over them: a mutation score is not a guarantee, and a gate that
# failed over a percentage would be a gate measuring the wrong thing.
#
# What the gate does refuse is a mutation leg that did not run while the
# modules that declare it were in scope. A mutant leg that reports nothing
# because the tool was missing is not a clean leg.

stage5_started_ms="$(now_ms)"
stage5_started_s=$(( stage5_started_ms / 1000 ))

if want_stage 5; then
    stage5_ran=1
    log "stage 5/5  the mutants"

    # The selection by diff is not Kotlin, so pitest cannot mutate it: its own
    # mutants (one per branch of the classifier and of --by-diff) are applied to
    # copies of the two files and the law has to fail on each. A module filter
    # asks for a module, and these two files are not a module: the plan
    # resolved that before anything ran.
    if [[ "$plan_diff_mutants" == 1 ]]; then
        if ! python3 scripts/test_classify_diff.py --mutants > "$log_dir/selection-mutants.out" 2>&1; then
            cat "$log_dir/selection-mutants.out" >&2
            fail "stage 5: a mutant of the selection by diff survived"
        fi
        cat "$log_dir/selection-mutants.out"
    fi

    mutant_tasks=("${plan_mutant_tasks[@]}")

    if [[ ${#mutant_tasks[@]} -eq 0 ]]; then
        if [[ ${#modules_with_mutants[@]} -eq 0 ]]; then
            echo "    no module declares the mutation tool yet; nothing to run (NOT_RUN, not PASS)"
        else
            echo "    the module filter selected no module with mutants" >&2
            fail "stage 5: the module filter selected nothing"
        fi
    else
        mutants_ran=1
        # The mutation leg is NOT forced to re-run either. Gradle re-runs
        # pitest when the sources it mutates or the tests it runs change, and
        # the report it leaves behind is the measurement of this tree.
        if ! ./pipelinek/gradlew -p pipelinek "${mutant_tasks[@]}" \
            > "$log_dir/stage5.log" 2>&1; then
            tail -40 "$log_dir/stage5.log" >&2
            fail "stage 5 (the tail of the stage log is above)"
        fi

        for m in "${modules_with_mutants[@]}"; do
            module_selected "$(gradle_path_of "$m")" || continue
            report="$m/build/reports/pitest/mutations.xml"
            if [[ ! -f "$report" ]]; then
                printf '    the mutation report of %s is missing: the leg did not run.\n' "$m" >&2
                fail "stage 5: a module with mutants produced no mutation report"
            fi
            # A report this run did not write was written by an earlier
            # invocation over the same inputs, and it is said so rather than
            # passed off as a measurement that happened now.
            if [[ "$(stat -c %Y "$report")" -ge "$stage5_started_s" ]]; then
                mutants_rewritten=$((mutants_rewritten + 1))
            else
                mutants_read=$((mutants_read + 1))
            fi
            # The report is read once and counted by STATUS. A mutant is
            # KILLED when a relevant assertion went red, SURVIVED when the
            # tests passed over the change, and the three states that are
            # neither a kill nor a survival are counted apart: a mutant that
            # no test reached says nothing about the guard, and a mutant that
            # timed out says the test was too slow, not that the code was
            # right.
            counts="$(python3 - "$report" <<'PY'
import re, sys
text = open(sys.argv[1], encoding="utf-8", errors="replace").read()
killed = len(re.findall(r"status='KILLED'", text))
survived = len(re.findall(r"status='SURVIVED'", text))
no_cov = len(re.findall(r"status='NO_COVERAGE'", text))
equiv = len(re.findall(r"status='(EQUIVALENT|TIMED_OUT|MEMORY_ERROR|NON_VIABLE)'", text))
timeout = len(re.findall(r"status='TIMED_OUT'", text))
memory = len(re.findall(r"status='MEMORY_ERROR'", text))
print(killed, survived, no_cov, equiv, timeout, memory)
PY
)"
            read -r k s nc eq tmo mem <<< "$counts"
            mutants_killed=$((mutants_killed + k))
            mutants_survived=$((mutants_survived + s))
            mutants_no_coverage=$((mutants_no_coverage + nc))
            mutants_equivalent=$((mutants_equivalent + eq))
            mutants_timeout=$((mutants_timeout + tmo))
            mutants_memory=$((mutants_memory + mem))
            mutants_run=$((mutants_run + k + s + nc + eq))
        done

        log "stage 5/5  the mutants"
        printf '    %d mutants: %d killed, %d survived, %d no coverage, %d equivalent, %d timed out\n' \
            "$mutants_run" "$mutants_killed" "$mutants_survived" "$mutants_no_coverage" \
            "$mutants_equivalent" "$mutants_timeout"
        printf '    %d mutation reports: %d rewritten by this run, %d read from disk\n' \
            "$((mutants_rewritten + mutants_read))" "$mutants_rewritten" "$mutants_read"
        if [[ "$mutants_survived" -gt 0 ]]; then
            printf '    a surviving mutant is a hole in the test that was supposed to\n'
            printf '    kill it. Strengthen the cheapest assertion that failed to, or\n'
            printf '    record why the mutant is equivalent. Do not exclude it to make\n'
            printf '    the number look better.\n'
        fi
    fi
fi

stage5_wall_ms=$(( $(now_ms) - stage5_started_ms ))

# --- The reduced run of a classified diff --------------------------------------
#
# Stage 1 has just passed. What remains is what the classifier named: the laws
# that READ the changed files. They go through the same census as the lanes
# (Gradle's exit is not the result, the JUnit reports are), and the verdict
# that follows is not the verdict of the gate.

# The module directory and the lane of a Gradle task such as
# `:pipeline-release:test`, as "<directory> <lane> <results directory>".
by_diff_task_lane() {
    local task="${1#:}" lane module
    lane="${task##*:}"
    module="${task%:*}"
    case "$lane" in
        test) printf 'pipelinek/%s unit build/test-results/test\n' "${module//://}" ;;
        integrationTest) printf 'pipelinek/%s integration build/test-results/integrationTest\n' "${module//://}" ;;
        *) return 1 ;;
    esac
}

run_by_diff_reads() {
    local reads_started_ns run gradle_args=("-Ppipelinek.excludeBootChecks") task
    local directory lane results verdict reports declared run_executed failed skipped rewritten unknown
    local executed=0 declared_total=0 broken=0 unmeasured=0 unknown_total=0
    [[ ${#by_diff_runs[@]} -gt 0 ]] || return 0

    reads_started_ns="$(now_ns)"
    stage3_started_ms="$(now_ms)"
    for run in "${by_diff_runs[@]}"; do
        # Word splitting is the point: a run is a task and its --tests pairs.
        # shellcheck disable=SC2206
        gradle_args+=($run)
    done
    log "by-diff  the laws that read the changed files"
    if ! ./pipelinek/gradlew -p pipelinek "${gradle_args[@]}" > "$log_dir/by-diff.log" 2>&1; then
        tail -40 "$log_dir/by-diff.log" >&2
        fail "stage 3 (the tail of the by-diff log is above)"
    fi
    for run in "${by_diff_runs[@]}"; do
        task="${run%% *}"
        read -r directory lane results < <(by_diff_task_lane "$task") || {
            fail "stage 3: by-diff names a task this gate has no census for ($task)"
        }
        verdict="$(census_reports "$directory" "$lane" "$directory/$results" "$reads_started_ns")" || {
            printf '    %s\n' "$verdict" >&2
            fail "stage 3: a by-diff read produced no countable report ($task)"
        }
        read -r _ reports declared run_executed failed skipped rewritten unknown _ <<< "$verdict"
        executed=$((executed + run_executed)); declared_total=$((declared_total + declared)); broken=$((broken + failed)); unmeasured=$((unmeasured + skipped)); unknown_total=$((unknown_total + unknown))
        by_diff_reports=$((by_diff_reports + reports)); by_diff_rewritten=$((by_diff_rewritten + rewritten))
    done
    by_diff_executed=$executed; by_diff_declared=$declared_total; by_diff_unknown=$unknown_total
    by_diff_failed=$broken
    by_diff_skipped=$unmeasured
    stage3_wall_ms=$(( $(now_ms) - stage3_started_ms ))
    stage3_ran=1
    if [[ "$broken" -gt 0 ]]; then
        fail "stage 3: a by-diff read failed ($broken)"
    fi
    if [[ "$unmeasured" -gt 0 ]]; then
        not_measured "stage 3: a by-diff read did not measure $unmeasured of its rows (skipped:$unmeasured)"
    fi
    if [[ "$executed" -eq 0 ]]; then
        fail "stage 3: the by-diff reads executed no test"
    fi
}

by_diff_reports=0; by_diff_rewritten=0; by_diff_declared=0; by_diff_executed=0; by_diff_failed=0; by_diff_skipped=0; by_diff_unknown=0

if [[ "$by_diff_reduced" == 1 ]]; then
    run_by_diff_reads
    printf '\n'
    printf 'REDUCED_PASS (by-diff, NOT the gate) %s base=%s classes=%s paths=%d reads=%s stages=1:%d reads:%d (seconds)\n' \
        "$(identity_fields)" "$by_diff_base" \
        "$(printf '%s\n' "${by_diff_classes[@]}" | LC_ALL=C sort -u | paste -sd,)" "$by_diff_paths" \
        "$( [[ ${#by_diff_runs[@]} -gt 0 ]] \
            && printf 'declared:%d executed:%d failed:%d skipped:%d rewritten:%d read:%d unknown:%d' \
                "$by_diff_declared" "$by_diff_executed" "$by_diff_failed" "$by_diff_skipped" \
                "$by_diff_rewritten" "$((by_diff_reports - by_diff_rewritten - by_diff_unknown))" "$by_diff_unknown" \
            || printf 'none' )" \
        "$(( stage1_wall_ms / 1000 ))" "$(( stage3_wall_ms / 1000 ))"
    printf 'NOT MEASURED by this run, on purpose (the complete gate is due for main, a candidate and a release):\n'
    printf '  - %s\n' "${by_diff_unmeasured[@]}"
    printf '  - stages 2, 4 and 5, and the unit lane outside the reads named above: NOT_RUN\n'
    write_gate_receipt "REDUCED_PASS"
    exit 0
fi

print_verdict PASS
