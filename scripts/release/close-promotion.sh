#!/usr/bin/env bash
# close-promotion.sh — a promotion is DONE only when the SDK is published
# to Central, verified there, and resolvable by a consumer who holds nothing.
#
# THE DEFECT THIS FILE CLOSES
#
#   A promotion could report success after checking only the GitHub release:
#   the tag was signed, the assets were complete and concordant, and nothing
#   in the path asked whether the Maven publication — the bytes a consumer
#   resolves by coordinates — had happened at all, let alone whether the
#   version resolves somewhere a consumer can reach. The user of the SDK
#   resolves from Central, so a promotion that ends at the GitHub attachments
#   ends before the product is usable: everything CHECKED, nothing CONSUMED.
#
# WHAT DONE MEANS HERE
#
#   This script is the last step of a promotion, and it declares DONE only
#   when every row below is a fact it measured or read from the receipt that
#   measured it:
#
#     1. the GitHub release is PUBLISHED (the verdict of
#        publish-github-release.sh — the check that already existed, kept,
#        because it is necessary and was never sufficient);
#     2. Central holds the publication VERIFIED: the receipt of
#        upload-sdk-bundle.sh says PUBLISHED_VERIFIED for THIS candidate,
#        THIS version and THESE destinations, which means the Portal
#        published the deployment and every artifact the manifest declares
#        was downloaded from the repository with the manifest's digest;
#     3. a COLD consumer — an isolated copy resolving with a Gradle
#        user home that did not exist before the run, so no cache of the
#        candidate anywhere on this machine can answer for it — resolved
#        THIS version from THE SAME repository and compiled against it
#        (scripts/release/verify-cold-consumer.sh, exactly once per
#        candidate and destination: a pass recorded in the journal is
#        reused, never re-run).
#
#   Anything else — a verdict that does not say PUBLISHED, a receipt in any
#   other state, a binding that names another candidate, a consumer that
#   resolved another version or did not compile — ends the run NOT DONE,
#   with the row that is red named in the verdict. A promotion that could
#   not measure a row has not passed it: NOT DONE is also the answer when
#   the measurement could not be made.
#
# PREPARE AND PROMOTE: TWO AUTHORIZATIONS, TWO VERDICTS
#
#   Preparing a candidate and promoting its channel are different acts,
#   authorized by different facts, and this script carries both under one
#   --mode:
#
#     --mode prepare: an explicit authorization artifact
#       (--prepare-authorization) binds the signed candidate by its
#       candidate_id, its version and the digest of the Maven manifest that
#       names it — the fingerprint of the exact bytes. That artifact alone
#       authorizes uploading the candidate to Central and verifying it
#       there (publication, complete inventory, signatures, download, and
#       the cold consumer below). It declares no GA and advances no
#       channel: its verdict word is PREPARED, never DONE. The GitHub
#       release verdict is not consulted in this mode at all — a draft,
#       or any other GitHub release state, never authorizes preparing.
#
#     --mode promote (the default): the existing close. The GitHub verdict
#       must identify this version PUBLISHED with prerelease=0 — observed
#       public GA — before Central is asked, and the Central receipt and
#       cold-consumer journal the preparation left behind are reused, so
#       promoting never uploads twice. Its verdict word is DONE.
#
#   The two artifacts are mutually exclusive: prepare refuses a
#   --github-verdict and promote refuses a --prepare-authorization, both as
#   usage errors, so no run can be read as authorized by the wrong fact.
#   Everything past authorization — the uploader's durable intent and
#   single submission, the bound receipt, the journalled consumer — is
#   the same machinery in both modes: an ambiguous Portal answer leaves
#   the recorded intent standing and forbids another automatic submission,
#   and a resume reuses the same deployment instead of posting again.
#
#   A consumer of the receipts (the release harness) reads the words as
#   they are written: PREPARED means the candidate is verified on Central
#   and consumable by coordinates, and nothing more — no channel, tag or
#   `latest` advances on PREPARED; only DONE, with observed GA behind it,
#   closes the promotion.
#
# THE MIRROR KEEPS ITS OWN VERDICT
#
#   The GitHub Packages mirror serves the same bytes under the same
#   coordinates, and it is NOT a substitute for Central in either direction:
#   a mirror that serves the version does not prove Central does, and a
#   Central publication does not prove the mirror does. Its verdict is read
#   here (--mirror-verdict — a file that says PASS or FAIL as a word of its
#   own, as the channels' verdicts do), declared in this script's verdict,
#   and decides nothing: a failed mirror stays visible on a DONE promotion,
#   and a passed mirror never rescues a failed Central. Two channels, two
#   answers, one of them mandatory.
#
# RESUMPTION, WITHOUT REPUBLISHING ANYTHING
#
#   The promotion can be interrupted anywhere, and resuming it must redo
#   nothing that already happened successfully:
#
#     - Central: the receipt is the journal. A receipt that already says
#       PUBLISHED_VERIFIED for this candidate, version and destinations is
#       REUSED — this script does not invoke the uploader again at all. Any
#       other receipt goes back through upload-sdk-bundle.sh, which resumes
#       its own deployment from the receipt (intent recorded before the
#       POST, poll or reconcile after it) and never posts twice for the
#       same version and bytes. This script adds no second upload logic:
#       the uploader is the one publisher, invoked as a sibling.
#     - The cold consumer runs exactly once per candidate and destination
#       successfully: its executions are journalled (--journal), and a
#       journalled PASS whose receipt still stands is reused. A failure is
#       journalled too and may be re-run — a red consumer is not a consumer
#       that ran successfully once, and refusing to re-ask would leave the
#       promotion NOT DONE forever on a transient answer.
#
#   The whole run is serialized on the journal: two closings of the same
#   promotion at once would each see no journalled pass and run the consumer
#   twice, which is exactly the duplication the journal exists to prevent.
#
# WHERE IT SITS IN A PROMOTION
#
#   After the stable tag (promote-stable.sh) and after the GitHub release
#   for it (publish-github-release.sh): the tag exists, the release is
#   published, the certification admitted the candidate, and only then does
#   this script close the channel. It publishes nothing to GitHub and cuts
#   no tag; its only publication is the Central one it drives through the
#   uploader, under the admission verdict named here.
#
# Usage:
#   close-promotion.sh --candidate-id <sha256:...> --version <v> \
#       --mode <prepare|promote> \
#       (--github-verdict <file> | --prepare-authorization <file>) \
#       --bundle <dir> --verdict <file> \
#       --manifest <file> --url <portal upload url> \
#       --repository <central repository url> --central-receipt <file> \
#       --journal <file> --out <verdict file> \
#       [--deployment <name>] [--consumer-receipt <file>] \
#       [--mirror-verdict <file>] \
#       [--timeout-seconds <n>] [--poll-interval-seconds <n>] \
#       [--verify-timeout-seconds <n>]
#
# --mode promote (the default) requires --github-verdict and refuses
# --prepare-authorization; --mode prepare requires
# --prepare-authorization and refuses --github-verdict. The authorization
# artifact's first line names what it authorizes, bound to the bytes:
#   prepare-authorization: AUTHORIZED candidate_id=sha256:<hex> \
#       version=<v> manifest_sha256=<hex>
# where manifest_sha256 is the digest of the --manifest file itself.
#
# --candidate-id binds every row: the receipt must name it, the manifest
# must be its publication, and the cold consumer must resolve its version.
# A receipt that names another candidate is another publication's receipt,
# and reusing it would close THIS promotion with ANOTHER promotion's proof.
#
# Exit codes: 0 = DONE in promote mode (GitHub published, Central
# verified, cold consumer passed; the mirror's verdict declared either
# way) or PREPARED in prepare mode (candidate authorized by its artifact,
# Central verified, cold consumer passed — no GA declared); 1 = NOT DONE,
# with the red row named in the verdict; 2 = usage error.

set -Eeuo pipefail

script_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"

MODE="promote"
CANDIDATE_ID=""
VERSION=""
GITHUB_VERDICT=""
PREPARE_AUTHORIZATION=""
BUNDLE=""
VERDICT=""
MANIFEST=""
PORTAL_URL=""
REPOSITORY_URL=""
DEPLOYMENT=""
CENTRAL_RECEIPT=""
JOURNAL=""
CONSUMER_RECEIPT=""
MIRROR_VERDICT=""
OUT_FILE=""
TIMEOUT_SECONDS=""
POLL_INTERVAL_SECONDS=""
VERIFY_TIMEOUT_SECONDS=""

usage() {
    # The header is printed as it is written, up to the first line that is
    # not a comment. A hardcoded line range goes stale the moment the text
    # grows, and a stale range truncates the instructions in silence.
    awk 'NR > 1 { if ($0 !~ /^#/) exit; sub(/^# ?/, ""); print }' "${BASH_SOURCE[0]}"
    exit 2
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --mode)                  MODE="${2:-}"; shift 2 ;;
        --candidate-id)          CANDIDATE_ID="${2:-}"; shift 2 ;;
        --version)               VERSION="${2:-}"; shift 2 ;;
        --github-verdict)        GITHUB_VERDICT="${2:-}"; shift 2 ;;
        --prepare-authorization) PREPARE_AUTHORIZATION="${2:-}"; shift 2 ;;
        --bundle)                BUNDLE="${2:-}"; shift 2 ;;
        --verdict)               VERDICT="${2:-}"; shift 2 ;;
        --manifest)              MANIFEST="${2:-}"; shift 2 ;;
        --url)                   PORTAL_URL="${2:-}"; shift 2 ;;
        --repository)            REPOSITORY_URL="${2:-}"; shift 2 ;;
        --deployment)            DEPLOYMENT="${2:-}"; shift 2 ;;
        --central-receipt)       CENTRAL_RECEIPT="${2:-}"; shift 2 ;;
        --journal)               JOURNAL="${2:-}"; shift 2 ;;
        --consumer-receipt)      CONSUMER_RECEIPT="${2:-}"; shift 2 ;;
        --mirror-verdict)        MIRROR_VERDICT="${2:-}"; shift 2 ;;
        --out)                   OUT_FILE="${2:-}"; shift 2 ;;
        --timeout-seconds)       TIMEOUT_SECONDS="${2:-}"; shift 2 ;;
        --poll-interval-seconds) POLL_INTERVAL_SECONDS="${2:-}"; shift 2 ;;
        --verify-timeout-seconds) VERIFY_TIMEOUT_SECONDS="${2:-}"; shift 2 ;;
        -h|--help)               usage ;;
        *)
            printf 'close-promotion: unknown argument %s\n' "$1" >&2
            usage
            ;;
    esac
done

if [[ -z "$CANDIDATE_ID" || -z "$VERSION" || -z "$BUNDLE" \
   || -z "$VERDICT" || -z "$MANIFEST" || -z "$PORTAL_URL" || -z "$REPOSITORY_URL" \
   || -z "$CENTRAL_RECEIPT" || -z "$JOURNAL" || -z "$OUT_FILE" ]]; then
    printf 'close-promotion: --candidate-id, --version, --bundle, --verdict, --manifest, --url, --repository, --central-receipt, --journal and --out are all required\n' >&2
    usage
fi

# The mode decides which fact authorizes the run, and the other fact's
# artifact is refused outright: a prepare that also carried a GitHub
# verdict could be misread as GA-authorized, and a promote that also
# carried a candidate authorization could be misread as needing none.
case "$MODE" in
    promote)
        if [[ -z "$GITHUB_VERDICT" ]]; then
            printf 'close-promotion: --mode promote requires --github-verdict (the observed public GA)\n' >&2
            usage
        fi
        if [[ -n "$PREPARE_AUTHORIZATION" ]]; then
            printf 'close-promotion: --mode promote refuses --prepare-authorization; a candidate authorization authorizes preparing, never promoting\n' >&2
            usage
        fi
        ;;
    prepare)
        if [[ -z "$PREPARE_AUTHORIZATION" ]]; then
            printf 'close-promotion: --mode prepare requires --prepare-authorization (the explicit authorization of this signed candidate)\n' >&2
            usage
        fi
        if [[ -n "$GITHUB_VERDICT" ]]; then
            printf 'close-promotion: --mode prepare refuses --github-verdict; preparing is authorized by the candidate artifact alone, and no GitHub release state — draft included — authorizes it\n' >&2
            usage
        fi
        ;;
    *)
        printf 'close-promotion: --mode must be prepare or promote, got %s\n' "$MODE" >&2
        usage
        ;;
esac

# CandidateId serializes as sha256:<hex>. Accept both that canonical form
# and a bare legacy digest at the boundary, comparing only the digest.
CANDIDATE_BARE="${CANDIDATE_ID#sha256:}"
if ! grep -Eq '^[0-9a-f]{64}$' <<< "$CANDIDATE_BARE"; then
    printf 'close-promotion: --candidate-id must be sha256:<64 hex>, got %s\n' "$CANDIDATE_ID" >&2
    exit 2
fi
CANDIDATE_ID="sha256:${CANDIDATE_BARE}"

[[ -n "$DEPLOYMENT" ]] || DEPLOYMENT="pipelinek-${VERSION}"
[[ -n "$CONSUMER_RECEIPT" ]] || CONSUMER_RECEIPT="${JOURNAL}.cold-consumer.txt"

for value_name in TIMEOUT_SECONDS POLL_INTERVAL_SECONDS VERIFY_TIMEOUT_SECONDS; do
    value="${!value_name}"
    if [[ -n "$value" ]] && { [[ ! "$value" =~ ^[0-9]+$ ]] || [[ "$value" -lt 1 ]]; }; then
        printf 'close-promotion: --%s must be a positive integer, got %s\n' \
            "$(printf '%s' "$value_name" | tr '[:upper:]' '[:lower:]' | tr '_' '-')" "$value" >&2
        exit 2
    fi
done

# The inputs this promotion is judged against must exist before anything is
# measured: a missing bundle, verdict or manifest is an operator error to
# name, not a NOT DONE to write around. The verdicts' CONTENT is judged
# below, and judged as rows of the promotion, not as usage.
REQUIRED_FILES=("$VERDICT" "$MANIFEST")
[[ "$MODE" != "promote" ]] || REQUIRED_FILES=("$GITHUB_VERDICT" "${REQUIRED_FILES[@]}")
[[ "$MODE" != "prepare" ]] || REQUIRED_FILES=("$PREPARE_AUTHORIZATION" "${REQUIRED_FILES[@]}")
for required in "${REQUIRED_FILES[@]}"; do
    if [[ ! -f "$required" ]]; then
        printf 'close-promotion: the file %s does not exist, so nothing can be judged against it\n' "$required" >&2
        exit 2
    fi
done
if [[ ! -d "$BUNDLE" ]]; then
    printf 'close-promotion: the bundle %s is not a directory, so there is nothing to publish\n' "$BUNDLE" >&2
    exit 2
fi
if [[ -n "$MIRROR_VERDICT" && ! -f "$MIRROR_VERDICT" ]]; then
    printf 'close-promotion: the mirror verdict %s does not exist\n' "$MIRROR_VERDICT" >&2
    exit 2
fi

# Destinations are named, never discovered: an address with a credential in
# it would carry that credential into command lines and logs, and an http
# address off loopback would carry the publication — and the consumer's
# whole resolution — in clear. The uploader re-checks its own destinations;
# this is the same refusal at the door that decides DONE.
check_destination() {
    local url="$1" what="$2" scheme authority host
    scheme="${url%%://*}"
    if [[ "$scheme" == "$url" ]]; then
        printf 'close-promotion: the %s address %s names no scheme\n' "$what" "$url" >&2
        exit 2
    fi
    authority="${url#*://}"
    authority="${authority%%/*}"
    if [[ "$authority" == *"@"* ]]; then
        printf 'close-promotion: the %s address carries a credential in it; credentials travel in the environment, never in an address\n' "$what" >&2
        exit 2
    fi
    host="${authority%%:*}"
    case "$scheme" in
        https) ;;
        http)
            case "$host" in
                127.0.0.1|localhost|\[::1\]) ;;
                *)
                    printf 'close-promotion: the %s address %s is http on a non-loopback host; only https, or http on loopback for a local double, is a destination\n' "$what" "$url" >&2
                    exit 2
                    ;;
            esac
            ;;
        *)
            printf 'close-promotion: the %s address %s uses the scheme %s; https (or loopback http) is the only destination this script knows\n' "$what" "$url" "$scheme" >&2
            exit 2
            ;;
    esac
}

check_destination "$PORTAL_URL" "portal"
check_destination "$REPOSITORY_URL" "repository"

# A trailing slash is spelling, not identity: the receipt records the
# repository as the uploader was given it, and a comparison that treated
# ".../maven2" and ".../maven2/" as different repositories would refuse a
# reuse that is the same destination, twice.
normalize_url() {
    local url="$1"
    while [[ "$url" == */ && "$url" != *:// ]]; do
        url="${url%/}"
    done
    printf '%s' "$url"
}

REPOSITORY_NORM="$(normalize_url "$REPOSITORY_URL")"
PORTAL_NORM="$(normalize_url "$PORTAL_URL")"

mkdir -p -- "$(dirname -- "$OUT_FILE")" "$(dirname -- "$CENTRAL_RECEIPT")" \
    "$(dirname -- "$JOURNAL")" "$(dirname -- "$CONSUMER_RECEIPT")"
touch -- "$JOURNAL"

# ── serialize on the journal ──────────────────────────────────────────────────
#
# The journal is read and appended by this script alone per promotion, and
# the read-check-run sequence it protects is exactly the one two concurrent
# closings would race: both observe "no journalled pass", both run the cold
# consumer, and the candidate gets two. The lock is held for the whole run,
# so the second closing waits and then reuses what the first recorded.

exec 9>"${JOURNAL}.lock"
flock -x 9

SCRATCH="$(mktemp -d "${TMPDIR:-/tmp}/close-promotion.XXXXXX")"
trap 'rm -rf -- "$SCRATCH"' EXIT

# ── the verdict ───────────────────────────────────────────────────────────────
#
# Written on EVERY exit past this point, DONE or NOT DONE alike: a refusal
# that leaves no verdict leaves the next reader to guess which row was red.
# The mirror row is written last and decides nothing; it is here so that a
# DONE promotion never reads as a promotion whose every channel passed.

GITHUB_STATE="NOT_RUN"
AUTH_STATE="NOT_RUN"
CENTRAL_STATE="NOT_RUN"
CENTRAL_DETAIL=""
COLD_STATE="NOT_RUN"
COLD_DETAIL=""
MIRROR_STATE="NOT_DECLARED"
REASON=""

if [[ -n "$MIRROR_VERDICT" ]]; then
    if grep -qw "FAIL" "$MIRROR_VERDICT" 2>/dev/null; then
        MIRROR_STATE="FAIL"
    elif grep -qw "PASS" "$MIRROR_VERDICT" 2>/dev/null; then
        MIRROR_STATE="PASS"
    else
        MIRROR_STATE="FAIL"
    fi
fi

finish() {
    local done_word="$1" code="$2"
    {
        printf 'promotion: %s candidate_id=%s version=%s\n' "$done_word" "$CANDIDATE_ID" "$VERSION"
        printf 'mode: %s\n' "$MODE"
        printf 'github-release: %s\n' "$GITHUB_STATE"
        printf 'prepare-authorization: %s\n' "$AUTH_STATE"
        printf 'central: %s%s\n' "$CENTRAL_STATE" "${CENTRAL_DETAIL:+ $CENTRAL_DETAIL}"
        printf 'cold-consumer: %s%s\n' "$COLD_STATE" "${COLD_DETAIL:+ $COLD_DETAIL}"
        printf 'mirror: %s (independent verdict; does not decide DONE)\n' "$MIRROR_STATE"
        [[ -z "$REASON" ]] || printf 'reason: %s\n' "$REASON"
    } > "$OUT_FILE"
    cat "$OUT_FILE"
    if [[ "$done_word" == "DONE" ]]; then
        printf 'close-promotion: DONE — GitHub published, Central verified, cold consumer passed (mirror: %s)\n' "$MIRROR_STATE"
    elif [[ "$done_word" == "PREPARED" ]]; then
        printf 'close-promotion: PREPARED — candidate authorized, Central verified, cold consumer passed; no GA declared and no channel advanced (mirror: %s)\n' "$MIRROR_STATE"
    else
        printf 'close-promotion: NOT DONE — %s\n' "$REASON" >&2
    fi
    exit "$code"
}

# ── 1. authorization: observed GA (promote) or the candidate artifact ───────
#
# Promote: the verdict of publish-github-release.sh, read as it was
# written: its first line names the tag it published. A promotion whose
# GitHub release is not published is incomplete before Central is even
# asked — publishing the version to Central first would put the consumable
# bytes ahead of the release that names them, in that order and on purpose.
# Only the stable GitHub verdict for this version may authorize promoting.
#
# Prepare: the GitHub verdict is not consulted at all. What authorizes
# preparing is the explicit authorization artifact, bound to this
# candidate, this version and the digest of this manifest — checked after
# the manifest binding below, where that digest is measured. A draft (or
# its absence) says nothing either way, by construction.

if [[ "$MODE" == "promote" ]]; then
    AUTH_STATE="NOT_REQUIRED"
    if awk -v tag="tag=v$VERSION" 'NR == 1 { ok = ($1 == "github-release:" &&
            $2 == "PUBLISHED" && $3 == tag && $4 == "prerelease=0") }
            END { exit !ok }' "$GITHUB_VERDICT"; then
        GITHUB_STATE="PUBLISHED"
    else
        GITHUB_STATE="NOT_PUBLISHED"
        REASON="the GitHub verdict does not identify this published stable version; the promotion stops before Central, because the stable release is the thing Central publication serves"
        finish "NOT DONE" 1
    fi
else
    GITHUB_STATE="NOT_REQUIRED"
fi

# Resume is subject to the same current admission as an initial submission.
if ! grep -q "maven publication ADMITTED:" "$VERDICT" ||
   grep -qE "maven publication (REFUSED|REJECTED)" "$VERDICT"; then
    REASON="the current Maven verdict does not admit publication"
    finish "NOT DONE" 1
fi
if ! python3 - "$MANIFEST" "$CANDIDATE_BARE" "$VERSION" <<'PY'
import json, sys
with open(sys.argv[1], encoding="utf-8") as handle:
    doc = json.load(handle)
if not (isinstance(doc, dict) and doc.get("candidate_id") in (sys.argv[2], "sha256:" + sys.argv[2])
        and doc.get("product_version") == sys.argv[3]):
    sys.exit(1)
PY
then
    CENTRAL_STATE="CONFLICT"
    REASON="the Maven manifest does not describe this candidate and version"
    finish "NOT DONE" 1
fi
MANIFEST_DIGEST="$(sha256sum "$MANIFEST" | cut -d' ' -f1)"

# The candidate authorization, bound to the exact bytes: its first line
# must name AUTHORIZED for this candidate, this version and this
# manifest's digest. An artifact naming another candidate, another
# version or another manifest authorizes another preparation, and a
# missing or illegible one authorizes nothing — preparing stops before
# Central is asked, exactly as promoting stops without observed GA.
if [[ "$MODE" == "prepare" ]]; then
    if awk -v candidate="candidate_id=$CANDIDATE_ID" -v version="version=$VERSION" \
            -v manifest="manifest_sha256=$MANIFEST_DIGEST" \
            'NR == 1 { ok = ($1 == "prepare-authorization:" && $2 == "AUTHORIZED" &&
                    $3 == candidate && $4 == version && $5 == manifest) }
             END { exit !ok }' "$PREPARE_AUTHORIZATION"; then
        AUTH_STATE="AUTHORIZED"
    else
        AUTH_STATE="REFUSED"
        REASON="the prepare authorization does not AUTHORIZE this candidate, this version and this manifest digest; without that explicit artifact nothing is prepared, and no GitHub release state substitutes for it"
        finish "NOT DONE" 1
    fi
fi

# ── 2. Central, through the one uploader ──────────────────────────────────────
#
# The receipt is read first, and bound before it is believed: status alone
# proves nothing about WHICH publication it describes. A receipt naming
# another candidate, another version or another destination is another
# publication's receipt, and closing this promotion with it would declare
# DONE on bytes nobody published for this candidate. A bound, verified
# receipt is reused WITHOUT invoking the uploader: nothing is reposted,
# repolled or redownloaded, because the downloads it already checked are
# the fact and the cold consumer below asks the repository again, from
# nothing, in any case. Anything else goes through upload-sdk-bundle.sh —
# the one publisher — which resumes its own deployment from the same receipt
# and never posts twice for the same version and bytes.

receipt_fields() {
    # Prints: status <TAB> candidateId <TAB> productVersion <TAB>
    # repositoryUrl <TAB> destination <TAB> manifestSha256 <TAB> deploymentId — or nothing, and a
    # non-zero status, when the receipt cannot be read as the document the
    # uploader writes. A receipt this script cannot read is a receipt it
    # must not guess at.
    python3 - "$CENTRAL_RECEIPT" <<'PY'
import json, sys
try:
    with open(sys.argv[1], encoding="utf-8") as fh:
        doc = json.load(fh)
except (OSError, ValueError):
    sys.exit(1)
if not isinstance(doc, dict) or doc.get("schema") != "pipelinek-central-publication-receipt-1":
    sys.exit(1)
def field(name):
    value = doc.get(name)
    return "" if value is None else str(value)
print("\t".join(field(n) for n in
                ("status", "candidateId", "productVersion",
                 "repositoryUrl", "destination", "manifestSha256", "deploymentId")))
PY
}

central_verified() {
    # The receipt at $CENTRAL_RECEIPT describes THIS publication and says
    # PUBLISHED_VERIFIED. Sets CENTRAL_DETAIL on success; prints the reason
    # to $SCRATCH/central-reason.txt and returns 1 otherwise.
    local fields status candidate version repository destination manifest_digest deployment_id
    if ! fields="$(receipt_fields)"; then
        printf 'the Central receipt %s could not be read as a publication receipt' "$CENTRAL_RECEIPT" \
            > "$SCRATCH/central-reason.txt"
        return 1
    fi
    IFS=$'\t' read -r status candidate version repository destination manifest_digest deployment_id <<< "$fields"
    if [[ "${candidate#sha256:}" != "$CANDIDATE_BARE" || "$version" != "$VERSION" \
       || "$manifest_digest" != "$MANIFEST_DIGEST" \
       || "$(normalize_url "$repository")" != "$REPOSITORY_NORM" \
       || "$(normalize_url "$destination")" != "$PORTAL_NORM" ]]; then
        printf 'the Central receipt names candidate=%s version=%s repository=%s destination=%s, and this promotion is candidate=%s version=%s repository=%s destination=%s; another publication receipt or a mismatched manifest cannot authorize this publication' \
            "$candidate" "$version" "$repository" "$destination" \
            "$CANDIDATE_BARE" "$VERSION" "$REPOSITORY_URL" "$PORTAL_URL" \
            > "$SCRATCH/central-reason.txt"
        return 1
    fi
    if [[ "$status" != "PUBLISHED_VERIFIED" ]]; then
        printf 'the Central receipt says %s, not PUBLISHED_VERIFIED' "${status:-<empty>}" \
            > "$SCRATCH/central-reason.txt"
        CENTRAL_RECEIPT_STATUS="$status"
        return 1
    fi
    if [[ -z "$deployment_id" ]]; then
        printf 'another publication receipt is needed: the deployment id is missing' > "$SCRATCH/central-reason.txt"
        return 1
    fi
    CENTRAL_DETAIL="deployment=${deployment_id:-<none>} receipt=${CENTRAL_RECEIPT}"
    return 0
}

CENTRAL_RECEIPT_STATUS=""

if [[ -f "$CENTRAL_RECEIPT" ]] && central_verified; then
    CENTRAL_STATE="PUBLISHED_VERIFIED"
    CENTRAL_DETAIL="reused ${CENTRAL_DETAIL}"
else
    # A bound receipt in any other state is resumable by the uploader; an
    # unbound one is a conflict it will refuse by name. Either way the
    # uploader, never this script, speaks to the Portal.
    if [[ -f "$CENTRAL_RECEIPT" ]]; then
        # Distinguish "someone else's receipt" from "ours, unfinished": the
        # first must not be driven through an upload that would fail on the
        # conflict after re-verifying a whole bundle. central_verified left
        # the reason; a status was recorded only when the binding matched.
        if [[ -z "$CENTRAL_RECEIPT_STATUS" && -s "$SCRATCH/central-reason.txt" ]] \
           && grep -q "another publication receipt" "$SCRATCH/central-reason.txt"; then
            CENTRAL_STATE="CONFLICT"
            REASON="$(cat "$SCRATCH/central-reason.txt")"
            finish "NOT DONE" 1
        fi
    fi

    # A different byte prevents promotion, before anything travels: every
    # artifact the manifest declares must be present in the bundle with the
    # manifest's digest. The admission verdict above judged a bundle measured
    # when it was written; this check judges the bytes that are about to
    # travel, so a bundle rebuilt, restored wrongly, or left over from
    # another candidate in the reusable staging directory is refused here
    # and never uploaded. (A verified receipt reused above travels nothing,
    # and needs no such check.)
    if ! python3 - "$MANIFEST" "$BUNDLE" > "$SCRATCH/bundle-check.txt" 2>&1 <<'PY'
import hashlib
import json
import pathlib
import sys

manifest_path = pathlib.Path(sys.argv[1])
bundle = pathlib.Path(sys.argv[2])

def refuse(message):
    print(message.replace("\n", " "), file=sys.stderr)
    sys.exit(1)

try:
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
except (OSError, ValueError) as error:
    refuse(f"the manifest could not be read as JSON: {error}")
artifacts = manifest.get("artifacts") if isinstance(manifest, dict) else None
if not isinstance(artifacts, list) or not artifacts:
    refuse("the manifest declares no artifacts, so no byte can be checked against it")
for artifact in artifacts:
    if not isinstance(artifact, dict):
        refuse("the manifest carries an artifact that is not an object")
    rel = artifact.get("path")
    claimed = artifact.get("sha256")
    if not isinstance(rel, str) or not rel or rel.startswith("/") \
            or ".." in pathlib.PurePosixPath(rel).parts or "\\" in rel:
        refuse(f"the manifest artifact path {rel!r} would escape the bundle")
    target = bundle / rel
    if not target.is_file():
        refuse(f"the bundle does not carry the artifact {rel} the manifest declares")
    actual = hashlib.sha256(target.read_bytes()).hexdigest()
    if actual != claimed:
        refuse(f"a byte differs: {rel} has digest {actual}, the manifest says {claimed}")
PY
    then
        CENTRAL_STATE="CONFLICT"
        REASON="the bundle bytes do not match this candidate's Maven manifest:"
        REASON+=" $(cat "$SCRATCH/bundle-check.txt")"
        REASON+="; a different byte prevents promotion — restore the archived"
        REASON+=" package with restore-maven-candidate.sh and promote those bytes"
        finish "NOT DONE" 1
    fi

    upload_args=(
        --bundle "$BUNDLE"
        --verdict "$VERDICT"
        --url "$PORTAL_URL"
        --deployment "$DEPLOYMENT"
        --out "$CENTRAL_RECEIPT"
        --manifest "$MANIFEST"
        --repository "$REPOSITORY_URL"
    )
    [[ -z "$TIMEOUT_SECONDS" ]] || upload_args+=(--timeout-seconds "$TIMEOUT_SECONDS")
    [[ -z "$POLL_INTERVAL_SECONDS" ]] || upload_args+=(--poll-interval-seconds "$POLL_INTERVAL_SECONDS")
    [[ -z "$VERIFY_TIMEOUT_SECONDS" ]] || upload_args+=(--verify-timeout-seconds "$VERIFY_TIMEOUT_SECONDS")

    upload_log="$SCRATCH/upload.log"
    if ! bash "${script_dir}/upload-sdk-bundle.sh" "${upload_args[@]}" > "$upload_log" 2>&1; then
        sed 's/^/upload-sdk-bundle: /' "$upload_log" >&2
        CENTRAL_STATE="FAILED"
        if [[ -s "$SCRATCH/central-reason.txt" ]]; then
            REASON="Central publication did not verify: $(cat "$SCRATCH/central-reason.txt"); the uploader's verdict is above"
        else
            REASON="Central publication did not verify; the uploader refused or failed (its output above names where), and the cold consumer was not run against a repository that does not serve this version"
        fi
        finish "NOT DONE" 1
    fi

    if ! central_verified; then
        CENTRAL_STATE="FAILED"
        REASON="the uploader reported success but the receipt does not say PUBLISHED_VERIFIED for this candidate: $(cat "$SCRATCH/central-reason.txt" 2>/dev/null)"
        finish "NOT DONE" 1
    fi
    CENTRAL_STATE="PUBLISHED_VERIFIED"
    CENTRAL_DETAIL="executed ${CENTRAL_DETAIL}"
fi

printf 'close-promotion: central PUBLISHED_VERIFIED (%s)\n' "$CENTRAL_DETAIL"

# ── 3. the cold consumer, once per candidate and destination ─────────────────
#
# The journal is the record of executions: one row per completed run, keyed
# by the bare candidate and the normalized repository. A PASS row whose
# receipt still stands — it names this candidate's version, resolved from
# this repository — is reused: the consumer already resolved and compiled
# once for this candidate and this destination, and running it again would
# measure the same fact twice while claiming it measured it once. A FAIL
# row is history, not a verdict reuse: the consumer is asked again, because
# a promotion must not stay NOT DONE on a transient answer it is forbidden
# to re-ask.

journal_pass_receipt() {
    awk -v candidate="$CANDIDATE_BARE" -v destination="$REPOSITORY_NORM" '
        $1 == "cold-consumer" {
            fields["candidate_id"] = ""; fields["destination"] = ""; fields["status"] = ""; fields["receipt"] = ""
            for (i = 2; i <= NF; i++) {
                split($i, pair, "=")
                if (pair[1] in fields) fields[pair[1]] = substr($i, index($i, "=") + 1)
            }
            if (fields["candidate_id"] == candidate && fields["destination"] == destination && fields["status"] == "PASS") {
                print fields["receipt"]
            }
        }' "$JOURNAL" | tail -1
}

cold_reusable() {
    local receipt="$1"
    [[ -n "$receipt" && -f "$receipt" ]] || return 1
    grep -qx "cold_consumer=1" "$receipt" || return 1
    grep -qx "sdk_version=${VERSION}" "$receipt" || return 1
    grep -qx "sdk_requested_version=${VERSION}" "$receipt" || return 1
    grep -qx "repository=${REPOSITORY_URL}" "$receipt" \
        || grep -qx "repository=${REPOSITORY_NORM}" "$receipt" || return 1
    return 0
}

consumer_receipt_journalled="$(journal_pass_receipt)"
if cold_reusable "$consumer_receipt_journalled"; then
    COLD_STATE="PASS"
    COLD_DETAIL="reused journalled pass receipt=${consumer_receipt_journalled} repository=${REPOSITORY_URL}"
    printf 'close-promotion: cold consumer already passed for candidate %s at %s; reusing %s\n' \
        "$CANDIDATE_ID" "$REPOSITORY_URL" "$consumer_receipt_journalled"
else
    consumer_log="$SCRATCH/cold-consumer.log"
    if bash "${script_dir}/verify-cold-consumer.sh" \
        --repository "$REPOSITORY_URL" \
        --expect-version "$VERSION" \
        --out "$CONSUMER_RECEIPT" > "$consumer_log" 2>&1; then
        printf 'cold-consumer candidate_id=%s destination=%s status=PASS receipt=%s\n' \
            "$CANDIDATE_BARE" "$REPOSITORY_NORM" "$CONSUMER_RECEIPT" >> "$JOURNAL"
        COLD_STATE="PASS"
        COLD_DETAIL="executed repository=${REPOSITORY_URL} receipt=${CONSUMER_RECEIPT}"
    else
        sed 's/^/verify-cold-consumer: /' "$consumer_log" >&2
        printf 'cold-consumer candidate_id=%s destination=%s status=FAIL receipt=%s\n' \
            "$CANDIDATE_BARE" "$REPOSITORY_NORM" "$CONSUMER_RECEIPT" >> "$JOURNAL"
        COLD_STATE="FAIL"
        REASON="the cold consumer did not resolve version ${VERSION} from ${REPOSITORY_URL} and compile against it (its output above names where); Central serving the bytes is not the same fact as a consumer resolving them from nothing"
        finish "NOT DONE" 1
    fi
fi

# ── 4. closed ─────────────────────────────────────────────────────────────────
#
# Promote: GitHub published, Central verified for this candidate, and a
# consumer with nothing cached resolved this version from Central and
# compiled — DONE. Prepare: the same Central and consumer facts under the
# candidate authorization, with no GA declared — PREPARED, which closes
# nothing: promotion still has to observe the public GA and reuse what
# was prepared here. The mirror's row is in the verdict either way and
# decided none of it.

if [[ "$MODE" == "prepare" ]]; then
    finish "PREPARED" 0
else
    finish "DONE" 0
fi
