#!/usr/bin/env bash
#
# Build the Linux packages of the desktop suite: one `.deb` per app, installed root-owned under
# /opt/tenshu/<app> (docs/proposals/desktop-linux-port.md §4, phase L3).
#
#   scripts/linux-package.sh                 # build the app images, then the packages
#   scripts/linux-package.sh --skip-build    # package the app images that are already built
#   scripts/linux-package.sh control maps    # build only these apps' images, then package all ten
#
# Output: dist/linux/tenshu-<app>_<version>_<arch>.deb
#
# ⚠⚠ Linux only, and for the architecture it runs on: an app image holds that host's launcher and
# runtime, so there is no cross-building. It refuses elsewhere instead of producing a wrong package.
#
# ⚠⚠ The directory under /opt/tenshu is the app's identity to the IPC peer gate
# (`ClientBinding.LinuxInstallDir`, `FirstPartyDesktopPeers.LINUX_CONTROL_DIRS`): the first column of APPS.
# The gate admits a peer only when every directory down to the launcher is owned by root and not
# writable by anyone else, which is why the package is built with --root-owner-group and the modes are
# set here and not left to the build host's umask.
#
# ⚠ Every app depends on `tenshu-control (= <version>)`: the suite moves in lockstep (§4.2).
#
# ⚠⚠ `tenshu-control` also carries what the apps share: one Java runtime in /opt/tenshu/runtime and
# one copy of every file all the apps have in /opt/tenshu/common (linux_share_files.py, §14). An app's
# package holds only its launcher and its own files, so it is useless, and uninstallable, without the
# Control of its exact version. Every app is therefore packaged in every run.
#
# ⚠⚠ Every native library is moved out of its jar into the image (linux_stage_natives.py, tested by
# test_linux_stage_natives.py): one left in a jar is unpacked into /tmp at run time and loaded from there.
#
# Needs: dpkg-deb, dpkg-query, ldd, readelf (binutils), python3 with PIL (python3-pil), and to build: JDK 17 + 25.
set -euo pipefail

cd "$(dirname "$0")/.."

[ "$(uname -s)" = "Linux" ] || { echo "✗ linux-package.sh builds on Linux only (this is $(uname -s))" >&2; exit 2; }
for tool in dpkg-deb dpkg-query dpkg ldd readelf python3; do
    command -v "$tool" >/dev/null || { echo "✗ needs $tool" >&2; exit 2; }
done
python3 -c 'import PIL' 2>/dev/null || { echo "✗ needs python3 with PIL (apt install python3-pil)" >&2; exit 2; }

SKIP_BUILD=0
ONLY=()
for argument in "$@"; do
    case "$argument" in
        --skip-build) SKIP_BUILD=1 ;;
        -*) echo "✗ unknown option $argument" >&2; exit 2 ;;
        *) ONLY+=("$argument") ;;
    esac
done

ARCH="$(dpkg --print-architecture)"
# ⚠ Control's, whichever apps are built: every package depends on exactly this version of
# tenshu-control, so an app built alone at another version would be a package that cannot install.
SUITE_VERSION="$(sed -n 's/^val desktopMarketingVersion = "\(.*\)"$/\1/p' apps/control/control-desktop/build.gradle.kts)"
[ -n "$SUITE_VERSION" ] || { echo "✗ no desktopMarketingVersion in apps/control/control-desktop/build.gradle.kts" >&2; exit 1; }
OUT="dist/linux"
STAGE="$OUT/stage"
MAINTAINER="Tenshu <support@tenshu.app>"
# The repository's public key, committed (§15.4). ⚠ Exactly the key the releases are signed with: the
# release and signing scripts refuse anything else.
KEYRING_PACKAGE=tenshu-archive-keyring
KEYRING_FILE=packaging/linux/keyring/tenshu-archive-keyring.gpg

# app directory | Gradle module | launcher / image name | reverse-DNS id | one-line description
APPS=(
    "control|control-desktop|TenshuControl|app.tenshu.control|Sync for your Tenshu apps"
    "drive|drive-desktop|TenshuDrive|app.tenshu.drive|Encrypted file storage"
    "calendar|calendar-desktop|TenshuCalendar|app.tenshu.calendar|Private, encrypted calendar"
    "contacts|contacts-desktop|TenshuContacts|app.tenshu.contacts|Your contacts, encrypted"
    "fit|fit-desktop|TenshuFit|app.tenshu.fit|Workouts and health, private"
    "home|home-desktop|TenshuHome|app.tenshu.home|Your Tenshu Hub's devices"
    "maps|maps-desktop|TenshuMaps|app.tenshu.maps|Offline maps of your places"
    "mia|mia-desktop|TenshuMia|app.tenshu.mia|Ask about your Tenshu data"
    "photos|photos-desktop|TenshuPhotos|app.tenshu.photos|Your encrypted photo library"
    "timeline|timeline-desktop|TenshuTimeline|app.tenshu.timeline|Where you went, kept private"
)

# Named apps limit what is BUILT. ⚠⚠ Every app is packaged every time: what the packages share is
# decided over all of them, so packages of two runs with different app sets would not fit together.
# ⚠ A name that is no app is an error, not an empty run.
BUILD=("${APPS[@]}")
if [ "${#ONLY[@]}" -gt 0 ]; then
    BUILD=()
    for name in "${ONLY[@]}"; do
        match=""
        for app in "${APPS[@]}"; do [ "${app%%|*}" = "$name" ] && match="$app"; done
        [ -n "$match" ] || { echo "✗ no app named $name (one of: $(printf '%s ' "${APPS[@]%%|*}"))" >&2; exit 2; }
        BUILD+=("$match")
    done
fi

if [ "$SKIP_BUILD" = 0 ]; then
    tasks=()
    for app in "${BUILD[@]}"; do IFS='|' read -r _ module _ _ _ <<<"$app"; tasks+=(":$module:createDistributable"); done
    ./gradlew "${tasks[@]}" --console=plain
fi

# The packages a tree's native libraries need, as `Depends:` wants them. Read from what the libraries
# link against on this host, the way jpackage's own deb packaging does it. Each carries this host's
# upstream version as its floor, so a package built on one release does not install on an older one
# and then fail on a missing symbol.
#
# ⚠ It fails, and does not guess, on a library nothing provides: one the linker cannot find that the
# image does not carry itself, or one that belongs to no package.
depends_of() {
    local tree="$1" ours="$2" linked lib name owner version
    # ldd exits non-zero on the scripts and static files among the executables; its output is what counts.
    linked="$(find "$tree" -type f \( -name '*.so' -o -name '*.so.*' -o -perm -u+x \) -print0 | { xargs -0 -r ldd 2>/dev/null || true; })"
    [ -n "$linked" ] || { echo "✗ ldd read nothing under $tree" >&2; return 1; }

    # The image's own libraries find each other through whoever loads them, so ldd alone cannot:
    # libjvm.so through the launcher, and libonnxruntime.so.1 is the name libonnxruntime.so answers to.
    local sonames
    # ⚠ Looked for in every package of ours ($ours): the runtime is in Control's, not in the app's.
    sonames="$(find "$ours" -type f -name '*.so*' -exec readelf -d {} + 2>/dev/null | sed -n 's/.*(SONAME).*\[\(.*\)\]/\1/p')"
    while read -r name; do
        [ -n "$(find "$ours" -name "$name" -print -quit)" ] || grep -qxF "$name" <<<"$sonames" || { echo "✗ $name is linked against, not on this host and not in any Tenshu package" >&2; return 1; }
    done < <(awk '/=> not found/ {print $1}' <<<"$linked" | sort -u)

    while read -r lib; do
        # Libraries the image brings itself are not a dependency on anything. ⚠ A diverted file answers
        # with `diversion by …` or, for an administrator's own, `local diversion from/to:` lines before
        # its owner: neither is a package.
        case "$lib" in "$PWD"/*) continue ;; esac
        owner="$( { dpkg-query -S "$(readlink -f "$lib")" 2>/dev/null || dpkg-query -S "$lib" 2>/dev/null || true; } | grep -v -E '^(local )?diversion ' | head -1 | cut -d: -f1)"
        [ -n "$owner" ] || { echo "✗ $lib belongs to no package" >&2; return 1; }
        version="$(dpkg-query -W -f '${Version}' "$owner")"
        echo "$owner (>= ${version%-*})"
    done < <(awk '/=> \// {print $3}' <<<"$linked" | sort -u) | sort -u | paste -sd, | sed 's/,/, /g'
}

# A failed run leaves no package from an earlier one behind to be mistaken for its result.
rm -rf -- "$STAGE"
rm -f -- "$OUT"/tenshu-*.deb
mkdir -p "$STAGE"

# ── 1. Stage every app as jpackage made it, with its native libraries moved into the image. ──

for app in "${APPS[@]}"; do
    IFS='|' read -r dir module image id summary <<<"$app"
    module="apps/$dir/$module"
    src="$module/build/compose/binaries/main/app/$image"
    [ -x "$src/bin/$image" ] || { echo "✗ no app image at $src (run without --skip-build)" >&2; exit 1; }

    # Control and Drive name their version once (`desktopMarketingVersion`); the others write it in place.
    version="$(sed -n 's/^val desktopMarketingVersion = "\(.*\)"$/\1/p' "$module/build.gradle.kts")"
    [ -n "$version" ] || version="$(sed -n 's/^ *packageVersion = "\(.*\)"$/\1/p' "$module/build.gradle.kts" | head -1)"
    [ -n "$version" ] || { echo "✗ no version in $module/build.gradle.kts" >&2; exit 1; }
    [ "$version" = "$SUITE_VERSION" ] || { echo "✗ $module is $version, the suite is $SUITE_VERSION: every app ships one version" >&2; exit 1; }

    # ⚠ The version is read from the build file, so an image left from an older build would be shipped
    # under a number it is not. The launcher's own configuration says what it was built as.
    cfg="$src/lib/app/$image.cfg"
    grep -qxF "java-options=-Djpackage.app-version=$version" "$cfg" \
        || { echo "✗ the app image at $src was not built as $version (run without --skip-build)" >&2; exit 1; }
    grep -qxF "java-options=-XX:+DisableAttachMechanism" "$cfg" \
        || { echo "✗ the app image at $src starts without -XX:+DisableAttachMechanism" >&2; exit 1; }
    # The windows' class is the main class with dashes for dots (LinuxWindowClass). A desktop entry
    # that names another one leaves the window without its launcher icon, and nothing else says so.
    window_class="$(sed -n 's/^app\.mainclass=//p' "$cfg" | head -1 | tr . -)"
    [ -n "$window_class" ] || { echo "✗ $cfg names no main class" >&2; exit 1; }
    grep -qxF "StartupWMClass=$window_class" "packaging/linux/$dir/$id.desktop" \
        || { echo "✗ $id.desktop does not say StartupWMClass=$window_class" >&2; exit 1; }
    # ⚠⚠ The gate admits any file in bin/ as the app, so the launcher is the only thing allowed there.
    [ "$(ls -A "$src/bin")" = "$image" ] || { echo "✗ $src/bin holds more than the launcher" >&2; exit 1; }

    pkg="tenshu-$dir"
    root="$STAGE/$pkg"
    install -d "$root/opt/tenshu/$dir" "$root/usr/share/applications" "$root/usr/share/metainfo" "$root/DEBIAN"
    cp -a "$src/." "$root/opt/tenshu/$dir/"

    # ⚠⚠ A library unpacked at run time lands in /tmp, where the user can swap it. Each one is moved
    # out of its jar into the image, so everything the app loads is under /opt (§4.1).
    python3 scripts/linux_stage_natives.py "$root/opt/tenshu/$dir" "$image" "$ARCH"

    if command -v desktop-file-validate >/dev/null; then
        desktop-file-validate "packaging/linux/$dir/$id.desktop"
    else
        echo "  (desktop-file-validate is not installed: $id.desktop is not checked)" >&2
    fi
    install -m 644 "packaging/linux/$dir/$id.desktop" "$root/usr/share/applications/$id.desktop"
    sed -e "s/@VERSION@/$version/" -e "s/@DATE@/$(date -u +%Y-%m-%d)/" "packaging/linux/$dir/$id.metainfo.xml" \
        > "$root/usr/share/metainfo/$id.metainfo.xml"

    # The hicolor icon set, from the 1024 px icon the app image carries.
    python3 - "$src/lib/$image.png" "$root/usr/share/icons/hicolor" "$id" <<'PY'
import os, sys
from PIL import Image
source, hicolor, name = sys.argv[1:4]
icon = Image.open(source).convert("RGBA")
if icon.width != icon.height:
    sys.exit(f"✗ {source} is not square ({icon.width}x{icon.height})")
for size in (16, 24, 32, 48, 64, 128, 256, 512):
    out = os.path.join(hicolor, f"{size}x{size}", "apps")
    os.makedirs(out, exist_ok=True)
    icon.resize((size, size), Image.LANCZOS).save(os.path.join(out, name + ".png"))
PY

    # Drive in Nautilus (desktop-linux-file-manager.md §5.6, F4): the extension and its emblems ship with Control,
    # whose socket they talk to. They do nothing until the user turns on "Show Drive in the file manager".
    if [ "$dir" = control ]; then
        install -D -m 644 packaging/linux/control/nautilus/tenshu-drive.py \
            "$root/usr/share/nautilus-python/extensions/tenshu-drive.py"
        install -d "$root/usr/share/icons/hicolor/scalable/emblems"
        install -m 644 packaging/linux/control/nautilus/emblems/*.svg "$root/usr/share/icons/hicolor/scalable/emblems/"
    fi

done

# ── 2. One runtime and one copy of what every app carries, in Control's package (§14). ──
# ⚠⚠ Control's, because every other package depends on exactly this version of it: an app is never
# installed beside shared files of another build.
share=()
for app in "${APPS[@]}"; do IFS='|' read -r dir _ image _ _ <<<"$app"; share+=("$dir:$image"); done
python3 scripts/linux_share_files.py "$STAGE" control "${share[@]}"

# ── 3. Modes, dependencies, packages. ──
version="$SUITE_VERSION"
for app in "${APPS[@]}"; do
    IFS='|' read -r dir module image id summary <<<"$app"
    pkg="tenshu-$dir"
    root="$STAGE/$pkg"

    # ⚠⚠ The gate reads these modes: nothing group- or world-writable, the launcher readable (a
    # launcher that is execute-only makes its process unreadable to the gate on the other side).
    # Whatever the build host's umask was: what the owner may execute, everyone may, and no file or
    # directory carries a setuid, setgid or sticky bit.
    find "$root" -type d -exec chmod u=rwx,go=rx,ug-s,-t {} +
    find "$root" -type f -exec chmod u+rw,go+rX,go-w,ug-s,-t {} +
    chmod 755 "$root/opt/tenshu/$dir/bin/$image"
    # ⚠⚠ What the launcher was told to load has to be there: a path into the shared directories that
    # names nothing is an app that fails at its first class.
    while read -r entry; do
        case "$entry" in
            /opt/tenshu/*) [ -e "$STAGE/tenshu-control$entry" ] || { echo "✗ $image.cfg names $entry, which no package installs" >&2; exit 1; } ;;
        esac
    done < <(sed -n -e 's/^app\.classpath=//p' -e 's/^app\.runtime=//p' -e 's/^java-options=-D[^=]*=\(\/opt\/tenshu\/.*\)$/\1/p' "$root/opt/tenshu/$dir/lib/app/$image.cfg")

    depends="$(depends_of "$root/opt/tenshu" "$STAGE")"
    if [ "$dir" = control ]; then
        [ -n "$depends" ] || { echo "✗ $pkg would declare no dependencies" >&2; exit 1; }
        # Through Control, every machine with any Tenshu app has the keyring package (§15.4).
        depends="$KEYRING_PACKAGE (= $version), $depends"
        # ⚠ The file-manager mount loads libfuse at run time (FFM, by soname), so depends_of's ldd never sees it,
        # and mounts through the setuid fusermount3 (desktop-linux-file-manager.md §4.2). `.so.4` is libfuse 3.17's.
        depends="$depends, fuse3, libfuse3-3 | libfuse3-4"
    else
        depends="tenshu-control (= $version)${depends:+, $depends}"
    fi
    # ⚠ The live map's natives (LWJGL, MapLibre's engine) link only the C runtime (libc, libm, libpthread, libdl): they dlopen the GL stack by
    # soname when a map opens, so depends_of's ldd never sees it (desktop-basemap-renderer.md §8). LWJGL's
    # EGL wants libEGL.so.1 and its GL libGLX.so.0; the engine takes libOpenGL.so.0 or else libGL.so.1.
    # ⚠ These are glvnd's dispatchers only: the driver behind them (Mesa or a vendor's) is the machine's.
    if grep -q '^java-options=-Dtenshu.maplibre.library=' "$root/opt/tenshu/$dir/lib/app/$image.cfg"; then
        depends="$depends, libegl1, libglx0, libopengl0 | libgl1"
    fi
    # Without nautilus-python the extension is a file nothing loads, and the mount still works: a recommendation.
    recommends=""
    [ "$dir" = control ] && recommends="Recommends: python3-nautilus"
    size_kb="$(du -sk "$root" --exclude=DEBIAN | cut -f1)"
    cat > "$root/DEBIAN/control" <<CONTROL
Package: $pkg
Version: $version
Architecture: $ARCH
Maintainer: $MAINTAINER
Installed-Size: $size_kb
Depends: $depends${recommends:+
$recommends}
Section: utils
Priority: optional
Homepage: https://tenshu.app
Description: $summary
 Part of the Tenshu suite. Every Tenshu app is installed in the same version as Tenshu Control,
 which carries the Java runtime and the files the apps share.
CONTROL
    chmod 644 "$root/DEBIAN/control"

    deb="$OUT/${pkg}_${version}_${ARCH}.deb"
    dpkg-deb --root-owner-group --build "$root" "$deb" >/dev/null
    echo "✓ $deb  ($(du -h "$deb" | cut -f1))  Depends: $depends"
done

# ── 4. The keyring package, the same for every architecture (§15.4). ──
# It carries the repository's public key and, on install and every upgrade, puts it where the download
# page's source names it. So a new or revoked signing subkey reaches every machine with the next upgrade.
fingerprint="$(python3 -I -c 'import sys; sys.path.insert(0, "scripts/lib"); import linux_publish as lp; print(lp.primary_fingerprint(open(sys.argv[1], "rb").read()))' "$KEYRING_FILE")" \
    || { echo "✗ $KEYRING_FILE is not one OpenPGP public key" >&2; exit 1; }
root="$STAGE/$KEYRING_PACKAGE"
install -d -m 755 "$root/usr/share/$KEYRING_PACKAGE" "$root/DEBIAN"
install -m 644 "$KEYRING_FILE" "$root/usr/share/$KEYRING_PACKAGE/tenshu-archive-keyring.gpg"
install -m 755 packaging/linux/keyring/postinst packaging/linux/keyring/postrm "$root/DEBIAN/"
cat > "$root/DEBIAN/control" <<CONTROL
Package: $KEYRING_PACKAGE
Version: $SUITE_VERSION
Architecture: all
Maintainer: $MAINTAINER
Installed-Size: $(du -sk "$root" --exclude=DEBIAN | cut -f1)
Section: misc
Priority: optional
Homepage: https://tenshu.app
Description: key for Tenshu's APT repository
 Keeps the key apt checks Tenshu's packages with up to date,
 including a new or revoked signing key. Purging it stops using
 the repository.
 .
 Key: $fingerprint
CONTROL
chmod 644 "$root/DEBIAN/control"
deb="$OUT/${KEYRING_PACKAGE}_${SUITE_VERSION}_all.deb"
dpkg-deb --root-owner-group --build "$root" "$deb" >/dev/null
echo "✓ $deb  (key $fingerprint)"

rm -rf -- "$STAGE"
