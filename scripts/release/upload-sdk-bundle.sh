#!/usr/bin/env bash
# upload-sdk-bundle.sh — publish the SIGNED bundle to Central Portal and prove
# that a consumer can resolve it.
#
# WHAT IT DOES, IN THIS ORDER, AND WHY THAT ORDER
#
#   1. refuses a destination it may not talk to, credentials that are missing
#      or unsafe, and a curl too old for the request shape below — before any
#      packaging and before any network, so an invocation that cannot succeed
#      sends nothing
#   2. refuses a verdict that does not ADMIT the publication
#   3. re-verifies the bundle: the digests and the signatures are recomputed
#   4. packages the bundle into a ZIP with the layout of a Maven repository
#   5. takes the per-destination-and-version lock and reads the receipt: a
#      receipt that names other bytes refuses the run, and a receipt that
#      already carries a deployment identifier resumes by CONSULTING that
#      deployment instead of uploading again
#   6. records the INTENT in the receipt before the POST, uploads the ZIP
#      (the only multipart part; name and publishingType travel in the query,
#      which is the shape the Portal API documents), and records the
#      deployment identifier the Portal answers with
#   7. polls the deployment until the Portal says PUBLISHED — VALIDATED is
#      not published, and a transient 404 while polling is retried, never
#      treated as success and never answered with a second POST
#   8. downloads every artifact the manifest declares from the repository
#      and compares each digest, with a bounded wait for the repository to
#      hold what the Portal published
#
# The run ends successfully ONLY at step 8 with every digest concordant. A
# portal STATUS of FAILED, a refusal, a conflict with the receipt, a missing
# manifest, a digest that never matches, or a wait that runs out all end the
# run in failure with the reason named — and the receipt says WHICH of those
# it was, so the next run resumes from the fact instead of guessing.
#
# WHY THE RECEIPT IS WRITTEN BEFORE THE POST. An accepted POST is not a
# published SDK: the Portal still has to validate and publish the deployment,
# and the process can die anywhere in between. If the intent (destination,
# version, candidate, bundle digest, deployment name) is durable before the
# bytes travel, an interruption is resumed by reconciling — adopting the
# deployment the Portal created, by its list, when the response that carried
# its identifier was lost — and never by uploading the same version twice.
# A response with no identifier is therefore an UNCERTAIN state to reconcile,
# not a success to announce and not a licence to post again blindly. Only a
# single identifier verifies an upload: several deployments under our name
# in the list, an upload response naming two identifiers, or a status
# response naming another deployment than the one queried all leave the
# receipt UNCERTAIN and pending reconciliation, with no second upload —
# identical bytes under another deployment are still another deployment.
# A status response naming no identifier verifies nothing either: queried
# by identifier and answered without one, whatever it states — published
# or failed — is pending unattributed, the receipt stays SUBMITTED
# (resumable, never closed, never reposted) until a response echoing the
# queried identifier resolves it.
#
# WHAT IT DOES NOT DO
#
# It does not decide whether the publication may happen: that decision is the
# verdict of the admission gate (`:pipeline-release:mavenPublication`, kept as
# a dependency of the `sdkUpload` task together with `sdkSigningTrustCheck`),
# and this script only reads it. It does not publish to a Maven-layout URL:
# the destination is the Portal endpoint that accepts a bundle.
#
# The credentials never reach the command line: they are read from the
# environment and handed to the transport through its configuration on
# standard input, so they do not appear in the process list. They are also
# never sent to the artifact repository of step 8: those bytes are public,
# and a credential must not follow a redirect to a host nobody chose.
#
# The destinations are limited, because an address is a place bytes and
# credentials travel to: https anywhere, or http on a loopback interface
# (where the contract test's fake Portal lives), and never an address with a
# credential embedded in it, which would put the secret in every process
# list and log line that names the address.
#
# Usage:
#   upload-sdk-bundle.sh --bundle <dir> --verdict <file> --url <url> \
#       --deployment <name> --out <receipt.json> [--manifest <file>] \
#       [--repository <url>] [--status-url <url>] \
#       [--publishing-type AUTOMATIC] [--timeout-seconds <n>] \
#       [--poll-interval-seconds <n>] [--verify-timeout-seconds <n>]
#
# --url is the Portal upload endpoint. --status-url defaults to its sibling
# (`.../upload` becomes `.../status`, and the deployments list is the other
# sibling). --repository is the Maven repository a consumer resolves the
# published bytes from. --manifest is the publication manifest whose
# digests step 8 compares; without it the Portal's word is all there is, and
# this script does not declare a success it cannot check.
#
# Exit codes: 0 = PUBLISHED and every download concordant; 1 = refused,
# failed, uncertain, or not yet published (see the receipt); 2 = usage error.

set -Eeuo pipefail

repo_root="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd)"

BUNDLE=""
VERDICT=""
URL=""
DEPLOYMENT=""
RECEIPT=""
MANIFEST=""
REPOSITORY_URL="https://repo.maven.apache.org/maven2/"
STATUS_URL=""
PUBLISHING_TYPE="AUTOMATIC"
TIMEOUT_SECONDS=1800
POLL_INTERVAL_SECONDS=20
VERIFY_TIMEOUT_SECONDS=600

TRUST_CONF="$repo_root/scripts/release/maven-signing-key.conf"
CHECKER="$repo_root/scripts/check-sdk-bundle.py"
LANDING_REPO="$repo_root/pipelinek/build/sdk-repo"
MATURITY_CONTRACT="$repo_root/pipelinek/contract/published-contract-maturity.json"
ASSETS_FILE="$repo_root/pipelinek/pipeline-release/build/candidate/published-assets.json"
USERNAME_VAR="SONATYPE_USERNAME"
PASSWORD_VAR="SONATYPE_PASSWORD"

fail() {
    printf 'upload-sdk-bundle: %s\n' "$1" >&2
    exit 1
}

usage() {
    awk 'NR > 1 { if ($0 !~ /^#/) exit; sub(/^# ?/, ""); print }' "${BASH_SOURCE[0]}"
    exit 2
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --bundle)             BUNDLE="${2:-}"; shift 2 ;;
        --verdict)            VERDICT="${2:-}"; shift 2 ;;
        --url)                URL="${2:-}"; shift 2 ;;
        --deployment)         DEPLOYMENT="${2:-}"; shift 2 ;;
        --out)                RECEIPT="${2:-}"; shift 2 ;;
        --manifest)           MANIFEST="${2:-}"; shift 2 ;;
        --repository)         REPOSITORY_URL="${2:-}"; shift 2 ;;
        --status-url)         STATUS_URL="${2:-}"; shift 2 ;;
        --publishing-type)    PUBLISHING_TYPE="${2:-}"; shift 2 ;;
        --timeout-seconds)    TIMEOUT_SECONDS="${2:-}"; shift 2 ;;
        --poll-interval-seconds) POLL_INTERVAL_SECONDS="${2:-}"; shift 2 ;;
        --verify-timeout-seconds) VERIFY_TIMEOUT_SECONDS="${2:-}"; shift 2 ;;
        -h|--help)            usage ;;
        *)
            printf 'upload-sdk-bundle: unknown argument %s\n' "$1" >&2
            usage ;;
    esac
done

if [[ -z "$BUNDLE" || -z "$VERDICT" || -z "$URL" || -z "$DEPLOYMENT" || -z "$RECEIPT" ]]; then
    printf 'upload-sdk-bundle: --bundle, --verdict, --url, --deployment and --out are all required\n' >&2
    usage
fi

for value_name in TIMEOUT_SECONDS POLL_INTERVAL_SECONDS VERIFY_TIMEOUT_SECONDS; do
    value="${!value_name}"
    if [[ ! "$value" =~ ^[0-9]+$ || "$value" -lt 1 ]]; then
        printf 'upload-sdk-bundle: --%s must be a positive integer, got %s\n' \
            "$(printf '%s' "$value_name" | tr '[:upper:]' '[:lower:]' | tr '_' '-')" "$value" >&2
        exit 2
    fi
done

SCRATCH="$(mktemp -d "${TMPDIR:-/tmp}/upload-sdk-bundle.XXXXXX")"
trap 'rm -rf -- "$SCRATCH"' EXIT

# ── 1. the destinations, the credentials, the transport ───────────────────────
#
# Checked first, because each of them refuses BEFORE anything is packaged or
# sent: a run that cannot talk to its destination, has no credential to talk
# with, or would shape the request with a curl too old for the query
# encoding has nothing to do but say so. curl 7.87 is the first release that
# encodes --url-query values; an older one would send the deployment name
# unencoded, and a name with a space or an accent would arrive corrupted.

check_destination() {
    local url="$1" what="$2" scheme authority host
    scheme="${url%%://*}"
    [[ "$scheme" != "$url" ]] || fail "the $what address $url names no scheme, so no byte is sent to it"
    authority="${url#*://}"
    authority="${authority%%/*}"
    if [[ "$authority" == *"@"* ]]; then
        fail "the $what address carries a credential in it; credentials travel in the environment, never in an address"
    fi
    host="${authority%%:*}"
    case "$scheme" in
        https) ;;
        http)
            case "$host" in
                127.0.0.1|localhost|\[::1\]) ;;
                *) fail "the $what address $url is http on a non-loopback host; only https, or http on loopback for a local double, is a destination" ;;
            esac
            ;;
        *) fail "the $what address $url uses the scheme $scheme; https (or loopback http) is the only destination this script knows" ;;
    esac
}

check_destination "$URL" "upload"
check_destination "$REPOSITORY_URL" "repository"
[[ -n "$STATUS_URL" ]] && check_destination "$STATUS_URL" "status"

# The status and deployments endpoints are siblings of the upload endpoint in
# the Portal API. Deriving them keeps one address the operator chooses, and
# one less place for two addresses to disagree about where the Portal is.
if [[ -z "$STATUS_URL" ]]; then
    case "$URL" in
        */upload) STATUS_URL="${URL%/upload}/status" ;;
        *) fail "the upload address $URL does not end in /upload, so the status address cannot be derived; name it with --status-url" ;;
    esac
fi
PORTAL_BASE="${URL%/upload}"
[[ "$PORTAL_BASE" != "$URL" ]] || PORTAL_BASE="${STATUS_URL%/status}"
DEPLOYMENTS_URL="${PORTAL_BASE}/deployments"

USERNAME="${!USERNAME_VAR:-}"
PASSWORD="${!PASSWORD_VAR:-}"
missing=()
[[ -n "$USERNAME" ]] || missing+=("$USERNAME_VAR")
[[ -n "$PASSWORD" ]] || missing+=("$PASSWORD_VAR")
if [[ ${#missing[@]} -gt 0 ]]; then
    printf 'upload-sdk-bundle: nothing was packaged and nothing was sent.\n' >&2
    printf '           the missing credentials: %s\n' "${missing[*]}" >&2
    printf '           They are read from the environment and never from a file of this\n' >&2
    printf '           repository: the account is a fact about the database of somebody\n' >&2
    printf '           else, and no byte travels without them.\n' >&2
    exit 1
fi
case "${USERNAME}${PASSWORD}" in
    *[\"\\]*|*$'\n'*|*$'\r'*)
        fail "the Portal credentials contain a quote, a backslash or a line break, which would break out of the transport configuration; refusing instead of escaping a secret"
        ;;
esac

curl_version="$(curl --version 2>/dev/null | head -1 | awk '{print $2}')"
curl_major="${curl_version%%.*}"
curl_rest="${curl_version#*.}"
curl_minor="${curl_rest%%.*}"
if [[ ! "$curl_version" =~ ^[0-9]+\.[0-9]+ ]] || (( curl_major < 7 || (curl_major == 7 && curl_minor < 87) )); then
    fail "curl $curl_version cannot encode the Portal query (--url-query needs 7.87 or later); nothing was sent"
fi
BEARER="$(printf '%s:%s' "$USERNAME" "$PASSWORD" | base64 -w0)"
unset USERNAME PASSWORD

# ── 2. the inputs and the verdict ─────────────────────────────────────────────

[[ -d "$BUNDLE" ]] || fail "the bundle $BUNDLE is not a directory, so there is nothing to upload"
[[ -f "$VERDICT" ]] || fail "the verdict $VERDICT does not exist, so no publication was admitted"
if [[ -n "$MANIFEST" && ! -f "$MANIFEST" ]]; then
    fail "the manifest $MANIFEST does not exist, so the published bytes cannot be checked against it"
fi

if grep -qE "maven publication (REFUSED|REJECTED)" "$VERDICT" 2>/dev/null; then
    printf 'upload-sdk-bundle: the publication was REFUSED, so nothing is uploaded.\n' >&2
    sed -n '1,40p' "$VERDICT" >&2
    exit 1
fi
if ! grep -q "maven publication ADMITTED:" "$VERDICT" 2>/dev/null; then
    fail "the verdict $VERDICT does not say that the publication was admitted, so nothing is uploaded"
fi

# ── 3. the bundle is re-verified, then packaged ───────────────────────────────
#
# The signatures are re-verified and the digests recomputed against the bytes
# that are about to travel, not against what a previous run measured. The
# packaging is deterministic (fixed timestamps, sorted entries), so the
# digest it produces is the identity the receipt pins: a resumed run that
# packages OTHER bytes gets a different digest and is refused as a conflict
# instead of silently publishing a second set of bytes under one version.

source "$repo_root/scripts/release/read-signing-trust.sh"

current="$(signing_current_key "$TRUST_CONF")" \
    || fail "the declaration of the Maven signing key names no current key; the bundle cannot be verified"
FINGERPRINT="${current%%|*}"
[[ -n "$FINGERPRINT" ]] || fail "the declaration of the Maven signing key names no current fingerprint"

group_path_in() {
    local repo="$1" candidate
    for candidate in dev/rubentxu/pipelinek dev/rubentxu/pipeline/v2; do
        if [[ -d "$repo/$candidate" ]]; then
            printf '%s' "$candidate"
            return 0
        fi
    done
    return 1
}

GROUP_PATH="$(group_path_in "$BUNDLE")" \
    || fail "the bundle carries no SDK group (neither dev/rubentxu/pipelinek nor the dev/rubentxu/pipeline/v2 of the releases before the rename)"
VERSION="$(find "$BUNDLE/$GROUP_PATH" -mindepth 2 -maxdepth 2 -type d -printf '%f\n' 2>/dev/null | sort -u | head -1)"
[[ -n "$VERSION" ]] || fail "the bundle holds no version, so there is nothing to upload"

checker_args=(
    --repo "$BUNDLE"
    --maturity "$MATURITY_CONTRACT"
    --version "$VERSION"
    --fingerprint "$FINGERPRINT"
)
if [[ -d "$LANDING_REPO" ]]; then
    checker_args+=(--landing-repo "$LANDING_REPO")
fi
if [[ -f "$ASSETS_FILE" ]]; then
    checker_args+=(--assets "$ASSETS_FILE")
fi
CHECK_REPORT="$SCRATCH/check-report.txt"

if ! python3 "$CHECKER" "${checker_args[@]}" > "$CHECK_REPORT" 2>&1; then
    cat "$CHECK_REPORT" >&2
    fail "the bundle does not pass its own checker, so it is not uploaded"
fi
grep -E "^(PASS|FAIL) (9|11)" "$CHECK_REPORT" || true

ZIP_DIR="$repo_root/pipelinek/build/sdk-upload"
mkdir -p -- "$ZIP_DIR"
ZIP_FILE="$ZIP_DIR/pipelinek-${VERSION}-bundle.zip"
rm -f -- "$ZIP_FILE"

find "$BUNDLE" -type f -exec env TZ=UTC touch -h -t 198001010000 {} + 2>/dev/null || true
(
    cd -- "$BUNDLE"
    find . -type f | sed 's|^\./||' | LC_ALL=C sort | zip -X -q "$ZIP_FILE" -@
) || fail "the bundle could not be packaged"

ZIP_SHA256="$(sha256sum "$ZIP_FILE" | cut -d' ' -f1)"
printf 'bundle:            %s\n' "$ZIP_FILE"
printf 'bundle sha256:     %s\n' "$ZIP_SHA256"

# ── 4. the manifest the downloads will be checked against ─────────────────────
#
# Read once, here, so the receipt can bind the publication to its candidate
# and its SDK ZIP, and so a manifest that names another version — or an
# artifact path that would escape the repository — is refused before a byte
# travels, not discovered after the Portal has published.

CANDIDATE_ID=""
SDK_ZIP_NAME=""
SDK_ZIP_SHA256=""
MANIFEST_SHA256=""
MANIFEST_BUNDLE_SHA256=""
if [[ -n "$MANIFEST" ]]; then
    MANIFEST_SHA256="$(sha256sum "$MANIFEST" | cut -d' ' -f1)"
    MANIFEST_FIELDS="$SCRATCH/manifest-fields.tsv"
    python3 - "$MANIFEST" > "$MANIFEST_FIELDS" <<'PY' || fail "the manifest $MANIFEST could not be read, so the published bytes cannot be checked"
import json, sys
with open(sys.argv[1], encoding="utf-8") as fh:
    doc = json.load(fh)
def emit(key, value):
    print(f"{key}\t{'' if value is None else value}")
emit("candidate_id", doc.get("candidate_id"))
emit("product_version", doc.get("product_version"))
sdk_zip = doc.get("sdk_zip") or {}
emit("sdk_zip_name", sdk_zip.get("name"))
emit("sdk_zip_sha256", sdk_zip.get("sha256"))
emit("bundle_sha256", doc.get("bundle_sha256"))
for artifact in doc.get("artifacts") or []:
    path = str(artifact.get("path", ""))
    if path.startswith("/") or ".." in path.split("/"):
        print(f"unsafe_path\t{path}")
PY
    while IFS=$'\t' read -r key value; do
        case "$key" in
            candidate_id) CANDIDATE_ID="$value" ;;
            product_version)
                [[ "$value" == "$VERSION" ]] || fail "the manifest names version $value and the bundle carries $VERSION; a manifest of another version checks nothing about these bytes"
                ;;
            sdk_zip_name) SDK_ZIP_NAME="$value" ;;
            sdk_zip_sha256) SDK_ZIP_SHA256="$value" ;;
            bundle_sha256) MANIFEST_BUNDLE_SHA256="$value" ;;
            unsafe_path) fail "the manifest artifact path $value would escape the repository; refusing before anything is sent" ;;
        esac
    done < "$MANIFEST_FIELDS"
    [[ -n "$CANDIDATE_ID" && -n "$MANIFEST_BUNDLE_SHA256" ]] \
        || fail "the manifest $MANIFEST names no candidate or no bundle digest, so the receipt cannot bind the publication"
fi

# ── 5. the receipt: durable intent first, then the fact of each step ──────────
#
# The receipt is JSON because it is read by the next run, not by a human
# scanning a log: one document binding destination, deployment name,
# version, candidate, SDK ZIP digest, bundle digest and deployment
# identifier, with a history of the states it passed through. It is written
# atomically (a temp file in the same directory, fsync, rename), so a kill
# in the middle of a write leaves the previous receipt intact, never half a
# document. The values travel to the writer in the environment, so a
# deployment name with a quote in it is data, not syntax.

RECEIPT_DIR="$(dirname -- "$RECEIPT")"
mkdir -p -- "$RECEIPT_DIR"

write_receipt() {
    local status="$1" deployment_id="$2" detail="$3"
    RCP_PATH="$RECEIPT" RCP_STATUS="$status" RCP_DEPLOYMENT_ID="$deployment_id" RCP_DETAIL="$detail" \
    RCP_DESTINATION="$URL" RCP_DEPLOYMENT_NAME="$DEPLOYMENT" RCP_PUBLISHING_TYPE="$PUBLISHING_TYPE" \
    RCP_VERSION="$VERSION" RCP_CANDIDATE_ID="$CANDIDATE_ID" RCP_SDK_ZIP_NAME="$SDK_ZIP_NAME" \
    RCP_SDK_ZIP_SHA256="$SDK_ZIP_SHA256" RCP_MANIFEST_SHA256="$MANIFEST_SHA256" \
    RCP_MANIFEST_BUNDLE_SHA256="$MANIFEST_BUNDLE_SHA256" RCP_ZIP_SHA256="$ZIP_SHA256" \
    RCP_REPOSITORY_URL="$REPOSITORY_URL" RCP_SIGNING_KEY="$FINGERPRINT" \
    python3 - <<'PY' || fail "the receipt $RECEIPT could not be written, so the publication state is not durable and the run stops"
import json, os
from datetime import datetime, timezone

path = os.environ["RCP_PATH"]
now = datetime.now(timezone.utc).isoformat()
doc = {}
if os.path.exists(path):
    try:
        with open(path, encoding="utf-8") as fh:
            loaded = json.load(fh)
        if isinstance(loaded, dict) and loaded.get("schema") == "pipelinek-central-publication-receipt-1":
            doc = loaded
    except (OSError, ValueError):
        doc = {}
doc["schema"] = "pipelinek-central-publication-receipt-1"
def take(field, env, keep_when_empty=False):
    value = os.environ.get(env, "")
    if value:
        doc[field] = value
    elif not keep_when_empty or field not in doc:
        doc[field] = None
take("destination", "RCP_DESTINATION", keep_when_empty=True)
take("deploymentName", "RCP_DEPLOYMENT_NAME", keep_when_empty=True)
take("publishingType", "RCP_PUBLISHING_TYPE", keep_when_empty=True)
take("productVersion", "RCP_VERSION", keep_when_empty=True)
take("candidateId", "RCP_CANDIDATE_ID", keep_when_empty=True)
take("sdkZipName", "RCP_SDK_ZIP_NAME", keep_when_empty=True)
take("sdkZipSha256", "RCP_SDK_ZIP_SHA256", keep_when_empty=True)
take("manifestSha256", "RCP_MANIFEST_SHA256", keep_when_empty=True)
take("manifestBundleSha256", "RCP_MANIFEST_BUNDLE_SHA256", keep_when_empty=True)
take("zipSha256", "RCP_ZIP_SHA256", keep_when_empty=True)
take("repositoryUrl", "RCP_REPOSITORY_URL", keep_when_empty=True)
take("signingKey", "RCP_SIGNING_KEY", keep_when_empty=True)
take("deploymentId", "RCP_DEPLOYMENT_ID", keep_when_empty=True)
doc["status"] = os.environ["RCP_STATUS"]
doc["updatedAt"] = now
history = doc.get("history") if isinstance(doc.get("history"), list) else []
history.append({"at": now, "status": doc["status"], "detail": os.environ.get("RCP_DETAIL", "")})
doc["history"] = history
tmp = f"{path}.tmp.{os.getpid()}"
with open(tmp, "w", encoding="utf-8") as fh:
    json.dump(doc, fh, indent=2, sort_keys=True)
    fh.write("\n")
    fh.flush()
    os.fsync(fh.fileno())
os.replace(tmp, path)
dir_fd = os.open(os.path.dirname(os.path.abspath(path)), os.O_RDONLY)
try:
    os.fsync(dir_fd)
finally:
    os.close(dir_fd)
PY
}

receipt_field() {
    RCP_PATH="$RECEIPT" RCP_FIELD="$1" python3 - <<'PY'
import json, os
try:
    with open(os.environ["RCP_PATH"], encoding="utf-8") as fh:
        doc = json.load(fh)
except (OSError, ValueError):
    doc = {}
value = doc.get(os.environ["RCP_FIELD"]) if isinstance(doc, dict) else None
print("" if value is None else value)
PY
}

# One upload per destination and version at a time. The lock file is named
# by the digest of the three, so two runs for different versions never block
# each other and two runs for the same version cannot interleave a POST
# between them. flock is a hard requirement: without it the exclusion this
# step exists for would be a hope.
command -v flock >/dev/null 2>&1 || fail "flock is not available, so the single-upload lock cannot be taken and no byte is sent"
LOCK_KEY="$(printf '%s|%s|%s' "$URL" "$VERSION" "$DEPLOYMENT" | sha256sum | cut -c1-16)"
LOCK_FILE="$RECEIPT_DIR/.central-publish-${LOCK_KEY}.lock"
exec 9>"$LOCK_FILE"
flock -x 9 || fail "the lock $LOCK_FILE could not be taken, so no byte is sent"

DEPLOYMENT_ID=""
SKIP_POLL=0
FRESH_INTENT=0

# ── 6. resume from the receipt, or record the intent ──────────────────────────
#
# A receipt that names other bytes is a conflict, and a conflict is refused:
# the version was already published (or attempted) with different bytes, and
# publishing over it would replace a version consumers may already resolve.
# A receipt whose deployment FAILED is terminal for the same reason. A
# receipt with an identifier resumes at the poll; a receipt with only an
# intent is reconciled against the Portal's deployment list — and when the
# list does not name the deployment either, the run fails UNCERTAIN instead
# of posting again, because the first POST may well have arrived.

if [[ -f "$RECEIPT" ]]; then
    prior_status="$(receipt_field status)"
    prior_id="$(receipt_field deploymentId)"
    prior_zip="$(receipt_field zipSha256)"
    prior_destination="$(receipt_field destination)"
    prior_name="$(receipt_field deploymentName)"
    prior_version="$(receipt_field productVersion)"
    prior_candidate="$(receipt_field candidateId)"
    if [[ "$prior_destination" != "$URL" || "$prior_name" != "$DEPLOYMENT" \
       || "$prior_version" != "$VERSION" || "$prior_zip" != "$ZIP_SHA256" \
       || ( -n "$prior_candidate" && -n "$CANDIDATE_ID" \
            && "${prior_candidate#sha256:}" != "${CANDIDATE_ID#sha256:}" ) ]]; then
        fail "the receipt $RECEIPT names a different publication (destination=$prior_destination name=$prior_name version=$prior_version zip_sha256=$prior_zip candidate=$prior_candidate); refusing to publish over it — a version is never replaced"
    fi
    case "$prior_status" in
        PUBLISHED_VERIFIED)
            DEPLOYMENT_ID="$prior_id"
            printf 'receipt:           a previous run already published and verified %s; re-checking the downloads\n' "$DEPLOYMENT_ID"
            SKIP_POLL=1
            ;;
        FAILED)
            fail "the receipt $RECEIPT records a FAILED publication; refusing to upload again under the same receipt — remove it only after deciding what the failure means"
            ;;
        *)
            if [[ -n "$prior_id" ]]; then
                DEPLOYMENT_ID="$prior_id"
                printf 'receipt:           resuming deployment %s, so nothing is uploaded again\n' "$DEPLOYMENT_ID"
            else
                printf 'receipt:           a previous run recorded its intent but no deployment identifier; reconciling with the Portal instead of uploading again\n'
            fi
            ;;
    esac
else
    write_receipt "INTENT_RECORDED" "" "intent recorded before any byte is sent"
    printf 'receipt:           intent recorded in %s before the upload\n' "$RECEIPT"
    FRESH_INTENT=1
fi

# ── 7. talking to the Portal ──────────────────────────────────────────────────
#
# Every authenticated call hands the bearer to curl through its configuration
# on standard input — never a command line — and captures the HTTP code
# separately from the body, because a refusal's body is evidence and curl's
# exit code alone cannot tell a 404 from a network failure. The response
# bodies go to scratch files, never to the terminal, so nothing the
# Portal answers can be mistaken for this script's own words.

portal_query() {
    # $1 = verb, $2 = url, $3 = body file. Prints the HTTP code (000 on transport failure).
    local verb="$1" url="$2" body="$3" code
    set +e
    code="$(printf 'header = "Authorization: Bearer %s"\n' "$BEARER" \
        | curl --disable --config - --silent --show-error --max-time 60 \
            --request "$verb" -H "Accept: application/json" -o "$body" -w '%{http_code}' "$url" 2>"$SCRATCH/curl-err.txt")"
    set -e
    printf '%s' "${code:-000}"
}

# deployment_id_from_response: $1 = upload response body. Prints the single
# identifier it names, or nothing when it names none — or several distinct
# ones, which no adoption may choose between.
deployment_id_from_response() {
    RCP_RESPONSE="$1" python3 - <<'PY'
import json, os, re, sys
raw = os.environ.get("RCP_RESPONSE", "")
uuid = re.compile(r"^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
text = raw.strip()
if uuid.match(text):
    print(text)
    sys.exit(0)
candidates = []
def consider(value, uuid_only=False):
    if isinstance(value, str) and value and (not uuid_only or uuid.match(value)):
        candidates.append(value)
def from_entry(entry):
    if isinstance(entry, dict):
        consider(entry.get("deploymentId"))
        consider(entry.get("deployment_id"))
        consider(entry.get("id"), uuid_only=True)
try:
    doc = json.loads(text)
except (TypeError, ValueError):
    for key in ("deploymentId", "deployment_id", "id"):
        for value in re.findall(r'"%s"\s*:\s*"([^"]*)"' % key, raw):
            consider(value, uuid_only=(key == "id"))
    if not candidates:
        match = re.match(r'^"([^"]*)"$', text)
        if match:
            consider(match.group(1))
else:
    if isinstance(doc, str):
        consider(doc)
    elif isinstance(doc, dict):
        from_entry(doc)
    elif isinstance(doc, list):
        for entry in doc:
            from_entry(entry)
distinct = {value.lower(): value for value in candidates}
if len(distinct) == 1:
    print(next(iter(distinct.values())))
    sys.exit(0)
sys.exit(1)
PY
}

portal_status_of() {
    # $1 = body file. Central Portal returns deploymentState. An unknown field is not a verdict.
    RCP_BODY="$1" python3 - <<'PY'
import json, os
try:
    with open(os.environ["RCP_BODY"], encoding="utf-8") as fh:
        doc = json.load(fh)
except (OSError, ValueError):
    doc = {}
if isinstance(doc, dict):
    value = doc.get("deploymentState")
    if isinstance(value, str) and value:
        print(value)
PY
}

# status_identity_matches: $1 = status body file, $2 = the identifier that
# was queried. Exit 0 when the response names exactly that identifier and
# nothing else distinct; 1 when it names another deployment, or several
# distinct ones; 2 when it names none (or cannot be read), so nothing it
# states can be attributed to the queried deployment.
status_identity_matches() {
    RCP_BODY="$1" RCP_WANT="$2" python3 - <<'PY'
import json, os, sys
try:
    with open(os.environ["RCP_BODY"], encoding="utf-8") as fh:
        doc = json.load(fh)
except (OSError, ValueError):
    sys.exit(2)
entries = [doc] if isinstance(doc, dict) else []
if isinstance(doc, list):
    entries = [entry for entry in doc if isinstance(entry, dict)]
found = {}
for entry in entries:
    for key in ("deploymentId", "deployment_id", "id"):
        value = entry.get(key)
        if isinstance(value, str) and value:
            found.setdefault(value.lower(), value)
if not found:
    sys.exit(2)
want = os.environ.get("RCP_WANT", "").lower()
sys.exit(0 if list(found) == [want] else 1)
PY
}

find_deployment_in_list() {
    # $1 = body file of the deployments list. Prints the identifier only
    # when every deployment bearing our name names the same one. Exit 0
    # when a single identifier is verified, 1 when none matches, 2 when
    # several distinct identifiers match and none may be chosen between.
    RCP_BODY="$1" RCP_NAME="$DEPLOYMENT" python3 - <<'PY'
import json, os, sys
try:
    with open(os.environ["RCP_BODY"], encoding="utf-8") as fh:
        doc = json.load(fh)
except (OSError, ValueError):
    doc = None
entries = []
if isinstance(doc, list):
    entries = doc
elif isinstance(doc, dict):
    for key in ("deployments", "content", "items"):
        if isinstance(doc.get(key), list):
            entries = doc[key]
            break
want = os.environ.get("RCP_NAME", "")
found = {}
for entry in entries:
    if not isinstance(entry, dict):
        continue
    name = entry.get("name") or entry.get("deploymentName") or entry.get("deployment_name")
    if name == want:
        for key in ("deploymentId", "deployment_id", "id"):
            ident = entry.get(key)
            if isinstance(ident, str) and ident:
                found.setdefault(ident.lower(), ident)
if len(found) == 1:
    print(next(iter(found.values())))
    sys.exit(0)
sys.exit(2 if found else 1)
PY
}

# reconcile_by_list: adopt the deployment the Portal created for our name,
# but only when the list verifies a single identifier for that name. Sets
# DEPLOYMENT_ID and records SUBMITTED on success; on failure it sets
# RECONCILE_FAILURE (the reason, never a remote body) and returns 1.
RECONCILE_FAILURE=""
reconcile_by_list() {
    local body="$SCRATCH/deployments.json" code found="" find_rc=0
    RECONCILE_FAILURE=""
    code="$(portal_query GET "$DEPLOYMENTS_URL" "$body")"
    if [[ "$code" != "200" ]]; then
        RECONCILE_FAILURE="the Portal deployments list answered HTTP $code, so the deployment cannot be adopted; nothing was uploaded again"
        printf 'reconcile:         %s\n' "$RECONCILE_FAILURE" >&2
        return 1
    fi
    found="$(find_deployment_in_list "$body")" || find_rc=$?
    if [[ "$find_rc" -eq 2 ]]; then
        RECONCILE_FAILURE="the Portal deployments list names several deployments called $DEPLOYMENT, so no single deployment can be adopted for this upload; nothing was uploaded again"
        printf 'reconcile:         %s\n' "$RECONCILE_FAILURE" >&2
        return 1
    fi
    if [[ -z "$found" ]]; then
        RECONCILE_FAILURE="the Portal deployments list names no deployment $DEPLOYMENT for this upload; the original upload may have arrived, so nothing was uploaded again"
        printf 'reconcile:         %s\n' "$RECONCILE_FAILURE" >&2
        return 1
    fi
    DEPLOYMENT_ID="$found"
    write_receipt "SUBMITTED" "$DEPLOYMENT_ID" "deployment adopted from the Portal deployments list"
    printf 'reconcile:         adopted deployment %s from the deployments list\n' "$DEPLOYMENT_ID"
    return 0
}

uncertain_exit() {
    local detail="$1"
    write_receipt "UNCERTAIN" "$DEPLOYMENT_ID" "$detail"
    printf 'upload-sdk-bundle: the upload outcome is UNCERTAIN: %s\n' "$detail" >&2
    printf '           The receipt %s records the intent, so a rerun reconciles\n' "$RECEIPT" >&2
    printf '           against the Portal instead of uploading again. Nothing is\n' >&2
    printf '           declared published. Resolve it with the deployments list at %s\n' "$DEPLOYMENTS_URL" >&2
    printf '           (deployment name %s) before removing the receipt by hand.\n' "$DEPLOYMENT" >&2
    exit 1
}

# ── 8. the single POST ────────────────────────────────────────────────────────
#
# Reached only for a fresh intent: a resumed run either already carries the
# deployment identifier, or reconciles by name above and never posts again.
# The Portal accepts ONE binary part; the deployment name and the publishing
# type are query values it expects there, so they travel with --url-query
# and the multipart body carries the bundle and nothing else.

if [[ -z "$DEPLOYMENT_ID" && "$SKIP_POLL" != "1" ]]; then
    if [[ "$FRESH_INTENT" != "1" ]]; then
        if ! reconcile_by_list; then
            uncertain_exit "${RECONCILE_FAILURE:-a previous run recorded its intent but no deployment could be adopted for it; the original upload may have arrived, so nothing was uploaded again}"
        fi
    else
        upload_body="$SCRATCH/upload-response.txt"
        set +e
        upload_code="$(printf 'header = "Authorization: Bearer %s"\n' "$BEARER" \
            | curl --disable --config - --silent --show-error --max-time 300 \
                -X POST "$URL" \
                --url-query "name=${DEPLOYMENT}" \
                --url-query "publishingType=${PUBLISHING_TYPE}" \
                -F "bundle=@${ZIP_FILE};type=application/octet-stream" \
                -o "$upload_body" -w '%{http_code}' 2>"$SCRATCH/curl-err.txt")"
        set -e
        upload_code="${upload_code:-000}"
        case "$upload_code" in
            2*)
                DEPLOYMENT_ID="$(deployment_id_from_response "$(cat -- "$upload_body")")" || DEPLOYMENT_ID=""
                if [[ -n "$DEPLOYMENT_ID" ]]; then
                    write_receipt "SUBMITTED" "$DEPLOYMENT_ID" "the Portal accepted the upload (HTTP $upload_code)"
                    printf 'deployment id:     %s\n' "$DEPLOYMENT_ID"
                elif reconcile_by_list; then
                    printf 'deployment id:     %s (adopted; the upload response named none verifiable)\n' "$DEPLOYMENT_ID"
                else
                    uncertain_exit "${RECONCILE_FAILURE:-the Portal accepted the upload (HTTP $upload_code) but named no single deployment identifier, and the deployments list verifies none either; the bytes may be published under a deployment this script cannot name}"
                fi
                ;;
            4*)
                write_receipt "FAILED" "" "the Portal refused the upload (HTTP $upload_code)"
                printf 'upload-sdk-bundle: the destination refused the bundle (HTTP %s).\n' "$upload_code" >&2
                printf '           The refusal body is not reproduced here; the receipt records the refusal.\n' >&2
                printf '           The bundle was NOT published, and the receipt records the refusal.\n' >&2
                exit 1
                ;;
            *)
                if ! reconcile_by_list; then
                    uncertain_exit "${RECONCILE_FAILURE:-the upload request failed (HTTP $upload_code) and no deployment could be adopted for it; the request may have arrived, so nothing was uploaded again}"
                fi
                printf 'deployment id:     %s (adopted after the upload request failed with HTTP %s)\n' "$DEPLOYMENT_ID" "$upload_code"
                ;;
        esac
    fi
fi

# ── 9. wait for PUBLISHED ─────────────────────────────────────────────────────
#
# VALIDATED means the Portal accepted the bytes as well-formed; it does not
# mean a consumer can resolve them, so the wait continues past it. A status
# that names another deployment — or several — is not this deployment's
# status at all, however published its bytes look: the receipt stays
# UNCERTAIN pending reconciliation and nothing is uploaded again. A status
# that names no identifier at all states nothing attributable either —
# published or failed, it is pending unattributed until a response echoing
# the queried identifier resolves it: the receipt stays SUBMITTED,
# resumable, never closed and never reposted. A 404
# here is the Portal saying it has not indexed the deployment yet — a state
# to keep asking about, bounded by the timeout, never a success and never a
# reason to upload again. Only a refusal of the credentials themselves (401,
# 403) ends the wait early, because asking again with the same credential
# cannot change that answer.

if [[ "$SKIP_POLL" != "1" ]]; then
    poll_deadline=$(( $(date +%s) + TIMEOUT_SECONDS ))
    last_portal_status=""
    last_poll_note=""
    while true; do
        status_body="$SCRATCH/status-response.json"
        case "$STATUS_URL" in
            *\?*) status_query_url="${STATUS_URL}&id=${DEPLOYMENT_ID}" ;;
            *)    status_query_url="${STATUS_URL}?id=${DEPLOYMENT_ID}" ;;
        esac
        poll_code="$(portal_query POST "$status_query_url" "$status_body")"
        if [[ "$poll_code" == "200" ]]; then
            identity_rc=0
            status_identity_matches "$status_body" "$DEPLOYMENT_ID" || identity_rc=$?
            if [[ "$identity_rc" -eq 1 ]]; then
                uncertain_exit "the Portal status response names a different deployment than the one queried, or names several, so the queried deployment's state cannot be trusted; nothing was uploaded again and the receipt stays pending reconciliation"
            fi
            portal_status="no-echo"
            [[ "$identity_rc" -eq 2 ]] || portal_status="$(portal_status_of "$status_body")"
            case "$portal_status" in
                PUBLISHED)
                    write_receipt "PUBLISHED" "$DEPLOYMENT_ID" "the Portal reports PUBLISHED"
                    printf 'portal status:     PUBLISHED\n'
                    break
                    ;;
                FAILED)
                    write_receipt "FAILED" "$DEPLOYMENT_ID" "the Portal reports FAILED"
                    fail "the deployment $DEPLOYMENT_ID FAILED at the Portal, so nothing was published; the receipt records the failure"
                    ;;
                *)
                    if [[ "$portal_status" != "$last_portal_status" ]]; then
                        if [[ "$portal_status" == "no-echo" ]]; then
                            write_receipt "SUBMITTED" "$DEPLOYMENT_ID" "the Portal status response names no deployment identifier, so nothing it states can be attributed to the queried deployment; pending until a response echoing the queried identifier resolves it, and nothing is uploaded again"
                            printf 'portal status:     response names no deployment id; pending unattributed (not published, nothing uploaded again)\n'
                        else
                            write_receipt "SUBMITTED" "$DEPLOYMENT_ID" "the Portal reports ${portal_status:-an unreadable status}"
                            printf 'portal status:     %s (not yet published; waiting)\n' "${portal_status:-unknown}"
                        fi
                        last_portal_status="$portal_status"
                    fi
                    ;;
            esac
        elif [[ "$poll_code" == "401" || "$poll_code" == "403" ]]; then
            write_receipt "FAILED" "$DEPLOYMENT_ID" "the status query was refused with HTTP $poll_code"
            fail "the Portal refused the status query with HTTP $poll_code; the credentials do not reach the deployment, and asking again cannot change that"
        else
            note="HTTP $poll_code"
            if [[ "$note" != "$last_poll_note" ]]; then
                printf 'portal status:     query answered %s; waiting (a transient answer is not a publication)\n' "$note"
                last_poll_note="$note"
            fi
        fi
        now_s="$(date +%s)"
        if [[ "$now_s" -ge "$poll_deadline" ]]; then
            write_receipt "SUBMITTED" "$DEPLOYMENT_ID" "still not PUBLISHED after ${TIMEOUT_SECONDS}s (last portal status: ${last_portal_status:-none read})"
            fail "the deployment $DEPLOYMENT_ID was not PUBLISHED within ${TIMEOUT_SECONDS}s, so nothing is declared published; rerun to resume consulting its status — the upload is not repeated"
        fi
        remaining=$(( poll_deadline - now_s ))
        sleep_sec="$POLL_INTERVAL_SECONDS"
        [[ "$remaining" -lt "$sleep_sec" ]] && sleep_sec="$remaining"
        sleep "$sleep_sec"
    done
fi

# ── 10. verify what a consumer will resolve ───────────────────────────────────
#
# PUBLISHED is the Portal's word; the manifest's digests against the bytes
# the repository actually serves are the fact. Every declared artifact is
# downloaded and hashed, with a bounded wait: the repository can lag the
# Portal, so an artifact that is not there yet is retried until the verify
# deadline, and one whose digest never matches blocks the success by name.
# No credential travels on these requests: the bytes are public, and a
# secret must not follow a redirect to a host nobody chose. The operator can
# re-ask the same question, with the model's verdict, through
# scripts/release/verify-published-maven.sh.

if [[ -z "$MANIFEST" ]]; then
    write_receipt "PUBLISHED_UNVERIFIED" "$DEPLOYMENT_ID" "the Portal reports PUBLISHED but no manifest was given, so no download could be checked"
    fail "the Portal reports PUBLISHED but no --manifest was given, so the downloads were not checked against anything; success is not declared — rerun with the manifest of this publication"
fi

ARTIFACTS_TSV="$SCRATCH/artifacts.tsv"
python3 - "$MANIFEST" > "$ARTIFACTS_TSV" <<'PY' || fail "the manifest $MANIFEST could not be read, so the published bytes cannot be checked"
import json, sys
with open(sys.argv[1], encoding="utf-8") as fh:
    doc = json.load(fh)
for artifact in doc.get("artifacts") or []:
    print(f"{artifact.get('sha256', '')}\t{artifact.get('path', '')}")
PY
artifact_count="$(grep -c . "$ARTIFACTS_TSV" || true)"
if [[ "$artifact_count" -lt 1 ]]; then
    write_receipt "PUBLISHED_UNVERIFIED" "$DEPLOYMENT_ID" "the manifest declares no artifacts, so no download could be concordant"
    fail "the manifest $MANIFEST declares no artifacts; a publication with nothing to download checks nothing, and success is not declared"
fi

REPO_BASE="${REPOSITORY_URL%/}/"
PENDING="$SCRATCH/pending.tsv"
cp -- "$ARTIFACTS_TSV" "$PENDING"
verify_deadline=$(( $(date +%s) + VERIFY_TIMEOUT_SECONDS ))
DOWNLOAD_FILE="$SCRATCH/download.bin"

while [[ -s "$PENDING" ]]; do
    still_pending="$SCRATCH/pending-next.tsv"
    : > "$still_pending"
    while IFS=$'\t' read -r declared_sha path; do
        [[ -n "$path" ]] || continue
        set +e
        download_code="$(curl --disable --silent --show-error --max-time 120 -L \
            -o "$DOWNLOAD_FILE" -w '%{http_code}' "${REPO_BASE}${path}" 2>/dev/null)"
        set -e
        if [[ "${download_code:-000}" == "200" ]] \
           && [[ "$(sha256sum "$DOWNLOAD_FILE" | cut -d' ' -f1)" == "$declared_sha" ]]; then
            printf 'verified:          %s\n' "$path"
        else
            printf '%s\t%s\n' "$declared_sha" "$path" >> "$still_pending"
        fi
    done < "$PENDING"
    mv -- "$still_pending" "$PENDING"
    if [[ ! -s "$PENDING" ]]; then
        break
    fi
    now_s="$(date +%s)"
    if [[ "$now_s" -ge "$verify_deadline" ]]; then
        missing_list="$(cut -f2 "$PENDING" | paste -sd ', ' -)"
        write_receipt "PUBLISHED_UNVERIFIED" "$DEPLOYMENT_ID" "downloads not concordant within ${VERIFY_TIMEOUT_SECONDS}s: $missing_list"
        fail "the Portal reports PUBLISHED but the repository did not serve every artifact with the manifest digest within ${VERIFY_TIMEOUT_SECONDS}s: $missing_list; success is not declared — rerun to resume verifying"
    fi
    remaining=$(( verify_deadline - now_s ))
    sleep_sec="$POLL_INTERVAL_SECONDS"
    [[ "$remaining" -lt "$sleep_sec" ]] && sleep_sec="$remaining"
    sleep "$sleep_sec"
done

write_receipt "PUBLISHED_VERIFIED" "$DEPLOYMENT_ID" "PUBLISHED at the Portal and every artifact downloaded with the manifest digest"
printf 'deployment id:     %s\n' "$DEPLOYMENT_ID"
printf 'destination:       %s\n' "$URL"
printf 'receipt:           %s\n' "$RECEIPT"
printf 'upload-sdk-bundle: PUBLISHED and verified (%s).\n' "$DEPLOYMENT_ID"
