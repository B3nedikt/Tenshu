#!/usr/bin/env bash
#
# Nightly backup of the mail server's REGISTRY to object storage
# (docs/proposals/mail-private-email-service.md §3.10 *Backups* and *M1b-1 as built*).
#
# ⚠⚠ The registry, never the queues. mail.db holds both: the address registry (which inbox and key
# an address's mail is sealed to, and from M1b-3 its tombstones) and the queues of sealed mail
# (`mail_message`, `inbox_message`, `inbox_chunk`, `inbox_blob`). A restored queue would bring back mail that
# devices had already drained, acked and since deleted, so the queues are emptied in the copy before
# it leaves the box. Losing the registry instead would let anyone claim every address again.
#
# How: one read transaction on the live database copies the schema of every table and index, and
# the ROWS of every table that is not a queue, into a new file; `sqlite_sequence` comes along, so a
# restored server never reuses a sequence number. ⚠⚠ Never a `VACUUM INTO` of the whole file first:
# the data volume is sized for the queues, a full copy of them needs as much free space again, and
# a full volume fails the live server's commits too. Queued ciphertext never leaves the live file.
# The read takes no write lock (WAL): the server keeps committing while it runs.
#
# The upload carries, as object metadata, the row count of every table it keeps. The restore test
# (restore-test-mail-registry.sh) recomputes those counts from what it downloads.
#
# ⚠ Every table that is not a queue is kept, so a table a later migration adds is backed up by
# default. A new QUEUE table must be added to QUEUE_TABLES below, or it is backed up too.
set -euo pipefail

ENV_FILE=${ENV_FILE:-/opt/tenshu/deploy.env}
DB=${DB:-/mnt/mail_data/mail.db}
# ⚠⚠ Never on the data volume: the mail server's container writes there, and this script runs as root (the
# relay's script explains it). The copy is the registry alone, so it is small.
WORK=${WORK:-/var/lib/tenshu-mail-backup}
LOG=${LOG:-/var/log/tenshu-mail-backup.log}
RESET_EPOCH_FILE=${RESET_EPOCH_FILE:-/opt/tenshu/reset-epoch}
QUEUE_TABLES="mail_message inbox_message inbox_chunk inbox_blob"
# The table whose rows are the registry; its count is what the size floor compares.
REGISTRY_TABLE=inbox_address
# The container can put a trigger or a view in the file that never ends, so reading it has a limit.
READ_LIMIT=${READ_LIMIT:-1h}

[ "$LOG" = "-" ] || exec >>"$LOG" 2>&1

# Dead man's switch (docs/how-to/box-health.md): pings BACKUP_PING_URL, or BACKUP_PING_URL/fail.
HC_ENV=${HC_ENV:-/opt/tenshu/healthchecks.env}
# shellcheck disable=SC1090
[ -f "$HC_ENV" ] && . "$HC_ENV"
ping_health() {
  [ -n "${BACKUP_PING_URL:-}" ] || return 0
  curl -fsS -m 10 --retry 3 -o /dev/null "${BACKUP_PING_URL}$1" || echo "  (health ping failed)"
}
# The work dir holds the registry copy until it is uploaded: removed on every exit.
# ⚠⚠ systemd ends a run that takes too long with TERM, and a closed terminal one by hand with HUP. Without this line the
# next trap sees the status of the last command that finished, which is 0, and reports a hung backup as a good one.
trap 'exit 143' TERM HUP INT
# ⚠⚠ Deleted at the end, so only ever a folder of this script's own, never $WORK: that can be set to a whole disk.
RUN_DIR=
trap 'status=$?; [ -z "$RUN_DIR" ] || rm -rf "$RUN_DIR"; if [ "$status" -eq 0 ]; then ping_health ""; else ping_health /fail; fi' EXIT
echo "=== $(date -u +%Y-%m-%dT%H:%M:%SZ) starting ==="

set -a
# shellcheck source=/dev/null
. "$ENV_FILE"
set +a
RUN_DIR="${WORK%/}/tenshu-backup-run"
: "${BACKUP_S3_ENDPOINT:?BACKUP_S3_ENDPOINT unset in $ENV_FILE}"
: "${BACKUP_S3_BUCKET:?BACKUP_S3_BUCKET unset in $ENV_FILE}"
: "${BACKUP_S3_REGION:?BACKUP_S3_REGION unset in $ENV_FILE}"
: "${BACKUP_S3_ACCESS_KEY:?BACKUP_S3_ACCESS_KEY unset in $ENV_FILE}"
: "${BACKUP_S3_SECRET_KEY:?BACKUP_S3_SECRET_KEY unset in $ENV_FILE}"

# ⚠⚠ A missing file is a failure, never an empty backup: a server started without DATABASE_URL
# runs in memory and writes nothing here, and that must page someone rather than back up nothing.
[ -s "$DB" ] || { echo "  FAILED: $DB does not exist or is empty: is the mail server on its data volume?"; exit 1; }
[ -f "$DB" ] || { echo "  FAILED: $DB is not a plain file"; exit 1; }

rm -rf "$RUN_DIR"
mkdir -p "$RUN_DIR"
chmod 700 "$RUN_DIR"
STAMP=$(date -u +%Y%m%dT%H%M%SZ)
OUT="$RUN_DIR/mail-registry-$STAMP.db"

# ⚠ As the server's own uid (10001, servers/mail-server/Dockerfile) when run as root: opening the live
# file can create its -wal and -shm, and root-owned ones would lock the server out of its database if
# it started during the copy.
# ⚠⚠ And because the file is the container's to write, its schema included: never the `sqlite3` command on it or on the
# copy (a view can have it run a shell command), never with this script's keys in the environment, and $RUN_DIR is taken
# back before root reads from it. The relay's script explains the three.
AS_SERVER=()
if [ "$(id -u)" = 0 ]; then
  chown 10001:10001 "$RUN_DIR"
  AS_SERVER=(setpriv --reuid=10001 --regid=10001 --clear-groups)
fi
# A python program on stdin, with the given arguments.
as_server() { ${AS_SERVER[@]+"${AS_SERVER[@]}"} env -i PATH="$PATH" timeout -k 10 "$READ_LIMIT" python3 -I - "$@"; }

for attempt in 1 2 3; do
  if as_server "$DB" "$OUT" "$QUEUE_TABLES" <<'PY'
import sqlite3, sys
live_path, out_path, queues = sys.argv[1], sys.argv[2], set(sys.argv[3].split())
live = sqlite3.connect(live_path, isolation_level=None, timeout=30)
out = sqlite3.connect(out_path, isolation_level=None)
live.execute("BEGIN")  # one snapshot for every read below
objects = live.execute(
    "SELECT type, name, sql FROM sqlite_master WHERE sql IS NOT NULL AND name NOT LIKE 'sqlite_%' "
    "ORDER BY CASE type WHEN 'table' THEN 0 ELSE 1 END, name").fetchall()
out.execute("BEGIN")
for kind, name, sql in objects:
    out.execute(sql)
for kind, name, sql in objects:
    if kind != "table" or name in queues:
        continue
    cols = len(live.execute('SELECT * FROM "%s" LIMIT 0' % name).description)
    out.executemany('INSERT INTO "%s" VALUES (%s)' % (name, ",".join("?" * cols)),
                    live.execute('SELECT * FROM "%s"' % name))
if live.execute("SELECT COUNT(*) FROM sqlite_master WHERE name = 'sqlite_sequence'").fetchone()[0]:
    out.execute("DELETE FROM sqlite_sequence")
    out.executemany("INSERT INTO sqlite_sequence(name, seq) VALUES (?, ?)", live.execute("SELECT name, seq FROM sqlite_sequence"))
out.execute("COMMIT")
live.execute("COMMIT")
live.close()
out.execute("VACUUM")
out.close()
PY
  then break; fi
  echo "  the copy failed (attempt $attempt), retrying in 30s"
  rm -f "$OUT"
  [ "$attempt" = 3 ] && { echo "  FAILED: could not copy the registry after 3 attempts"; exit 1; }
  sleep 30
done

# The checks, then three lines: the schema version, the registry's row count, and "table=rows" for every table kept,
# sorted: the restore test's reference.
REPORT=$(as_server "$OUT" "$QUEUE_TABLES" "$REGISTRY_TABLE" <<'PY'
import sqlite3, sys
path, queues, registry = sys.argv[1], sys.argv[2].split(), sys.argv[3]
def refuse(why):
    sys.exit(f"  FAILED: {why}")
try:
    db = sqlite3.connect(path)
    if db.execute("PRAGMA integrity_check").fetchone()[0] != "ok":
        refuse("the registry copy fails integrity_check")
    names = sorted(r[0] for r in db.execute("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'"))
    if "schema_version" not in names:
        refuse("no schema_version table: not a mail server database")
    schema = db.execute("SELECT COALESCE(MAX(version), 0) FROM schema_version").fetchone()[0]
    if not isinstance(schema, int) or schema < 1:
        refuse(f"schema_version reads {schema!r}: not a mail server database")
    if registry not in names:
        refuse(f"no {registry} table (schema version {schema})")
    counts = {n: db.execute('SELECT COUNT(*) FROM "%s"' % n).fetchone()[0] for n in names}
except sqlite3.Error as e:
    refuse(f"the registry copy does not read ({e})")
for q in queues:
    if counts.get(q, 0):
        refuse(f"{q} is not empty in the copy")
print(schema)
print(counts[registry])
print(",".join("%s=%d" % (n, counts[n]) for n in names))
PY
)
{ read -r SCHEMA; read -r REGISTRY_ROWS; read -r TABLES; } <<<"$REPORT"
chown "$(id -u):$(id -g)" "$RUN_DIR"
{ [ -f "$OUT" ] && [ ! -L "$OUT" ]; } || { echo "  FAILED: $OUT is not a plain file"; exit 1; }

gzip -6 "$OUT"
GZ="$OUT.gz"
KEY="mail-registry/$(date -u +%Y)/mail-registry-$STAMP.db.gz"

# ⚠⚠ A floor on the REGISTRY's row count, relative to the previous upload: a backup
# with far fewer rows than the last one means the server is pointed at the wrong file, and restoring
# it would let anyone claim the missing addresses. Exempt once after a deliberate reset
# (date -u +%s > $RESET_EPOCH_FILE), as on the relay and commerce.
python3 -I - "$GZ" "$KEY" "$TABLES" "$SCHEMA" "$REGISTRY_ROWS" "$RESET_EPOCH_FILE" <<'PY'
import os, sys, boto3
from botocore.config import Config
src, key, tables, schema, rows, epoch_file = sys.argv[1:7]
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
prev = None
try:
    for page in s3.get_paginator("list_objects_v2").paginate(Bucket=bucket, Prefix="mail-registry/"):
        for o in page.get("Contents", []):
            if prev is None or o["LastModified"] > prev["LastModified"]:
                prev = o
except Exception as e:  # noqa: BLE001
    raise SystemExit(f"FAILED: cannot list {bucket}/mail-registry/ ({e}). The floor needs s3:ListBucket.")
if prev is not None:
    prev_rows = int(s3.head_object(Bucket=bucket, Key=prev["Key"])["Metadata"].get("registry-rows", "0"))
    fraction = float(env.get("BACKUP_MIN_FRACTION", "0.5"))
    try:
        epoch = float(open(epoch_file).read().strip())
    except (OSError, ValueError):
        epoch = None
    if epoch is not None and epoch > prev["LastModified"].timestamp():
        print(f"  first backup after the reset at {int(epoch)}: the floor does not apply")
    elif int(rows) < prev_rows * fraction:
        raise SystemExit(f"FAILED: {rows} registry rows is under {fraction:.0%} of the previous backup's "
                         f"{prev_rows} and no reset is recorded since: refusing a suspect backup. If the shrink "
                         f"is real: `date -u +%s > {epoch_file}` and run tenshu-mail-backup.service once.")
s3.upload_file(src, bucket, key, ExtraArgs={"Metadata": {"tables": tables, "schema-version": schema, "registry-rows": rows}})
head = s3.head_object(Bucket=bucket, Key=key)
want = os.path.getsize(src)
if head["ContentLength"] != want:
    raise SystemExit(f"FAILED: uploaded {want} bytes but the object is {head['ContentLength']}")
if head["Metadata"].get("tables") != tables:
    raise SystemExit("FAILED: the object's table counts did not survive the upload")
print(f"  uploaded {key} ({want} bytes)")
PY

echo "  OK  schema $SCHEMA, tables $TABLES, key=$KEY"
echo "=== $(date -u +%Y-%m-%dT%H:%M:%SZ) done ==="
