#!/usr/bin/env bash
# Publish Tenshu's own F-Droid repository: an index of the APKs store/android-release.json names.
#
#   scripts/fdroid-repo.sh --init-key     # once: create the index-signing key in the Keychain
#   scripts/fdroid-repo.sh --dry-run      # build it into build/fdroid-repo with a throwaway key; no upload
#   scripts/fdroid-repo.sh                # build, sign, upload to s3://tenshu-releases/fdroid/repo/,
#                                         # then write store/fdroid-repo.json
#   scripts/fdroid-repo.sh --verify       # check the public repository against the committed files
#
# Run it after every `android-direct-publish.sh`: the repository is a function of the committed
# manifest. It builds no app: each APK is downloaded from the manifest's URL and must hash to the
# manifest's SHA-256. Users add https://releases.tenshu.app/fdroid/repo in an F-Droid client, which
# pins the index key's fingerprint (android-direct-apk-distribution.md D6, threat model A50).
#
# Needs:  Pillow (play-listing-assets.py), fdroidserver (`fdroid` on PATH, or FDROID=<path>; measured with 2.4.6: pipx install
#         fdroidserver), keytool, curl, aws (publish), the Android SDK (ANDROID_HOME, default
#         ~/Library/Android/sdk).
# Keychain items (account `tenshu`), created by --init-key:
#   fdroid-repo-keystore            the PKCS12 keystore, base64, alias `tenshu-fdroid`
#   fdroid-repo-keystore-password   its password
# R2 access as in android-direct-publish.sh (RELEASES_ENDPOINT, r2-releases-* Keychain items).

set -euo pipefail

ROOT="$(git -C "$(dirname "$0")" rev-parse --show-toplevel)"
cd "$ROOT"

MODE=publish
case "${1:-}" in
  "") ;;
  --init-key) MODE=init ;;
  --dry-run) MODE=dry-run ;;
  --verify) MODE=verify ;;
  -h|--help) sed -n '2,22p' "$0"; exit 0 ;;
  *) echo "fdroid-repo: unknown argument '$1'" >&2; exit 2 ;;
esac

ACCOUNT=tenshu
KEYSTORE_ITEM=fdroid-repo-keystore
PASSWORD_ITEM=fdroid-repo-keystore-password
ALIAS=tenshu-fdroid
RECORD=store/fdroid-repo.json
WORK=build/fdroid-repo
CACHE=build/fdroid-repo-cache
ASSETS=build/fdroid-repo-assets
RELEASES_BUCKET="${RELEASES_BUCKET:-tenshu-releases}"
PREFIX=fdroid/repo/
ADDRESS=https://releases.tenshu.app/fdroid/repo
APK_TYPE="application/vnd.android.package-archive"
# APK names carry the versionCode, so a name keeps its bytes; a day, not `immutable`, in case a code
# is ever re-cut. The index changes in place, so a client sees a release within minutes.
APK_CACHE="public, max-age=86400"
INDEX_CACHE="public, max-age=300"
FDROID="${FDROID:-fdroid}"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"

log() { echo "fdroid-repo: $*"; }
die() { echo "fdroid-repo: $*" >&2; exit 1; }
keychain() { security find-generic-password -a "$ACCOUNT" -s "$1" -w 2>/dev/null || true; }
# A certificate's SHA-256 as F-Droid writes it: lower case, no colons.
fingerprint() { grep -m1 'SHA256:' | sed -E 's/.*SHA256: *//' | tr -d ':' | tr 'A-F' 'a-f'; }

STAGE="$(mktemp -d "${TMPDIR:-/tmp}/fdroid-repo.XXXXXX")"
trap 'rm -rf "$STAGE"' EXIT

# ── --init-key ───────────────────────────────────────────────────────────────
if [ "$MODE" = init ]; then
  [ -z "$(keychain "$KEYSTORE_ITEM")" ] \
    || die "'$KEYSTORE_ITEM' already exists in the Keychain. A new key means every user removes the repository and adds it again: delete the item deliberately first."
  password="$(openssl rand -base64 30)"
  # ⚠ Through the environment, never argv, so the password is not visible in `ps`.
  STOREPASS="$password" keytool -genkeypair -keystore "$STAGE/key.p12" -storetype PKCS12 \
    -alias "$ALIAS" -keyalg RSA -keysize 4096 -validity 10950 \
    -dname "CN=Tenshu F-Droid repository, O=Tenshu" -storepass:env STOREPASS >/dev/null
  # ⚠ Through `security -i`'s stdin, not its argv: `ps` would show the key and password otherwise.
  # Both values are base64, so they need no quoting there.
  printf 'add-generic-password -U -a %s -s %s -w %s\nadd-generic-password -U -a %s -s %s -w %s\n' \
    "$ACCOUNT" "$PASSWORD_ITEM" "$password" "$ACCOUNT" "$KEYSTORE_ITEM" "$(base64 < "$STAGE/key.p12" | tr -d '\n')" \
    | security -i >/dev/null
  [ "$(keychain "$PASSWORD_ITEM")" = "$password" ] && [ -n "$(keychain "$KEYSTORE_ITEM")" ] || die "the Keychain did not take the key"
  echo "Key generated into the Keychain (account $ACCOUNT: $KEYSTORE_ITEM, $PASSWORD_ITEM)."
  echo "Index fingerprint: $(STOREPASS="$password" keytool -list -v -keystore "$STAGE/key.p12" -storepass:env STOREPASS | fingerprint)"
  echo "⚠ The Keychain holds the only copy. Back it up offline with the side-channel key (threat model A50)."
  exit 0
fi

# ── --verify ─────────────────────────────────────────────────────────────────
# Public, no credentials. The index must be signed by the committed fingerprint, list exactly the
# manifest's APKs, and every APK must download from the repository with the manifest's hash.
if [ "$MODE" = verify ]; then
  want="$(python3 -I scripts/lib/fdroid_repo.py fingerprint)" || die "$RECORD does not check"
  curl -fsS --max-time 60 -o "$STAGE/entry.jar" "$ADDRESS/entry.jar" || die "no $ADDRESS/entry.jar"
  got="$(keytool -printcert -jarfile "$STAGE/entry.jar" | fingerprint)"
  [ "$got" = "$want" ] || die "entry.jar is signed by $got, $RECORD pins $want"
  jarsigner -verify "$STAGE/entry.jar" >/dev/null 2>&1 || die "entry.jar's signature does not verify"
  # Older clients read the v1 index instead: it must carry the same signer.
  curl -fsS --max-time 60 -o "$STAGE/index-v1.jar" "$ADDRESS/index-v1.jar" || die "no $ADDRESS/index-v1.jar"
  [ "$(keytool -printcert -jarfile "$STAGE/index-v1.jar" | fingerprint)" = "$want" ] || die "index-v1.jar is not signed by $want"
  jarsigner -verify "$STAGE/index-v1.jar" >/dev/null 2>&1 || die "index-v1.jar's signature does not verify"
  unzip -p "$STAGE/entry.jar" entry.json > "$STAGE/entry.json"
  read -r index_name index_sha < <(python3 -I -c 'import json,sys; i=json.load(open(sys.argv[1]))["index"]; print(i["name"], i["sha256"])' "$STAGE/entry.json")
  curl -fsS --max-time 60 -o "$STAGE/index-v2.json" "$ADDRESS$index_name" || die "no $ADDRESS$index_name"
  [ "$(shasum -a 256 "$STAGE/index-v2.json" | cut -d' ' -f1)" = "$index_sha" ] \
    || die "$index_name does not hash to what the signed entry.jar names"
  python3 -I scripts/lib/fdroid_repo.py check-index "$STAGE/index-v2.json"
  apks="$(python3 -I -c 'import json,sys
for p in json.load(open(sys.argv[1]))["packages"].values():
    for v in p["versions"].values(): print(v["file"]["name"], v["file"]["sha256"])' "$STAGE/index-v2.json")"
  while read -r name sha; do
    curl -fsS --max-time 600 -o "$STAGE/apk" "$ADDRESS$name" || die "no $ADDRESS$name"
    [ "$(shasum -a 256 "$STAGE/apk" | cut -d' ' -f1)" = "$sha" ] || die "$name does not hash to $sha"
    echo "  ok   ${name#/}"
  done <<< "$apks"
  log "verified: index signed by $want, $(wc -l <<< "$apks" | tr -d ' ') APKs"
  exit 0
fi

# ── build (dry run and publish) ──────────────────────────────────────────────
command -v "$FDROID" >/dev/null 2>&1 || die "'$FDROID' not found: pipx install fdroidserver (or set FDROID)"
command -v keytool >/dev/null 2>&1 || die "keytool is not on PATH"
keystore="$STAGE/index.p12"
if [ "$MODE" = dry-run ]; then
  # A throwaway key, so the dry run takes the same signing path as a publish.
  FDROID_KEYSTORE_PASS="$(openssl rand -base64 30)"; export FDROID_KEYSTORE_PASS
  STOREPASS="$FDROID_KEYSTORE_PASS" keytool -genkeypair -keystore "$keystore" -storetype PKCS12 \
    -alias "$ALIAS" -keyalg RSA -keysize 2048 -validity 1 -dname "CN=dry run" -storepass:env STOREPASS >/dev/null
  KEY_FPR="$(STOREPASS="$FDROID_KEYSTORE_PASS" keytool -list -v -keystore "$keystore" -storepass:env STOREPASS | fingerprint)"
else
  encoded="$(keychain "$KEYSTORE_ITEM")"; FDROID_KEYSTORE_PASS="$(keychain "$PASSWORD_ITEM")"
  [ -n "$encoded" ] && [ -n "$FDROID_KEYSTORE_PASS" ] || die "no index key in the Keychain: run scripts/fdroid-repo.sh --init-key"
  export FDROID_KEYSTORE_PASS
  printf '%s' "$encoded" | base64 -d > "$keystore"
  unset encoded
  KEY_FPR="$(STOREPASS="$FDROID_KEYSTORE_PASS" keytool -list -v -keystore "$keystore" -storepass:env STOREPASS | fingerprint)"
  [ -n "$KEY_FPR" ] || die "could not read the index certificate from the keystore"
  if [ -f "$RECORD" ]; then
    pinned="$(python3 -I -c 'import json,sys; print(json.load(open(sys.argv[1]))["fingerprint"])' "$RECORD")"
    [ "$pinned" = "$KEY_FPR" ] || die "the Keychain key is $KEY_FPR, $RECORD pins $pinned: every client would refuse the new index"
  fi
fi

rm -rf "${ROOT:?}/$WORK" "${ROOT:?}/$ASSETS"
mkdir -p "$WORK" "$CACHE"
# The Play listing's icon, feature graphic and screenshots, so both stores show the same listing.
python3 scripts/play-listing-assets.py $(python3 -I -B -c 'import sys; sys.path.insert(0, "scripts/lib"); import direct_publish; print(" ".join(direct_publish.APPS))') \
  --out "$ASSETS" > "$STAGE/assets.log" 2>&1 || { cat "$STAGE/assets.log" >&2; die "play-listing-assets.py failed"; }
downloads="$(python3 -I scripts/lib/fdroid_repo.py prepare "$WORK" "$keystore" "$ASSETS")" || die "nothing was built"
while IFS=$'\t' read -r app url sha bytes name; do
  if [ ! -f "$CACHE/$sha.apk" ]; then
    curl -fsS --max-time 600 -o "$CACHE/$sha.part" "$url" || die "download of $app failed: $url"
    mv "$CACHE/$sha.part" "$CACHE/$sha.apk"
  fi
  # ⚠ Hashed every run, cached or not: the index is about to vouch for these bytes.
  [ "$(shasum -a 256 "$CACHE/$sha.apk" | cut -d' ' -f1)" = "$sha" ] \
    || { rm -f "$CACHE/$sha.apk"; die "$app: $url does not hash to the manifest's $sha"; }
  [ "$(wc -c < "$CACHE/$sha.apk" | tr -d ' ')" = "$bytes" ] || die "$app: size differs from the manifest"
  cp "$CACHE/$sha.apk" "$WORK/repo/$name"
  echo "  apk  $name"
done <<< "$downloads"

( cd "$WORK" && "$FDROID" update --create-metadata ) > "$STAGE/update.log" 2>&1 \
  || { cat "$STAGE/update.log" >&2; die "fdroid update failed"; }
grep -E 'WARNING|ERROR' "$STAGE/update.log" | grep -v 'repo_icon' || true
python3 -I scripts/lib/fdroid_repo.py check-index "$WORK/repo/index-v2.json" || die "nothing was uploaded"

# Everything under repo/ but fdroidserver's run status. The entry point goes last, so a client never
# reads an entry that names an index not yet uploaded.
( cd "$WORK/repo" && find . -type f ! -path './status/*' | sed 's|^\./||' | LC_ALL=C sort ) > "$STAGE/files"
{ grep '\.apk$' "$STAGE/files" || true; grep -v '\.apk$' "$STAGE/files" | grep -vE '^entry\.(jar|json)$' || true
  grep -E '^entry\.(jar|json)$' "$STAGE/files" || true; } > "$STAGE/order"

signed="$(keytool -printcert -jarfile "$WORK/repo/entry.jar" | fingerprint)"
[ "$signed" = "$KEY_FPR" ] || die "entry.jar is signed by '$signed', not the key $KEY_FPR"

if [ "$MODE" = dry-run ]; then
  log "dry run: built $WORK/repo, signed with a throwaway key; would upload $(wc -l < "$STAGE/order" | tr -d ' ') objects to s3://$RELEASES_BUCKET/$PREFIX"
  log "the index lists: $(python3 -I -c 'import json,sys
d=json.load(open(sys.argv[1]))["packages"]
print(", ".join(k + " " + str(next(iter(v["versions"].values()))["manifest"]["versionCode"]) for k, v in sorted(d.items())))' "$WORK/repo/index-v2.json")"
  exit 0
fi

# ── R2 access (as android-direct-publish.sh) ─────────────────────────────────
command -v aws >/dev/null 2>&1 || die "the 'aws' CLI is not on PATH (brew install awscli)"
if [ -z "${RELEASES_ENDPOINT:-}" ]; then
  RELEASES_ENDPOINT="$(terraform -chdir=deploy/cloudflare-releases output -raw s3_endpoint 2>/dev/null || true)"
fi
case "${RELEASES_ENDPOINT:-}" in
  https://*.r2.cloudflarestorage.com) ;;
  *) die "no R2 endpoint: set RELEASES_ENDPOINT (https://<account>.r2.cloudflarestorage.com)" ;;
esac
id="${RELEASES_R2_ACCESS_KEY_ID:-$(keychain r2-releases-access-key-id)}"
secret="${RELEASES_R2_SECRET_ACCESS_KEY:-$(keychain r2-releases-secret-access-key)}"
[ -n "$id" ] && [ -n "$secret" ] || die "no R2 key pair (r2-releases-access-key-id / r2-releases-secret-access-key)"
unset AWS_SESSION_TOKEN AWS_SECURITY_TOKEN AWS_PROFILE AWS_DEFAULT_PROFILE
export AWS_ACCESS_KEY_ID="$id" AWS_SECRET_ACCESS_KEY="$secret"
AWS=(aws --endpoint-url "$RELEASES_ENDPOINT" --region auto)
"${AWS[@]}" s3api head-bucket --bucket "$RELEASES_BUCKET" >/dev/null 2>&1 || die "bucket '$RELEASES_BUCKET' not reachable"

content_type() {
  case "$1" in
    *.apk) echo "$APK_TYPE" ;; *.json) echo application/json ;; *.jar) echo application/java-archive ;;
    *.xml) echo application/xml ;; *.png) echo image/png ;; *.jpg|*.jpeg) echo image/jpeg ;;
    *.html) echo "text/html; charset=utf-8" ;; *.css) echo text/css ;; *.txt) echo "text/plain; charset=utf-8" ;;
    *) echo application/octet-stream ;;
  esac
}

# What the index being replaced names (APKs, icons, screenshots): kept one more release, because a
# client or edge may hold that index for INDEX_CACHE after this run.
"${AWS[@]}" s3api get-object --bucket "$RELEASES_BUCKET" --key "${PREFIX}index-v2.json" "$STAGE/previous.json" >/dev/null 2>&1 \
  || echo '{}' > "$STAGE/previous.json"
python3 -I -c 'import json, sys
def walk(v):
    if isinstance(v, dict):
        n = v.get("name")
        if isinstance(n, str) and n.startswith("/"): print(n[1:])
        for x in v.values(): walk(x)
    elif isinstance(v, list):
        for x in v: walk(x)
walk(json.load(open(sys.argv[1])))' "$STAGE/previous.json" | LC_ALL=C sort -u > "$STAGE/previous"

log "uploading $(wc -l < "$STAGE/order" | tr -d ' ') objects to s3://$RELEASES_BUCKET/$PREFIX"
while read -r rel; do
  file="$WORK/repo/$rel"; key="$PREFIX$rel"
  case "$rel" in *.apk) cache="$APK_CACHE" ;; *) cache="$INDEX_CACHE" ;; esac
  "${AWS[@]}" s3api put-object --bucket "$RELEASES_BUCKET" --key "$key" --body "$file" \
    --content-type "$(content_type "$rel")" --cache-control "$cache" >/dev/null || die "upload of $key failed"
  have="$("${AWS[@]}" s3api head-object --bucket "$RELEASES_BUCKET" --key "$key" --query ContentLength --output text 2>/dev/null || true)"
  [ "$have" = "$(wc -c < "$file" | tr -d ' ')" ] || die "$key reads back as $have bytes"
  case "$rel" in
    *.apk)
      # ⚠ R2 does not check bytes against anything (T-DA-01): hash each APK back before the index,
      # uploaded after it, vouches for it.
      "${AWS[@]}" s3api get-object --bucket "$RELEASES_BUCKET" --key "$key" "$STAGE/readback" >/dev/null
      [ "$(shasum -a 256 < "$STAGE/readback" | cut -d' ' -f1)" = "$(shasum -a 256 < "$file" | cut -d' ' -f1)" ] \
        || die "$key in the bucket does not hash to the uploaded file: investigate before anything else"
      rm -f "$STAGE/readback"; echo "  put  $rel" ;;
  esac
done < "$STAGE/order"

# What an earlier run left under the prefix and neither this index nor the one it replaced names.
"${AWS[@]}" s3api list-objects-v2 --bucket "$RELEASES_BUCKET" --prefix "$PREFIX" \
  --query 'Contents[].Key' --output text | tr '\t' '\n' | grep -v '^None$' | sed "s|^$PREFIX||" | LC_ALL=C sort > "$STAGE/present"
comm -23 "$STAGE/present" <(LC_ALL=C sort -u "$STAGE/order" "$STAGE/previous") | while read -r rel; do
  [ -n "$rel" ] || continue
  "${AWS[@]}" s3api delete-object --bucket "$RELEASES_BUCKET" --key "$PREFIX$rel" >/dev/null
  echo "  del  $rel"
done

python3 -I scripts/lib/fdroid_repo.py record "$KEY_FPR" "$STAGE"
if [ -f "$RECORD" ]; then diff -u "$RECORD" "$STAGE/fdroid-repo.json" || true; else cat "$STAGE/fdroid-repo.json"; fi
cp "$STAGE/fdroid-repo.json" "$RECORD"
python3 -I scripts/lib/fdroid_repo.py check
log "done: commit $RECORD, then check the public side with scripts/fdroid-repo.sh --verify"
