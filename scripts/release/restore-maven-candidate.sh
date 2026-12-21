#!/usr/bin/env bash
# restore-maven-candidate.sh — recover one candidate's archived Maven package
# into an empty directory, byte for byte, or refuse.
#
# WHY THIS EXISTS. The GA promotion resumes a candidate prepared earlier,
# possibly on an executor whose reusable staging directory has since been
# cleared by another candidate. The archived package (see
# archive-maven-candidate.sh) is the original: this script hands it back
# WITHOUT rebuilding anything — no Gradle run, no re-staging, no re-signing
# — so the bytes the promotion publishes are the bytes the certification
# admitted, measured again here against the archive's own fingerprints and
# against the publication manifest.
#
# VERIFIED BEFORE ANY BYTE IS COPIED, AND A DIFFERENT BYTE REFUSES.
#   - the candidate directory is restricted (no group/other access) and its
#     candidate-id.txt names the requested candidate;
#   - SHA256SUMS lists exactly the files present, each with its digest;
#   - the manifest names this candidate, every artifact digest matches the
#     archived bundle, and the bundle root digest over every bundle file
#     equals bundle_sha256;
#   - the request names this candidate and this exact manifest.
# Only then is anything copied, and only into an empty or not-yet-existing
# --out directory: a restore never overwrites, so a promotion consumes
# either the verified original or nothing at all.
#
# The restored directory mirrors the archive minus candidate-id.txt, and
# keeps SHA256SUMS beside the bundle it covers. Point the promotion at it:
# close-promotion.sh --bundle <out>/bundle \
#     --manifest <out>/maven-publication-manifest.json ...
#
# Usage:
#   restore-maven-candidate.sh --candidate-id <sha256:...> \
#       --archive-root <dir> --out <empty dir>
#
# Exit codes: 0 = the verified original was restored; 1 = refused (nothing
# was copied); 2 = usage error.

set -Eeuo pipefail

CANDIDATE_ID=""
ARCHIVE_ROOT=""
OUT_DIR=""

usage() {
    awk 'NR > 1 { if ($0 !~ /^#/) exit; sub(/^# ?/, ""); print }' "${BASH_SOURCE[0]}"
    exit 2
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --candidate-id) CANDIDATE_ID="${2:-}"; shift 2 ;;
        --archive-root) ARCHIVE_ROOT="${2:-}"; shift 2 ;;
        --out)          OUT_DIR="${2:-}"; shift 2 ;;
        -h|--help)      usage ;;
        *)
            printf 'restore-maven-candidate: unknown argument %s\n' "$1" >&2
            usage
            ;;
    esac
done

if [[ -z "$CANDIDATE_ID" || -z "$ARCHIVE_ROOT" || -z "$OUT_DIR" ]]; then
    printf 'restore-maven-candidate: --candidate-id, --archive-root and --out\n' >&2
    printf '           are all required\n' >&2
    usage
fi

CANDIDATE_BARE="${CANDIDATE_ID#sha256:}"
if ! grep -Eq '^[0-9a-f]{64}$' <<< "$CANDIDATE_BARE"; then
    printf 'restore-maven-candidate: --candidate-id must be sha256:<64 hex>, got %s\n' \
        "$CANDIDATE_ID" >&2
    exit 2
fi
CANDIDATE_ID="sha256:${CANDIDATE_BARE}"

candidate_dir="${ARCHIVE_ROOT}/${CANDIDATE_BARE}"
if [[ ! -d "$candidate_dir" ]]; then
    printf 'restore-maven-candidate: no archive for candidate %s at %s\n' \
        "$CANDIDATE_ID" "$candidate_dir" >&2
    printf '           the staging directory is not an archive: only a candidate archived\n' >&2
    printf '           by archive-maven-candidate.sh can be restored without rebuilding\n' >&2
    exit 1
fi

# The output must be empty or absent: restoring over another claimant's
# files would make the restored set neither the original nor provably so.
if [[ -e "$OUT_DIR" ]]; then
    if [[ ! -d "$OUT_DIR" || -n "$(ls -A -- "$OUT_DIR")" ]]; then
        printf 'restore-maven-candidate: refusing --out %q: it exists and is not\n' \
            "$OUT_DIR" >&2
        printf '           an empty directory\n' >&2
        exit 1
    fi
fi

fail() {
    printf 'restore-maven-candidate: %s\n' "$1" >&2
    exit 1
}

python3 - "$candidate_dir" "$CANDIDATE_BARE" <<'PY' \
    || fail "the archive does not verify against itself and its manifest; nothing was restored"
import hashlib
import json
import pathlib
import stat
import sys

archive = pathlib.Path(sys.argv[1])
bare = sys.argv[2]
canonical = "sha256:" + bare

def digest_of(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()

def refuse(message):
    print(f"restore-maven-candidate: {message}", file=sys.stderr)
    sys.exit(1)

mode = stat.S_IMODE(archive.stat().st_mode)
if mode & 0o077:
    refuse(f"the archive directory {archive} is not restricted "
           f"(mode {oct(mode)}): expected no group or other access")

for name in ("candidate-id.txt", "SHA256SUMS", "maven-publication-manifest.json",
             "maven-publication-request.json", "certification.json",
             "certification-request.json", "sdk-bundle.txt"):
    if not (archive / name).is_file():
        refuse(f"the archive is incomplete: {name} is missing")
if not (archive / "bundle").is_dir():
    refuse("the archive is incomplete: bundle/ is missing")

if (archive / "candidate-id.txt").read_text(encoding="utf-8").strip() != canonical:
    refuse("the archived candidate-id.txt does not name the requested candidate")

# SHA256SUMS must list exactly the files present — a file added to, removed
# from, or altered inside the archive breaks the equality either way.
listed = {}
for line in (archive / "SHA256SUMS").read_text(encoding="utf-8").splitlines():
    if not line.strip():
        continue
    parts = line.split(None, 1)
    if len(parts) != 2 or len(parts[0]) != 64:
        refuse(f"SHA256SUMS carries a line that is not a sha256sum entry: {line!r}")
    listed[parts[1].strip().lstrip("*")] = parts[0]
present = {
    path.relative_to(archive).as_posix()
    for path in archive.rglob("*")
    if path.is_file() and path.name != "SHA256SUMS"
}
if listed.keys() != present:
    refuse("SHA256SUMS does not list exactly the archived files: "
           f"unlisted={sorted(present - listed.keys())} "
           f"missing={sorted(listed.keys() - present)}")
for rel, claimed in listed.items():
    if digest_of(archive / rel) != claimed:
        refuse(f"a byte differs: {rel} does not match its archived fingerprint")

try:
    manifest = json.loads(
        (archive / "maven-publication-manifest.json").read_text(encoding="utf-8"))
    request = json.loads(
        (archive / "maven-publication-request.json").read_text(encoding="utf-8"))
except (OSError, ValueError) as error:
    refuse(f"a document could not be read as JSON: {error}")

if not isinstance(manifest, dict) or manifest.get("candidate_id") not in (bare, canonical):
    refuse("the archived manifest does not name this candidate")
artifacts = manifest.get("artifacts")
if not isinstance(artifacts, list) or not artifacts:
    refuse("the archived manifest publishes nothing: artifacts is empty")

bundle_dir = archive / "bundle"
digests = {}
for path in sorted(bundle_dir.rglob("*")):
    if path.is_file():
        digests[path.relative_to(bundle_dir).as_posix()] = digest_of(path)
for artifact in artifacts:
    if not isinstance(artifact, dict):
        refuse("the archived manifest carries an artifact that is not an object")
    rel = artifact.get("path")
    if not isinstance(rel, str) or digests.get(rel) != artifact.get("sha256"):
        refuse(f"a byte differs: bundle artifact {rel!r} is not the manifest's bytes")
preimage = "".join(f"{digests[rel]}  {rel}\n" for rel in sorted(digests))
if manifest.get("bundle_sha256") != hashlib.sha256(preimage.encode("utf-8")).hexdigest():
    refuse("a byte differs: the archived bundle root digest is not the manifest's bundle_sha256")

if not isinstance(request, dict) or request.get("candidate_id") not in (bare, canonical):
    refuse("the archived publication request does not name this candidate")
manifest_rel = "maven-publication-manifest.json"
if request.get("manifest_sha256") != digest_of(archive / manifest_rel):
    refuse("the archived publication request does not name this exact manifest")
PY

mkdir -p -- "$OUT_DIR"
cp -r -- "$candidate_dir/bundle" "$OUT_DIR/bundle"
for document in maven-publication-manifest.json maven-publication-request.json \
                certification-request.json certification.json sdk-bundle.txt SHA256SUMS; do
    cp -- "$candidate_dir/$document" "$OUT_DIR/$document"
done

printf 'restore-maven-candidate: restored candidate %s into %s (verified, not rebuilt)\n' \
    "$CANDIDATE_ID" "$OUT_DIR"
printf 'restore-maven-candidate: bundle=%s/bundle manifest=%s/maven-publication-manifest.json\n' \
    "$OUT_DIR" "$OUT_DIR"
