#!/usr/bin/env bash
#
# Does R8 write the same dex every time? Runs ONLY the R8 step of each app's release build, several
# times in this one checkout, and compares what it wrote. A reproducible build needs one output per
# app. Measurements and what they mean: docs/how-to/android-release.md "Reproducible builds".
#
#   scripts/android-r8-repeat.sh                         # all ten apps, 20 runs each
#   scripts/android-r8-repeat.sh --runs 8 control photos
#   scripts/android-r8-repeat.sh --r8 9.6.0-alpha16 control   # with another R8, to compare versions
#
# Exit 0 when every app gave one output, 1 when any app gave more than one, 2 when it could not run
# (bad arguments, a failed build). Each distinct output is kept under
# build/r8-repeat/<bundled|the --r8 version>/<app>/<hash>/, so two of them can be compared with
# `dexdump -d`. A run replaces the earlier results for the same R8 only.
#
# ⚠ One output in N runs is not proof. A second output that shows in 3 runs of 20 is missed by 8
# runs about one time in four; 20 runs miss it one time in 25. Lower --runs only for a quick look.
# ⚠ It builds the `--direct` configuration (Stripe rail), the one an F-Droid build has to equal, and
# stops before packaging, so it needs no signing key.
# ⚠ --r8 sets `android.r8.versionOverride`, which the plugin calls experimental. It is for measuring.

set -euo pipefail

ALL_APPS="control drive maps timeline calendar contacts fit photos home mia"
die() { echo "android-r8-repeat.sh: $*" >&2; exit 2; }
module_of() { if [[ "$1" == control ]]; then echo control; else echo "$1-android"; fi; }

RUNS=20
R8_VERSION=""
APPS=""
while [[ $# -gt 0 ]]; do
  case "$1" in
    --runs)
      # No leading zero: bash would read `010` as octal.
      [[ "${2:-}" =~ ^[1-9][0-9]*$ && "$2" -ge 2 ]] || die "--runs needs a number, 2 or more"
      RUNS="$2"; shift 2 ;;
    --r8)
      [[ -n "${2:-}" && "$2" != -* ]] || die "--r8 needs a version"
      R8_VERSION="$2"; shift 2 ;;
    -h|--help) sed -n '2,20p' "$0"; exit 0 ;;
    *)
      [[ " $ALL_APPS " == *" $1 "* ]] || die "unknown app '$1' (one of: $ALL_APPS)"
      [[ " $APPS " == *" $1 "* ]] || APPS="$APPS $1"
      shift ;;
  esac
done
[[ -n "$APPS" ]] || APPS="$ALL_APPS"

cd "$(dirname "$0")/.."
OUT="build/r8-repeat/${R8_VERSION:-bundled}"
rm -rf "$OUT"
mkdir -p "$OUT"

# No build cache: a cached R8 output would be restored, not produced, and every run would agree.
ARGS=(-Ptenshu.android.billingRail=stripe --no-build-cache --no-configuration-cache)
[[ -z "$R8_VERSION" ]] || ARGS+=("-Pandroid.r8.versionOverride=$R8_VERSION")
TASKS=()
for app in $APPS; do TASKS+=(":$(module_of "$app"):minifyReleaseWithR8" --rerun); done

for run in $(seq 1 "$RUNS"); do
  ./gradlew "${TASKS[@]}" "${ARGS[@]}" > "$OUT/gradle-$run.log" 2>&1 \
    || die "run $run failed: $OUT/gradle-$run.log"
  for app in $APPS; do
    dex="apps/$app/$(module_of "$app")/build/intermediates/dex/release/minifyReleaseWithR8"
    ls "$dex"/classes*.dex > /dev/null 2>&1 || die "$app: R8 wrote no dex under $dex"
    hash=$(cat "$dex"/classes*.dex | shasum -a 256 | cut -c1-16)
    echo "$app $hash" >> "$OUT/hashes.txt"
    if [[ ! -d "$OUT/$app/$hash" ]]; then
      mkdir -p "$OUT/$app/$hash"
      cp "$dex"/classes*.dex "$OUT/$app/$hash/"
    fi
  done
  echo "run $run of $RUNS done"
done

status=0
for app in $APPS; do
  counts=$(awk -v app="$app" '$1 == app { print $2 }' "$OUT/hashes.txt" | sort | uniq -c | sort -rn \
    | awk '{ printf "%s x%s  ", $2, $1 }')
  distinct=$(awk -v app="$app" '$1 == app { print $2 }' "$OUT/hashes.txt" | sort -u | wc -l | tr -d ' ')
  if [[ "$distinct" -eq 1 ]]; then
    echo "✓ $app: one output in $RUNS runs"
  else
    echo "✗ $app: $distinct outputs in $RUNS runs: $counts"
    status=1
  fi
done
[[ "$RUNS" -ge 20 ]] || echo "⚠ $RUNS runs: a ✓ here is a quick look, not a result (see the header)."
exit $status
