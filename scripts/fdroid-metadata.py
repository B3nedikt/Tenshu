#!/usr/bin/env python3
"""Write the F-Droid build recipes (fdroiddata `metadata/<application id>.yml`) for one release.

    scripts/fdroid-metadata.py --commit <40 hex> --version-code 9 --version-name 1.0.2 \\
        --binaries 'https://example.org/fdroid/%v/tenshu-{app}-%c.apk' --out <fdroiddata>/metadata

One file per app, all ten unless `--app` names some. Nothing is fetched and nothing is sent: the
files are the whole output. docs/how-to/android-release.md "The F-Droid recipe" says what each line
is for and what has been measured.

--commit     the commit of the public repository's `fdroid-release` branch to build. F-Droid's
             documentation asks for the full hash, not a branch or tag name.
--binaries   where the APK signed with the side-channel key can be downloaded. `{app}` becomes the
             app's short name (control, drive, …); `%c` and `%v` are F-Droid's own placeholders for
             the version code and name, and one of them must be there (F-Droid's documentation:
             the address "must be versioned"). F-Droid builds the commit, copies the signature from this file
             onto its own build, and publishes only if the result verifies.
             ⚠ That file must be a build of the SAME commit. The APK on tenshu.app is built from
             master with another R8, so it is not that file.
"""
import argparse
import os
import re
import sys

# SHA-256 of the side-channel signing certificate, as F-Droid writes it: lower case, no colons.
# The readable copy is in docs/how-to/android-release.md; test_fdroid_metadata.py keeps the two equal.
SIGNING_CERT_SHA256 = "c4d4816ed4656d593a6bfaa6ed3504aec34b95c826160bcf2bc2a5773b9dacf3"

# The NDK the root build.gradle.kts pins (`ndkVersion`), under the name F-Droid knows it by.
NDK_VERSION = "28.2.13676358"
NDK_RELEASE = "r28c"

REPO = "https://github.com/B3nedikt/Tenshu"

# short name → (Gradle module, name shown, F-Droid categories). The categories are from
# fdroiddata's config/categories.yml as read on 2026-12-04; `fdroid lint` refuses an unknown one.
# The order of the lines written below is the one `fdroid rewritemeta` keeps: fdroiddata's CI
# refuses a file that command would change.
APPS = {
    "control": ("control", "Tenshu Control", ["Cloud Storage & File Sync", "System"]),
    "drive": ("drive-android", "Tenshu Drive", ["Cloud Storage & File Sync", "File Manager"]),
    "maps": ("maps-android", "Tenshu Maps", ["Navigation"]),
    "timeline": ("timeline-android", "Tenshu Timeline", ["Location Tracker & Sharer"]),
    "calendar": ("calendar-android", "Tenshu Calendar", ["Calendar & Agenda"]),
    "contacts": ("contacts-android", "Tenshu Contacts", ["Contact"]),
    "fit": ("fit-android", "Tenshu Fit", ["Workout", "Sports & Health"]),
    "photos": ("photos-android", "Tenshu Photos", ["Gallery"]),
    "home": ("home-android", "Tenshu Home", ["System"]),
    "mia": ("mia-android", "Tenshu Mia", ["System"]),
}


# short name → {F-Droid anti-feature: the reason shown on the app's page}. Declared by us, so a
# reviewer does not have to: docs/how-to/android-release.md "The F-Droid recipe".
# TetheredNet: Android has no setting for the relay address, which is fixed at build time
# (`tenshu.relayUrl` in apps/control/control-shared-proxy/build.gradle.kts). Only Control holds INTERNET.
# ⚠ Keep each reason on one line of at most 68 characters: `fdroid rewritemeta` folds a longer one,
# and fdroiddata's CI refuses a file that command would change.
AUTHOR_NAME = "Tenshu"
AUTHOR_EMAIL = "support@tenshu.app"
RELAY_HOST = "relay.tenshu.app"
ANTI_FEATURES = {
    "control": {"TetheredNet": f"Syncs only through {RELAY_HOST}; its server is open source."},
}


def module_path(app):
    """The app module's folder, relative to the repository root: the recipe's `subdir`."""
    return f"apps/{app}/{APPS[app][0]}"


def application_id(app):
    return f"app.tenshu.{app}.android"


def recipe(app, commit, version_code, version_name, binaries):
    module, name, categories = APPS[app]
    lines = []
    if app in ANTI_FEATURES:
        lines.append("AntiFeatures:")
        for feature, reason in sorted(ANTI_FEATURES[app].items()):
            lines += [f"  {feature}:", f"    en-US: {reason}"]
    lines.append("Categories:")
    lines += [f"  - {c}" for c in sorted(categories)]
    lines += [
        "License: Apache-2.0",
        # fdroiddata asks every new recipe for an author name and a way to reach the author.
        f"AuthorName: {AUTHOR_NAME}",
        f"AuthorEmail: {AUTHOR_EMAIL}",
        "WebSite: https://tenshu.app",
        f"SourceCode: {REPO}",
        f"IssueTracker: {REPO}/issues",
        "",
        f"AutoName: {name}",
        "",
        "RepoType: git",
        f"Repo: {REPO}.git",
        f"Binaries: {binaries.replace('{app}', app)}",
        "",
        "Builds:",
        f"  - versionName: {version_name}",
        f"    versionCode: {version_code}",
        f"    commit: {commit}",
        f"    subdir: {module_path(app)}",
        "    sudo:",
        # F-Droid's build image is Debian trixie, which has no JDK 17 package; bookworm's is the one
        # other recipes install. `--auto` then leaves the newest, 21, as the `java` Gradle starts on.
        '      - echo "deb https://deb.debian.org/debian bookworm main" > /etc/apt/sources.list.d/bookworm.list',
        "      - apt-get update",
        "      - apt-get install -y -t bookworm openjdk-17-jdk-headless",
        "      - apt-get install -y openjdk-21-jdk-headless",
        "      - update-alternatives --auto java",
        "    gradle:",
        "      - yes",
        "    prebuild:",
        "      - sed -i -e '/foojay/d' ../../../settings.gradle.kts",
        "      - echo tenshu.releaseStoreFile=unused-fdroid-builds-unsigned >> ../../../local.properties",
        f"    ndk: {NDK_RELEASE}",
        "    gradleprops:",
        "      - tenshu.android.billingRail=stripe",
        f"      - tenshu.versionCode={version_code}",
        f"      - tenshu.versionName={version_name}",
        "",
        f"AllowedAPKSigningKeys: {SIGNING_CERT_SHA256}",
        "",
        "AutoUpdateMode: None",
        "UpdateCheckMode: None",
        f"CurrentVersion: {version_name}",
        f"CurrentVersionCode: {version_code}",
        "",
    ]
    return "\n".join(lines)


def fail(message):
    print(f"fdroid-metadata: {message}", file=sys.stderr)
    return 2


def main(argv):
    parser = argparse.ArgumentParser(description="Write the F-Droid recipes for one release.")
    parser.add_argument("--commit", required=True)
    parser.add_argument("--version-code", required=True)
    parser.add_argument("--version-name", required=True)
    parser.add_argument("--binaries", required=True)
    parser.add_argument("--out", required=True)
    parser.add_argument("--app", action="append", choices=sorted(APPS))
    args = parser.parse_args(argv)

    if not re.fullmatch(r"[0-9a-f]{40}", args.commit):
        return fail(f"--commit must be the full 40-character hash, got '{args.commit}'. "
                    "F-Droid's documentation asks for it, and a short hash can stop being unique.")
    if not re.fullmatch(r"[1-9][0-9]{0,9}", args.version_code) or int(args.version_code) > 2147483647:
        return fail(f"--version-code must be a whole number from 1 to 2147483647, got '{args.version_code}'.")
    # Three numbers at least: YAML reads "26.0", "1e3" or "0x10" as a number and F-Droid would then
    # look for another version name than the one the build was given. "1.0.2" can only be text.
    if not re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+([.-][0-9A-Za-z]+)*", args.version_name):
        return fail(f"--version-name must look like 1.0.2 or 1.0.2-rc1, got '{args.version_name}'.")
    if not args.binaries.startswith("https://") or re.search(r"\s", args.binaries):
        return fail("--binaries must be one https:// address.")
    if "{app}" not in args.binaries:
        return fail("--binaries has no {app}: all ten recipes would name the same file.")
    if "%c" not in args.binaries and "%v" not in args.binaries:
        return fail("--binaries has neither %c nor %v: F-Droid's documentation requires a versioned address.")
    if not os.path.isdir(args.out):
        return fail(f"--out '{args.out}' is not a directory (an fdroiddata clone's metadata/).")

    for app in args.app or list(APPS):
        path = os.path.join(args.out, application_id(app) + ".yml")
        with open(path, "w", encoding="utf-8", newline="\n") as handle:
            handle.write(recipe(app, args.commit, args.version_code, args.version_name, args.binaries))
        print(path)
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
