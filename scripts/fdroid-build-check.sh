#!/bin/bash
# Builds one recipe the way fdroiddata's CI job "fdroid build" does, inside F-Droid's build image.
#
#   docker run --rm -v <fdroiddata clone>:/builds/fdroid/fdroiddata -w /builds/fdroid/fdroiddata \
#       -v $PWD/scripts/fdroid-build-check.sh:/fdroid-build-check.sh:ro \
#       registry.gitlab.com/fdroid/fdroidserver:buildserver-trixie \
#       bash /fdroid-build-check.sh app.tenshu.home.android:9
#
# The clone must already hold metadata/<application id>.yml (scripts/fdroid-metadata.py), without
# its `Binaries:` line while no signed APK is published: the build then stops at the unsigned APK,
# tmp/<application id>_<version code>.apk in the clone.
#
# The steps are that job's own, in its order (fdroiddata `.gitlab-ci.yml`, read 2026-12-07). Left
# out: finding the changed recipes (the build is named here), the code-quality report, the
# throwaway signing and `fdroid publish`, and `tools/audit-gradle.py`.
# ⚠ The image is amd64 only. docs/how-to/android-release.md "The F-Droid recipe".
set -exo pipefail

build="$1"
appid="${build%:*}"
echo "$build" | grep -Eq '^[A-Za-z0-9._]+:[1-9][0-9]*$' || { echo "usage: $0 <application id>:<version code>"; exit 2; }
test -f "metadata/$appid.yml" || { echo "no metadata/$appid.yml in $PWD"; exit 2; }

export CI_PROJECT_DIR="$PWD"
export ANDROID_HOME=/opt/android-sdk
export DEBIAN_FRONTEND=noninteractive

# The two commits fdroiddata pins as its root of trust; read from its own file so this follows it.
pin() {
    sed -n "s/.*git -C \\\$$1 checkout -B master \\([0-9a-f]\\{40\\}\\).*/\\1/p" .gitlab-ci.yml | head -1
}
fdroidserver_pin="$(pin fdroidserver)"
bootstrap_pin="$(pin BOOTSTRAP_BUILDSERVER)"
test -n "$fdroidserver_pin" && test -n "$bootstrap_pin" \
    || { echo "fdroiddata's .gitlab-ci.yml no longer pins fdroidserver the way this script reads it"; exit 3; }

chown -R "$(whoami)" .
test -d build || mkdir build

apt-get update
apt-get -y dist-upgrade

test -n "$fdroidserver" || source /etc/profile.d/bsenv.sh

sdkmanager "platform-tools" "build-tools;31.0.0"

rm -rf "$fdroidserver"
git clone https://gitlab.com/fdroid/fdroidserver.git "$fdroidserver"
git -C "$fdroidserver" config transfer.fsckObjects true
git -C "$fdroidserver" checkout -B master "$fdroidserver_pin"
git -C "$fdroidserver" pull origin master --ff-only
export PATH="$fdroidserver:$PATH"
export PYTHONPATH="$fdroidserver:$fdroidserver/examples"
export PYTHONUNBUFFERED=true
export serverwebroot=/tmp
git -C "$fdroidserver" log -1 --format='fdroidserver %H %cs'

git -C "$home_vagrant/gradlew-fdroid" pull

git -C /tmp/ clone https://gitlab.com/fdroid/fdroid-bootstrap-buildserver.git
export BOOTSTRAP_BUILDSERVER=/tmp/fdroid-bootstrap-buildserver
git -C $BOOTSTRAP_BUILDSERVER config transfer.fsckObjects true
git -C $BOOTSTRAP_BUILDSERVER checkout -B master "$bootstrap_pin"
git -C $BOOTSTRAP_BUILDSERVER pull origin master --ff-only
cp $BOOTSTRAP_BUILDSERVER/roles/production_hardening/files/gitconfig "$CI_PROJECT_DIR/../.gitconfig"

for d in logs tmp unsigned "$home_vagrant/.android" "$home_vagrant/.gradle" "$home_vagrant/metadata"; do
    test -d "$d" || mkdir "$d"
    chown -R vagrant "$d"
done
ln -s "$home_vagrant/.gradle" "$CI_PROJECT_DIR/.gradle"
ln -s "$CI_PROJECT_DIR/tmp" "$home_vagrant/tmp"
ln -s "$CI_PROJECT_DIR/srclibs" "$home_vagrant/srclibs"

sysctl fs.inotify.max_user_watches=524288 || true

export GRADLE_USER_HOME="$home_vagrant/.gradle"
# Unquoted on purpose where it is used: it is a command line, as in fdroiddata's job.
fdroid="sudo --preserve-env --user vagrant
    env PATH=$fdroidserver:$(sudo --user vagrant -i printenv PATH)
    env PYTHONPATH=$fdroidserver:$fdroidserver/examples
    env PYTHONUNBUFFERED=true
    env TERM=${TERM:-dumb}
    env HOME=$home_vagrant
    fdroid"

# Each `fdroid build --on-server` expects sudo and uninstalls it.
apt-get install -y sudo
apt-get install -y openjdk-21-jdk-headless
update-alternatives --set java /usr/lib/jvm/java-21-openjdk-amd64/bin/java
cp -R "$CI_PROJECT_DIR/build" "$home_vagrant/build"
if [ -d "metadata/$appid" ]; then cp -R "metadata/$appid" "$home_vagrant/metadata"; fi
cp -R "metadata/$appid.yml" "$home_vagrant/metadata"
chown -R vagrant "$home_vagrant" "$CI_PROJECT_DIR"
pushd "$home_vagrant"
ln -s "$CI_PROJECT_DIR" "$home_vagrant/fdroiddata"
ln -s "$CI_PROJECT_DIR/../.gitconfig" "$home_vagrant/.gitconfig"
$fdroid fetchsrclibs "$build" --verbose
rm "$home_vagrant/fdroiddata" "$home_vagrant/.gitconfig"
(unset CI; $fdroid build --verbose --test --refresh-scanner --on-server --no-tarball "$build")
popd

set +x
ls -l "$CI_PROJECT_DIR/tmp" "$CI_PROJECT_DIR/unsigned" 2>/dev/null || true
test -e "$CI_PROJECT_DIR/tmp/${appid}_${build#*:}.apk" \
    || { echo "the build left no tmp/${appid}_${build#*:}.apk"; exit 4; }
# The runner's user must be able to read the result.
chmod -R a+rX "$CI_PROJECT_DIR/tmp" "$CI_PROJECT_DIR/unsigned" 2>/dev/null || true
