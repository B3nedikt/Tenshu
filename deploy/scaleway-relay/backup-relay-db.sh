#!/usr/bin/env bash
#
# Nightly snapshot of the relay's SQLite database to object storage.
#
# ⚠⚠ `VACUUM INTO` and not `cp`. A `cp` of a live WAL database can capture the main file and the WAL
# from different instants — a torn snapshot that opens cleanly and is missing rows, which is the same
# class of failure as copying `relay.db` without its `-wal` (that one yields a valid, EMPTY database
# with no error anywhere; see docs/how-to/move-the-relay-to-another-provider.md). `VACUUM INTO` is one
# of SQLite's two documented online-safe routes and needs no downtime: it writes a fully checkpointed,
# self-contained file with no WAL beside it, so a restore is a single file drop.
#
# ⚠ Runs against the LIVE relay. It takes no write lock for the duration — but see the note on
# SQLITE_BUSY below; this is why it retries rather than failing the night.
#
# ⚠ Two copies: BACKUP_S3_* (same region as the box) and, when BACKUP_DR_S3_BUCKET is set, the same file
# again to the second region (nl-ams, Object-Locked). The second upload runs only after the first is
# verified; if it fails the run exits 2 (unit failed) with the first copy untouched. Credentials are the
# job's own least-privilege key (deploy/scaleway-backup-access): it can write, it cannot delete.
set -euo pipefail

ENV_FILE=${ENV_FILE:-/opt/tenshu/deploy.env}
DB=${DB:-/mnt/relay_data/relay.db}
# ⚠⚠ Never on the data volume: the relay's container writes there. This script runs as root on the host, so
# whoever took over the container could put a symlink in its way and have it write or delete anywhere on the box.
# ⚠ The root disk is small and holds every docker image layer, so the free space is checked before the
# snapshot: a backup that fills it takes the service down, one that fails says so (box-health.md).
WORK=${WORK:-/var/lib/tenshu-relay-backup}
# Kept free on that disk beyond the snapshot and its gzip.
MIN_FREE_MIB=${MIN_FREE_MIB:-1024}
# The container can put a view in the file that never ends, so reading it has a limit.
READ_LIMIT=${READ_LIMIT:-1h}
LOG=${LOG:-/var/log/tenshu-relay-backup.log}

exec >>"$LOG" 2>&1

# Dead man's switch (docs/how-to/box-health.md): a finished run pings BACKUP_PING_URL, a failed one
# BACKUP_PING_URL/fail. ⚠ The alert that matters is the one raised when NO ping arrives — a full disk
# that stops this script before it can say anything is exactly how the commerce backups failed
# silently for 23 days in October 2026. Optional, so a box without the file still backs up.
HC_ENV=${HC_ENV:-/opt/tenshu/healthchecks.env}
# shellcheck disable=SC1090
[ -f "$HC_ENV" ] && . "$HC_ENV"
ping_health() {
  [ -n "${BACKUP_PING_URL:-}" ] || return 0
  curl -fsS -m 10 --retry 3 -o /dev/null "${BACKUP_PING_URL}$1" || echo "  (health ping failed)"
}
# The work dir is emptied on every run, not just on success: a snapshot left behind by a failed
# upload is disk space that nothing else will ever reclaim. Set before the env file is
# read, so a missing or incomplete deploy.env reports /fail too.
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

# Upload one file to one target and read its size back. `primary` is BACKUP_S3_*; `dr` is BACKUP_DR_S3_*
# (the second region), on the same key unless BACKUP_DR_S3_ACCESS_KEY overrides it.
#
# ⚠⚠ The plausibility floor is RELATIVE, not absolute, and it runs on the PRIMARY upload only. It used to
# be "under 1 MB ⇒ refuse", which caught a truncated snapshot but also refused every snapshot of a freshly
# reset relay — an empty relay.db is ~272 KiB (3.6 KiB gzipped), so a reset meant weeks of no backups and
# nightly /fail pings. Now: refuse a snapshot under BACKUP_MIN_FRACTION (default 0.5) of the previous
# primary upload — unless /opt/tenshu/reset-epoch (written by deploy/reset-test-data.sh) is newer than that
# upload, i.e. this is the first snapshot after a deliberate reset. integrity_check and the ledger check
# below still apply (they run before upload() is called). A refused primary exits before the second region is tried, so the floor guards both.
# ⚠ The floor LISTS the primary bucket: the backup key needs s3:ListBucket there
# (deploy/scaleway-backup-access grants it on the primary bucket only — the second region is never listed).
RESET_EPOCH_FILE=${RESET_EPOCH_FILE:-/opt/tenshu/reset-epoch}
upload() {
python3 -I - "$1" "$2" "$3" "relay-db/" "$RESET_EPOCH_FILE" "tenshu-relay-backup.service" <<'PY'
import base64, hashlib, os, sys, boto3
from botocore.config import Config
src, key, target, prefix, epoch_file, unit = sys.argv[1:7]
p = "BACKUP_S3_" if target == "primary" else "BACKUP_DR_S3_"
env = os.environ
s3 = boto3.client(
    "s3",
    endpoint_url=env[p + "ENDPOINT"],
    region_name=env[p + "REGION"],
    aws_access_key_id=env.get(p + "ACCESS_KEY") or env["BACKUP_S3_ACCESS_KEY"],
    aws_secret_access_key=env.get(p + "SECRET_KEY") or env["BACKUP_S3_SECRET_KEY"],
    config=Config(signature_version="s3v4"),
)
bucket = env[p + "BUCKET"]
if target == "primary":
    size = os.path.getsize(src)
    prev = None
    try:
        for page in s3.get_paginator("list_objects_v2").paginate(Bucket=bucket, Prefix=prefix):
            for o in page.get("Contents", []):
                if prev is None or o["LastModified"] > prev["LastModified"]:
                    prev = o
    except Exception as e:  # noqa: BLE001 — any listing failure is the same answer
        raise SystemExit(f"FAILED: cannot list {bucket}/{prefix} to find the previous upload ({e}). "
                         "The size floor needs s3:ListBucket on the backup key.")
    if prev is not None:
        fraction = float(env.get("BACKUP_MIN_FRACTION", "0.5"))
        try:
            epoch = float(open(epoch_file).read().strip())
        except (OSError, ValueError):
            epoch = None
        after_reset = epoch is not None and epoch > prev["LastModified"].timestamp()
        if after_reset:
            print(f"  first snapshot after the reset at {int(epoch)} — the size floor does not apply")
        elif size < prev["Size"] * fraction:
            raise SystemExit(f"FAILED: {size} bytes is under {fraction:.0%} of the previous upload "
                             f"({prev['Key']}, {prev['Size']} bytes) and no reset is recorded since — "
                             "refusing a suspect backup. If the shrink is real: `date -u +%s > "
                             f"{epoch_file}` and `systemctl start {unit}` (one run), or set "
                             "BACKUP_MIN_FRACTION in /opt/tenshu/deploy.env (standing).")
    s3.upload_file(src, bucket, key)
else:
    # ⚠ One PUT carrying Content-MD5. The second-region bucket is Object-Locked, and S3 requires an
    # integrity header on uploads to a locked bucket; the box's boto3 (jammy's 1.20) adds none by
    # itself. The MD5 is computed streaming and the body is a file handle, so nothing is read whole.
    # (A single PUT tops out at 5 GB — far above a gzipped snapshot.)
    md5 = hashlib.md5()
    with open(src, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            md5.update(chunk)
    with open(src, "rb") as f:
        s3.put_object(Bucket=bucket, Key=key, Body=f,
                      ContentMD5=base64.b64encode(md5.digest()).decode(),
                      StorageClass=env.get("BACKUP_DR_S3_STORAGE_CLASS") or "ONEZONE_IA")
# Read the object's size back rather than trusting a silent PUT. The relay's own content plane was
# migrated on the strength of exactly this check (index byte_len vs what S3 returns).
got = s3.head_object(Bucket=bucket, Key=key)["ContentLength"]
want = os.path.getsize(src)
if got != want:
    raise SystemExit(f"FAILED: uploaded {want} bytes to {target} but the object is {got}")
print(f"  uploaded {key} to {target} {bucket} ({got} bytes)")
PY
}

STAMP=$(date -u +%Y%m%dT%H%M%SZ)
SNAP="$RUN_DIR/relay-$STAMP.db"
rm -rf "$RUN_DIR"
install -d -m 700 "$RUN_DIR"
# ⚠⚠ The database is the container's to write, its schema included, so whoever took the container over decides what
# opening it does. Three rules follow, and each closes a way to root on this box:
# - Never the `sqlite3` command: its `edit()` runs a shell command, and a view or a CHECK in the file can call it.
#   Python's module has no such function.
# - Never as root: a crafted journal beside the file makes whoever opens it for writing delete any path it names. So: a
#   uid that owns nothing else here, the live file read-only, and an empty environment instead of this one with its keys.
# - $RUN_DIR is taken back before root reads from it: a link put there in time would be followed.
AS_READER=()
if [ "$(id -u)" = 0 ]; then
  chown 10001:10001 "$RUN_DIR"
  AS_READER=(setpriv --reuid=10001 --regid=10001 --clear-groups)
fi
# A pipe put in its place would hold whoever opens it.
[ -f "$DB" ] || { echo "  FAILED: $DB is not a plain file"; exit 1; }
DB_MIB=$(( $(stat -c %s "$DB") / 1048576 ))
FREE_MIB=$(df -Pm "$RUN_DIR" | awk 'NR==2 {print $4}')
NEED_MIB=$(( DB_MIB * 2 + MIN_FREE_MIB ))
if [ "$FREE_MIB" -lt "$NEED_MIB" ]; then
  echo "  FAILED: $WORK has ${FREE_MIB} MiB free and the snapshot needs ${NEED_MIB}: free the disk (docker image prune -a), or set WORK to a directory no container can write to"
  exit 1
fi

# ⚠ Retry on SQLITE_BUSY. VACUUM INTO reads the whole database; a concurrent writer can still make it
# fail, and losing a night's backup to one transient lock is not acceptable when the retry is free.
#
# The checks: integrity_check, the migration ledger matches the live one, and the identity table reads. A torn or
# foreign file fails here rather than on the day it is restored. Exit 1 is worth another try, 2 is not.
REPORT=""
for attempt in 1 2 3; do
  code=0
  REPORT=$(${AS_READER[@]+"${AS_READER[@]}"} env -i PATH="$PATH" timeout -k 10 "$READ_LIMIT" python3 -I - "$DB" "$SNAP" <<'PY'
import sqlite3, sys, time, urllib.parse
live_path, snap_path = sys.argv[1], sys.argv[2]

def refuse(why):
    print(f"  FAILED: {why}, refusing to upload", file=sys.stderr)
    sys.exit(2)

def schema_of(db):
    return db.execute("SELECT COALESCE(MAX(version), 0) FROM schema_version").fetchone()[0]

try:
    live = sqlite3.connect("file:" + urllib.parse.quote(live_path) + "?mode=ro", uri=True, isolation_level=None, timeout=10)
    live.execute("VACUUM INTO ?", (snap_path,))
    live_schema = schema_of(live)
    live.close()
except sqlite3.Error as e:
    print(f"  VACUUM INTO: {e}", file=sys.stderr)
    sys.exit(1)
try:
    snap = sqlite3.connect(snap_path, isolation_level=None)
    # ⚠⚠ Marks the COPY, never the live file: a relay that starts on a database with this table knows it was restored, and
    # frees no content, because the references made after this moment are missing from it.
    snap.execute("CREATE TABLE IF NOT EXISTS snapshot_mark (taken_at_ms INTEGER NOT NULL)")
    snap.execute("INSERT INTO snapshot_mark(taken_at_ms) VALUES (?)", (int(time.time() * 1000),))
    if snap.execute("PRAGMA integrity_check").fetchone()[0] != "ok":
        refuse("the snapshot fails integrity_check")
    schema = schema_of(snap)
    if not isinstance(schema, int) or schema < 1 or schema != live_schema:
        refuse(f"the snapshot's schema_version {schema!r} does not match the live database's {live_schema!r}")
    snap.execute("SELECT COUNT(*) FROM realm").fetchone()
    print(int(snap.execute("SELECT COUNT(*) FROM sync_block").fetchone()[0]))
    snap.close()
except sqlite3.Error as e:
    refuse(f"the snapshot does not read ({e})")
PY
  ) || code=$?
  [ "$code" = 0 ] && break
  [ "$code" = 2 ] && exit 1
  # 124, or 137 when it had to be killed.
  case "$code" in 124|137) echo "  FAILED: reading $DB took longer than $READ_LIMIT"; exit 1 ;; esac
  echo "  the snapshot failed (attempt $attempt), retrying in 30s"
  rm -f "$SNAP"
  [ "$attempt" = 3 ] && { echo "  FAILED: could not snapshot after 3 attempts (is $DB readable by uid 10001, its directory included, with its -wal and -shm beside it?)"; exit 1; }
  sleep 30
done
chown "$(id -u):$(id -g)" "$RUN_DIR"
{ [ -f "$SNAP" ] && [ ! -L "$SNAP" ]; } || { echo "  FAILED: $SNAP is not a plain file"; exit 1; }
SNAP_BYTES=$(stat -c %s "$SNAP")
BLOCKS=$REPORT

gzip -6 "$SNAP"
GZ="$SNAP.gz"
GZ_BYTES=$(stat -c %s "$GZ")
KEY="relay-db/$(date -u +%Y)/relay-$STAMP.db.gz"

upload "$GZ" "$KEY" primary

# ⚠⚠ The second region (nl-ams), AFTER the primary is in place and verified. A failure here must be
# loud — the run exits 2 and systemd marks the unit failed — but it cannot touch the first copy: this
# step only reads the local file, and nothing in this script deletes from either bucket.
DR_FAILED=0
if [ -n "${BACKUP_DR_S3_BUCKET:-}" ]; then
  if [ -z "${BACKUP_DR_S3_ENDPOINT:-}" ] || [ -z "${BACKUP_DR_S3_REGION:-}" ]; then
    echo "  FAILED: DR: BACKUP_DR_S3_BUCKET is set but BACKUP_DR_S3_ENDPOINT/REGION are not"
    DR_FAILED=1
  elif upload "$GZ" "$KEY" dr; then
    echo "  DR: OK  ${BACKUP_DR_S3_BUCKET} ($BACKUP_DR_S3_REGION)"
  else
    echo "  FAILED: DR: second-region upload to ${BACKUP_DR_S3_BUCKET} failed — the primary copy ${KEY} is in place and untouched"
    DR_FAILED=1
  fi
else
  # Not a failure while the second region is being rolled out; the how-to's monitoring greps for it.
  echo "  ⚠ DR: BACKUP_DR_S3_BUCKET unset — no second-region copy tonight"
fi

echo "  OK  snapshot ${SNAP_BYTES}b -> ${GZ_BYTES}b gz, sync_block=${BLOCKS}, key=${KEY}"
if [ "$DR_FAILED" = 1 ]; then
  echo "=== $(date -u +%Y-%m-%dT%H:%M:%SZ) done — PRIMARY OK, SECOND REGION FAILED (exit 2) ==="
  exit 2
fi
echo "=== $(date -u +%Y-%m-%dT%H:%M:%SZ) done ==="
