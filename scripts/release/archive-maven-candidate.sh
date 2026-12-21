#!/usr/bin/env bash
# archive-maven-candidate.sh — keep one candidate's signed Maven bundle, with
# the documents that describe it, outside the reusable staging directory.
#
# WHY THIS EXISTS. stage-sdk-bundle.sh clears its staging repository on every
# run, so the signed bundle of a candidate lives there only until the next
# candidate is prepared on the same executor. The publication manifest pins
# the bundle's digest against its candidate, but a digest cannot publish:
# when the GA promotion later resumes this candidate, the bytes it names must
# still exist somewhere, or the promotion would have to rebuild them from a
# different revision — and rebuilt bytes are not the bytes any certification
# admitted. This script is that somewhere: one directory per candidate,
# named by the candidate's bare digest, holding the bundle bytes, the
# publication manifest and request, the certification request and receipt,
# the staging receipt and a SHA256SUMS over all of it.
#
# THE GUARANTEES, BEFORE ANY BYTE IS COPIED.
#   - the bundle on disk is the bundle the manifest describes: every
#     artifact digest matches, and the bundle root digest over every file
#     equals bundle_sha256;
#   - the request names this candidate and this exact manifest;
#   - the staging receipt names this manifest's version;
#   - the bundle is exactly the inventory the manifest declares under the
#     producer's naming — its artifacts and their standard signatures and
#     checksums; a credential-shaped name outside that inventory, and any
#     symlink, refuses the archive.
#
# An archive that already exists for this candidate is never replaced: the
# same bytes are an idempotent success, different bytes are a refusal.
#
# Permissions are restricted by construction (umask 077, directories 0700,
# files 0600): the archive root sits outside the workspace build tree, under
# the state root by convention, and never inside the staging repository.
#
# Usage:
#   archive-maven-candidate.sh --candidate-id <sha256:...> --bundle <dir> \
#       --manifest <file> --request <file> \
#       --certification-request <file> --certification-receipt <file> \
#       --receipt <file> --archive-root <dir>
#
# Exit codes: 0 = archived (or already archived with the same bytes);
# 1 = refused; 2 = usage error.

set -Eeuo pipefail

CANDIDATE_ID=""
BUNDLE=""
MANIFEST=""
REQUEST=""
CERT_REQUEST=""
CERT_RECEIPT=""
RECEIPT=""
ARCHIVE_ROOT=""

usage() {
    awk 'NR > 1 { if ($0 !~ /^#/) exit; sub(/^# ?/, ""); print }' "${BASH_SOURCE[0]}"
    exit 2
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --candidate-id)          CANDIDATE_ID="${2:-}"; shift 2 ;;
        --bundle)                BUNDLE="${2:-}"; shift 2 ;;
        --manifest)              MANIFEST="${2:-}"; shift 2 ;;
        --request)               REQUEST="${2:-}"; shift 2 ;;
        --certification-request) CERT_REQUEST="${2:-}"; shift 2 ;;
        --certification-receipt) CERT_RECEIPT="${2:-}"; shift 2 ;;
        --receipt)               RECEIPT="${2:-}"; shift 2 ;;
        --archive-root)          ARCHIVE_ROOT="${2:-}"; shift 2 ;;
        -h|--help)               usage ;;
        *)
            printf 'archive-maven-candidate: unknown argument %s\n' "$1" >&2
            usage
            ;;
    esac
done

if [[ -z "$CANDIDATE_ID" || -z "$BUNDLE" || -z "$MANIFEST" || -z "$REQUEST" \
      || -z "$CERT_REQUEST" || -z "$CERT_RECEIPT" || -z "$RECEIPT" \
      || -z "$ARCHIVE_ROOT" ]]; then
    printf 'archive-maven-candidate: --candidate-id, --bundle, --manifest, --request,\n' >&2
    printf '           --certification-request, --certification-receipt, --receipt and\n' >&2
    printf '           --archive-root are all required\n' >&2
    usage
fi

# The canonical form is sha256:<hex>; the bare digest names the directory.
CANDIDATE_BARE="${CANDIDATE_ID#sha256:}"
if ! grep -Eq '^[0-9a-f]{64}$' <<< "$CANDIDATE_BARE"; then
    printf 'archive-maven-candidate: --candidate-id must be sha256:<64 hex>, got %s\n' \
        "$CANDIDATE_ID" >&2
    exit 2
fi
CANDIDATE_ID="sha256:${CANDIDATE_BARE}"

for required in "$MANIFEST" "$REQUEST" "$CERT_REQUEST" "$CERT_RECEIPT" "$RECEIPT"; do
    if [[ ! -f "$required" ]]; then
        printf 'archive-maven-candidate: the file %s does not exist, so nothing can be archived\n' \
            "$required" >&2
        exit 1
    fi
done
if [[ ! -d "$BUNDLE" ]]; then
    printf 'archive-maven-candidate: the bundle %s is not a directory\n' "$BUNDLE" >&2
    exit 1
fi

# The archive must not be the staging repository, inside it, or inside the
# bundle it copies: an archive that overlaps its source would copy itself,
# and one inside the reusable staging directory would be cleared with it.
bundle_real="$(realpath -m -- "$BUNDLE")"
root_real="$(realpath -m -- "$ARCHIVE_ROOT")"
candidate_real="${root_real}/${CANDIDATE_BARE}"
if [[ "$candidate_real" == "$bundle_real" \
      || "$candidate_real" == "$bundle_real"/* \
      || "$bundle_real" == "$candidate_real"/* \
      || "$bundle_real" == "$root_real" ]]; then
    printf 'archive-maven-candidate: refusing --archive-root %q: it overlaps the bundle %q\n' \
        "$ARCHIVE_ROOT" "$BUNDLE" >&2
    exit 2
fi

fail() {
    printf 'archive-maven-candidate: %s\n' "$*" >&2
    exit 1
}

# ── the inputs describe this candidate, and carry no credential ───────────────
#
# Measured here, before any copy: the manifest's candidate, version and
# per-artifact digests against the bundle bytes; the bundle root digest over
# EVERY file (the MavenBundleMeasurement rule: SHA-256 of the sorted lines
# "<sha256>  <path>"); the request's candidate and manifest digest; the
# staging receipt's version. A bundle that disagrees with its manifest is not
# archived, because an archive of inconsistent documents would only preserve
# the inconsistency under a candidate's name.
python3 - "$BUNDLE" "$MANIFEST" "$REQUEST" "$RECEIPT" "$CANDIDATE_BARE" <<'PY' \
    || fail "the inputs do not describe this candidate consistently; nothing was archived"
import hashlib
import json
import pathlib
import sys

bundle = pathlib.Path(sys.argv[1])
manifest_path = pathlib.Path(sys.argv[2])
request_path = pathlib.Path(sys.argv[3])
receipt_path = pathlib.Path(sys.argv[4])
bare = sys.argv[5]
canonical = "sha256:" + bare

def digest_of(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()

def refuse(message):
    print(f"archive-maven-candidate: {message}", file=sys.stderr)
    sys.exit(1)

# A name that carries a credential marker refuses the archive — unless the
# file is exactly one the manifest declares under the producer's naming
# (the inventory check below): a declared coordinate can itself contain
# "credential", and its name is not a credential. The documents archived
# beside the bundle are judged here, by name, with no exception.
def credential_shaped(name):
    lowered = name.lower()
    return (
        lowered == ".env"
        or lowered.startswith(".env.")
        or lowered.endswith(".key")
        or any(marker in lowered for marker in
               ("secret", "credential", "password", "passwd", "token"))
    )

for source in (manifest_path, request_path, receipt_path):
    if credential_shaped(source.name):
        refuse(f"refusing to archive the credential-shaped file {source.name}")

files = []
for path in sorted(bundle.rglob("*")):
    if path.is_symlink():
        refuse(f"refusing to archive a symlink: {path}")
    if path.is_file():
        files.append(path.relative_to(bundle).as_posix())
if not files:
    refuse(f"the bundle {bundle} holds no file, so there is nothing to archive")

try:
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    request = json.loads(request_path.read_text(encoding="utf-8"))
except (OSError, ValueError) as error:
    refuse(f"a document could not be read as JSON: {error}")

if not isinstance(manifest, dict) or manifest.get("candidate_id") not in (bare, canonical):
    refuse("the manifest does not name this candidate")
version = manifest.get("product_version")
if not isinstance(version, str) or not version:
    refuse("the manifest names no product version")
artifacts = manifest.get("artifacts")
if not isinstance(artifacts, list) or not artifacts:
    refuse("the manifest publishes nothing: artifacts is empty")

digests = {}
for rel in files:
    digests[rel] = digest_of(bundle / rel)
for artifact in artifacts:
    if not isinstance(artifact, dict):
        refuse("the manifest carries an artifact that is not an object")
    rel = artifact.get("path")
    claimed = artifact.get("sha256")
    if not isinstance(rel, str) or not rel or rel.startswith("/") \
            or ".." in pathlib.PurePosixPath(rel).parts or "\\" in rel:
        refuse(f"the manifest artifact path {rel!r} would escape the bundle")
    if not isinstance(claimed, str) or len(claimed) != 64 \
            or any(ch not in "0123456789abcdef" for ch in claimed):
        refuse(f"the manifest artifact {rel} names no SHA-256 digest")
    if digests.get(rel) != claimed:
        refuse(f"the bundle bytes of {rel} do not match the manifest digest")

# The exact inventory. A declared artifact belongs to the bundle only under
# the producer's naming — <group>/<module>/<version>/<module>-<version>
# carrying the POM, the module metadata, the JAR or its sources/javadoc
# companions — with its standard sidecars beside it: the detached signature
# and the four checksums of the artifact and of the signature, the shape
# stage-sdk-bundle.sh signs and checks. The set is derived from each
# declared path, so no coordinate is duplicated here. Every other file
# refuses: a credential-shaped name outside this inventory by that name,
# and any other foreign file as not part of the declared bundle. This runs
# before the root digest is judged, so the refusal names the file.
declared_inventory = set()
for artifact in artifacts:
    declared = artifact["path"]
    parts = pathlib.PurePosixPath(declared).parts
    if len(parts) < 3 or parts[-2] != version:
        continue
    stem = f"{parts[-3]}-{parts[-2]}"
    if pathlib.PurePosixPath(declared).name not in (
            stem + ".pom", stem + ".module", stem + ".jar",
            stem + "-sources.jar", stem + "-javadoc.jar"):
        continue
    for signature in ("", ".asc"):
        for checksum in ("", ".md5", ".sha1", ".sha256", ".sha512"):
            declared_inventory.add(declared + signature + checksum)
for rel in files:
    if rel in declared_inventory:
        continue
    if credential_shaped(pathlib.PurePosixPath(rel).name):
        refuse(f"refusing to archive the credential-shaped file {rel}")
    refuse(f"refusing to archive {rel}: it is not an artifact the manifest "
           "declares under the producer's naming, nor a standard signature "
           "or checksum of one")

preimage = "".join(f"{digests[rel]}  {rel}\n" for rel in sorted(digests))
root_digest = hashlib.sha256(preimage.encode("utf-8")).hexdigest()
if manifest.get("bundle_sha256") != root_digest:
    refuse("the bundle root digest does not equal the manifest bundle_sha256: "
           "the bundle was rebuilt or changed after the manifest was written")

if not isinstance(request, dict) or request.get("candidate_id") not in (bare, canonical):
    refuse("the publication request does not name this candidate")
if request.get("manifest_sha256") != digest_of(manifest_path):
    refuse("the publication request does not name this exact manifest")

receipt_lines = receipt_path.read_text(encoding="utf-8", errors="replace").splitlines()
if f"version={version}" not in receipt_lines:
    refuse("the staging receipt does not name this manifest's version")
PY

# ── copy into a restricted incoming directory, then name it by candidate ──────
umask 077
mkdir -p -- "$ARCHIVE_ROOT"
chmod 0700 "$ARCHIVE_ROOT"

incoming="$(mktemp -d "${ARCHIVE_ROOT}/.incoming.XXXXXX")"
cleanup_incoming() { rm -rf -- "$incoming"; }
trap cleanup_incoming EXIT

mkdir -p -- "$incoming/bundle"
cp -r -- "$BUNDLE/." "$incoming/bundle/"
cp -- "$MANIFEST" "$incoming/maven-publication-manifest.json"
cp -- "$REQUEST" "$incoming/maven-publication-request.json"
cp -- "$CERT_REQUEST" "$incoming/certification-request.json"
cp -- "$CERT_RECEIPT" "$incoming/certification.json"
cp -- "$RECEIPT" "$incoming/sdk-bundle.txt"
printf '%s\n' "$CANDIDATE_ID" > "$incoming/candidate-id.txt"

find "$incoming" -type d -exec chmod 0700 {} +
find "$incoming" -type f -exec chmod 0600 {} +

(
    cd -- "$incoming"
    find . -type f ! -name 'SHA256SUMS' -print0 \
        | LC_ALL=C sort -z \
        | while IFS= read -r -d '' entry; do sha256sum -- "${entry#./}"; done
) > "$incoming/SHA256SUMS"
chmod 0600 "$incoming/SHA256SUMS"

candidate_dir="${ARCHIVE_ROOT}/${CANDIDATE_BARE}"
if [[ -e "$candidate_dir" ]]; then
    # Never replaced. The same bytes are already archived; anything else —
    # including a damaged existing archive — is a refusal that names itself.
    if [[ ! -d "$candidate_dir" || ! -f "$candidate_dir/SHA256SUMS" ]] \
        || ! (cd -- "$candidate_dir" && sha256sum -c --quiet SHA256SUMS); then
        fail "an archive for candidate $CANDIDATE_ID exists at $candidate_dir" \
             "and does not verify; refusing to replace it"
    fi
    if cmp -s -- "$incoming/SHA256SUMS" "$candidate_dir/SHA256SUMS"; then
        printf 'archive-maven-candidate: candidate %s is already archived at %s (same bytes)\n' \
            "$CANDIDATE_ID" "$candidate_dir"
        exit 0
    fi
    fail "an archive for candidate $CANDIDATE_ID exists at $candidate_dir" \
         "with different bytes; refusing to replace it"
fi

mv -- "$incoming" "$candidate_dir"
trap - EXIT
chmod 0700 "$candidate_dir"
printf 'archive-maven-candidate: archived candidate %s at %s\n' \
    "$CANDIDATE_ID" "$candidate_dir"
printf 'archive-maven-candidate: bundle, manifest, request, certification and\n'
printf 'archive-maven-candidate: fingerprints retained outside the staging directory\n'
