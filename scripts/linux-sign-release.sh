#!/usr/bin/env bash
#
# Sign the APT repository scripts/linux-release.sh built, on the Mac that holds the repository key
# (docs/proposals/desktop-linux-port.md §15; runbook docs/how-to/linux-release.md).
#
#   scripts/linux-sign-release.sh [<repo dir>]    default build/linux-release/apt
#
# Writes  dists/stable/InRelease and Release.gpg, signed by the key's signing subkey.
#
# ⚠⚠ The public key is not exported here: it is the committed packaging/linux/keyring/
# tenshu-archive-keyring.gpg, which the release script put into the repository and the keyring package
# installs on users' machines (§15.4). Both signatures are checked against that file alone, so a
# signing subkey the committed key does not hold (a new one, not yet committed) is refused instead of
# published to users who could not verify it.
#
# ⚠⚠ The key is a primary key that only certifies, kept offline, and a signing subkey in this Mac's
# gpg keyring (§15.3). The signature must come from that SUBKEY, which the keyring users download once
# holds from the first release on: it can then move to a token with nothing for users to do. A primary
# that signs would put the only key that can make new subkeys on this Mac, so it is refused.
#
# It never makes a key and never reads a passphrase: gpg asks through its agent (pinentry-mac, with
# the passphrase saved in the Keychain if you chose so). GNUPGHOME selects another keyring.
#
# Needs: gpg and gpgv (brew install gnupg pinentry-mac). Runs on macOS's bash 3.2 and on Linux.
set -euo pipefail

cd "$(dirname "$0")/.."

die() { echo "✗ $*" >&2; exit 1; }

KEY=""
REPO=build/linux-release/apt
while [ $# -gt 0 ]; do
    case "$1" in
        --key) [ $# -ge 2 ] || die "--key needs a fingerprint"; KEY="$2"; shift ;;
        -h|--help) sed -n '2,24p' "$0"; exit 0 ;;
        -*) die "unknown option $1" ;;
        *) REPO="$1" ;;
    esac
    shift
done

for tool in gpg gpgv; do
    command -v "$tool" >/dev/null || die "needs $tool (brew install gnupg pinentry-mac)"
done
SUITE=stable
release="$REPO/dists/$SUITE/Release"
[ -f "$release" ] || die "no $release (build it on Linux with scripts/linux-release.sh and copy it here)"
KEYRING="$REPO/tenshu-archive-keyring.gpg"
[ -f "$KEYRING" ] || die "no $KEYRING (the release script puts the committed key there)"
cmp -s "$KEYRING" packaging/linux/keyring/tenshu-archive-keyring.gpg \
    || die "$KEYRING is not the committed packaging/linux/keyring/tenshu-archive-keyring.gpg"
primary="$(gpg --batch --with-colons --show-keys "$KEYRING" 2>/dev/null | awk -F: '$1 == "fpr" {print $10; exit}')"
[ -n "$KEY" ] || KEY="$primary"
echo "$KEY" | grep -Eq '^[0-9A-F]{40}$' || die "--key takes the full 40-character primary fingerprint in capitals, not '$KEY'"
[ "$primary" = "$KEY" ] || die "the committed key's primary is '$primary', not $KEY"
signers="$(sed -n 's/^Signed-By: //p' "$release")"
[ "$signers" = "$KEY" ] || die "the Release names '$signers' in Signed-By, not $KEY: built for another key"

gpg --batch --list-secret-keys "$KEY" >/dev/null 2>&1 || die "no secret key $KEY in ${GNUPGHOME:-~/.gnupg}"

WORK="$(mktemp -d "${TMPDIR:-/tmp}/linux-sign.XXXXXX")"
trap 'rm -rf "$WORK"' EXIT

cp "$KEYRING" "$WORK/keyring.gpg"

# Signs the Release both ways. `--local-user <primary>` without `!` lets gpg pick the signing subkey.
rm -f "$REPO/dists/$SUITE/InRelease" "$release.gpg"
gpg --yes --local-user "$KEY" --digest-algo SHA512 --armor --detach-sign --output "$WORK/Release.gpg" "$release" \
    || die "gpg could not sign with $KEY (no signing subkey here, or no passphrase given)"
gpg --yes --local-user "$KEY" --digest-algo SHA512 --clearsign --output "$WORK/InRelease" "$release" \
    || die "gpg could not sign with $KEY"

# ⚠⚠ Checked the way apt checks it: against the committed key alone. And which key signed: a subkey of
# $KEY, never $KEY itself.
check() {
    gpgv --status-fd 3 --keyring "$WORK/keyring.gpg" "$@" 3>"$WORK/status" 2>"$WORK/gpgv.log" \
        || { cat "$WORK/gpgv.log" >&2; die "the signature does not verify against the committed key: a signing subkey it does not hold? Export the public key into packaging/linux/keyring/ (runbook §1), commit it, and build the release again"; }
    # VALIDSIG <signing key fpr> <date> <timestamp> <expiry> <version> <reserved> <pubkey algo> <hash algo> <class> <primary fpr>
    validsig="$(sed -n 's/^\[GNUPG:\] VALIDSIG //p' "$WORK/status")"
    [ -n "$validsig" ] || die "gpgv reported no valid signature"
    signer="$(echo "$validsig" | awk '{print $1}')"
    owner="$(echo "$validsig" | awk '{print $NF}')"
    [ "$owner" = "$KEY" ] || die "signed by a key of $owner, not of $KEY"
    [ "$signer" != "$KEY" ] || die "signed by the primary key itself: the release must be signed by its signing subkey (see the header)"
    [ "$(echo "$validsig" | awk '{print $8}')" = 10 ] || die "not a SHA512 signature"
}
check "$WORK/InRelease"
SUBKEY="$signer"
check "$WORK/Release.gpg" "$release"
[ "$signer" = "$SUBKEY" ] || die "InRelease and Release.gpg were signed by different subkeys"

# ⚠⚠ Users' machines hold the key that was last PUBLISHED, not the committed one: a release that adds a
# subkey has to be signed by a subkey they already have (runbook §4). gpg picks the newest signing
# subkey on its own, so a new one whose secret is already here would sign too early, and every machine
# would refuse the release. Checked against the published key, when there is one.
MANIFEST=store/linux-release.json
if [ -f "$MANIFEST" ]; then
    command -v curl >/dev/null || die "needs curl to fetch the published key"
    url="$(python3 -I -c 'import json, sys; print(json.load(open(sys.argv[1]))["keyring"]["url"])' "$MANIFEST")"
    sha="$(python3 -I -c 'import json, sys; print(json.load(open(sys.argv[1]))["keyring"]["sha256"])' "$MANIFEST")"
    curl -fsSL --max-time 60 -o "$WORK/published.gpg" "$url" || die "could not fetch the published key from $url"
    [ "$(shasum -a 256 "$WORK/published.gpg" | cut -d' ' -f1)" = "$sha" ] \
        || die "the key served at $url is not the one $MANIFEST records"
    cp "$WORK/published.gpg" "$WORK/keyring.gpg"
    check "$WORK/InRelease"
    [ "$signer" = "$SUBKEY" ] || die "the published key and the committed one disagree on the signer"
else
    echo "  (no $MANIFEST: a first release, nothing published to check against)"
fi

cp "$WORK/InRelease" "$REPO/dists/$SUITE/InRelease"
cp "$WORK/Release.gpg" "$release.gpg"
chmod 644 "$REPO/dists/$SUITE/InRelease" "$release.gpg"

echo "✓ $REPO signed by subkey $SUBKEY of $KEY"
echo "  next: scripts/linux-direct-publish.sh --dry-run"
