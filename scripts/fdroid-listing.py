#!/usr/bin/env python3
"""The F-Droid listings of the ten Android apps, made from the Google Play copy.

    scripts/fdroid-listing.py write                 # write <module>/src/main/play/listings/…
    scripts/fdroid-listing.py check                 # fail if those files are not what `write` gives
    scripts/fdroid-listing.py validate              # can the Play copy be turned into listings at all?
    scripts/fdroid-listing.py images --from build/store/play --out <fdroiddata>/metadata

F-Droid has no listing form: it reads name, summary and description from the app's own source at
the commit it builds. In a repository holding ten apps the only per-app place it looks is the
Gradle module's `src/<source set>/play/` (the layout of the Triple-T publishing plugin, which we do
not use; fdroidserver `copy_triple_t_store_metadata`, found through the recipe's `subdir`). The
root `fastlane/metadata/android/` it also reads would give all ten apps one listing.
docs/how-to/android-release.md "The F-Droid listing" has what was checked.

The text is the Play copy (`store/<app>/play/<locale>/`, docs/how-to/store-listings.md §8) with the
one sentence that names the store changed, so `store-listing.py play-check` and `claims.md` keep
covering every sentence.
⚠⚠ The files under `src/main/play` are on the `fdroid-release` branch only. F-Droid reads them at
the commit it builds, which is always that branch's, so scripts/fdroid-release-branch.sh runs
`write` at the cut and commits the result; on master they are gitignored and nothing has to be
kept in step. ⚠ `write` owns those folders: it deletes any other file in them.
⚠ What can still go wrong on master is a Play copy `write` refuses (the store sentence reworded, a
Play word added, a new locale). A release tag cannot be fixed afterwards, so the pre-commit hook
runs `validate` on every commit touching `store/`.

`images` copies icon, feature graphic and phone screenshots from a folder `play-listing-assets.py`
assembled into fdroiddata's own layout (`metadata/<application id>/<locale>/…`), the second place
F-Droid reads. Images are not committed here: the captures live in R2, not in git.
"""
import argparse
import importlib.util
import os
import shutil
import sys

sys.dont_write_bytecode = True
HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)

_spec = importlib.util.spec_from_file_location("fdroid_metadata", os.path.join(HERE, "fdroid-metadata.py"))
fdroid_metadata = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(fdroid_metadata)
APPS = fdroid_metadata.APPS

# Play's file name → the name fdroidserver reads under listings/<locale>/, and F-Droid's limit.
TEXTS = {
    "title.txt": ("title.txt", 50),
    "short_description.txt": ("short-description.txt", 80),
    "full_description.txt": ("full-description.txt", 4000),
}
# The sentence telling the reader where to get Tenshu Control, per locale: (Play's, F-Droid's).
# Every app but Control has it exactly once; a locale without an entry cannot be written.
STORE_SENTENCE = {
    "en-US": ("Install Tenshu Control from Google Play", "Install Tenshu Control from F-Droid"),
    "de-DE": ("Installiere Tenshu Control über Google Play", "Installiere Tenshu Control über F-Droid"),
}
# What must not survive into an F-Droid listing, in any case.
PLAY_WORDS = ("google play", "play store", "playstore", "play billing", "in-app purchase", "in-app-kauf")


class Refused(Exception):
    pass


def locales(app):
    base = os.path.join(ROOT, "store", app, "play")
    return sorted(d for d in os.listdir(base) if os.path.isdir(os.path.join(base, d)))


def listing_dir(app, locale):
    return os.path.join(ROOT, fdroid_metadata.module_path(app), "src", "main", "play", "listings", locale)


def texts(app, locale):
    """{F-Droid file name: text} for one app and locale, or Refused."""
    if locale not in STORE_SENTENCE:
        raise Refused(f"{app} {locale}: no store sentence for this locale in STORE_SENTENCE")
    play, fdroid = STORE_SENTENCE[locale]
    out = {}
    for source, (name, limit) in TEXTS.items():
        path = os.path.join(ROOT, "store", app, "play", locale, source)
        with open(path, encoding="utf-8") as handle:
            text = handle.read()
        if source == "full_description.txt":
            want = 0 if app == "control" else 1
            if text.count(play) != want:
                raise Refused(f"{path}: expected '{play}' {want} time(s), found {text.count(play)}")
            text = text.replace(play, fdroid)
        for word in PLAY_WORDS:
            if word in text.lower():
                raise Refused(f"{path}: still says '{word}' after the store sentence was changed")
        if len(text.strip()) > limit:
            raise Refused(f"{path}: {len(text.strip())} characters, F-Droid allows {limit}")
        out[name] = text
    return out


def expected():
    """{absolute path: text} of every generated file."""
    files = {}
    for app in APPS:
        for locale in locales(app):
            for name, text in texts(app, locale).items():
                files[os.path.join(listing_dir(app, locale), name)] = text
    return files


def existing():
    found = set()
    for app in APPS:
        base = os.path.join(ROOT, fdroid_metadata.module_path(app), "src", "main", "play")
        for folder, _dirs, names in os.walk(base):
            # Not what Finder leaves behind: it is no listing file, and git never sees it.
            found.update(os.path.join(folder, name) for name in names if not name.startswith("."))
    return found


def write():
    files = expected()
    for stale in sorted(existing() - set(files)):
        os.remove(stale)
        print(f"removed {os.path.relpath(stale, ROOT)}")
    for path, text in sorted(files.items()):
        os.makedirs(os.path.dirname(path), exist_ok=True)
        with open(path, "w", encoding="utf-8", newline="") as handle:
            handle.write(text)
    print(f"{len(files)} files for {len(APPS)} apps")
    return 0


def check():
    files = expected()
    wrong = []
    for path, text in sorted(files.items()):
        try:
            with open(path, encoding="utf-8", newline="") as handle:
                if handle.read() != text:
                    wrong.append(f"differs: {os.path.relpath(path, ROOT)}")
        except FileNotFoundError:
            wrong.append(f"missing: {os.path.relpath(path, ROOT)}")
    wrong += [f"not generated: {os.path.relpath(p, ROOT)}" for p in sorted(existing() - set(files))]
    for line in wrong:
        print(f"fdroid-listing: {line}", file=sys.stderr)
    if wrong:
        print("fdroid-listing: `scripts/fdroid-listing.py write` makes them (committed on fdroid-release only).",
              file=sys.stderr)
        return 1
    print(f"{len(files)} files in step with the Play copy")
    return 0


def images(source, out):
    if not os.path.isdir(source):
        raise Refused(f"--from '{source}' is not a directory (run scripts/play-listing-assets.py first)")
    if not os.path.isdir(out):
        raise Refused(f"--out '{out}' is not a directory (an fdroiddata clone's metadata/)")
    for app in APPS:
        for locale in locales(app):
            src = os.path.join(source, app, locale, "images")
            dst = os.path.join(out, fdroid_metadata.application_id(app), locale)
            shots = os.path.join(src, "phoneScreenshots")
            graphics = [n for n in ("icon.png", "featureGraphic.png") if os.path.isfile(os.path.join(src, n))]
            names = sorted(n for n in os.listdir(shots) if n.endswith(".png")) if os.path.isdir(shots) else []
            # What this command put there last time goes first, whatever the source holds now: a
            # graphic that was dropped, or a set that shrank, must not stay in F-Droid's listing.
            for name in ("icon.png", "featureGraphic.png"):
                if os.path.isfile(os.path.join(dst, name)):
                    os.remove(os.path.join(dst, name))
            shutil.rmtree(os.path.join(dst, "phoneScreenshots"), ignore_errors=True)
            if graphics or names:
                os.makedirs(dst, exist_ok=True)
            for name in graphics:
                shutil.copyfile(os.path.join(src, name), os.path.join(dst, name))
            if names:
                os.makedirs(os.path.join(dst, "phoneScreenshots"))
                for name in names:
                    shutil.copyfile(os.path.join(shots, name), os.path.join(dst, "phoneScreenshots", name))
            print(f"{app} {locale}: {', '.join(graphics) or 'no graphic'}, {len(names)} screenshot(s)")
    return 0


def main(argv):
    parser = argparse.ArgumentParser(description="F-Droid listings from the Play copy.")
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("write")
    commands.add_parser("check")
    commands.add_parser("validate")
    pictures = commands.add_parser("images")
    pictures.add_argument("--from", dest="source", required=True)
    pictures.add_argument("--out", required=True)
    args = parser.parse_args(argv)
    try:
        if args.command == "write":
            return write()
        if args.command == "check":
            return check()
        if args.command == "validate":
            print(f"{len(expected())} listing files can be written")
            return 0
        return images(args.source, args.out)
    except Refused as refusal:
        print(f"fdroid-listing: {refusal}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
