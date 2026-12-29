#!/usr/bin/env bash
#
# Nightly restore test of the mail registry backup (docs/proposals/mail-private-email-service.md
# §3.10 *M1b-1 as built*). A backup nobody has restored is a hope, so this restores the newest one
# every night, on the mail box, next to the live server and without touching it:
#
#   1. downloads the newest object under mail-registry/ and fails if it is older than
#      RESTORE_MAX_AGE_HOURS (default 36): a backup job that stopped is caught here too;
#   2. checks the file: integrity_check, the queues empty, and every table's row count equal to the
#      counts the backup recorded in the object's metadata;
#   3. boots the mail server's own image on it (the tag in deploy.env), in a throwaway container with
#      no network at all and its own edge credential, made up for this run;
#   4. asks that server for /health, and looks up one address sampled from the restored registry
#      through POST /registry/lookup: the answer must name the inbox the file holds for it.
#
# ⚠⚠ Nothing here prints an address or an inbox id: the log says "a sampled address: OK". The
# sample travels to the container on stdin, never on a command line another process could read.
# ⚠ The work dir and the container are removed on every exit.
set -euo pipefail

ENV_FILE=${ENV_FILE:-/opt/tenshu/deploy.env}
# ⚠⚠ Never on the data volume, as for the backup.
WORK=${WORK:-/var/lib/tenshu-mail-restore-test}
LOG=${LOG:-/var/log/tenshu-mail-restore-test.log}
MAX_AGE_HOURS=${RESTORE_MAX_AGE_HOURS:-36}
QUEUE_TABLES="mail_message inbox_message inbox_chunk inbox_blob"
REGISTRY_TABLE=inbox_address
CONTAINER="tenshu-mail-restore-test-$$"

[ "$LOG" = "-" ] || exec >>"$LOG" 2>&1

HC_ENV=${HC_ENV:-/opt/tenshu/healthchecks.env}
# shellcheck disable=SC1090
[ -f "$HC_ENV" ] && . "$HC_ENV"
ping_health() {
  [ -n "${RESTORE_TEST_PING_URL:-}" ] || return 0
  curl -fsS -m 10 --retry 3 -o /dev/null "${RESTORE_TEST_PING_URL}$1" || echo "  (health ping failed)"
}
cleanup() {
  status=$?
  docker rm -f "$CONTAINER" >/dev/null 2>&1 || true
  rm -rf "$WORK"
  if [ "$status" -eq 0 ]; then ping_health ""; else ping_health /fail; fi
}
trap cleanup EXIT
echo "=== $(date -u +%Y-%m-%dT%H:%M:%SZ) starting ==="

set -a
# shellcheck source=/dev/null
. "$ENV_FILE"
set +a
: "${BACKUP_S3_ENDPOINT:?BACKUP_S3_ENDPOINT unset in $ENV_FILE}"
: "${BACKUP_S3_BUCKET:?BACKUP_S3_BUCKET unset in $ENV_FILE}"
: "${BACKUP_S3_REGION:?BACKUP_S3_REGION unset in $ENV_FILE}"
: "${BACKUP_S3_ACCESS_KEY:?BACKUP_S3_ACCESS_KEY unset in $ENV_FILE}"
: "${BACKUP_S3_SECRET_KEY:?BACKUP_S3_SECRET_KEY unset in $ENV_FILE}"
IMAGE=${MAIL_IMAGE:-ghcr.io/b3nedikt/tenshu-mail:${MAIL_IMAGE_TAG:?MAIL_IMAGE_TAG unset in $ENV_FILE}}

rm -rf "$WORK"
mkdir -p "$WORK"
chmod 700 "$WORK"

# ---- 1. the newest backup --------------------------------------------------
python3 -I - "$WORK/restore.db.gz" "$WORK/meta" "$MAX_AGE_HOURS" <<'PY'
import datetime, os, sys, boto3
from botocore.config import Config
dest, meta_path, max_age_h = sys.argv[1], sys.argv[2], float(sys.argv[3])
env = os.environ
s3 = boto3.client(
    "s3",
    endpoint_url=env["BACKUP_S3_ENDPOINT"],
    region_name=env["BACKUP_S3_REGION"],
    aws_access_key_id=env["BACKUP_S3_ACCESS_KEY"],
    aws_secret_access_key=env["BACKUP_S3_SECRET_KEY"],
    config=Config(signature_version="s3v4"),
)
bucket = env["BACKUP_S3_BUCKET"]
newest = None
for page in s3.get_paginator("list_objects_v2").paginate(Bucket=bucket, Prefix="mail-registry/"):
    for o in page.get("Contents", []):
        if newest is None or o["LastModified"] > newest["LastModified"]:
            newest = o
if newest is None:
    raise SystemExit(f"FAILED: no backup under {bucket}/mail-registry/")
age_h = (datetime.datetime.now(datetime.timezone.utc) - newest["LastModified"]).total_seconds() / 3600
if age_h > max_age_h:
    raise SystemExit(f"FAILED: the newest backup, {newest['Key']}, is {age_h:.1f} h old (limit {max_age_h:g} h): "
                     "the nightly backup has stopped")
s3.download_file(bucket, newest["Key"], dest)
meta = s3.head_object(Bucket=bucket, Key=newest["Key"])["Metadata"]
for field in ("tables", "schema-version"):
    if field not in meta:
        raise SystemExit(f"FAILED: {newest['Key']} carries no {field} metadata")
with open(meta_path, "w") as f:
    f.write(meta["tables"] + "\n" + meta["schema-version"] + "\n")
print(f"  downloaded {newest['Key']} ({newest['Size']} bytes, {age_h:.1f} h old)")
PY
WANT_TABLES=$(sed -n 1p "$WORK/meta")
WANT_SCHEMA=$(sed -n 2p "$WORK/meta")

# ---- 2. the file -----------------------------------------------------------
gunzip "$WORK/restore.db.gz"
DBF="$WORK/restore.db"
# ⚠⚠ Never the `sqlite3` command: a view in the file can have it run a shell command, and this is root. Two lines: the
# schema version and "table=rows" for every table, compared below.
REPORT=$(python3 -I - "$DBF" "$QUEUE_TABLES" <<'PY'
import sqlite3, sys
db = sqlite3.connect(sys.argv[1])
if db.execute("PRAGMA integrity_check").fetchone()[0] != "ok":
    sys.exit("  FAILED: integrity_check")
names = sorted(r[0] for r in db.execute("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'"))
counts = {n: db.execute('SELECT COUNT(*) FROM "%s"' % n).fetchone()[0] for n in names}
for q in sys.argv[2].split():
    if counts.get(q, 0):
        sys.exit(f"  FAILED: the queue table {q} is not empty in a backup")
print(db.execute("SELECT COALESCE(MAX(version), 0) FROM schema_version").fetchone()[0])
print(",".join("%s=%d" % (n, counts[n]) for n in names))
PY
)
{ read -r GOT_SCHEMA; read -r GOT_TABLES; } <<<"$REPORT"
[ "$GOT_TABLES" = "$WANT_TABLES" ] || { echo "  FAILED: the file holds $GOT_TABLES, the backup recorded $WANT_TABLES"; exit 1; }
[ "$GOT_SCHEMA" = "$WANT_SCHEMA" ] || { echo "  FAILED: schema version $GOT_SCHEMA, the backup recorded $WANT_SCHEMA"; exit 1; }
REGISTRY_ROWS=$(tr ',' '\n' <<<"$GOT_TABLES" | sed -n "s/^$REGISTRY_TABLE=//p")
[ -n "$REGISTRY_ROWS" ] || { echo "  FAILED: no $REGISTRY_TABLE table in the backup"; exit 1; }
echo "  file OK: schema $GOT_SCHEMA, $GOT_TABLES"

# ---- 3. the server, on the restored file ------------------------------------
# A credential made up for this run: the restored server answers this container's lookup and nobody
# else's, and the real edge credential never leaves the edge box.
EDGE_SECRET=$(head -c 32 /dev/urandom | base64 | tr -d '\n=+/')
EDGE_HASH=$(printf %s "$EDGE_SECRET" | sha256sum | cut -d' ' -f1)
# Any 32 bytes: no sender is ever authenticated by this container.
DUMMY_ISSUER_KEY=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=
docker create --name "$CONTAINER" --network none --memory 512m \
  -e DEV_MODE=false -e PORT=8080 -e BIND_HOST=127.0.0.1 \
  -e DATABASE_URL=jdbc:sqlite:/data/mail.db \
  -e ENTITLEMENT_ISSUER_PUBKEY="$DUMMY_ISSUER_KEY" \
  -e EDGE_CREDENTIAL_SHA256="$EDGE_HASH" \
  "$IMAGE" >/dev/null
# The image runs as uid 10001; `cp -a` keeps the owner, so the server can open it for writing (WAL).
chown 10001:10001 "$DBF"
docker cp -a "$DBF" "$CONTAINER:/data/mail.db"
docker start "$CONTAINER" >/dev/null

# Plain HTTP over bash's /dev/tcp, inside the container: it has no network to be reached on, and the
# image has no curl. The request comes on stdin.
http_in_container() {
  docker exec -i "$CONTAINER" bash -c 'exec 3<>/dev/tcp/127.0.0.1/8080 || exit 1; cat >&3; timeout 15 cat <&3'
}

healthy=0
for _ in $(seq 1 60); do
  # ⚠ Captured first, never `| grep -q` under pipefail: grep exits on its match, the writer dies of
  # SIGPIPE, and the pipeline reports a success as a failure.
  HEALTH=$(printf 'GET /health HTTP/1.0\r\nHost: localhost\r\n\r\n' | http_in_container 2>/dev/null || true)
  if [[ "${HEALTH%%$'\r'*}" == *" 200 "* ]]; then
    healthy=1; break
  fi
  [ "$(docker inspect -f '{{.State.Running}}' "$CONTAINER")" = true ] || break
  sleep 2
done
if [ "$healthy" != 1 ]; then
  echo "  FAILED: the server did not answer /health on the restored file. Its last lines:"
  docker logs --tail 20 "$CONTAINER" 2>&1 | sed 's/^/    /'
  exit 1
fi
SERVER_LOG=$(docker logs "$CONTAINER" 2>&1)
[[ $'\n'"$SERVER_LOG" == *$'\n'"Mail persistence: SQLite"* ]] \
  || { echo "  FAILED: the server did not open the restored file (no 'Mail persistence: SQLite' line)"; exit 1; }
echo "  server OK: /health answered on the restored file"

# ---- 4. a lookup through the server -----------------------------------------
if [ "$REGISTRY_ROWS" = 0 ]; then
  echo "  ⚠ the registry is empty: no address to look up (expected only before the first registration)"
else
  # Tab-separated, read into variables, never echoed.
  IFS=$'\t' read -r SAMPLE_ADDRESS SAMPLE_INBOX < <(python3 -I - "$DBF" "$REGISTRY_TABLE" <<'PY'
import sqlite3, sys
row = sqlite3.connect(sys.argv[1]).execute(f"SELECT address, inbox_id FROM {sys.argv[2]} ORDER BY random() LIMIT 1").fetchone()
print("\t".join(row))
PY
  )
  BODY=$(printf '{"address":"%s"}' "$SAMPLE_ADDRESS")
  RESPONSE=$(printf 'POST /registry/lookup HTTP/1.0\r\nHost: localhost\r\nX-Edge-Credential: %s\r\nContent-Type: application/json\r\nContent-Length: %d\r\n\r\n%s' \
    "$EDGE_SECRET" "${#BODY}" "$BODY" | http_in_container)
  STATUS=${RESPONSE%%$'\r'*}
  case "$STATUS" in
    *' 200 '*) ;;
    *) echo "  FAILED: a lookup of a sampled address answered '$STATUS'"; exit 1 ;;
  esac
  [[ "$RESPONSE" == *"\"inboxId\":\"$SAMPLE_INBOX\""* ]] \
    || { echo "  FAILED: a lookup of a sampled address answered another inbox than the file holds"; exit 1; }
  unset SAMPLE_ADDRESS SAMPLE_INBOX BODY RESPONSE
  echo "  lookup OK: a sampled address (of $REGISTRY_ROWS) resolves to its inbox through the restored server"
fi

echo "=== $(date -u +%Y-%m-%dT%H:%M:%SZ) done: the newest backup restores ==="
