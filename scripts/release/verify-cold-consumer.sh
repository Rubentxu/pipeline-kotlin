#!/usr/bin/env bash
# verify-cold-consumer.sh — a consumer with no cache of the candidate.
#
# WHAT IT ANSWERS, IN ONE SENTENCE
#
#   Can a program outside this repository, holding nothing of this candidate
#   anywhere on this machine, resolve the candidate's version from the
#   repository the publication named, compile against it, and run with the
#   bytes that repository declares?
#
# WHY COLD, AND WHY THE COLDNESS IS THE POINT
#
#   The isolated-consumer gate (verify-external-consumer.sh) resolves from a
#   temporary COPY of the local publication and refreshes its resolution
#   against that copy. Both halves are local: a machine whose caches already
#   hold the candidate can answer a resolution without the repository serving
#   anything, and a copy proves what the copy holds, not what the remote
#   repository serves. The question a promotion has to answer is the other
#   one: the version is OUT THERE, and a consumer who has never seen it can
#   resolve it from there and compile. So this consumer runs with a Gradle
#   user home that did not exist before the run and is deleted with it: no
#   cached module, no cached metadata, no daemon state of an earlier build.
#   Everything the build resolves, it resolves over the network, from the
#   one repository named here — the product's groups are bound to it by the
#   consumer build's own exclusive content, so the resolution cannot fall
#   back to a second repository and call the answer this one's.
#
#   The cold home is per run and throwaway because a home that survives is a
#   cache: the second run against the same home would resolve, in part, what
#   the first run downloaded, and the measurement would stop being about the
#   repository. What is used is released; the receipt is what remains.
#
# WHAT IT DOES NOT DO
#
#   It publishes nothing, and it does not ask a hosted service a question:
#   that measurement belongs to the isolated-consumer gate against the local
#   publication. This gate measures the REMOTE side of the same contract —
#   that the bytes a consumer resolves from the named repository are the
#   candidate's, at the candidate's version, compilable by a consumer who
#   starts from nothing. The consumer build's own laws (the runtime
#   classpath, and the identity of the resolved bytes against the digests
#   the repository declares) run with the build, remote repository included:
#   the declared digest is read from the repository's own .sha256 sidecar,
#   never from a local copy of it.
#
# Usage:
#   verify-cold-consumer.sh --repository <url> --expect-version <v>
#       [--out <receipt>]
#
# --repository is the Maven repository a consumer resolves the candidate
# from (the destination the promotion published to). https anywhere, or
# http on a loopback interface where the publication's local double lives;
# an address carrying a credential is refused, because it would put the
# credential in every process list and log line that names the address.
#
# --expect-version is required and is compared with the version the consumer
# RESOLVED, inside the consumer's own build: a consumer that resolved another
# version compiled against another SDK, whatever it resolved it from.
#
# Exit codes: 0 = the cold consumer resolved this version from the named
# repository, compiled and passed its own laws; 1 = refused or failed;
# 2 = usage error.

set -Eeuo pipefail

repo_root="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd)"

REPOSITORY=""
EXPECT_VERSION=""
OUT_FILE=""

usage() {
    # The header is printed as it is written, up to the first line that is
    # not a comment. A hardcoded line range goes stale the moment the text
    # grows, and a stale range truncates the instructions in silence.
    awk 'NR > 1 { if ($0 !~ /^#/) exit; sub(/^# ?/, ""); print }' "${BASH_SOURCE[0]}"
    exit 2
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --repository)     REPOSITORY="${2:-}"; shift 2 ;;
        --expect-version) EXPECT_VERSION="${2:-}"; shift 2 ;;
        --out)            OUT_FILE="${2:-}"; shift 2 ;;
        -h|--help)        usage ;;
        *)
            printf 'verify-cold-consumer: unknown argument %s\n' "$1" >&2
            usage
            ;;
    esac
done

if [[ -z "$REPOSITORY" || -z "$EXPECT_VERSION" ]]; then
    printf 'verify-cold-consumer: --repository and --expect-version are both required\n' >&2
    usage
fi

# ── the destination ───────────────────────────────────────────────────────────
#
# Checked before anything is built, because an address is a place bytes
# travel to, and an address with a credential in it would carry that
# credential into the build's command line and its reports. The consumer
# this gate runs needs no credential of its own: the bytes it resolves are
# the public ones a consumer of the SDK resolves.

check_destination() {
    local url="$1" scheme authority host
    scheme="${url%%://*}"
    [[ "$scheme" != "$url" ]] || {
        printf 'verify-cold-consumer: the repository %s names no scheme, so nothing resolves from it\n' "$url" >&2
        exit 2
    }
    authority="${url#*://}"
    authority="${authority%%/*}"
    if [[ "$authority" == *"@"* ]]; then
        printf 'verify-cold-consumer: the repository address carries a credential in it; credentials travel in the environment, never in an address\n' >&2
        exit 2
    fi
    host="${authority%%:*}"
    case "$scheme" in
        https) ;;
        http)
            case "$host" in
                127.0.0.1|localhost|\[::1\]) ;;
                *)
                    printf 'verify-cold-consumer: the repository %s is http on a non-loopback host; only https, or http on loopback for a local double, is a destination\n' "$url" >&2
                    exit 2
                    ;;
            esac
            ;;
        *)
            printf 'verify-cold-consumer: the repository %s uses the scheme %s; https (or loopback http) is the only destination this gate knows\n' "$url" "$scheme" >&2
            exit 2
            ;;
    esac
}

check_destination "$REPOSITORY"

# ── the cold room ─────────────────────────────────────────────────────────────
#
# Two throwaway directories, both deleted with the run: the consumer's own
# isolated copy (no build state of any earlier build travels into it, so the
# build RESOLVES instead of finding itself up to date) and the Gradle user
# home, which starts empty and carries nothing of the candidate — nor of
# anything else — into the resolution.

CONSUMER_SOURCES="$repo_root/examples/example-service-client"
if [[ ! -d "$CONSUMER_SOURCES/src" ]]; then
    printf 'verify-cold-consumer: the consumer sources are missing at %s\n' \
        "$CONSUMER_SOURCES" >&2
    exit 2
fi

WORK="$(mktemp -d "${TMPDIR:-/tmp}/pipelinek-cold-consumer.XXXXXX")"
FRESH_HOME="$WORK/gradle-user-home"
CONSUMER="$WORK/consumer"
MEASUREMENT="$WORK/identity-measurement.txt"
BUILD_LOG="$WORK/consumer.log"

cleanup() {
    case "$WORK" in
        /tmp/*|/var/tmp/*|"${TMPDIR:-/tmp}"/*) rm -rf -- "$WORK" ;;
        *) printf 'verify-cold-consumer: refusing to delete %s\n' "$WORK" >&2 ;;
    esac
}
trap cleanup EXIT

mkdir -p -- "$FRESH_HOME" "$CONSUMER"
cp -r "$CONSUMER_SOURCES/src" "$CONSUMER/"
cp "$CONSUMER_SOURCES/build.gradle.kts" "$CONSUMER_SOURCES/settings.gradle.kts" "$CONSUMER/"
cp "$repo_root/.tool-versions" "$CONSUMER/"

row() {
    printf 'cold-consumer: %s\n' "$1"
}

fail() {
    printf 'verify-cold-consumer: %s\n' "$1" >&2
    printf 'COLD-CONSUMER: FAIL\n'
    exit 1
}

row "repository $REPOSITORY"
row "expected version $EXPECT_VERSION"
row "gradle user home $FRESH_HOME (empty, created for this run)"

# ── resolve, compile, and the consumer's own laws ─────────────────────────────
#
# installDist is the build that compiles the consumer and runs both of its
# laws: the runtime classpath must carry no server, provider or Jenkins, and
# every resolved SDK artifact must be the bytes the repository declares, at
# the version asked for. The repository under test is a URL here: the
# consumer build reads the declared digests from the repository's own
# sidecars over the network, because a digest read from a local copy would
# measure the copy. The wrapper and the plugins resolve into the fresh home
# too — cold means cold for the candidate, and the home holds nothing else
# either, so nothing the resolution answers with was remembered by an
# earlier build of anything.

if ! GRADLE_USER_HOME="$FRESH_HOME" \
    "$repo_root/pipelinek/gradlew" --console=plain --no-daemon -g "$FRESH_HOME" \
    -p "$CONSUMER" installDist \
    -PsdkRepo="$REPOSITORY" \
    -PsdkVersion="$EXPECT_VERSION" \
    -PidentityMeasurement="$MEASUREMENT" \
    > "$BUILD_LOG" 2>&1; then
    tail -30 "$BUILD_LOG" >&2
    fail "the cold consumer could not resolve version $EXPECT_VERSION from $REPOSITORY, compile against it and pass its own laws"
fi

sed -n 's/^consumer: /cold-consumer: /p' "$BUILD_LOG"

# ── the measurement ───────────────────────────────────────────────────────────
#
# The receipt carries what the consumer MEASURED — the version it resolved,
# how many artifacts matched the digests the repository declares, and the
# digest of the client artifact it ran with — and a receipt without them is
# refused before it is written: a receipt that says nothing measured reads
# like a green. The resolved version is compared here, against the version
# the caller named, because the caller's question is about THIS candidate:
# a consumer that resolved another version resolved another SDK, and the
# promotion that asked about this candidate must not accept its answer.

MATCHED="$(sed -n 's/^artifacts_matched=//p' "$MEASUREMENT" 2>/dev/null | head -1)"
CLIENT_DIGEST="$(sed -n 's/^client_digest=//p' "$MEASUREMENT" 2>/dev/null | head -1)"
RESOLVED_VERSION="$(sed -n 's/^resolved_version=//p' "$MEASUREMENT" 2>/dev/null | head -1)"

[[ "$MATCHED" =~ ^[0-9]+$ && "$MATCHED" -gt 0 ]] \
    || fail "the cold consumer resolved no artifact whose digest the repository declares; there is nothing to receipt"
[[ "$CLIENT_DIGEST" =~ ^[0-9a-f]{64}$ ]] \
    || fail "the cold consumer's measurement carries no digest of the client artifact it ran with"
[[ -n "$RESOLVED_VERSION" ]] \
    || fail "the cold consumer's measurement carries no version it resolved; it would say nothing measured"
[[ "$RESOLVED_VERSION" == "$EXPECT_VERSION" ]] \
    || fail "the cold consumer resolved version $RESOLVED_VERSION from $REPOSITORY and this candidate is $EXPECT_VERSION; another version is another SDK"

row "resolved version $RESOLVED_VERSION from $REPOSITORY"
row "$MATCHED artifact(s) match the digests the repository declares"

if [[ -n "$OUT_FILE" ]]; then
    mkdir -p -- "$(dirname -- "$OUT_FILE")"
    {
        printf 'cold_consumer=1\n'
        printf 'sdk_version=%s\n' "$RESOLVED_VERSION"
        printf 'sdk_requested_version=%s\n' "$EXPECT_VERSION"
        printf 'repository=%s\n' "$REPOSITORY"
        printf 'artifacts_matched=%s\n' "$MATCHED"
        printf 'client_digest=%s\n' "$CLIENT_DIGEST"
        printf 'cache=cold\n'
    } > "$OUT_FILE"
fi

printf 'COLD-CONSUMER: PASS\n'
