#!/usr/bin/env bash
#
# Makes the `fdroid-release` branch in a clone of the PUBLIC repository: one release commit plus one
# commit that builds with a newer R8 than the Android Gradle plugin bundles and carries the F-Droid
# listings. Why a newer R8, and when this branch can go: docs/how-to/android-release.md
# "Reproducible builds". The listings: the same file, "The F-Droid listing".
#
#   scripts/fdroid-release-branch.sh v1.0.2          # run INSIDE the public clone; base: a tag or commit
#   scripts/fdroid-release-branch.sh --r8 9.6.0-alpha17 v1.0.2
#
# Run it from a checkout that has this script (the public `master`); the base may be older.
# It REPLACES the local `fdroid-release` branch (printing where it was), checks it out, and stops.
# It never pushes: push it yourself (`git push --force-with-lease origin fdroid-release`).
#
# ⚠⚠ The APK F-Droid is to equal must be built from THIS branch's commit too, not from the release
# commit: another R8 writes another dex. So an F-Droid release is a second binary next to the one
# on tenshu.app, signed with the same key.
# ⚠⚠ Refuses the private repository: a branch pushed from there publishes its whole history.
# ⚠ `android.r8.versionOverride` is a setting the plugin calls experimental, and the R8 it names
# here is a pre-release. Run scripts/android-r8-repeat.sh --r8 <version> before changing it.

set -euo pipefail

# One block, so bash has read the whole script before the checkout below can swap this file for the
# base commit's copy of it.
{

BRANCH=fdroid-release
R8_VERSION=9.6.0-alpha16     # measured: one output for all ten apps (android-release.md)
die() { echo "fdroid-release-branch.sh: $*" >&2; exit 2; }

BASE=""
while [[ $# -gt 0 ]]; do
  case "$1" in
    --r8)
      [[ "${2:-}" =~ ^[0-9][0-9A-Za-z.-]*$ ]] || die "--r8 needs a version like 9.6.0-alpha16"
      R8_VERSION="$2"; shift 2 ;;
    -h|--help) sed -n '2,20p' "$0"; exit 0 ;;
    -*) die "unknown option '$1'" ;;
    *) [[ -z "$BASE" ]] || die "one base only"; BASE="$1"; shift ;;
  esac
done
[[ -n "$BASE" ]] || die "name the release to branch from (a tag or commit)"

ROOT=$(git rev-parse --show-toplevel 2>/dev/null) || die "not inside a git checkout"
cd "$ROOT"
COMMIT=$(git rev-parse --verify --quiet "$BASE^{commit}") || die "no such tag or commit: $BASE"
# The export's rules file is never exported, so it exists in the private repository only: in its
# working tree, and in every commit of it.
RULES=scripts/public-export-rules.json
if [[ -e "$RULES" ]] || git cat-file -e "$COMMIT:$RULES" 2>/dev/null; then
  die "this is the private repository; run it inside a clone of the public one"
fi
[[ -z "$(git status --porcelain)" ]] || die "the checkout has uncommitted changes"
# Everything that can refuse is checked on the base commit BEFORE the branch is touched.
git cat-file -e "$COMMIT:gradle.properties" 2>/dev/null || die "$BASE has no gradle.properties"
if git show "$COMMIT:gradle.properties" | grep -q '^android\.r8\.versionOverride='; then
  die "$BASE already sets android.r8.versionOverride; nothing for this branch to add"
fi
git config user.name > /dev/null && git config user.email > /dev/null \
  || die "git has no user.name / user.email here, so the commit would fail"

OLD=$(git rev-parse --verify --quiet --short "refs/heads/$BRANCH" || true)
[[ -z "$OLD" ]] || echo "replacing $BRANCH (was $OLD; \`git branch -f $BRANCH $OLD\` brings it back)"
git checkout --quiet -B "$BRANCH" "$COMMIT"
cat >> gradle.properties <<EOF

# F-Droid branch only (scripts/fdroid-release-branch.sh): the R8 the plugin bundles gives one of two
# dex files for one commit, so its build is not reproducible. Remove with the plugin's own R8 9.6.
android.r8.versionOverride=$R8_VERSION
EOF
git add gradle.properties
commit_failed() {
  git reset --quiet --hard "$COMMIT"
  die "${1:-the commit failed}; $BRANCH is at $BASE without the R8 line${OLD:+ (it was $OLD)}"
}
# The listings F-Droid shows are read from the commit it builds, so they are written here, from the
# base's own Play copy, and nowhere else: master ignores these folders, hence `add --force`.
LISTINGS="no F-Droid listings"
if [[ -f scripts/fdroid-listing.py ]]; then
  python3 scripts/fdroid-listing.py write > /dev/null || commit_failed "the listings could not be written"
  # Only what `write` makes: forcing a whole folder would also commit a .DS_Store lying in it.
  git add --force -- ':(glob)apps/*/*/src/main/play/listings/*/*.txt' \
    || commit_failed "the listings could not be added"
  LISTINGS="$(git ls-files -- ':(glob)apps/*/*/src/main/play/listings/*/*.txt' | wc -l | tr -d ' ') listing files"
fi
git commit --quiet -m "F-Droid build: R8 $R8_VERSION

Based on $BASE ($(git rev-parse --short "$COMMIT")). Two changes. android.r8.versionOverride in
gradle.properties: the R8 bundled with the Android Gradle plugin does not write the same dex twice
for Control and Photos, so their builds cannot be reproduced. And the F-Droid listings under
<module>/src/main/play, written by scripts/fdroid-listing.py from the Play copy ($LISTINGS)." || commit_failed

echo "✓ $BRANCH is $(git rev-parse --short HEAD): $BASE plus R8 $R8_VERSION, $LISTINGS. Not pushed."
[[ -f scripts/fdroid-listing.py ]] \
  || echo "⚠ $BASE has no scripts/fdroid-listing.py, so F-Droid would show no name, summary or description from this commit."
git cat-file -e "HEAD:.github/workflows/android-reproducible.yml" 2>/dev/null \
  || echo "⚠ $BASE has no Android reproducible build workflow, so that check cannot run on this branch."
echo "  Build the APKs F-Droid is to equal from this commit, then:"
echo "  git push --force-with-lease origin $BRANCH"
exit 0
}
