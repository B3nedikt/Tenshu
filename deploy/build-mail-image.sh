#!/usr/bin/env bash
# Build a linux/amd64 mail-server image from a NATIVELY-built fat jar, and optionally publish it or
# load it on the mail box.
#
#   ./deploy/build-mail-image.sh                      # build only, tag = short HEAD sha
#   ./deploy/build-mail-image.sh --push               # build, then publish it to GHCR
#   ./deploy/build-mail-image.sh --ship <mail box>    # build, then load it there (no registry)
#   ./deploy/build-mail-image.sh --tag local --platform linux/arm64   # e.g. for deploy/ovh-mail/local-proof.sh
#
# The twin of deploy/build-commerce-image.sh, which explains the `prebuilt` target and why `--push`
# is preferred over `--ship`. ⚠ This does NOT restart anything: deploy/ovh-mail/install.sh --tag
# points the box at a tag (docs/proposals/mail-private-email-service.md §3.10 *M1b-1 as built*).

set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$REPO_ROOT"

IMAGE="ghcr.io/b3nedikt/tenshu-mail"
TAG=""
SHIP_HOST=""
PUSH=0
# The OVH boxes are amd64. The `prebuilt` target emulates nothing, so the other architecture is free.
PLATFORM="${PLATFORM:-linux/amd64}"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --tag)  TAG="${2:?--tag needs a value}"; shift 2 ;;
    --platform) PLATFORM="${2:?--platform needs linux/amd64 or linux/arm64}"; shift 2 ;;
    --ship) SHIP_HOST="${2:?--ship needs a host}"; shift 2 ;;
    --push) PUSH=1; shift ;;
    -h|--help) sed -n '2,12p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "unknown arg: $1" >&2; exit 1 ;;
  esac
done

# Default to the short HEAD sha.
# ⚠ A dirty tree still tags with HEAD's sha, which would label an image that is not that commit.
if [[ -z "$TAG" ]]; then
  TAG="$(git rev-parse --short=8 HEAD)"
  if ! git diff --quiet || ! git diff --cached --quiet; then
    echo "⚠  working tree is dirty: tagging as '$TAG' would misname this image."
    echo "   Commit, stash, or pass --tag <something-else>." >&2
    exit 1
  fi
fi

echo "==> Building the fat jar natively (arch-independent bytecode)…"
./gradlew --console=plain :mail-server:buildFatJar

JAR="servers/mail-server/build/libs/mail-server-all.jar"
[[ -f "$JAR" ]] || { echo "expected $JAR to exist after buildFatJar" >&2; exit 1; }
echo "    $(du -h "$JAR" | cut -f1)  $JAR"

echo "==> Assembling $PLATFORM image (COPY + metadata only, no emulation)…"
docker buildx build \
  --platform "$PLATFORM" \
  --target prebuilt \
  --file servers/mail-server/Dockerfile \
  --tag "$IMAGE:$TAG" \
  --load \
  .

ARCH="$(docker image inspect "$IMAGE:$TAG" --format '{{.Architecture}}/{{.Os}}')"
EXPECTED_ARCH="$(echo "$PLATFORM" | sed 's#^linux/##')/linux"
[[ "$ARCH" == "$EXPECTED_ARCH" ]] || { echo "expected $EXPECTED_ARCH, got $ARCH" >&2; exit 1; }
echo "    built $IMAGE:$TAG ($ARCH)"

if [[ "$PUSH" == 1 ]]; then
  echo "==> Pushing $IMAGE:$TAG to GHCR…"
  if ! docker push "$IMAGE:$TAG"; then
    cat >&2 <<'MSG'

Push failed. The overwhelmingly likely cause is the token, not the tag: GHCR needs a CLASSIC PAT
with `write:packages`, and reports an under-scoped one as a generic denial. Re-auth with:

  echo "$GHCR_PAT" | docker login ghcr.io -u b3nedikt --password-stdin
MSG
    exit 1
  fi
  echo "    pushed $IMAGE:$TAG"
fi

if [[ -n "$SHIP_HOST" ]]; then
  echo "==> Loading it on $SHIP_HOST (no registry involved)…"
  SSH_TARGET="$SHIP_HOST"
  # ⚠ Bare hostname means root@, as for every box from deploy/ovh-host.
  [[ "$SSH_TARGET" == *@* ]] || SSH_TARGET="root@$SSH_TARGET"
  docker save "$IMAGE:$TAG" | gzip -1 | ssh "$SSH_TARGET" 'gunzip | docker load'
  cat <<EOF2

Image is on $SHIP_HOST but NOTHING is running it yet. To cut over:

  deploy/ovh-mail/install.sh $SHIP_HOST --tag $TAG

⚠ A --ship-only tag is not in GHCR: push it too, or a rebuilt box cannot pull it.
EOF2
fi
