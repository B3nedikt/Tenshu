#!/usr/bin/env bash
#
# Linux captures of the INSTALLED Tenshu apps in the Lima VM over the maintainer's capture realm
# (docs/how-to/store-screenshots.md §10). The Linux twin of scripts/store-screenshots-desktop.sh:
# nothing is installed, seeded or signed in here. The apps under /opt/tenshu, paired into the realm,
# are driven by scripts/lib/linux_shots.py (copied into the VM and run in its GNOME session) and each
# window captured with GNOME Shell's ScreenshotArea.
#
#   scripts/store-screenshots-linux.sh [drive] [photos] [calendar] [contacts] [fit] [--lang en|de|both] [--backup]
#
# writes, per app and language, BOTH appearances (the scheme flips live, so a frame that costs
# something to reach, such as a share link, is reached once):
#
#   store/<app>/screenshots/desktop/linuxlanding/<lang>/NN-<screen>.png        light
#   store/<app>/screenshots/desktop/linuxlanding/<lang>/dark/NN-<screen>.png   dark
#
# at a 1280 × 800 pt window (2560 × 1600 px, title bar included) like the Mac set.
# ⚠ Never committed: publish with scripts/store-publish.sh, as the other captures are.
#
# ⚠⚠ The session must be Xorg at scaling-factor 2: on Wayland the title bar stays 1× against 2×
#    content. ⚠⚠ Launch with LANG/LC_ALL/LANGUAGE, never JAVA_TOOL_OPTIONS: Control's peer gate
#    refuses an app started with it, and Drive then shows "Couldn't load this folder".
# ⚠ Dark frames need a build whose theme reads the XDG portal (desktop-linux-port.md §13.8).
# --backup adds Drive 03-backup, which WRITES to the realm: per language it generates ~120 JPEGs in
#    ~/Pictures/Holiday photos (scripts/lib/gen_holiday_photos.py, a fresh seed each, since Drive
#    dedupes content), switches backup on, captures the pass mid-way, then switches backup off and
#    deletes the local folder. ⚠⚠ It leaves Backup/Desktop (… on Linux) in the realm: delete the
#    Backup folder in Drive afterwards, by hand (the script never deletes realm data blind), and
#    check nothing else sits in it first. ~/Pictures must hold no other images, or Drive lists a
#    second folder row the Mac frame has not.
# ⚠⚠ The captures show a REAL realm — look at every one before publishing (§10). Drive 04 creates a
#    public link and revokes it before the walk moves on; check "My shares" is empty afterwards.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
VM="${TENSHU_LINUX_VM:-tenshu-linux}"
W=1280 H=800

apps=() langs=(en de) backup=0
while [ $# -gt 0 ]; do
  case "$1" in
    --backup) backup=1 ;;
    --lang)
      case "${2:-}" in
        both) langs=(en de) ;;
        en|de) langs=("$2") ;;
        *) echo "store-screenshots-linux: --lang takes en, de or both" >&2; exit 2 ;;
      esac
      shift ;;
    drive|photos|calendar|contacts|fit) apps+=("$1") ;;
    *) echo "store-screenshots-linux: unknown argument $1" >&2; exit 2 ;;
  esac
  shift
done
[ ${#apps[@]} -gt 0 ] || apps=(drive photos calendar contacts fit)

vm() { limactl shell "$VM" -- bash -c "$1"; }
VM_HOME="$(vm 'echo $HOME')"
limactl copy "$ROOT/scripts/lib/linux_shots.py" "$VM:$VM_HOME/bin/linux_shots.py"
limactl copy "$ROOT/scripts/lib/gen_holiday_photos.py" "$VM:$VM_HOME/bin/gen_holiday_photos.py"
L() { vm "python3 ~/bin/linux_shots.py $(printf '%q ' "$@")"; }

# What a failed run would leave behind in the REAL realm, said on the way out. Each step that
# creates something sets it before acting and clears it once undone.
PENDING_LINK="" PENDING_BACKUP=""
on_exit() {
  [ -n "$PENDING_LINK" ] && echo "store-screenshots-linux: ⚠⚠ a PUBLIC share link may still be live ($PENDING_LINK): revoke it in Drive → Shared → My shares" >&2
  [ -n "$PENDING_BACKUP" ] && echo "store-screenshots-linux: ⚠⚠ backup may still be ON ($PENDING_BACKUP): switch it off in Drive → Synced folders, then delete the realm's Backup folder" >&2
  return 0
}
trap on_exit EXIT

locale_of() { [ "$1" = de ] && echo de_DE.UTF-8 || echo en_US.UTF-8; }

# Stop APP and start it again in LANG, at the capture size. Control stays up: it is started once.
relaunch() { # app lang
  local loc bin; loc="$(locale_of "$2")"
  bin="Tenshu$(printf %s "${1:0:1}" | tr a-z A-Z)${1:1}" # macOS bash 3.2 has no ${1^}
  vm "systemctl --user stop tenshu-shots-$1 2>/dev/null || true
      systemd-run --user --unit=tenshu-shots-$1 --collect -E DISPLAY=:0 -E GDK_SCALE=2 \
        -E LANG=$loc -E LC_ALL=$loc -E LANGUAGE=${loc%%_*} /opt/tenshu/$1/bin/$bin >/dev/null"
  L wait "$1" 120
  sleep 8 # the first screen loads over IPC
  L place "$1" "$W" "$H"
}

ensure_control() {
  vm "systemctl --user is-active -q tenshu-shots-control" && return
  vm "systemd-run --user --unit=tenshu-shots-control --collect -E DISPLAY=:0 -E GDK_SCALE=2 \
        /opt/tenshu/control/bin/TenshuControl >/dev/null"
  sleep 8
}

# Capture APP's window as NN-screen in the current scheme (dark/ when dark).
shot() { # app lang scheme name
  local sub=""; [ "$3" = dark ] && sub=dark/
  L scheme "$3"
  sleep 1
  L capture "$1" "~/shots/$1/$2/$sub$4.png" >/dev/null
}

# Both schemes of the screen on show, light first; leaves the desktop light.
both() { # app lang name
  shot "$1" "$2" light "$3"
  shot "$1" "$2" dark "$3"
  L scheme light
}

# Window points below are the 1280 × 800 window's own (title bar included), from en and de walks.
walk_drive() { # lang
  # ⚠⚠ Revoke presses the FIRST row of My shares: a link already there would be revoked instead of
  # the new one, and the new one left live. Check My shares is empty, then say so.
  [ "${MY_SHARES_EMPTY:-}" = 1 ] || { echo "store-screenshots-linux: check Drive → Shared → My shares is empty, then rerun with MY_SHARES_EMPTY=1" >&2; exit 2; }
  relaunch drive "$1"
  L click drive 47 177; sleep 4 # Files
  both drive "$1" 01-files
  L click drive 254 575; sleep 3 # Dolomites 2026 (rows open on one click)
  L click drive 250 328; sleep 10 # IMG_5116.jpg; the full image decodes
  both drive "$1" 05-viewer
  # Frame 4: the viewer's ⋮ → Link → Generate link. A real public link, revoked below.
  L click drive 1228 69; sleep 2
  L click drive 388 563; sleep 4
  PENDING_LINK="IMG_5116.jpg, $1 walk"
  L click drive 380 760; sleep 8
  both drive "$1" 04-share-link
  L key Escape; sleep 1
  L key Escape; sleep 1
  L click drive 47 246; sleep 3 # Shared
  L click drive 972 125; sleep 3 # My shares
  L click drive 1215 220; sleep 3 # Revoke (the only link)
  L capture drive "~/shots/drive/$1/.my-shares-after-revoke.png" >/dev/null
  PENDING_LINK="" # unless the proof below shows a row: look at it
  [ "$backup" = 1 ] && backup_frame "$1"
  return 0
}

# Drive 03-backup: Synced Folders mid-pass. See --backup above for what it leaves in the realm.
backup_frame() { # lang
  local seed; seed="$(date +%s)"
  vm "python3 ~/bin/gen_holiday_photos.py \"\$HOME/Pictures/Holiday photos\" 120 $seed"
  L click drive 47 177; sleep 3 # Files
  L click drive 1212 82; sleep 3 # settings
  L click drive 200 138; sleep 3 # Synced folders
  PENDING_BACKUP="Holiday photos, $1 walk"
  L click drive 1212 138; sleep 4 # Automatically back up folders: on
  L click drive 1212 631; sleep 40 # Holiday photos: on; the pass's status line catches up
  both drive "$1" 03-backup
  L click drive 1212 138; sleep 2 # backup off (hides the folder list too)
  PENDING_BACKUP=""
  vm "rm -rf \"\$HOME/Pictures/Holiday photos\""
  echo "store-screenshots-linux: ⚠ delete Backup/Desktop (… on Linux) from the realm in Drive, by hand"
}

# Photos (store-screenshot-stories.md §3a). ⚠ The grouping resets to DAY on every launch, and the
# control (the icon left of search) cycles day → day → month → year: two presses reach month.
# ⚠ Search needs this device's index (Control → Settings → Models: SigLIP, "Search photos by
# description" on for this device, Index now). Faces and pets have NO backend on Linux, so 02-people
# shows the named people's cover photos, never face crops or pets.
walk_photos() { # lang
  local query=forest; [ "$1" = de ] && query=Wald
  relaunch photos "$1"
  L click photos 47 108; sleep 3 # Photos
  L click photos 1131 69; sleep 2
  L click photos 1131 69; sleep 12 # grouped by month; the first screen's previews decode
  # Frame 1: the year scrubber's thumb shows only while the feed moves (it fades 1.2 s after), so
  # each scheme scrolls two lines and captures inside that beat (§10).
  L scheme light; sleep 1
  L scroll photos 700 450 2; L capture photos "~/shots/photos/$1/01-library.png" >/dev/null
  L scroll photos 700 450 -2; L scheme dark; sleep 4
  L scroll photos 700 450 2; L capture photos "~/shots/photos/$1/dark/01-library.png" >/dev/null
  L scroll photos 700 450 -2; L scheme light; sleep 1
  L click photos 47 177; sleep 4 # Collections
  L click photos 1214 149; sleep 4 # People: View all
  both photos "$1" 02-people
  L click photos 28 69; sleep 2 # back (no rail on this screen)
  L click photos 47 108; sleep 3 # Photos
  L click photos 1179 69; sleep 2 # search
  L click photos 600 73; sleep 1 # the field
  L type "$query"; sleep 8
  both photos "$1" 03-search
  L click photos 147 73; sleep 2 # back out of search
  # Frame 4: the sunset beach (October's first row, sixth), Edit → Filters → Ember.
  # ⚠ Only previewed: never Save. Closing asks to discard, and the walk does.
  L click photos 47 108; sleep 4
  L click photos 744 356; sleep 5
  L click photos 307 765; sleep 4 # Edit
  L click photos 1043 772; sleep 3 # Filters
  L click photos 347 699; sleep 3 # Ember
  both photos "$1" 04-editor
  L click photos 28 65; sleep 2 # close the editor
  L click photos 763 465; sleep 2 # Discard
  L click photos 28 65; sleep 2 # back to the feed
  L click photos 47 177; sleep 3 # Collections
  L click photos 775 79; sleep 5 # Duplicates
  both photos "$1" 05-duplicates
  L click photos 28 69; sleep 2
}

# Calendar. ⚠ The month shows today's: the realm's events were generated around 2026-11-20 and
# recur, so a later month is still full. ⚠ The holiday feed must be in the capture's language,
# one subscribed feed at a time as the Mac walk keeps it. Nothing outside can read which one is in,
# so say it: CALENDAR_FEED_LANG=en|de (the language of the feed subscribed now). Run one language per feed.
CALENDAR_FEED_LANG="${CALENDAR_FEED_LANG:-}"
# ⚠⚠ The feed is swapped BY HAND, never by the walk: the subscribed feed's row is a blind window
# point, and the same ⋮ on an owned calendar holds Delete. Calendar → Manage calendars → the holiday
# feed's ⋮ → Unsubscribe; then + → Subscribe to a calendar with the language's address and name.
calendar_feed_url() { # lang
  [ "$1" = de ] && echo "https://www.thunderbird.net/media/caldata/autogen/GermanHolidays.ics (Feiertage)" \
    || echo "https://www.thunderbird.net/media/caldata/autogen/UKHolidays.ics (Public holidays)"
}

walk_calendar() { # lang
  [ -n "$CALENDAR_FEED_LANG" ] || { echo "store-screenshots-linux: set CALENDAR_FEED_LANG=en|de" >&2; exit 2; }
  relaunch calendar "$1"
  if [ "$CALENDAR_FEED_LANG" != "$1" ]; then
    echo "store-screenshots-linux: swap the holiday feed to $1 by hand: $(calendar_feed_url "$1"), then rerun with CALENDAR_FEED_LANG=$1 --lang $1" >&2
    exit 2
  fi
  L click calendar 389 132; sleep 3 # Today
  both calendar "$1" 01-month
  L click calendar 110 772; sleep 3 # Manage calendars
  both calendar "$1" 02-calendars
  # Frame 4: Family's ⋮ → Import or export… ⚠ Delete is the next item down: aim at the centre.
  L click calendar 1239 141; sleep 2
  L click calendar 1189 245; sleep 2
  both calendar "$1" 04-import
  L key Escape; sleep 1
  L click calendar 28 69; sleep 2
}

# Contacts: 01, 05, 04 (frames 2 and 3 show a live invitation and a code: throwaway realm only).
walk_contacts() { # lang
  relaunch contacts "$1"
  L click contacts 47 108; sleep 4 # Contacts; portraits decode
  both contacts "$1" 01-contacts
  L click contacts 256 164; sleep 3 # "2 possible duplicates" (the fixture makes exactly two)
  both contacts "$1" 05-duplicates
  L click contacts 28 69; sleep 2
  L click contacts 435 755; sleep 2 # +
  L click contacts 439 755; sleep 2 # Import contacts
  both contacts "$1" 04-import
  L key Escape; sleep 1
}

walk_fit() { # lang
  # ⚠ Dated like the Mac's: the fixture (store/fixtures/fit/generate_fit.py) is generated for the
  # capture day and imported through File → Import activity file…; today's ring is full only then.
  # Fit's in-window File menu bar pushes the rail ~46 points lower than the other apps'.
  relaunch fit "$1"
  L click fit 47 154; sleep 3 # Home
  both fit "$1" 01-home
  # No 03-workout yet: the Mac's shows the route on its map, but the VM has no map region, so the
  # route reads "Map not available". Download one in Maps first, then add the frame.
  L click fit 47 288; sleep 2.5 # Browse
  L click fit 966 384; sleep 3 # the Sleep card
  both fit "$1" 04-sleep
  L click fit 28 110; sleep 1.5 # back
  # No frame 5 on desktop: its import screen is a log of the fixture's own file names.
}

ensure_control
for app in "${apps[@]}"; do
  for lang in "${langs[@]}"; do
    vm "rm -rf ~/shots/$app/$lang" # a frame this walk does not take must not ride along from an old run
    "walk_$app" "$lang"
    out="$ROOT/store/$app/screenshots/desktop/linuxlanding/$lang"
    mkdir -p "$out/dark"
    for f in $(vm "cd ~/shots/$app/$lang && ls *.png dark/*.png 2>/dev/null"); do
      limactl copy "$VM:$VM_HOME/shots/$app/$lang/$f" "$out/$f"
    done
    if [ "$app" = drive ]; then # proof the link is gone, kept out of the store tree
      mkdir -p "$ROOT/build/store-shots/linux"
      limactl copy "$VM:$VM_HOME/shots/drive/$lang/.my-shares-after-revoke.png" \
        "$ROOT/build/store-shots/linux/drive-$lang-my-shares.png"
      echo "store-screenshots-linux: check build/store-shots/linux/drive-$lang-my-shares.png shows no link"
    fi
  done
done
echo "store-screenshots-linux: done. Look at every frame before publishing."
