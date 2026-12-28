#!/usr/bin/env bash
# gate-book.sh — the book of the executed PASS verdicts of the gate.
#
# WHY: a whole gate costs minutes, and a later run over the same content
# used to pay them again: the same tree, measured once, measured in full
# a second time because nothing kept the verdict with its provenance.
# The book keeps one entry per verdict key, outside every worktree, and
# a later run answers from it in seconds when — and only when — every
# coordinate of the key still agrees.
#
# The key is hashed from the coordinates a different run would change:
# the tree that was measured, the merge base the scope was computed
# against, the seal of the gate's own inputs, and the fingerprint of
# the ambient JVM. An entry self-declares every coordinate, so a reader
# checks the answer against the request instead of trusting the path:
# an entry whose declared coordinates differ from the request, an entry
# whose key is not the hash of its own declared coordinates, an entry
# with incomplete provenance, an entry citing no executed step, or an
# entry that is not a PASS is refused, and the caller measures again.
# A step that declares NOT_RUN measured nothing: cited beside an
# executed step it neither passes nor blocks, and cited alone it is
# the absence of a verdict, never a green. The book holds executed
# PASS verdicts only: a FAIL or a run that did not measure is the
# absence of a verdict, and an absence that could be read back as a
# previous verdict is exactly the green this book refuses to print.
# The cost of a failed attempt is kept by the durable receipt of that
# run, apart from this book.
#
# Reuse is narrower than storage. A verdict is only answered from the
# book when the working tree is what HEAD names, the machine lock is
# already held by the caller, the repository has an origin to attribute
# the entry to, and the merge base exists. Any doubt refuses the reuse
# and the gate measures: a needless miss costs one measurement, an
# unwarranted reuse invents a green.
#
#   scripts/gate-book.sh dir
#   scripts/gate-book.sh plan REPO BASE_REF
#   scripts/gate-book.sh read DIR REPO_ID KEY TREE BASE SEAL ENV
#   scripts/gate-book.sh store DIR REPO_ID KEY TREE BASE SEAL ENV COMMIT MEASURED_AT RECEIPT VERDICT STEP...
#   scripts/gate-book.sh --self-test
#
# `plan` prints the coordinates and the key, or a reason and a non-zero
# exit when the run may not be answered from the book. `read` prints
# the entry file when it holds an executed PASS about exactly the
# coordinates asked for. `store` refuses every verdict that is not PASS
# and publishes the entry by renaming a whole temporary file over it,
# so a reader never sees half an entry.

set -uo pipefail

book_dir() {
    printf '%s' "${PIPELINEK_GATE_BOOK:-${XDG_STATE_HOME:-$HOME/.local/state}/pipelinek/gate-book}"
}

# working_tree_is_head REPO : whether the working tree of $1 IS HEAD's tree,
# without hashing anything.
working_tree_is_head() {
    git -C "$1" diff --quiet HEAD -- >/dev/null 2>&1 || return 1
    [[ -z "$(git -C "$1" ls-files --others --exclude-standard 2>/dev/null)" ]] || return 1
    return 0
}

# repository_id REPO : the book is shared by the repository's remote, not by
# a worktree — two worktrees of one repository read the same book, and two
# repositories never do. Empty when the repository has no origin: a verdict
# nobody can attribute is not shared.
repository_id() {
    local url
    url="$(git -C "$1" remote get-url origin 2>/dev/null)" || return 0
    [[ -n "$url" ]] || return 0
    printf '%s' "$url" | sha256sum | cut -d' ' -f1
}

# gate_seal ROOT : the seal of the inputs that define what the gate is.
# The gate records its own definition beside the verdict because a PASS
# earned by one definition of the gate is not evidence about another, and
# the tree hash alone would say the same only to a reader who already
# trusts it. A missing input seals nothing: empty, and the plan refuses.
gate_seal() {
    local root="$1" file
    local -a inputs=(
        scripts/verify-all.sh
        scripts/gate-lock.sh
        scripts/gate-book.sh
        pipelinek/gradle/wrapper/gradle-wrapper.properties
    )
    for file in "${inputs[@]}"; do
        [[ -f "$root/$file" ]] || return 1
    done
    {
        for file in "${inputs[@]}"; do
            printf '%s\n' "$file"
            sha256sum <"$root/$file"
        done
    } | sha256sum | cut -d' ' -f1
}

# env_jvm_seal : the fingerprint of the JVM this run will execute in,
# which no file attests. The flags the environment injects reach every
# JVM the build spawns, the launcher JAVA_HOME or PATH names decides
# which JVM that is, and the per-user Gradle configuration injects build
# logic into every invocation. A PASS earned in one of those JVMs is
# evidence about that JVM: the same bytes in another one are a different
# run, so the seal is part of the key. It is deliberately
# over-inclusive: a needless miss costs one measurement, an unwarranted
# reuse invents a green.
env_jvm_seal() {
    local guh launcher="" launcher_version="" init_script
    guh="${GRADLE_USER_HOME:-$HOME/.gradle}"
    if [[ -n "${JAVA_HOME:-}" && -x "${JAVA_HOME}/bin/java" ]]; then
        launcher="${JAVA_HOME}/bin/java"
    else
        launcher="$(command -v java 2>/dev/null || true)"
    fi
    launcher_version=""
    if [[ -n "$launcher" ]]; then
        launcher_version="$("$launcher" -version 2>&1 | head -2 || true)"
    fi
    {
        printf 'JAVA_HOME=%s\nGRADLE_USER_HOME=%s\nGRADLE_OPTS=%s\nJAVA_OPTS=%s\nJAVA_TOOL_OPTIONS=%s\n_JAVA_OPTIONS=%s\nJDK_JAVA_OPTIONS=%s\n' \
            "${JAVA_HOME:-}" "$guh" "${GRADLE_OPTS:-}" "${JAVA_OPTS:-}" \
            "${JAVA_TOOL_OPTIONS:-}" "${_JAVA_OPTIONS:-}" "${JDK_JAVA_OPTIONS:-}"
        printf 'JAVA_LAUNCHER=%s\nJAVA_VERSION=%s\n' "$launcher" "$launcher_version"
        if [[ -f "$guh/gradle.properties" ]]; then
            sha256sum <"$guh/gradle.properties"
        fi
        for init_script in "$guh"/init.d/* "$guh"/init.gradle; do
            if [[ -f "$init_script" ]]; then
                printf 'INIT=%s\n' "${init_script#"$guh"/}"
                sha256sum <"$init_script"
            fi
        done
    } | sha256sum | cut -d' ' -f1
}

# gate_book_key TREE BASE SEAL ENV SCOPE : the identity of a verdict, hashed.
gate_book_key() {
    printf '%s\n%s\n%s\n%s\n%s\n' "$1" "$2" "$3" "$4" "$5" | sha256sum | cut -d' ' -f1
}

# plan REPO BASE_REF : the coordinates a verdict about the current content
# would be keyed on, or the reason this run may not be answered from the
# book. The merge base is part of the key because the scope a verdict was
# computed against is part of what it measured; moving the base ref
# forward without merging it leaves the merge base — and the key —
# unchanged, and a tree that is unchanged keeps its verdict.
plan() {
    local repo="$1" base_ref="$2" repo_id tree base seal env_seal
    if [[ "${PIPELINEK_GATE_LOCKED:-0}" != "1" ]]; then
        printf 'reason=the machine lock is not held by this run\n'
        return 1
    fi
    if ! working_tree_is_head "$repo"; then
        printf 'reason=the working tree is not what HEAD names\n'
        return 1
    fi
    repo_id="$(repository_id "$repo")"
    if [[ -z "$repo_id" ]]; then
        printf 'reason=the repository has no origin to attribute a verdict to\n'
        return 1
    fi
    tree="$(git -C "$repo" rev-parse 'HEAD^{tree}' 2>/dev/null || true)"
    if [[ -z "$tree" ]]; then
        printf 'reason=the tree of HEAD cannot be named\n'
        return 1
    fi
    base="$(git -C "$repo" merge-base HEAD "$base_ref" 2>/dev/null || true)"
    if [[ -z "$base" ]]; then
        printf 'reason=no merge base between HEAD and %s\n' "$base_ref"
        return 1
    fi
    seal="$(gate_seal "$repo" || true)"
    if [[ -z "$seal" ]]; then
        printf 'reason=the gate inputs cannot be sealed\n'
        return 1
    fi
    env_seal="$(env_jvm_seal)"
    printf 'repo_id=%s\n' "$repo_id"
    printf 'tree=%s\n' "$tree"
    printf 'base=%s\n' "$base"
    printf 'seal=%s\n' "$seal"
    printf 'env=%s\n' "$env_seal"
    printf 'key=%s\n' "$(gate_book_key "$tree" "$base" "$seal" "$env_seal" full)"
}

# steps_cite_measurement STEP... : whether the steps cite at least one
# executed measurement and none declares failure. A step whose whole
# value is a NOT_RUN declaration measured nothing and does not count;
# cited beside an executed step it neither passes nor blocks. A step
# declaring failures contradicts the PASS it would be cited under.
steps_cite_measurement() {
    local step executed=0
    for step in "$@"; do
        [[ "$step" == "NOT_RUN" || "$step" == *=NOT_RUN ]] && continue
        [[ "$step" =~ (^|[^0-9])failed:[1-9] ]] && return 1
        [[ "$step" =~ (^|=)FAIL$ ]] && return 1
        executed=1
    done
    [[ "$executed" -eq 1 ]]
}

# declared_once ENTRY FIELD : the value of the FIELD= line when the
# entry declares it exactly once, empty otherwise. A coordinate
# declared twice is an entry arguing with itself, and the first line
# winning would let a reader pick the convenient half.
declared_once() {
    [[ "$(grep -c "^$2=" "$1" 2>/dev/null || true)" == "1" ]] || return 1
    sed -n "s/^$2=//p" "$1" | head -1
}

# book_read DIR REPO_ID KEY TREE BASE SEAL ENV : prints the entry file when
# it holds an executed PASS about exactly the content asked for. The path
# is a hash of the key, but path agreement is not enough: an entry that
# self-declares coordinates different from the request is refused on
# content, the key is recomputed from the declared coordinates and must
# be the path, the provenance is complete, and an entry citing no
# executed step is refused, because a green citing nothing measured
# would say measured with nothing measured.
book_read() {
    local entry="$1/$2/$3" key="$3" declared_tree declared_base declared_seal declared_env
    shift 3
    [[ -n "${1:-}" && -n "${2:-}" && -n "${3:-}" && -n "${4:-}" ]] || return 1
    [[ "$3" != "unsealed" ]] || return 1
    [[ -f "$entry" ]] || return 1
    declared_tree="$(declared_once "$entry" tree)" || return 1
    declared_base="$(declared_once "$entry" base)" || return 1
    declared_seal="$(declared_once "$entry" seal)" || return 1
    declared_env="$(declared_once "$entry" env)" || return 1
    [[ "$declared_tree" == "$1" && "$declared_base" == "$2" && "$declared_seal" == "$3" && "$declared_env" == "$4" ]] || return 1
    [[ "$(gate_book_key "$declared_tree" "$declared_base" "$declared_seal" "$declared_env" full)" == "$key" ]] || return 1
    grep -qx 'verdict=PASS' "$entry" 2>/dev/null || return 1
    grep -qx 'locked=1' "$entry" 2>/dev/null || return 1
    local provenance
    for provenance in commit measured_at receipt; do
        [[ -n "$(declared_once "$entry" "$provenance")" ]] || return 1
    done
    grep -q '^step=' "$entry" 2>/dev/null || return 1
    local -a steps=()
    mapfile -t steps < <(sed -n 's/^step=//p' "$entry")
    steps_cite_measurement "${steps[@]}" || return 1
    printf '%s' "$entry"
}

# book_store DIR REPO_ID KEY TREE BASE SEAL ENV COMMIT MEASURED_AT RECEIPT
# VERDICT STEP... : publish one executed PASS. The book only ever holds
# PASS, and only the executed kind: refusing every other verdict here is
# what keeps a failed attempt out of the book of greens, whatever a
# caller asks. The key must be the hash of the coordinates it files
# under, the provenance must be complete, and the steps must cite an
# executed measurement. The entry self-declares every coordinate of
# its key and the lock it was earned under, so a reader can check the
# answer against the request instead of trusting the path.
book_store() {
    local dir="$1" repo_id="$2" key="$3"
    shift 3
    local tree="$1" base="$2" seal="$3" env_seal="$4" commit="$5" measured_at="$6" receipt="$7" verdict="$8"
    shift 8
    [[ "$verdict" == "PASS" ]] || return 1
    [[ -n "$tree" && -n "$base" && -n "$seal" && -n "$env_seal" && -n "$key" && -n "$repo_id" ]] || return 1
    [[ "$seal" != "unsealed" ]] || return 1
    [[ -n "$commit" && -n "$measured_at" && -n "$receipt" ]] || return 1
    [[ "$(gate_book_key "$tree" "$base" "$seal" "$env_seal" full)" == "$key" ]] || return 1
    steps_cite_measurement "$@" || return 1
    [[ "${PIPELINEK_GATE_LOCKED:-0}" == "1" ]] || return 1
    local entry="$dir/$repo_id/$key" tmp step
    mkdir -p "$(dirname "$entry")" || return 1
    tmp="$(mktemp "$entry.tmp.XXXXXX")" || return 1
    {
        printf 'verdict=%s\n' "$verdict"
        printf 'locked=1\n'
        printf 'tree=%s\n' "$tree"
        printf 'base=%s\n' "$base"
        printf 'seal=%s\n' "$seal"
        printf 'env=%s\n' "$env_seal"
        printf 'commit=%s\n' "$commit"
        printf 'measured_at=%s\n' "$measured_at"
        printf 'receipt=%s\n' "$receipt"
        for step in "$@"; do
            printf 'step=%s\n' "$step"
        done
    } >"$tmp" || { rm -f "$tmp"; return 1; }
    mv -f "$tmp" "$entry" || { rm -f "$tmp"; return 1; }
}

SELF_DIR=""
trap 'if [[ -n "$SELF_DIR" ]]; then /usr/bin/rm -rf "$SELF_DIR" >/dev/null 2>&1 || true; fi' EXIT

self_test() {
    local failures=0 started
    started=$(date +%s)
    local self_dir
    self_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
    local self="$self_dir/$(basename "${BASH_SOURCE[0]}")"
    # The scratch tree lives in this repository's own git directory: a
    # repository there is a repository the machine can read, while one in
    # the shared temporary directory is a question other tools would have
    # to answer about a repository that is not theirs.
    local repo_git_dir
    repo_git_dir="$(git -C "$self_dir/.." rev-parse --absolute-git-dir 2>/dev/null || true)"
    if [[ -z "$repo_git_dir" ]]; then
        printf 'gate-book: self-test NOT certified — this repository cannot be named.\n'
        return 1
    fi
    SELF_DIR="$(mktemp -d "$repo_git_dir/gate-book-self.XXXXXX")"
    local root="$SELF_DIR/repo" book="$SELF_DIR/book" guh="$SELF_DIR/guh"
    mkdir -p "$root/scripts" "$root/pipelinek/gradle/wrapper" "$guh"
    FAILURES=0

    note_fail() { printf '  FAIL: %s\n' "$1"; FAILURES=$((FAILURES + 1)); }

    # Scratch git runs from inside the scratch tree: the repository is
    # its own context there, never the directory the caller stood in.
    sgit() { (cd "$root" && git "$@"); }
    run_plan() { # REPO BASE_REF — extra env assignments via the caller
        (cd "$1" && /bin/bash "$self" plan "$1" "$2" 2>/dev/null)
    }
    field() { printf '%s\n' "$1" | sed -n "s/^$2=//p" | head -1; }

    export PIPELINEK_GATE_LOCKED=1 GRADLE_USER_HOME="$guh"
    git init -qb main "$root" >/dev/null 2>&1
    sgit config user.name "Gate Book Self Test"
    sgit config user.email "gate-book@example.invalid"
    sgit remote add origin https://example.invalid/gate-book.git
    printf 'gate definition one\n' >"$root/scripts/verify-all.sh"
    printf 'lock definition\n' >"$root/scripts/gate-lock.sh"
    printf 'book definition\n' >"$root/scripts/gate-book.sh"
    printf 'distributionUrl=https://example.invalid/gradle.zip\n' >"$root/pipelinek/gradle/wrapper/gradle-wrapper.properties"
    printf 'content one\n' >"$root/code.txt"
    sgit add -A >/dev/null 2>&1
    sgit commit -q -m "feat: one" >/dev/null 2>&1
    sgit branch base >/dev/null 2>&1

    local plan1 repo_id key1 tree base seal env1 entry
    plan1="$(run_plan "$root" base)" || note_fail "plan refused a clean locked tree with a merge base"
    repo_id="$(field "$plan1" repo_id)"; key1="$(field "$plan1" key)"
    tree="$(field "$plan1" tree)"; base="$(field "$plan1" base)"
    seal="$(field "$plan1" seal)"; env1="$(field "$plan1" env)"
    [[ -n "$key1" && -n "$repo_id" ]] || note_fail "plan printed no key"

    # An executed PASS enters the book and is read back under the same key.
    book_store "$book" "$repo_id" "$key1" "$tree" "$base" "$seal" "$env1" \
        "$(sgit rev-parse HEAD)" "2026-01-01T00:00:00Z" "receipt-one.txt" PASS \
        "tests=declared:1 executed:1" "stages=1:1" \
        || note_fail "store refused an executed PASS under the lock"
    entry="$(book_read "$book" "$repo_id" "$key1" "$tree" "$base" "$seal" "$env1" 2>/dev/null || true)"
    [[ -n "$entry" && -f "$entry" ]] || note_fail "read did not return the stored PASS"

    # The base ref moves forward without being merged: the merge base does
    # not move, the tree does not move, and the key is the same.
    sgit checkout -q base >/dev/null 2>&1
    printf 'elsewhere\n' >"$root/other.txt"
    sgit add -A >/dev/null 2>&1
    sgit commit -q -m "feat: base advances" >/dev/null 2>&1
    sgit checkout -q main >/dev/null 2>&1
    local plan2
    plan2="$(run_plan "$root" base)" || note_fail "plan refused after the base ref moved"
    [[ "$(field "$plan2" key)" == "$key1" ]] || note_fail "moving the base ref changed the key"
    entry="$(book_read "$book" "$repo_id" "$(field "$plan2" key)" "$(field "$plan2" tree)" "$(field "$plan2" base)" "$(field "$plan2" seal)" "$(field "$plan2" env)" 2>/dev/null || true)"
    [[ -n "$entry" ]] || note_fail "read missed after the base ref moved without scope change"

    # A real change of content is a different tree and a different key:
    # the stored PASS is not answered for it.
    printf 'content two\n' >"$root/code.txt"
    sgit add -A >/dev/null 2>&1
    sgit commit -q -m "feat: two" >/dev/null 2>&1
    local plan3
    plan3="$(run_plan "$root" base)" || note_fail "plan refused the changed tree"
    [[ "$(field "$plan3" key)" != "$key1" ]] || note_fail "a content change kept the key"
    entry="$(book_read "$book" "$repo_id" "$(field "$plan3" key)" "$(field "$plan3" tree)" "$(field "$plan3" base)" "$(field "$plan3" seal)" "$(field "$plan3" env)" 2>/dev/null || true)"
    [[ -z "$entry" ]] || note_fail "read answered a PASS for changed content"
    sgit reset -q --hard HEAD~1 >/dev/null 2>&1

    # Another ambient JVM is another key.
    local plan_env
    plan_env="$(GRADLE_OPTS="-Xmx1g -Dprobe=on" run_plan "$root" base 2>/dev/null || true)"
    [[ "$(field "$plan_env" env)" != "$env1" ]] || note_fail "a JVM flag change kept the ambient seal"
    [[ "$(field "$plan_env" key)" != "$key1" ]] || note_fail "a JVM flag change kept the key"

    # Without the lock held, the plan refuses: reuse needs the lock taken.
    local plan_unlocked
    plan_unlocked="$(PIPELINEK_GATE_LOCKED=0 run_plan "$root" base 2>/dev/null || true)"
    [[ "$(field "$plan_unlocked" reason)" == *"machine lock"* ]] || note_fail "plan answered without the machine lock held"

    # A dirty tree is never answered: the content measured is not HEAD.
    printf 'dirty\n' >>"$root/code.txt"
    local plan_dirty
    plan_dirty="$(run_plan "$root" base 2>/dev/null || true)"
    [[ "$(field "$plan_dirty" reason)" == *"not what HEAD names"* ]] || note_fail "plan answered over a dirty tree"
    sgit checkout -q -- code.txt >/dev/null 2>&1

    # A failed attempt never enters the book, under any verdict word that
    # is not an executed PASS.
    if book_store "$book" "$repo_id" "failkey" "$tree" "$base" "$seal" "$env1" \
        "$(sgit rev-parse HEAD)" "2026-01-01T00:00:00Z" "receipt-fail.txt" FAIL "tests=FAILED"; then
        note_fail "store accepted a FAIL verdict"
    fi
    [[ ! -e "$book/$repo_id/failkey" ]] || note_fail "a FAIL verdict left an entry in the book"
    if book_store "$book" "$repo_id" "notrunkey" "$tree" "$base" "$seal" "$env1" \
        "$(sgit rev-parse HEAD)" "2026-01-01T00:00:00Z" "receipt-notrun.txt" NOT_RUN "tests=NOT_RUN"; then
        note_fail "store accepted a NOT_RUN verdict"
    fi
    [[ ! -e "$book/$repo_id/notrunkey" ]] || note_fail "a NOT_RUN verdict left an entry in the book"

    # A hand-written FAIL entry at the right path is refused on content.
    mkdir -p "$book/$repo_id"
    {
        printf 'verdict=FAIL\nlocked=1\ntree=%s\nbase=%s\nseal=%s\nenv=%s\nstep=tests=FAILED\n' \
            "$tree" "$base" "$seal" "$env1"
    } >"$book/$repo_id/$key1.fake"
    entry="$(book_read "$book" "$repo_id" "$key1.fake" "$tree" "$base" "$seal" "$env1" 2>/dev/null || true)"
    [[ -z "$entry" ]] || note_fail "read returned a hand-written FAIL entry"

    # Corruption fails closed: tampering one declared coordinate makes
    # the entry be refused, and the caller measures again.
    local good_entry="$book/$repo_id/$key1"
    cp "$good_entry" "$SELF_DIR/good-entry"
    sed -i 's/^tree=.*/tree=ffffffffffffffffffffffffffffffffffffffff/' "$good_entry"
    entry="$(book_read "$book" "$repo_id" "$key1" "$tree" "$base" "$seal" "$env1" 2>/dev/null || true)"
    [[ -z "$entry" ]] || note_fail "read returned an entry with a corrupted tree coordinate"
    cp "$SELF_DIR/good-entry" "$good_entry"

    # An incomplete key fails closed: no env declared, no answer.
    sed -i '/^env=/d' "$good_entry"
    entry="$(book_read "$book" "$repo_id" "$key1" "$tree" "$base" "$seal" "$env1" 2>/dev/null || true)"
    [[ -z "$entry" ]] || note_fail "read returned an entry with an incomplete key"
    cp "$SELF_DIR/good-entry" "$good_entry"

    # A PASS with every coordinate right and no executed step is refused:
    # a green citing nothing measured is not a verdict.
    {
        printf 'verdict=PASS\nlocked=1\ntree=%s\nbase=%s\nseal=%s\nenv=%s\n' \
            "$tree" "$base" "$seal" "$env1"
    } >"$book/$repo_id/$key1.torn"
    entry="$(book_read "$book" "$repo_id" "$key1.torn" "$tree" "$base" "$seal" "$env1" 2>/dev/null || true)"
    [[ -z "$entry" ]] || note_fail "read returned a PASS entry with no executed step"

    # Another seal is another key, however right the path looks.
    entry="$(book_read "$book" "$repo_id" "$key1" "$tree" "$base" "ffffffffffffffffffffffffffffffffffffffff" "$env1" 2>/dev/null || true)"
    [[ -z "$entry" ]] || note_fail "read answered across seals"

    # The store files an entry only under the key its own coordinates
    # hash to, with complete provenance.
    if book_store "$book" "$repo_id" "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff" "$tree" "$base" "$seal" "$env1" \
        "$(sgit rev-parse HEAD)" "2026-01-01T00:00:00Z" "receipt-one.txt" PASS "tests=declared:1 executed:1"; then
        note_fail "store accepted an entry under a key its coordinates do not hash to"
    fi
    if book_store "$book" "$repo_id" "$key1" "$tree" "$base" "$seal" "$env1" \
        "" "2026-01-01T00:00:00Z" "receipt-one.txt" PASS "tests=declared:1 executed:1"; then
        note_fail "store accepted an entry with incomplete provenance"
    fi

    # A PASS filed at a path its coordinates do not hash to is refused
    # on content, however right the coordinates look.
    {
        printf 'verdict=PASS\nlocked=1\ntree=%s\nbase=%s\nseal=%s\nenv=%s\ncommit=%s\nmeasured_at=2026-01-01T00:00:00Z\nreceipt=r.txt\nstep=tests=declared:1 executed:1\n' \
            "$tree" "$base" "$seal" "$env1" "$(sgit rev-parse HEAD)"
    } >"$book/$repo_id/0000000000000000000000000000000000000000000000000000000000000000"
    entry="$(book_read "$book" "$repo_id" "0000000000000000000000000000000000000000000000000000000000000000" "$tree" "$base" "$seal" "$env1" 2>/dev/null || true)"
    [[ -z "$entry" ]] || note_fail "read returned an entry whose key does not correspond to its coordinates"

    # A PASS whose provenance is incomplete is refused: without the
    # commit it was measured at, there is nothing to answer from.
    {
        printf 'verdict=PASS\nlocked=1\ntree=%s\nbase=%s\nseal=%s\nenv=%s\nmeasured_at=2026-01-01T00:00:00Z\nreceipt=r.txt\nstep=tests=declared:1 executed:1\n' \
            "$tree" "$base" "$seal" "$env1"
    } >"$book/$repo_id/$key1"
    entry="$(book_read "$book" "$repo_id" "$key1" "$tree" "$base" "$seal" "$env1" 2>/dev/null || true)"
    [[ -z "$entry" ]] || note_fail "read returned an entry with incomplete provenance"
    cp "$SELF_DIR/good-entry" "$book/$repo_id/$key1"

    # A step that declares NOT_RUN measured nothing: alone it is no
    # verdict, and beside an executed step it neither passes nor
    # blocks. A step declaring failures contradicts the PASS.
    {
        printf 'verdict=PASS\nlocked=1\ntree=%s\nbase=%s\nseal=%s\nenv=%s\ncommit=%s\nmeasured_at=2026-01-01T00:00:00Z\nreceipt=r.txt\nstep=tests=NOT_RUN\n' \
            "$tree" "$base" "$seal" "$env1" "$(sgit rev-parse HEAD)"
    } >"$book/$repo_id/$key1"
    entry="$(book_read "$book" "$repo_id" "$key1" "$tree" "$base" "$seal" "$env1" 2>/dev/null || true)"
    [[ -z "$entry" ]] || note_fail "read returned a PASS citing only NOT_RUN steps"
    cp "$SELF_DIR/good-entry" "$book/$repo_id/$key1"
    if book_store "$book" "$repo_id" "$key1" "$tree" "$base" "$seal" "$env1" \
        "$(sgit rev-parse HEAD)" "2026-01-01T00:00:00Z" "receipt-one.txt" PASS "tests=NOT_RUN"; then
        note_fail "store accepted a PASS citing only NOT_RUN steps"
    fi
    {
        printf 'verdict=PASS\nlocked=1\ntree=%s\nbase=%s\nseal=%s\nenv=%s\ncommit=%s\nmeasured_at=2026-01-01T00:00:00Z\nreceipt=r.txt\nstep=tests=declared:1 executed:1\nstep=extra=NOT_RUN\n' \
            "$tree" "$base" "$seal" "$env1" "$(sgit rev-parse HEAD)"
    } >"$book/$repo_id/$key1"
    entry="$(book_read "$book" "$repo_id" "$key1" "$tree" "$base" "$seal" "$env1" 2>/dev/null || true)"
    [[ -n "$entry" ]] || note_fail "read refused an executed PASS beside a NOT_RUN step"
    cp "$SELF_DIR/good-entry" "$book/$repo_id/$key1"
    {
        printf 'verdict=PASS\nlocked=1\ntree=%s\nbase=%s\nseal=%s\nenv=%s\ncommit=%s\nmeasured_at=2026-01-01T00:00:00Z\nreceipt=r.txt\nstep=tests=declared:1 executed:1 failed:1\n' \
            "$tree" "$base" "$seal" "$env1" "$(sgit rev-parse HEAD)"
    } >"$book/$repo_id/$key1"
    entry="$(book_read "$book" "$repo_id" "$key1" "$tree" "$base" "$seal" "$env1" 2>/dev/null || true)"
    [[ -z "$entry" ]] || note_fail "read returned a PASS whose step declares failures"
    cp "$SELF_DIR/good-entry" "$book/$repo_id/$key1"

    # A coordinate declared twice is refused, and an unsealed seal is
    # never a key, however self-consistent the entry looks.
    {
        printf 'verdict=PASS\nlocked=1\ntree=%s\ntree=ffffffffffffffffffffffffffffffffffffffff\nbase=%s\nseal=%s\nenv=%s\ncommit=%s\nmeasured_at=2026-01-01T00:00:00Z\nreceipt=r.txt\nstep=tests=declared:1 executed:1\n' \
            "$tree" "$base" "$seal" "$env1" "$(sgit rev-parse HEAD)"
    } >"$book/$repo_id/$key1"
    entry="$(book_read "$book" "$repo_id" "$key1" "$tree" "$base" "$seal" "$env1" 2>/dev/null || true)"
    [[ -z "$entry" ]] || note_fail "read returned an entry declaring a coordinate twice"
    cp "$SELF_DIR/good-entry" "$book/$repo_id/$key1"
    local unsealed_key
    unsealed_key="$(gate_book_key "$tree" "$base" unsealed "$env1" full)"
    {
        printf 'verdict=PASS\nlocked=1\ntree=%s\nbase=%s\nseal=unsealed\nenv=%s\ncommit=%s\nmeasured_at=2026-01-01T00:00:00Z\nreceipt=r.txt\nstep=tests=declared:1 executed:1\n' \
            "$tree" "$base" "$env1" "$(sgit rev-parse HEAD)"
    } >"$book/$repo_id/$unsealed_key"
    entry="$(book_read "$book" "$repo_id" "$unsealed_key" "$tree" "$base" unsealed "$env1" 2>/dev/null || true)"
    [[ -z "$entry" ]] || note_fail "read answered under an unsealed seal"

    if [[ "$FAILURES" -ne 0 ]]; then
        printf 'gate-book: self-test NOT certified — %d assertions failed.\n' "$FAILURES"
        return 1
    fi
    printf 'gate-book: self-test certified — an executed PASS is stored and read back, a base ref moving without merging keeps the key, a content change and another ambient JVM miss it, no lock and a dirty tree refuse the plan, FAIL and NOT_RUN never enter, a corrupted or incomplete entry and a PASS without an executed step are refused, another seal misses, a wrong key, incomplete provenance, a coordinate declared twice, an unsealed seal and a step declaring failures are refused, and a NOT_RUN step beside an executed one still answers — %ss.\n' "$(( $(date +%s) - started ))"
    return 0
}

case "${1:-}" in
    --self-test) self_test; exit $? ;;
    dir) book_dir; printf '\n' ;;
    plan)
        [[ $# -eq 3 ]] || { printf 'gate-book: plan takes REPO BASE_REF\n' >&2; exit 2; }
        plan "$2" "$3" || exit 1
        ;;
    read)
        [[ $# -eq 8 ]] || { printf 'gate-book: read takes DIR REPO_ID KEY TREE BASE SEAL ENV\n' >&2; exit 2; }
        book_read "$2" "$3" "$4" "$5" "$6" "$7" "$8" || exit 1
        ;;
    store)
        [[ $# -ge 12 ]] || { printf 'gate-book: store takes DIR REPO_ID KEY TREE BASE SEAL ENV COMMIT MEASURED_AT RECEIPT VERDICT STEP...\n' >&2; exit 2; }
        shift
        book_store "$@" || exit 1
        ;;
    *) printf 'gate-book: usage: dir | plan REPO BASE_REF | read ... | store ... | --self-test\n' >&2; exit 2 ;;
esac
