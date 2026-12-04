#!/usr/bin/env bash
#
# Build the APT repository of one Tenshu release from the packages scripts/linux-package.sh made, ready
# to be signed (docs/proposals/desktop-linux-port.md §5.1, §15, phase L4; runbook docs/how-to/linux-release.md).
#
#   scripts/linux-release.sh [<package dir> ...]
#   ... --test-uri http://127.0.0.1:18090/apt     a repository for a local test, never to be published
#
# ⚠ It does not sign. The key is on the maintainer's Mac, which signs with scripts/linux-sign-release.sh;
# this script takes the public key from packaging/linux/keyring/, writes its fingerprint into the
# Release (`Signed-By`), and needs no secret. `--key <fingerprint>`, if given, must name that key.
#
# Reads   the .deb files in each <package dir> (default dist/linux): one build per architecture, all
#         of one suite version. Packages of several architectures may sit side by side.
# Writes  build/linux-release/apt/, the whole repository as it is published:
#           pool/main/<package>_<version>_<arch>.deb
#           dists/stable/main/binary-<arch>/Packages{,.gz,.xz}   and by-hash/SHA256/<hex> copies
#           dists/stable/Release          unsigned: Release.gpg and InRelease come from the signing script
#           tenshu-archive-keyring.gpg   the committed public key, for the download page's first install
#           tenshu.sources               the deb822 source that names that keyring (Signed-By)
#
# ⚠⚠ The repository holds ONE version, the whole suite: every package of every architecture given,
# all of the same version. A suite published in parts would let `apt upgrade` see a Control that its
# apps do not match (§4.2), so a missing package fails the build.
#
# ⚠⚠ `Acquire-By-Hash: yes`: apt fetches every index by the hash InRelease names, so for apt the index
# files are immutable like the packages and InRelease is what switches releases. The plain `Packages*`,
# `Release` and `Release.gpg` are rewritten too, for clients that do not fetch by hash, so publishing
# has an order (§15.1): packages, by-hash copies, InRelease, then the rest, and the previous release's
# packages and by-hash copies stay for a while.
#
# Needs: apt-ftparchive (apt-utils), dpkg-deb, xz, gzip. Linux only, like the packaging.
set -euo pipefail

cd "$(dirname "$0")/.."

die() { echo "✗ $*" >&2; exit 1; }

[ "$(uname -s)" = Linux ] || die "linux-release.sh runs on Linux only (this is $(uname -s))"
for tool in apt-ftparchive dpkg-deb xz gzip sha256sum sha512sum; do
    command -v "$tool" >/dev/null || die "needs $tool"
done

KEY=""
URI="https://releases.tenshu.app/apt"
DIRS=()
while [ $# -gt 0 ]; do
    case "$1" in
        --key) [ $# -ge 2 ] || die "--key needs a fingerprint"; KEY="$2"; shift ;;
        # ⚠ The one way to another address: a repository that names a test server must never be the
        # one that gets published, so it is asked for by name and said in the last line.
        --test-uri) [ $# -ge 2 ] || die "--test-uri needs an address"; URI="$2"; shift ;;
        -h|--help) sed -n '2,30p' "$0"; exit 0 ;;
        -*) die "unknown option $1" ;;
        *) DIRS+=("$1") ;;
    esac
    shift
done
# ⚠⚠ The committed public key is the repository's key: the keyring package carries it, the download
# page hands it out, and every signature is checked against it (§15.4).
KEYRING_FILE=packaging/linux/keyring/tenshu-archive-keyring.gpg
COMMITTED="$(python3 -I -c 'import sys; sys.path.insert(0, "scripts/lib"); import linux_publish as lp; print(lp.primary_fingerprint(open(sys.argv[1], "rb").read()))' "$KEYRING_FILE")" \
    || die "$KEYRING_FILE is not one OpenPGP public key"
[ -z "$KEY" ] || [ "$KEY" = "$COMMITTED" ] || die "--key $KEY is not the committed key $COMMITTED"
KEY="$COMMITTED"
[ "${#DIRS[@]}" -gt 0 ] || DIRS=(dist/linux)

SUITE=stable
COMPONENT=main
OUT=build/linux-release
REPO="$OUT/apt"
ORIGIN="Tenshu"
# Every app the suite ships, Control first, from scripts/linux-package.sh's table; and the keyring
# package, which is the same for every architecture (`Architecture: all`) and so in every index.
KEYRING_PACKAGE=tenshu-archive-keyring
APP_PACKAGES=$(sed -n 's/^    "\([a-z]*\)|.*/tenshu-\1/p' scripts/linux-package.sh)
[ -n "$APP_PACKAGES" ] || die "could not read the app table of scripts/linux-package.sh"
SUITE_PACKAGES="$APP_PACKAGES $KEYRING_PACKAGE"

# ── The key ──
# ⚠ Named by its full primary fingerprint: the Release's `Signed-By` tells apt which key may sign the
# next release, and a subkey of that primary is accepted with it.
[[ "$KEY" =~ ^[0-9A-F]{40}$ ]] || die "--key takes a full 40-character fingerprint in capitals, not $KEY"

# ── The packages ──
debs=()
for dir in "${DIRS[@]}"; do
    [ -d "$dir" ] || die "no directory $dir"
    for deb in "$dir"/tenshu-*.deb; do [ -f "$deb" ] && debs+=("$deb"); done
done
[ "${#debs[@]}" -gt 0 ] || die "no tenshu-*.deb in ${DIRS[*]}"

VERSION=""
declare -A seen=()
archs=()
for deb in "${debs[@]}"; do
    package="$(dpkg-deb -f "$deb" Package)"
    version="$(dpkg-deb -f "$deb" Version)"
    arch="$(dpkg-deb -f "$deb" Architecture)"
    [ -n "$VERSION" ] || VERSION="$version"
    [ "$version" = "$VERSION" ] || die "$deb is $version, the release is $VERSION: one version for the whole suite"
    # Every build host makes the keyring package; a release of two architectures keeps the first one.
    # (Their bytes differ by timestamps; their key is checked below.)
    [ "$package" = "$KEYRING_PACKAGE" ] && [ -n "${seen[$package/$arch]:-}" ] && continue
    [ -z "${seen[$package/$arch]:-}" ] || die "$package for $arch is given twice (${seen[$package/$arch]} and $deb)"
    seen[$package/$arch]="$deb"
    if [ "$package" = "$KEYRING_PACKAGE" ]; then
        [ "$arch" = all ] || die "$deb is for $arch: the keyring package is for all architectures"
    else
        [ "$arch" != all ] || die "$deb is for all architectures: only the keyring package is"
        case " ${archs[*]} " in *" $arch "*) ;; *) archs+=("$arch") ;; esac
    fi
done
[ "${#archs[@]}" -gt 0 ] || die "no app package in ${DIRS[*]}"
[ -n "${seen[$KEYRING_PACKAGE/all]:-}" ] || die "$KEYRING_PACKAGE is missing: a release is the whole suite"
for arch in "${archs[@]}"; do
    for package in $APP_PACKAGES; do
        [ -n "${seen[$package/$arch]:-}" ] || die "$package for $arch is missing: a release is the whole suite"
    done
done
# ⚠ The key the keyring package installs on users' machines is the key that signs: anything else would
# have their next upgrade replace the key they trust with one that does not verify the repository.
cmp -s "$KEYRING_FILE" <(dpkg-deb --fsys-tarfile "${seen[$KEYRING_PACKAGE/all]}" | tar -xOf - ./usr/share/$KEYRING_PACKAGE/tenshu-archive-keyring.gpg) \
    || die "${seen[$KEYRING_PACKAGE/all]} does not carry $KEYRING_FILE (repackage with scripts/linux-package.sh)"
for key in "${!seen[@]}"; do
    case " $(echo $SUITE_PACKAGES) " in *" ${key%/*} "*) ;; *) die "${seen[$key]} is no package of the suite" ;; esac
done

# ── The repository ──
rm -rf -- "$OUT"
mkdir -p "$REPO/pool/$COMPONENT"
for deb in "${seen[@]}"; do
    install -m 644 "$deb" "$REPO/pool/$COMPONENT/$(dpkg-deb -f "$deb" Package)_${VERSION}_$(dpkg-deb -f "$deb" Architecture).deb"
done

(
    cd "$REPO"
    for arch in "${archs[@]}"; do
        index="dists/$SUITE/$COMPONENT/binary-$arch"
        mkdir -p "$index"
        apt-ftparchive -o APT::FTPArchive::MD5=false -o APT::FTPArchive::SHA1=false \
            --arch "$arch" packages "pool/$COMPONENT" > "$index/Packages"
        # ⚠ Each architecture's index names exactly its own packages and the keyring package, the whole suite.
        listed="$(sed -n 's/^Package: //p' "$index/Packages" | sort | tr '\n' ' ')"
        [ "$listed" = "$(echo "$SUITE_PACKAGES" | tr ' ' '\n' | sort | tr '\n' ' ')" ] \
            || { echo "✗ the $arch index lists: $listed" >&2; exit 1; }
        gzip -9nk "$index/Packages"
        xz -9k "$index/Packages"
        # The by-hash copies apt fetches when the Release says Acquire-By-Hash. ⚠ apt asks by the
        # strongest hash the Release lists, which is SHA512: without that copy it falls back to the
        # plain file, the one that changes in place.
        for algorithm in SHA256 SHA512; do
            mkdir -p "$index/by-hash/$algorithm"
            for file in Packages Packages.gz Packages.xz; do
                digest="$("$(echo "$algorithm" | tr A-Z a-z)sum" "$index/$file" | cut -d' ' -f1)"
                cp "$index/$file" "$index/by-hash/$algorithm/$digest"
            done
        done
    done
    # ⚠ No MD5 or SHA1 lists: apt does not need them beside SHA256/SHA512, and newer verifiers frown on them.
    apt-ftparchive -o APT::FTPArchive::MD5=false -o APT::FTPArchive::SHA1=false \
        -o "APT::FTPArchive::Release::Origin=$ORIGIN" \
        -o "APT::FTPArchive::Release::Label=$ORIGIN" \
        -o "APT::FTPArchive::Release::Suite=$SUITE" \
        -o "APT::FTPArchive::Release::Codename=$SUITE" \
        -o "APT::FTPArchive::Release::Version=$VERSION" \
        -o "APT::FTPArchive::Release::Architectures=${archs[*]}" \
        -o "APT::FTPArchive::Release::Components=$COMPONENT" \
        -o "APT::FTPArchive::Release::Description=Tenshu $VERSION" \
        -o "APT::FTPArchive::Release::Acquire-By-Hash=yes" \
        -o "APT::FTPArchive::Release::Signed-By=$KEY" \
        release "dists/$SUITE" > "dists/$SUITE/Release.new"
    # The by-hash directories are not themselves listed: apt finds them by the hashes of the plain files.
    grep -v '/by-hash/' "dists/$SUITE/Release.new" > "dists/$SUITE/Release"
    rm "dists/$SUITE/Release.new"
)

install -m 644 "$KEYRING_FILE" "$REPO/tenshu-archive-keyring.gpg"
cat > "$REPO/tenshu.sources" <<SOURCES
Types: deb
URIs: $URI
Suites: $SUITE
Components: $COMPONENT
Signed-By: /etc/apt/keyrings/tenshu-archive-keyring.gpg
SOURCES

echo "✓ $REPO: Tenshu $VERSION for ${archs[*]}, $(echo $SUITE_PACKAGES | wc -w) packages each, for $URI, to be signed by $KEY"
echo "  next: copy $REPO to the Mac and run scripts/linux-sign-release.sh"
[ "$URI" = "https://releases.tenshu.app/apt" ] || echo "  ⚠ a TEST repository ($URI): do not publish it" >&2
