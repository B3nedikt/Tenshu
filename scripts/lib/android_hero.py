#!/usr/bin/env python3
"""The hero's phone: each app's frame 1 on an Android phone that is a device of the desktop capture
realm (docs/how-to/store-screenshots.md §10.3), so the landing hero's laptop and phone show the same
content (store-screenshot-stories.md §5, rule 6).

    ANDROID_SERIAL=emulator-5556 python3 scripts/lib/android_hero.py [--lang en|de] [--appearance light|dark]

Nothing is installed, seeded or signed in here: the phone must already be paired into the realm and
synced (§10.3). Writes store/<app>/screenshots/android/phonehero/<lang>/[dark/]01-<screen>.png —
a device of its own, so it never replaces the support or landing sets.
"""
import argparse
import os
import subprocess
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import android_shots as a  # noqa: E402

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
LANG = "en"
PKG = {app: f"app.tenshu.{app}.android" for app in ("drive", "photos", "calendar", "contacts", "fit")}


def ready():
    """Past "Checking Tenshu Control…" and any "Can't reach" banner: a locale change restarts Control."""
    deadline = time.time() + 90
    while time.time() < deadline:
        texts = [t for t, _, _ in a.nodes() if t]
        if texts and not any(t.startswith(("Checking Tenshu", "Tenshu Control wird", "Can't reach", "Can’t reach")) for t in texts):
            return
        time.sleep(2)
    sys.exit("android_hero: the app never reached Control")


def open_app(app):
    a.adb("shell", "am", "force-stop", PKG[app], check=False)
    # ⚠ monkey sometimes starts nothing and exits cleanly: go by the resumed activity.
    for _ in range(4):
        a.adb("shell", "monkey", "-p", PKG[app], "-c", "android.intent.category.LAUNCHER", "1", check=False)
        time.sleep(6)
        top = subprocess.run(["adb", "-s", a.SERIAL, "shell", "dumpsys", "activity", "activities"],
                             capture_output=True, text=True).stdout
        if any("topResumedActivity" in line and PKG[app] in line for line in top.splitlines()):
            break
    else:
        sys.exit(f"android_hero: {app} did not come to the front")
    ready()


def back():
    a.adb("shell", "input", "keyevent", "4")
    time.sleep(1.5)


def tap_any(*labels, timeout=60, desc=False, startswith=False):
    """Tap the first of LABELS on screen — one per language, since --lang picks the app's locale."""
    deadline = time.time() + timeout
    while time.time() < deadline:
        for label in labels:
            if a.find(label, desc=desc, startswith=startswith):
                return a.tap(label, desc=desc, startswith=startswith)
        time.sleep(1)
    sys.exit(f"android_hero: none of {labels} appeared")


def wait_any(*labels, timeout=60):
    """Until one of [labels] is on screen: the walks run in English and German."""
    deadline = time.time() + timeout
    while time.time() < deadline:
        if any(a.find(label) for label in labels):
            return
        time.sleep(1)
    sys.exit(f"android_hero: none of {labels} appeared")


def without_caret(name, tries=6):
    """The focused field's caret blinks, and the capture without it is the smaller PNG of a still screen."""
    path = os.path.join(a.OUT, f"{name}.png")
    best = None
    for _ in range(tries):
        a.shot(name, settle=0.3)
        with open(path, "rb") as f:
            data = f.read()
        if best is None or len(data) < len(best):
            best = data
    with open(path, "wb") as f:
        f.write(best)


def drive(frame):
    open_app("drive")
    tap_any("Files", "Dateien")
    time.sleep(2)
    for label in ("Switch to list view", "Zur Listenansicht wechseln"):
        if a.find(label, desc=True):
            a.tap(label, desc=True)
    time.sleep(3)
    frame("01-files")
    a.tap("Dolomites 2026", timeout=180)  # a loaded emulator can take minutes to list the root
    time.sleep(2)
    a.tap("IMG_5116.jpg")
    time.sleep(7)  # the full image downloads and decodes
    frame("05-viewer")


def photos(frame):
    open_app("photos")
    # Grouped by month, as on the desktop (store-screenshots.md §10).
    for _ in range(4):
        if a.find("Grouped by month.", desc=True, startswith=True) or a.find("Nach Monat gruppiert.", desc=True, startswith=True):
            break
        tap_any("Grouped by", "Nach ", desc=True, startswith=True)
        time.sleep(1.5)
    time.sleep(8)  # the first screen's thumbnails decode
    frame("01-library")
    # ⚠ The nav pill labels only the selected tab, so the other one is tapped by position.
    a.adb("shell", "input", "tap", "678", "2220")
    time.sleep(3)
    tap_any("View all", "Alle ansehen")
    time.sleep(3)
    frame("02-people")
    back()
    a.adb("shell", "input", "tap", "372", "2220")  # back to the library
    time.sleep(2)
    tap_any("Search", "Suchen", desc=True)
    time.sleep(1.5)
    # ⚠ Under load `input text` doubles letters ("foorrest", "Waald"), one at a time too: check the
    # field and type it again until it reads right.
    query = "Wald" if LANG == "de" else "forest"
    for _ in range(5):
        for letter in query:
            a.adb("shell", "input", "text", letter)
            time.sleep(0.9)
        time.sleep(1)
        if any(t == query for t, _, _ in a.nodes()):
            break
        tap_any("Clear", "Löschen", "Leeren", desc=True, timeout=5)
        time.sleep(1)
    else:
        sys.exit("android_hero: the search query never typed cleanly")
    a.dismiss_keyboard()
    # The results, then their thumbnails: the first query after a launch loads the model.
    wait_any("looks like this", "sieht so aus", timeout=120)
    time.sleep(5)
    without_caret("03-search")
    back()
    if a.find("looks like this") or a.find("sieht so aus"):
        back()
    time.sleep(1.5)
    # ⚠ The filter is only previewed: never Save, the original stays as it is.
    a.adb("shell", "input", "tap", "540", "1450")
    time.sleep(3)
    tap_any("Edit", "Bearbeiten")
    time.sleep(3)
    tap_any("Filters", "Filter")
    time.sleep(1.5)
    a.tap("Ember")
    time.sleep(3)
    frame("04-editor")
    tap_any("Close editor", "Editor schließen", desc=True)
    time.sleep(1.5)
    for label in ("Discard", "Verwerfen"):
        if a.find(label):
            a.tap(label)
    time.sleep(1.5)
    back()
    a.adb("shell", "input", "tap", "678", "2220")
    time.sleep(3)
    tap_any("Duplicates", "Duplikate")
    time.sleep(4)
    frame("05-duplicates")


def calendar(frame):
    open_app("calendar")
    tap_any("Month", "Monat")
    tap_any("Today", "Heute")
    time.sleep(3)
    frame("01-month")
    tap_any("Calendars", "Kalender", desc=True)
    time.sleep(2)
    frame("02-calendars")
    tap_any("More for Family", "Mehr für Family", desc=True)
    time.sleep(1.2)
    tap_any("Import or export…", "Importieren oder exportieren…")
    time.sleep(1.5)
    frame("04-import")


def contacts(frame):
    open_app("contacts")
    # A locale switch restarts Control too: the list can spin for a while after launch.
    a.wait("Aiko Tanaka", timeout=90)  # the fixture's first contact (store-screenshots.md §10.1)
    time.sleep(4)  # portraits decode
    frame("01-contacts")
    tap_any("2 possible duplicates", "2 mögliche Duplikate")
    time.sleep(2.5)
    frame("05-duplicates")
    back()
    tap_any("Add a contact", "Kontakt hinzufügen", desc=True)
    time.sleep(1.2)
    tap_any("Import contacts", "Kontakte importieren")
    time.sleep(2)
    frame("04-import")


def fit(frame):
    open_app("fit")
    # ⚠ With Health Connect granted, Fit imports on every launch and Home draws empty until it is
    # done: wait for the day's figures, not a fixed beat.
    a.wait("kcal", timeout=90)  # the same in every language
    time.sleep(3)
    frame("01-home")
    tap_any("History", "Verlauf")
    time.sleep(2.5)
    a.tap("Morning run along the Arno", startswith=True)
    a.wait("ROUTE", timeout=60)
    time.sleep(8)  # the basemap's tiles and the route
    frame("03-workout")
    back()
    tap_any("Browse", "Entdecken")
    time.sleep(2.5)
    tap_any("Sleep", "Schlaf")
    time.sleep(3)
    frame("04-sleep")


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--lang", default="en", choices=["en", "de"])
    p.add_argument("--appearance", default="light", choices=["light", "dark"])
    p.add_argument("apps", nargs="*", default=["drive", "photos", "calendar", "contacts", "fit"])
    args = p.parse_args()
    if not a.SERIAL:
        sys.exit("android_hero: set ANDROID_SERIAL to the paired phone")
    a.adb("shell", "cmd", "uimode", "night", "yes" if args.appearance == "dark" else "no")
    for pkg in PKG.values():
        a.adb("shell", "cmd", "locale", "set-app-locales", pkg, "--locales", "de-DE" if args.lang == "de" else "en-US")
    global LANG
    LANG = args.lang
    a.adb("shell", "monkey", "-p", "app.tenshu.control.android", "-c", "android.intent.category.LAUNCHER", "1", check=False)
    time.sleep(6)
    for app in args.apps:
        out = os.path.join(ROOT, "store", app, "screenshots", "android", "phonehero", args.lang)
        if args.appearance == "dark":
            out = os.path.join(out, "dark")
        os.makedirs(out, exist_ok=True)
        a.OUT = out

        def frame(name):
            a.shot(name)
            print(f"  {app}: {os.path.join(out, name)}.png", flush=True)

        globals()[app](frame)


if __name__ == "__main__":
    main()
