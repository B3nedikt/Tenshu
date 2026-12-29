#!/usr/bin/env bash
# Put the mail box's stack on a host from deploy/ovh-mail's Terraform, or update it there
# (docs/proposals/mail-private-email-service.md §3.10 *M1b-1 as built*; runbook: README.md).
#
#   deploy/ovh-mail/install.sh <host>               # copy the stack, scripts and timers; (re)start
#   deploy/ovh-mail/install.sh <host> --tag 1a2b3c4d   # also point MAIL_IMAGE_TAG at that image first
#
# Idempotent: running it again is the redeploy. It copies
#   stack/docker-compose.yml, stack/Caddyfile  -> /opt/tenshu/mail/
#   backup-mail-registry.sh, restore-test-mail-registry.sh -> /opt/tenshu/
#   systemd/*.service, systemd/*.timer         -> /etc/systemd/system/
# then pulls the image, starts the stack and enables both timers.
#
# ⚠⚠ It never writes /opt/tenshu/deploy.env, which holds the box's secrets: make it on the box from
# stack/deploy.env.example. Without it this script stops before touching anything.
# ⚠ Bare hostname means root@, as for every box from deploy/ovh-host.
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
HOST="${1:?usage: install.sh <host> [--tag TAG]}"
shift
TAG=""
while [[ $# -gt 0 ]]; do
  case "$1" in
    --tag) TAG="${2:?--tag needs a value}"; shift 2 ;;
    *) echo "unknown arg: $1" >&2; exit 1 ;;
  esac
done
[[ "$HOST" == *@* ]] || HOST="root@$HOST"
# Validated here because it is spliced into a remote sed: an image tag is [A-Za-z0-9_.-] only.
[[ -z "$TAG" || "$TAG" =~ ^[A-Za-z0-9_.-]+$ ]] || { echo "not an image tag: $TAG" >&2; exit 1; }

ssh "$HOST" 'test -f /opt/tenshu-host/READY' \
  || { echo "$HOST has no /opt/tenshu-host/READY: cloud-init has not finished (deploy/ovh-host)." >&2; exit 1; }
ssh "$HOST" 'findmnt -n /mnt/mail_data >/dev/null' \
  || { echo "$HOST has nothing mounted at /mnt/mail_data: the database would land on the root disk." >&2; exit 1; }
ssh "$HOST" 'test -f /opt/tenshu/deploy.env' \
  || { echo "$HOST has no /opt/tenshu/deploy.env: make it from deploy/ovh-mail/stack/deploy.env.example first." >&2; exit 1; }

echo "==> Copying the stack, the scripts and the timers to $HOST"
ssh "$HOST" 'mkdir -p /opt/tenshu/mail && chmod 600 /opt/tenshu/deploy.env'
scp -q "$HERE/stack/docker-compose.yml" "$HERE/stack/Caddyfile" "$HOST:/opt/tenshu/mail/"
scp -q "$HERE/backup-mail-registry.sh" "$HERE/restore-test-mail-registry.sh" "$HOST:/opt/tenshu/"
scp -q "$HERE"/systemd/*.service "$HERE"/systemd/*.timer "$HOST:/etc/systemd/system/"
ssh "$HOST" 'chmod 755 /opt/tenshu/backup-mail-registry.sh /opt/tenshu/restore-test-mail-registry.sh'

if [[ -n "$TAG" ]]; then
  echo "==> MAIL_IMAGE_TAG=$TAG"
  ssh "$HOST" "grep -q '^MAIL_IMAGE_TAG=' /opt/tenshu/deploy.env \
    && sed -i 's|^MAIL_IMAGE_TAG=.*|MAIL_IMAGE_TAG=$TAG|' /opt/tenshu/deploy.env \
    || echo 'MAIL_IMAGE_TAG=$TAG' >> /opt/tenshu/deploy.env"
fi

echo "==> Starting the stack"
# ⚠ `pull` is allowed to fail: a tag loaded with build-mail-image.sh --ship is on the box but in no
# registry. `up` then fails loudly if the image is in neither place.
ssh "$HOST" 'cd /opt/tenshu/mail \
  && (docker compose --env-file /opt/tenshu/deploy.env pull mail || echo "  (pull failed; using the local image if there is one)") \
  && docker compose --env-file /opt/tenshu/deploy.env up -d \
  && docker compose --env-file /opt/tenshu/deploy.env exec -T caddy caddy reload --config /etc/caddy/Caddyfile --adapter caddyfile'
# ⚠ The reload is not optional: `up -d` leaves a running Caddy alone when only the Caddyfile changed,
# and Caddy does not watch the file, so a changed Caddyfile would otherwise never take effect.

echo "==> Enabling the backup and the restore test"
ssh "$HOST" 'systemctl daemon-reload && systemctl enable --now tenshu-mail-backup.timer tenshu-mail-restore-test.timer'

echo "==> Waiting for /health through Caddy"
ssh "$HOST" 'set -a; . /opt/tenshu/deploy.env; set +a
  for _ in $(seq 1 30); do
    if curl -fsS -m 5 --resolve "$MAIL_HOST:443:127.0.0.1" "https://$MAIL_HOST/health" >/dev/null 2>&1; then
      echo "  https://$MAIL_HOST/health answers"; exit 0
    fi
    sleep 5
  done
  echo "  /health did not answer through Caddy within 150 s. Is the A record in place (Caddy needs it for the certificate)?"
  echo "  docker compose -f /opt/tenshu/mail/docker-compose.yml --env-file /opt/tenshu/deploy.env logs --tail 50"
  exit 1'

cat <<EOF

Done. Before the box counts as deployed, run the first backup and its restore test by hand:

  ssh $HOST 'systemctl start tenshu-mail-backup.service && systemctl start tenshu-mail-restore-test.service \\
    && tail -n 20 /var/log/tenshu-mail-backup.log /var/log/tenshu-mail-restore-test.log'
EOF
