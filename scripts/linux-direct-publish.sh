#!/usr/bin/env bash
#
# Publish the APT repository scripts/linux-release.sh made to the release bucket, in the order that
# keeps every client on one whole release, and record it in the repo
# (docs/proposals/desktop-linux-port.md §15; the macOS twin is scripts/macos-direct-publish.sh).
#
#   scripts/linux-direct-publish.sh --dry-run    # check + show the uploads and the manifest diff; no network
#   scripts/linux-direct-publish.sh              # upload, in order, then rewrite the manifest
#   scripts/linux-direct-publish.sh --verify     # download what the manifest names, check it
#
# Reads   build/linux-release/apt/ as scripts/linux-release.sh built it ON LINUX, copied to this Mac and
#         signed here by scripts/linux-sign-release.sh.
# Uploads s3://$RELEASES_BUCKET/apt/... → https://releases.tenshu.app/apt/..., in four phases:
#           1 the packages, 2 the by-hash index copies   Cache-Control: immutable
#           3 InRelease                                   Cache-Control: max-age=60
#           4 Release, Release.gpg, the plain indexes, the keyring and the source
# Writes  store/linux-release.json (committed; the tenshu.app Linux download pages read it).
#
# ⚠⚠ REFUSES, before any network (scripts/lib/linux_publish.py): a repository whose files are not what
# its signed Release says, a missing by-hash copy, packages not of one version or without Control, a
# keyring whose key is not the one the Release names, a source that names a test server, a downgrade,
# a published version with other bytes, and a change of key.
#
# ⚠⚠ InRelease is what moves apt from one release to the next, so it goes up after everything it
# names and before the plain files that clients without by-hash read. Nothing is ever deleted here: the
# previous release's packages and by-hash copies stay for clients that read the old InRelease a moment
# ago (§15.1). Cleaning them up later is a separate step.
#
# Environment (all optional): the same bucket, endpoint and key as the other direct releases.
#   RELEASES_ENDPOINT   default: `terraform -chdir=deploy/cloudflare-releases output -raw s3_endpoint`
#   RELEASES_BUCKET     default tenshu-releases
#   RELEASES_R2_ACCESS_KEY_ID / RELEASES_R2_SECRET_ACCESS_KEY — else the Keychain:
#                       r2-releases-access-key-id / r2-releases-secret-access-key (account tenshu). Never printed.

set -euo pipefail

ROOT="$(git -C "$(dirname "$0")" rev-parse --show-toplevel)"
cd "$ROOT"

MODE=publish
DIR=build/linux-release/apt
while [ $# -gt 0 ]; do
  case "$1" in
    --dry-run|--verify)
      [ "$MODE" = publish ] || { echo "linux-direct-publish: --dry-run and --verify do not combine" >&2; exit 2; }
      MODE="${1#--}" ;;
    -h|--help) sed -n '2,32p' "$0"; exit 0 ;;
    -*) echo "linux-direct-publish: unknown option '$1'" >&2; exit 2 ;;
    *) DIR="$1" ;;
  esac
  shift
done

RELEASES_BUCKET="${RELEASES_BUCKET:-tenshu-releases}"
MANIFEST=store/linux-release.json
HELPER=scripts/lib/linux_publish.py

log() { echo "linux-direct-publish: $*"; }
die() { echo "linux-direct-publish: $*" >&2; exit 1; }

# ── --verify ─────────────────────────────────────────────────────────────────
# Every object the committed manifest names must download from the public URL with the recorded bytes
# and hash, and the caching it was given. ⚠ The whole file, not a HEAD: R2 does not check a key's bytes.
if [ "$MODE" = verify ]; then
  command -v curl >/dev/null 2>&1 || die "curl is not on PATH"
  urls="$(python3 -I "$HELPER" urls)" || die "$MANIFEST does not check"
  TMPV="$(mktemp -d "${TMPDIR:-/tmp}/linux-verify.XXXXXX")"
  trap 'rm -rf "$TMPV"' EXIT
  header() { awk -F': *' -v h="$1" 'tolower($1)==h {sub(/\r$/, "", $2); v=$2} END {print v}' "$TMPV/headers"; }
  failed=0 checked=0
  while IFS=$'\t' read -r what url sha bytes cache; do
    [ -n "$what" ] || continue
    checked=$((checked + 1))
    problem=""
    status="$(curl -sS --max-time 900 -D "$TMPV/headers" -o "$TMPV/body" -w '%{http_code}' "$url" 2>&1 || true)"
    if [ "$status" != 200 ]; then
      problem="HTTP ${status:-no answer}"
    else
      got_sha="$(shasum -a 256 "$TMPV/body" | cut -d' ' -f1)"
      [ "$got_sha" = "$sha" ] || problem="sha256 $got_sha, manifest says $sha"
      [ -n "$problem" ] || [ "$bytes" = - ] || [ "$(wc -c < "$TMPV/body" | tr -d ' ')" = "$bytes" ] || problem="size differs"
      [ -n "$problem" ] || [ "$(header cache-control)" = "$cache" ] || problem="Cache-Control '$(header cache-control)'"
    fi
    if [ -n "$problem" ]; then echo "  FAIL $what — $url — $problem"; failed=$((failed + 1)); else echo "  ok   $what"; fi
  done <<< "$urls"
  # ⚠ The file that switches releases: the one apt reads first must be this manifest's release.
  checked=$((checked + 1))
  base="$(python3 -I -c 'import json; print(json.load(open("store/linux-release.json"))["repository"])')"
  if [ "$(curl -sS --max-time 60 -D "$TMPV/headers" -o "$TMPV/InRelease" -w '%{http_code}' "$base/dists/stable/InRelease" 2>&1 || true)" != 200 ]; then
    echo "  FAIL InRelease — not served"; failed=$((failed + 1))
  elif ! python3 -I "$HELPER" check-inrelease "$TMPV/InRelease"; then
    failed=$((failed + 1))
  elif [ "$(header cache-control)" != "public, max-age=60" ]; then
    echo "  FAIL InRelease — Cache-Control '$(header cache-control)'"; failed=$((failed + 1))
  else
    echo "  ok   InRelease"
  fi
  [ "$failed" = 0 ] || die "$failed of $checked objects are not served correctly — do not point a page at this manifest"
  log "verified $checked objects"
  exit 0
fi

# ── check + plan (no network) ────────────────────────────────────────────────
[ -d "$DIR" ] || die "no such directory: $DIR (build it on Linux with scripts/linux-release.sh, copy it here, sign it with scripts/linux-sign-release.sh)"
STAGE="$(mktemp -d "${TMPDIR:-/tmp}/linux-publish.XXXXXX")"
trap 'rm -rf "$STAGE"' EXIT
log "checking $DIR against its signed Release and the published manifest"
python3 -I "$HELPER" plan "$DIR" "$STAGE" || die "nothing was uploaded and $MANIFEST is untouched"

show_diff() {
  if [ -f "$MANIFEST" ]; then diff -u "$MANIFEST" "$STAGE/linux-release.json" || true
  else echo "--- (new) $MANIFEST"; cat "$STAGE/linux-release.json"; fi
}

if [ "$MODE" = dry-run ]; then
  log "dry run — would upload to s3://$RELEASES_BUCKET/ in this order (those already there are skipped); no network"
  while IFS=$'\t' read -r phase file key bytes _sha ctype cache; do
    printf '  %s  %-70s %10s  %s; %s\n' "$phase" "$key" "$bytes" "$ctype" "$cache"
  done < "$STAGE/objects.tsv"
  show_diff
  exit 0
fi

# ── R2 access ────────────────────────────────────────────────────────────────
keychain() { security find-generic-password -a tenshu -s "$1" -w 2>/dev/null || true; }
command -v aws >/dev/null 2>&1 || die "the 'aws' CLI is not on PATH (brew install awscli)"
if [ -z "${RELEASES_ENDPOINT:-}" ]; then
  RELEASES_ENDPOINT="$(terraform -chdir=deploy/cloudflare-releases output -raw s3_endpoint 2>/dev/null || true)"
fi
case "${RELEASES_ENDPOINT:-}" in
  https://*.r2.cloudflarestorage.com) ;;
  "") die "no R2 endpoint: set RELEASES_ENDPOINT, or run from the checkout where deploy/cloudflare-releases was applied" ;;
  *) die "RELEASES_ENDPOINT=$RELEASES_ENDPOINT is not an R2 endpoint (https://<account>.r2.cloudflarestorage.com)" ;;
esac
id="${RELEASES_R2_ACCESS_KEY_ID:-$(keychain r2-releases-access-key-id)}"
secret="${RELEASES_R2_SECRET_ACCESS_KEY:-$(keychain r2-releases-secret-access-key)}"
[ -n "$id" ] && [ -n "$secret" ] || die "no R2 key pair (deploy/cloudflare-releases/README.md)"
unset AWS_SESSION_TOKEN AWS_SECURITY_TOKEN AWS_PROFILE AWS_DEFAULT_PROFILE
export AWS_ACCESS_KEY_ID="$id" AWS_SECRET_ACCESS_KEY="$secret"
AWS=(aws --endpoint-url "$RELEASES_ENDPOINT" --region auto)
"${AWS[@]}" s3api head-bucket --bucket "$RELEASES_BUCKET" >/dev/null 2>&1 \
  || die "bucket '$RELEASES_BUCKET' does not exist (or this key cannot see it). Nothing was uploaded."

# ── the four phases, in order ────────────────────────────────────────────────
# An immutable object already there is kept only if the hash recorded with it (metadata sha256), its
# size and its headers are right. ⚠ Not size alone: a package's key is its name, so a rebuild of the same
# version and size after a run that never wrote the manifest would otherwise keep the stale file, and apt
# would refuse it ("Hash Sum mismatch"). Everything else is put, read back and hashed: R2 does not check
# that a key matches its bytes.
head_of() {
  "${AWS[@]}" s3api head-object --bucket "$RELEASES_BUCKET" --key "$1" \
    --query '[ContentLength, ContentType, CacheControl, Metadata.sha256]' --output text 2>/dev/null || true
}
phase_seen=0
while IFS=$'\t' read -r phase file key bytes sha ctype cache; do
  [ "$phase" = "$phase_seen" ] || { log "phase $phase"; phase_seen="$phase"; }
  want="$(printf '%s\t%s\t%s\t%s' "$bytes" "$ctype" "$cache" "$sha")"
  if [ "$cache" != "${cache%immutable}" ] && [ "$(head_of "$key")" = "$want" ]; then
    echo "  have   $key"
    continue
  fi
  "${AWS[@]}" s3api put-object --bucket "$RELEASES_BUCKET" --key "$key" --body "$file" \
    --content-type "$ctype" --cache-control "$cache" --metadata "sha256=$sha" >/dev/null \
    || die "upload of $key failed in phase $phase — $MANIFEST is untouched; run again to finish"
  "${AWS[@]}" s3api get-object --bucket "$RELEASES_BUCKET" --key "$key" "$STAGE/readback" >/dev/null \
    || die "could not read $key back — $MANIFEST is untouched"
  [ "$(shasum -a 256 "$STAGE/readback" | cut -d' ' -f1)" = "$sha" ] \
    || die "$key in the bucket is not the file just uploaded. Investigate before anything else; $MANIFEST is untouched"
  rm -f "$STAGE/readback"
  echo "  put    $key"
done < "$STAGE/objects.tsv"

# ── manifest last ────────────────────────────────────────────────────────────
show_diff
mkdir -p "$(dirname "$MANIFEST")"
cp "$STAGE/linux-release.json" "$MANIFEST"
python3 -I "$HELPER" check
log "done — commit $MANIFEST, check the public side with --verify, then deploy apex (the download pages read it)"
