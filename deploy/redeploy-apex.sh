#!/usr/bin/env bash
# Pull a prebuilt apex image onto the droplet and restart the stack.
# This is the fast deploy path — no on-box build, seconds not minutes. The image
# must already be in GHCR (push it via CI or deploy/build-and-push-apex.sh first).
#
#   ./deploy/redeploy-apex.sh <apex_ip>            # deploy :latest
#   ./deploy/redeploy-apex.sh <apex_ip> 1a2b3c4    # deploy a pinned tag (recommended)
#
# Pinning a tag is safer than :latest — you know exactly what's running and can
# roll back by re-running with the previous tag.
#
# Note: if the GHCR package is private, the droplet needs to be logged in once:
#   ssh root@<ip> 'echo "$GHCR_READ_PAT" | docker login ghcr.io -u b3nedikt --password-stdin'
# (a PAT with read:packages). Make the package public in GitHub → Packages and
# no login is needed.

set -euo pipefail

HOST="${1:?usage: redeploy-apex.sh <apex_ip> [image_tag]}"
TAG="${2:-latest}"

COMPOSE="docker compose -f web/apex/docker-compose.yml --env-file /opt/tenshu/apex.env"

echo "Deploying ghcr.io/b3nedikt/tenshu-apex:$TAG to $HOST …"
# shellcheck disable=SC2087
ssh "root@${HOST}" "set -euo pipefail
  cd /opt/tenshu/repo
  git pull --ff-only || true          # pick up compose/Caddyfile changes, if any
  export APEX_IMAGE_TAG='${TAG}'
  ${COMPOSE} pull apex
  ${COMPOSE} up -d
  ${COMPOSE} ps"

echo "Verifying…"
# ⚠⚠ The page itself, over HTTPS and from this box whatever DNS says. Port 80 is only Caddy's redirect: it answers
# without a certificate and without a site. APEX_DOMAIN can be a list; its first name is the site's.
if ! ssh "root@${HOST}" "cd /opt/tenshu/repo
  domain=\$(${COMPOSE} exec -T apex printenv APEX_DOMAIN </dev/null | cut -d, -f1 | tr -d ' ')
  [ -n \"\$domain\" ] || exit 1
  for _ in \$(seq 1 45); do
    curl -fsS -m 10 -o /dev/null --resolve \"\$domain:443:127.0.0.1\" \"https://\$domain/\" 2>/dev/null && exit 0
    sleep 2
  done
  exit 1"; then
  echo "FAILED: the site is not being served — check: ssh root@${HOST} '${COMPOSE} logs --tail=100 apex'" >&2
  exit 1
fi
echo "The site is being served."
