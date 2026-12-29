# Backing up (and restoring) the commerce database

⚠⚠ **Surveyed 2026-09-14: commerce had no backups of any kind** — no cron, no systemd timer, no dumps
on disk — for the service holding account, session, entitlement and billing rows. The relay got
nightly snapshots the same week. This closes that.

It is small (8 071 kB, 12 tables), so there was never a capacity reason to skip it.

⚠ **Prepared, not applied (2026-10-23):** a second copy in nl-ams, a least-privilege key for this box,
and bucket policies. The relay how-to's [*What lives where*](back-up-the-relay-database.md#what-lives-where)
table covers both boxes, and its [*Applying the backup hardening*](back-up-the-relay-database.md#applying-the-backup-hardening)
runbook is the one place the rollout is written down — steps 1–4 and 8–9, 11 and 13 touch commerce.

---

## What it does

`deploy/commerce-backup/backup-commerce-db.sh`, run by a systemd timer at **03:42 UTC** (offset from
the relay's 03:17 so the two do not contend for upload bandwidth).

The folder is provider-neutral on purpose: the script names no cloud, and the bucket and endpoint come
from `/opt/tenshu/deploy.env` (OVH `s3.gra.io.cloud.ovh.net` since the 2026-11-12 move). It lived in
`deploy/scaleway-commerce/` until 2026-11-24, which is the path a pinned-SHA `git show` still needs.

⚠⚠ **Never `pg_restore --list … | grep -q` under `pipefail`.** `grep -q` exits on its first match,
`pg_restore` dies of SIGPIPE (141), and the pipeline reports a table that is present as missing. That
race failed a good dump on 2026-11-24 (*"no TABLE DATA for schema_version"*, live database fine); the
script now reads the listing once into a variable.

⚠ `pg_dump` runs **inside** the database container. Postgres is an internal-only Compose service and
the host has no postgres client packages, so a bare `pg_dump` on the host has neither a reachable
server nor the binary.

⚠ `-Fc` (custom format) is compressed and restorable selectively with `pg_restore`. It is also
self-describing, which is what lets the script validate the archive before uploading: it runs
`pg_restore --list` and requires at least one `TABLE DATA` entry, so a truncated or corrupt dump fails
on the night it is taken rather than on the day it is needed. It also requires `TABLE DATA` for
`schema_version` and `account`, a readable live `schema_version`, and a dump that is not suspiciously
small (below), and it reads the uploaded object's size back rather than trusting a silent `PUT`.

⚠⚠ **The size floor is RELATIVE, and it can refuse a legitimate shrink.** The script refuses a
dump under **50 %** of the previous upload (`BACKUP_MIN_FRACTION`), unless `/opt/tenshu/reset-epoch`
is newer than that upload. The reset wipe writes that file, so the first dump after a reset goes
through. An absolute floor would have refused every post-reset night (an empty commerce dump is ~16 kB, 3 kB gzipped). When the
shrink is real — a big deletion, a purge — the run fails with `/fail` and says so. There are two ways
out, both on the box:

- **One run:** `date -u +%s > /opt/tenshu/reset-epoch`, then `systemctl start tenshu-commerce-backup.service`. The next
  upload after it is exempt, then the floor applies again against the new, smaller size.
- **Standing:** set `BACKUP_MIN_FRACTION=0.2` (or `0` to disable) in `/opt/tenshu/deploy.env`. The
  script sources it.

⚠ **The floor needs `s3:ListBucket` on the backup bucket** (it lists `commerce-db/` to find the previous
upload), not just `PutObject`/`HeadObject`. Until the backup hardening is applied the backup key is the
project-wide Scaleway API key (see `deploy/scaleway-commerce-backups/outputs.tf`); no bucket policy narrows
it, so it can list. The scoped `commerce-backup` key keeps `ListBucket` on the **fr-par** bucket for this
(`deploy/scaleway-backup-access`); keep it there, or every night fails with *"cannot list"*. nl-ams is never
listed.

**Where it goes** — two buckets, the second only when `BACKUP_DR_S3_BUCKET` is set:

| bucket | region | class | what can the commerce key do there |
|---|---|---|---|
| `tenshu-commerce-db-backups` | fr-par | Standard (Multi-AZ) | write and read back; ⚠ cannot delete, **can** overwrite |
| `tenshu-commerce-db-backups-ams` | nl-ams | One Zone | write and read back; versioned + Object Lock 30 d, so neither a delete nor an overwrite destroys a dump |

The second upload runs only after the first is in place and size-verified, as one `PUT` with
`Content-MD5` (the locked bucket requires an integrity header). ⚠⚠ If it fails the log says
`FAILED: DR: …`, the run exits **2** (unit failed), and the fr-par dump is untouched — the step only
reads the local file. Both buckets expire after 30 days through `set-lifecycle.py` (the provider cannot
express it; on the versioned bucket it also expires noncurrent versions a day later).

⚠⚠ **A nightly dump is a backup, not a cutover.** `pg_dump` takes a consistent MVCC snapshot, so it is
internally consistent without stopping anything — but consistent *as of its start*. Migrating commerce
needs the source quiesced first, or writes accepted after the dump exist only on the old database:
[`move-commerce-to-scaleway.md`](move-commerce-to-scaleway.md).

## Restore

⚠ Postgres is **16.14**. A restore target must be **≥ 16** — a 15 refuses the archive.

```bash
setopt interactivecomments 2>/dev/null || true   # zsh reads a pasted comment as a command without it
gunzip commerce-20260914T034200Z.dump.gz
BOX=root@<box>; DUMP=commerce-20260914T034200Z.dump

# ⚠ stop commerce first: what it writes while the database is being replaced is lost
# ⚠⚠ The ONLY correct invocation. One that names only the compose file of the repository, without the override, renders
#    cleanly with an EMPTY seed and no db service, and starts commerce without a seed.
# ⚠ The compose files are read off the running container: their path differs between the boxes.
DC='export COMPOSE_PATH_SEPARATOR=, COMPOSE_FILE="$(docker inspect -f "{{index .Config.Labels \"com.docker.compose.project.config_files\"}}" commerce-service-commerce-1)"; docker compose -p commerce-service --env-file /opt/tenshu/deploy.env'
PSQL='docker exec -i commerce-service-db-1 psql -U commerce -v ON_ERROR_STOP=1'
# ⚠⚠ The dump goes into a NEW, empty database, and the old one stays beside it under another name. `pg_restore --clean`
#    over the old one drops only what the dump knows: a table that a newer version added stays, and commerce does not
#    start, because it creates that table again. It also destroys the only record of everything since the dump.
# ⚠ pipe INTO the container: the host has no pg_restore. Each step runs only if the one before worked.
STOPPED='[ -z "$(docker ps -q --filter name=^commerce-service-commerce-1$ --filter status=running)" ]'
restored=
ssh -n $BOX "$DC stop commerce" &&
  ssh -n $BOX "$STOPPED" &&
  ssh -n $BOX "$PSQL -d postgres -c 'ALTER DATABASE commerce RENAME TO commerce_before_restore' -c 'CREATE DATABASE commerce'" &&
  ssh $BOX 'docker exec -i commerce-service-db-1 pg_restore -U commerce -d commerce --exit-on-error' < $DUMP &&
  restored=1
```

The volume needs room for both databases.

**To go back, or to begin again after an attempt that failed half-way**, as long as commerce has not started on the restored
database. Here `commerce_before_restore` is **the live database of a few minutes ago**, and the only record of everything
since the dump:

```bash
restored= numbered= accounts=
ssh -n $BOX "$STOPPED" &&
  ssh -n $BOX "$PSQL -d commerce_before_restore -c 'SELECT count(*) AS accounts_of_the_live_database FROM account'" &&
  ssh -n $BOX "$PSQL -d postgres -c 'DROP DATABASE IF EXISTS commerce' -c 'ALTER DATABASE commerce_before_restore RENAME TO commerce'"
```

Commerce is still stopped. To begin again, run the restore block. To stay on the old database: `ssh -n $BOX "$DC start commerce"`,
which starts the container as it was.

⚠⚠ Not once commerce has started on the restored one: it has booked payments and given document numbers that are in no other
place. Rename it then (`ALTER DATABASE commerce RENAME TO commerce_restored`) instead of dropping it, rename the old one
back, and run the numbers step with `commerce_restored` in the place of `commerce_before_restore` and `restored=1` set
before it. Then start the container as above.

⚠⚠ *"database commerce_before_restore already exists"* at the first attempt, when none came before it today: that is the copy
of an **earlier** restore. Nothing has been changed yet. Look at it, rename it, and begin again. **Do not run the block
above**: it would put that old copy in the place of the live database.

**Before commerce starts**, no document number may be given twice. The dump sets the two counters back to its own moment:

```bash
# 1000 is for an old database that cannot be read, or that is behind the dump and so was not the live one.
# ⚠ Either way there can be a gap in the numbers: note the restore, its date and the first number after it with the
# accounts. Expect two numbers, neither below the last one ever given.
numbered=
{ { [ "$restored" = 1 ] && ssh -n $BOX "$STOPPED"; } || { echo 'STOP: not restored, or commerce is running' >&2; false; }; } && ssh $BOX 'bash -s' <<'SH' && numbered=1
set -eu
q() { docker exec -i commerce-service-db-1 psql -U commerce -tAq -v ON_ERROR_STOP=1 -d "$1" -c "$2" </dev/null; }
plus=0
for s in invoice_number_seq credit_note_number_seq; do
  now=$(q commerce "SELECT last_value FROM $s")
  was=$(q commerce_before_restore "SELECT last_value FROM $s") && [ "$was" -ge "$now" ] || plus=1000
done
[ "$plus" = 0 ] || echo "the old database is unreadable or behind the dump: 1000 numbers are left out"
for s in invoice_number_seq credit_note_number_seq; do
  now=$(($(q commerce "SELECT last_value FROM $s") + plus))
  was=$(q commerce_before_restore "SELECT last_value FROM $s") || was=$now
  new=$(q commerce "SELECT setval('$s', GREATEST($now, $was))")
  echo "$s: $new"
done
SH
```

**Then bring the accounts up to today.** ⚠⚠ Every payment names its account by an id. Whoever signed up since the dump has
none in the restored database, and gets another one by signing up again: the payment is then refused, for Stripe and for
Google Play alike, while both go on charging. This takes over, whole and as they were an hour ago, the accounts (with their
plan's provider and their data store), the sign-ins, the newsletter consents, and what is reserved, released and due for
shared folders. So whoever was closed or erased since the dump is closed or erased again:

```bash
accounts=
{ { [ "$restored" = 1 ] && ssh -n $BOX "$STOPPED"; } || { echo 'STOP: not restored, or commerce is running' >&2; false; }; } && ssh $BOX 'bash -s' <<'SH' && accounts=1
set -euo pipefail
p() { docker exec -i commerce-service-db-1 psql -U commerce -tAq -v ON_ERROR_STOP=1 -d "$1"; }
cols() { p commerce <<<"SELECT string_agg(column_name, ',' ORDER BY ordinal_position) FROM information_schema.columns WHERE table_schema = 'public' AND table_name = '$1'"; }
v() { p "$1" <<<"SELECT max(version) FROM schema_version"; }
[ "$(v commerce)" = "$(v commerce_before_restore)" ] || { echo "STOP: the dump has version $(v commerce) of the tables, the old database $(v commerce_before_restore)." >&2; exit 1; }
rows() { p commerce_before_restore <<<"COPY (SELECT $2 FROM $1) TO STDOUT"; echo '\.'; }
{
  a=$(cols account)
  echo "BEGIN; CREATE TEMP TABLE was (LIKE account); CREATE TEMP TABLE numbers (kind text, number bigint);"
  echo "COPY was ($a) FROM STDIN;"; rows account "$a"
  echo "COPY numbers FROM STDIN;"; rows invoice "'invoice', number"
  echo "COPY numbers FROM STDIN;"; rows credit_note "'credit note', number"
  cat <<'SQL'
-- ⚠⚠ An account that was ever verified keeps its row, and a document is never deleted. A database that lacks one the dump
-- has was not the live one, and would take people's accounts away.
DO $$ BEGIN
  IF EXISTS (SELECT 1 FROM account a WHERE (a.email_verified_at IS NOT NULL OR a.closed_at IS NOT NULL) AND NOT EXISTS (SELECT 1 FROM was w WHERE w.id = a.id))
    OR EXISTS (SELECT 'invoice', number FROM invoice UNION ALL SELECT 'credit note', number FROM credit_note EXCEPT SELECT kind, number FROM numbers)
  THEN RAISE EXCEPTION 'STOP: the old database lacks accounts or documents that the dump has. Nothing was taken over.'; END IF;
END $$;
-- Sign-ups nobody finished, and that commerce has deleted since. `acceptance` gives rows up only for this.
SELECT set_config('tenshu.expire_unverified', 'on', true);
DELETE FROM acceptance x WHERE NOT EXISTS (SELECT 1 FROM was w WHERE w.id = x.account_id);
SQL
  for t in account account_owner session marketing_consent realm_allowance realm_closure_due realm_release released_realm; do
    c=$(cols $t); echo "DELETE FROM $t; COPY $t ($c) FROM STDIN;"; rows $t "$c"
  done
  echo "DELETE FROM email_verification;"
  echo "SELECT 'accounts: ' || count(*) || ', closed: ' || count(closed_at) || ', erased: ' || count(erased_at) FROM account;"
  echo "COMMIT;"
} | p commerce
SH
```

⚠ *"STOP: the dump has version …"*: the dump is from before a change of the tables. Take a newer one. If there is none, run
the statements of the missing versions (`MIGRATIONS` in `store/CommerceDatabase.kt`, commerce would do it at its start) on
`commerce`, add each version to `schema_version`, and run the step again.

⚠⚠ **If `commerce_before_restore` cannot be read, its accounts are what was damaged, the step says that it lacks
accounts or documents, or the numbers step called it behind the dump**, leave this step out. Do *Re-applying erasures after a restore* (below) by hand, and before any event is resent, create the missing account of everybody who pays
under the id their purchase names: `account_id` in the metadata of their Stripe subscription, `obfuscatedExternalAccountId` of
a Google purchase. Then set `accounts=1`.

```sql
INSERT INTO account (id, email_normalised, created_at, status, rail) VALUES ('<that id>', '<their address, lower case>', <now in ms>, 'Active', 'Free');
```

Start:

```bash
# ⚠⚠ the start is INSIDE the check, and the check includes the steps above: pasted as separate lines, a failed step does
#    not stop the next one. The image must be the one that ran: an older one cannot read a newer database.
if [ "$restored" = 1 ] && [ "$numbered" = 1 ] && [ "$accounts" = 1 ] &&
   ssh -n $BOX "$DC config" | grep -qE '^\s+ISSUER_SEED: .{20,}' &&
   ssh -n $BOX "$DC config --services" | grep -qx db &&
   ssh -n $BOX "$DC config --images commerce" | grep -qxF "$(ssh -n $BOX 'docker inspect -f "{{.Config.Image}}" commerce-service-commerce-1')"; then
  ssh -n $BOX "$DC up -d commerce"
else
  echo 'STOP: restore, numbers or accounts not confirmed, no seed / no db service, or another image in the rendered config — commerce NOT started' >&2
fi
```

### ⚠⚠ Payments since the dump

A payment, a refund or a cancellation after the dump is missing, and Stripe and Google consider it delivered: neither
sends it again by itself. Somebody who paid is left without a plan. After the start, and **only with the accounts in
place** (above): an event that names an account we do not have is answered as done, books nothing, and is not taken a second
time (its row in `stripe_event` has to be deleted first).

- **Stripe** (plans, invoices, refunds). Send every event since the dump again, **the oldest first**: the
  Dashboard does it one by one for 15 days back (*Developers → Events*, *Resend*), `stripe events resend <evt_id> --live
  --webhook-endpoint <we_id>` for 30 days. Of the types that `StripeWebhookRouting` handles. An event that the dump
  already holds is recognised and changes nothing. ⚠ The booking carries the day of the resend, not of the payment.
- **Google Play.** A plan bought since comes back by itself: the app hands its purchase over again when it is opened,
  and Google's next message about it (a renewal at the latest) books it too.
- **Redeemed codes** are open again, and the plan they gave is gone.
- **Accepted terms** since the dump are only in `commerce_before_restore`: export `acceptance` and keep it.
- **Documents numbered since the dump** are there only, too: export `invoice` and `credit_note` of
  `commerce_before_restore` and keep them with the accounts. A resent payment is booked under a new number, so mark the
  old one as replaced.

When the restored database is known to be good and nothing is needed from the old one any more, drop
`commerce_before_restore`: it holds what erasures have deleted since.

**From nl-ams** (fr-par down, or its dumps gone or suspect): the same keys, `commerce-db/<year>/commerce-<stamp>.dump.gz`,
in `tenshu-commerce-db-backups-ams` at `https://s3.nl-ams.scw.cloud`. Fetch with the **admin** key (the box
key cannot list); the relay how-to's [*Restoring from the second region*](back-up-the-relay-database.md#restoring-from-the-second-region-nl-ams)
has the snippet — change the bucket and the prefix. ⚠ The bucket is versioned: if the newest dump looks
wrong (size far off its neighbours), `list_object_versions` shows earlier versions of the same key, which
an overwrite cannot remove for 30 days. Then restore exactly as above.

Then verify against the counts you expect — `account`, `session`, `acceptance`, `redemption_code`:

```bash
ssh root@<box> 'docker exec commerce-service-db-1 psql -U commerce -d commerce \
  -c "select relname, n_live_tup from pg_stat_user_tables order by n_live_tup desc"'
```

⚠⚠ **And check the issuer.** A restore that silently changed `ISSUER_SEED` — because the box was
rebuilt from tfvars rather than restored — produces a different issuer public key, and the relay then
rejects every entitlement with `402 entitlement_required`. That failure looks like the relay refusing
writes, not like a commerce problem:

```bash
ssh root@<box> 'docker logs commerce-service-commerce-1 2>&1 | grep "issuer public key"'
# sha256 of that value must equal the sha256 of the relay's ENTITLEMENT_ISSUER_PUBKEY
```

### ⚠⚠ Re-applying erasures after a restore

A dump older than an account deletion brings the person back: their email, sessions and the account
row as it was before `eraseAccount`, or an open account where it had been closed. **Before commerce
serves traffic**, every account erased or closed after the dump's timestamp must be erased or closed
again. Otherwise we hold an address we told the person we deleted, and because an older dump also
forgets the closure, the relay sweep stops posting that owner.

- **Where the list comes from.** If the database you are replacing is still readable, the accounts step of the restore has
  done all of this already. Otherwise the only source is the erasure request log
  ([`policy/erasure-request-runbook.md`](../policy/erasure-request-runbook.md) §1), which covers email
  requests only. ⚠ **Self-service deletions made after the dump and lost with the live database
  are not recorded anywhere else**: the app logs name accounts by id prefix and roll over within days.
- **Closures** can be re-applied with `/admin/accounts/close` (by email, so only while the restored
  row still carries the address). ⚠ It stamps `closed_at` = now, which restarts the relay's 30-day
  grace; to keep the original date, set `closed_at` from the saved list by SQL. ⚠ The console is
  probably off in production ([`tech-debt.md`](../tech-debt.md) *Commerce's compose drops ~18 env vars*).
- **Erasures** have **no operator tool**. `eraseAccount` is reachable only through the user's
  deletion code. Until one exists, re-erasing is the SQL inside `PostgresCommerceStore.eraseAccount`,
  run by hand in one transaction per account (it keeps an earlier `closed_at` via `COALESCE`).
- Then follow the relay side ([`back-up-the-relay-database.md`](back-up-the-relay-database.md)
  *Re-applying erasures after a restore*): once closures are back, the closure sweep re-erases relay
  owners on its own.

Gap and sizing: [`tech-debt.md`](../tech-debt.md) *A database restore does not re-apply erasures*.

## Installing it on a box

⚠⚠ **First, the five `BACKUP_S3_*` lines in the box's `/opt/tenshu/deploy.env`.** Neither
`deploy/scaleway-commerce`'s cloud-init nor anything else writes them, and without them the script
exits at its required-variable checks having dumped nothing.

- **Moving boxes:** carry them across box to box, so the key is never printed:
  ```bash
  ssh root@<old> "grep '^BACKUP_S3_' /opt/tenshu/deploy.env" \
    | ssh root@<box> 'grep -q "^BACKUP_S3_" /opt/tenshu/deploy.env || cat >> /opt/tenshu/deploy.env'
  ```
  ⚠⚠ And **disable the old box's timer** at the cutover (`systemctl disable --now
  tenshu-commerce-backup.timer`): both boxes upload to the same prefix under the same key pattern, so
  a stale database's nightly dump would sit beside, and look as new as, the live one.
- **First install:** append `terraform output -raw backup_settings_for_deploy_env` from
  [`deploy/scaleway-commerce-backups`](../../deploy/scaleway-commerce-backups) (endpoints, buckets,
  regions — `BACKUP_S3_*` and `BACKUP_DR_S3_*`, no secrets), then the two key lines from
  `terraform output -raw commerce_box_env` in [`deploy/scaleway-backup-access`](../../deploy/scaleway-backup-access),
  **piped over ssh, never written to a file in the checkout** (runbook step 8 has the line). Then run
  `python3 set-lifecycle.py` in `deploy/scaleway-commerce-backups` to apply the 30-day expiry to both
  buckets (Terraform cannot express it; see that module's `main.tf`).

```bash
# ⚠ ON THE BOX: cloud-init installs no boto3, and without it the uploader dies at `import boto3`
ssh root@<box> 'apt-get install -y python3-boto3'
scp deploy/commerce-backup/backup-commerce-db.sh root@<box>:/opt/tenshu/
scp deploy/commerce-backup/tenshu-commerce-backup.{service,timer} root@<box>:/etc/systemd/system/
# ⚠ gated: five BACKUP_S3_* lines with real values (a `<placeholder>` does not count), or nothing is enabled.
#   (BACKUP_DR_S3_* is optional to the gate: without it the run warns "DR: … unset" and exits 0.)
#   The log is shown either way (the script writes failures there, not to the terminal), and the ssh exits
#   with the SCRIPT's status, not tail's.
ssh root@<box> '[ "$(grep -c "^BACKUP_S3_[A-Z_]*=[^<]" /opt/tenshu/deploy.env)" = 5 ] ||
    { echo "STOP: BACKUP_S3_* incomplete in deploy.env — nothing enabled" >&2; exit 1; }
  chmod +x /opt/tenshu/backup-commerce-db.sh &&
  systemctl daemon-reload && systemctl enable --now tenshu-commerce-backup.timer &&
  { /opt/tenshu/backup-commerce-db.sh; rc=$?; tail -5 /var/log/tenshu-commerce-backup.log; exit $rc; }'
```

⚠⚠ **Then give it a dead man's switch:** [`box-health.md`](box-health.md). Its failures go to a log
file on the box, and in October 2026 a full root disk failed this backup every night for 23 days with
nothing noticing. `deploy/box-health/install.sh <host> commerce` sets up the ping — and re-copies this
script, so use it rather than the `scp` above whenever the script changes.

⭐ Unlike the relay's, this script needs **no sqlite3** — but it does need `docker exec` access to the
database container, so it must run on the box itself and not from a workstation.

## Monitoring that it ran

```bash
ssh root@<box> 'systemctl list-timers tenshu-commerce-backup.timer; systemctl --failed "tenshu-*"'
ssh root@<box> 'grep -E "DR: OK|FAILED|done" /var/log/tenshu-commerce-backup.log | tail -3'
#   exit 1 = no dump at all · exit 2 = fr-par OK, nl-ams FAILED — both mark the unit failed
cd deploy/scaleway-backup-access && python3 check-backups.py   # the buckets' view: newest dump < 26 h, both regions
```

## What the separation does and does not buy

The dumps go to **different buckets** from the relay's snapshots, because they contain billing rows and
the relay box holds S3 credentials in its `deploy.env`.

⚠⚠ **Until the runbook is applied, that is a separation of data, not of access**: both boxes carry the
one project-wide admin key, which reaches every bucket. After it:

- this box carries **only** the `commerce-backup` key. IAM gives it object read + write in the Project
  and **no delete anywhere**; bucket policies limit it, among the backup buckets, to the two commerce
  ones, and every backup bucket's policy leaves it out — so it cannot read or touch the relay's
  snapshots or mirrors, and nothing on the relay box can touch the commerce dumps;
- ⚠ IAM scopes to a **Project**, not a bucket, so on a bucket with **no** policy the key keeps its
  project-wide read + write. Today that is the relay's content bucket: a compromised commerce box could
  read and **overwrite** content blobs until the runbook's step 12 (`enforce_on_content_bucket`) polices
  it. The alternative is a separate Project for commerce (open decision D10 in the relay how-to).

Design and limits: [`deploy/scaleway-backup-access/main.tf`](../../deploy/scaleway-backup-access/main.tf)
and the relay how-to's [*Keys*](back-up-the-relay-database.md#keys).
