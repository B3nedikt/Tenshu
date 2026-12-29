#!/usr/bin/env bash
# Pull a prebuilt relay image onto the droplet and restart the stack.
# This is the fast deploy path — no on-box build, seconds not minutes. The image
# must already be in GHCR (push it via CI or deploy/build-and-push.sh first).
#
#   ./deploy/redeploy.sh <relay_ip>            # deploy :latest
#   ./deploy/redeploy.sh <relay_ip> 1a2b3c4    # deploy a pinned tag (recommended)
#
# Pinning a tag is safer than :latest — you know exactly what's running and can
# roll back by re-running with the previous tag.
#
# Note: if the GHCR package is private, the droplet needs to be logged in once:
#   ssh root@<ip> 'echo "$GHCR_READ_PAT" | docker login ghcr.io -u b3nedikt --password-stdin'
# (a PAT with read:packages). Make the package public in GitHub → Packages and
# no login is needed.

set -euo pipefail

HOST="${1:?usage: redeploy.sh <relay_ip> [image_tag]}"
TAG="${2:-latest}"

COMPOSE="docker compose -f servers/sync-relay-server/docker-compose.yml --env-file /opt/tenshu/deploy.env"

echo "Deploying ghcr.io/b3nedikt/tenshu-relay:$TAG to $HOST …"
# shellcheck disable=SC2087
ssh "root@${HOST}" "set -euo pipefail
  cd /opt/tenshu/repo
  git pull --ff-only || true          # pick up compose/Caddyfile changes, if any
  export RELAY_IMAGE_TAG='${TAG}'
  ${COMPOSE} pull relay
  ${COMPOSE} up -d
  ${COMPOSE} ps"

echo "Verifying…"
# ⚠⚠ The service itself, from inside its compose network. Port 80 of the box is only Caddy's redirect to HTTPS: it
# answers whether or not anything is behind it.
if ! ssh "root@${HOST}" "cd /opt/tenshu/repo
  for _ in \$(seq 1 45); do
    ${COMPOSE} exec -T caddy wget -q -T 10 -O /dev/null http://relay:8080/health </dev/null 2>/dev/null && exit 0
    sleep 2
  done
  exit 1"; then
  echo "FAILED: The relay is not healthy — check: ssh root@${HOST} '${COMPOSE} logs --tail=100 relay'" >&2
  exit 1
fi
echo "The relay is healthy."
