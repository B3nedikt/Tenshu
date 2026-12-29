# The mail box (`deploy/ovh-mail`)

The mail server (`servers/mail-server`) on a box of its own at OVH, behind Caddy, with its SQLite on
a data volume, nightly registry backups and a nightly restore test. This is M1b-1 of
[`mail-private-email-service.md`](../../docs/proposals/mail-private-email-service.md) §3.10; the
design and what was proved are there (*M1b-1 as built*). This file is the runbook.

⚠⚠ **This box is not the edge.** It holds ciphertext, the address registry and routing metadata. The
edge (Postfix on port 25, `deploy/ovh-mail-edge`, M1b-4) is the other box, and the only one that
ever holds plaintext.

| Piece | Where |
|---|---|
| Instance + data volume (`/mnt/mail_data`) | `main.tf`, over `deploy/ovh-host` |
| Backup bucket + its key | `deploy/ovh-project` (`mail_backup`) |
| Image | `deploy/build-mail-image.sh` → `ghcr.io/b3nedikt/tenshu-mail:<sha>` |
| Stack | `stack/docker-compose.yml`, `stack/Caddyfile` → `/opt/tenshu/mail/` |
| Secrets and settings | `/opt/tenshu/deploy.env` on the box, from `stack/deploy.env.example` |
| Backup / restore test | `backup-mail-registry.sh`, `restore-test-mail-registry.sh` → `/opt/tenshu/`, timers in `systemd/` |
| Putting it all on the box | `install.sh` |
| The proof on a laptop | `local-proof.sh` |

## First deploy

1. **The bucket and its key.** In `deploy/ovh-project` (its state lives in the primary checkout):
   `terraform apply`. It adds `<prefix>-mail-registry-backups`, a 30-day expiry on it, and a key that
   can write and read that bucket and nothing else. `terraform output -raw mail_env_overrides` prints
   the `BACKUP_S3_*` lines for step 4.
2. **The box.** Here: `cp terraform.tfvars.example terraform.tfvars`, fill in `service_name`,
   `terraform init && terraform apply`. Wait for `verify_hint` to show `/mnt/mail_data` mounted.
3. **DNS.** An `A` record for the mail server's hostname, pointing at the `ipv4` output,
   **DNS-only** (Cloudflare's proxy would sit between devices and a server that must see the
   client's address for its rate limits). `mailnet` runs with IPv6, so an IPv6 client reaches
   Caddy as itself and gets a budget of its own. An `AAAA` for the `ipv6` output waits until the
   box passes the checks in `docs/how-to/server-logging.md` *Client addresses over IPv6* (Docker
   27 or later, and an IPv6 default route still there once the stack is up). Caddy gets the certificate over
   HTTP-01 on port 80 as soon as the record resolves.
4. **`/opt/tenshu/deploy.env`** on the box, from `stack/deploy.env.example`, `chmod 600`:
   - `MAIL_HOST`, `ACME_EMAIL`;
   - `ENTITLEMENT_ISSUER_PUBKEY`: the commerce issuer's public key, the value the relay already has;
   - `EDGE_CREDENTIAL_SHA256`: make the credential on the operator's machine, keep it for the edge
     box's secret store, put only its hash here (the example file has the command);
   - the `BACKUP_S3_*` lines from step 1.
5. **The image.** `deploy/build-mail-image.sh --push` (needs a `write:packages` token; see the
   commerce twin). It prints the tag.
6. **The stack.** `deploy/ovh-mail/install.sh <box> --tag <tag>`. It refuses a box whose cloud-init
   has not finished, with no data volume, or with no `deploy.env`. It ends by waiting for
   `https://$MAIL_HOST/health` through Caddy.
7. **The first backup and restore test**, by hand, before anything else depends on the box (the
   command is printed by `install.sh`). Both logs must end in `done`.

## Updating

`deploy/build-mail-image.sh --push`, then `deploy/ovh-mail/install.sh <box> --tag <new tag>`. The
same script copies a changed Caddyfile, compose file, script or timer, and reloads Caddy (a
running Caddy never rereads its file by itself). A rollback is the same
command with the old tag.

## What runs, and when

| Unit | When | What |
|---|---|---|
| `tenshu-mail-backup.timer` | 03:57 UTC | `backup-mail-registry.sh`: the registry, never the queues, to the bucket |
| `tenshu-mail-restore-test.timer` | 04:57 UTC | `restore-test-mail-registry.sh`: the newest backup into a throwaway server |

Logs: `/var/log/tenshu-mail-backup.log`, `/var/log/tenshu-mail-restore-test.log`. Optional dead
man's switches in `/opt/tenshu/healthchecks.env`: `BACKUP_PING_URL` and `RESTORE_TEST_PING_URL`
(`docs/how-to/box-health.md`).

- ⚠⚠ **The queues are never backed up** (§3.10 *Backups*): a restored queue would bring back mail
  devices had already drained, acked and deleted. Losing the box loses mail not yet drained.
- ⚠ **The backup refuses a registry under half the previous backup's rows**, since a registry that
  lost its rows would let anyone claim every address again. After a deliberate reset, or when that
  many accounts really gave their addresses up:
  `date -u +%s > /opt/tenshu/reset-epoch`, then run the backup once.
- ⚠ **The restore test fails when the newest backup is older than 36 hours**, so it also pages when
  the backup itself stopped. `RESTORE_MAX_AGE_HOURS` in `deploy.env` changes that.
- ⚠ The backup never copies the queues, not even to a temporary file: one read transaction copies
  the schema and the other tables' rows into a small new file. A `VACUUM INTO` of the whole
  database would need as much free space again on a volume sized for the queues.
- ⚠ A new **queue** table in a later `MailDatabase` migration must be added to `QUEUE_TABLES` in
  both scripts, or it is backed up. Any other new table (the registry's tombstones, say) is backed
  up and restore-tested with no change.

## Restoring for real

The restore test does everything a real restore needs except the last step:

```bash
ssh root@<box>
cd /opt/tenshu/mail && docker compose --env-file /opt/tenshu/deploy.env stop mail
# fetch the object the restore test last checked (its log names the key), then:
gunzip -c mail-registry-<stamp>.db.gz > /root/mail.db.restored   # not on the data volume: the container could have put a link there
python3 - <<'PY'   # no sequence number given since the backup is given again
import sqlite3
db = sqlite3.connect("/root/mail.db.restored")
for table in ("mail_message", "inbox_message"):
    if not db.execute("UPDATE sqlite_sequence SET seq = seq + 10000000 WHERE name = ?", (table,)).rowcount:
        db.execute("INSERT INTO sqlite_sequence(name, seq) VALUES (?, 10000000)", (table,))
db.commit()
PY
for suffix in "" -wal -shm -journal; do   # together: the newest rows may be in the -wal alone
  if [ -e "/mnt/mail_data/mail.db$suffix" ]; then mv "/mnt/mail_data/mail.db$suffix" "/mnt/mail_data/mail.db.broken$suffix"; fi
done
# the addresses registered since the backup: the step below, if the old database still opens
mv /root/mail.db.restored /mnt/mail_data/mail.db && chown 10001:10001 /mnt/mail_data/mail.db
docker compose --env-file /opt/tenshu/deploy.env start mail
```

⚠ Move the old `-wal`, `-shm` and `-journal` with the old file: SQLite would otherwise apply the old
database's log to the restored one, and the old file would lose what only its log holds. ⚠ The server runs as uid 10001, hence the `chown`.

⚠⚠ Skip the sequence step and a device that read a message's number before the restore can ack away the
new message that was given the same one, unread.

⚠⚠ **Addresses registered since the backup are gone**, and nothing brings them back: the edge answers
`550` for them and anyone may claim them. If `mail.db.broken` still opens, take its registry whole, before
the `mv` that puts the restored file in place. ⚠ Replace the three tables and never merge them: an address
released since the backup would be registered and given up at once.

```bash
python3 - <<'PY'
import sqlite3
db = sqlite3.connect("file:/root/mail.db.restored", uri=True)
db.execute("PRAGMA trusted_schema = OFF")
# ⚠ mode=ro: the container wrote that file, and a crafted journal has whoever opens it for writing delete any path it names
db.execute("ATTACH 'file:/mnt/mail_data/mail.db.broken?mode=ro' AS old")
assert [r[0] for r in db.execute("PRAGMA old.integrity_check")] == ["ok"], "damaged: keep the backup's registry"
for table in ("inbox_address", "inbox_address_tombstone", "address_claim"):
    print(table, db.execute(f"SELECT COUNT(*) FROM {table}").fetchone()[0], "->", db.execute(f"SELECT COUNT(*) FROM old.{table}").fetchone()[0])
    db.execute(f"DELETE FROM {table}")
    db.execute(f"INSERT INTO {table} SELECT * FROM old.{table}")
db.commit()
PY
```

If it does not open, tell the people affected to register their address again.

## Logs and what they hold

- **Caddy** (`docker exec <caddy> tail /var/log/caddy/mail.log`): time, method, status, size,
  duration; no client address (`docs/how-to/server-logging.md`, whose *Incident switch* is the one
  exception). ⚠⚠ **No URI at all**: every path here holds an address or an
  inbox id, both capabilities. Kept at most 7 days.
- **The server** (`docker compose logs mail`): one line per request naming the route template
  (`/inbox/{inboxId}`), never the path.
- **The scripts** print counts and object keys, never an address or an inbox id.

## The proof on a laptop

`deploy/ovh-mail/local-proof.sh` runs all of the above against Docker on this machine, with
localhost for the domain, SeaweedFS for the bucket and an Ubuntu container for the box, and writes
`local-proof/report.txt`. It needs Docker with Compose, a JDK for the build, `sqlite3`, `keytool`
and ports 18080 and 18443. ⚠ It sets `DEV_MODE=true`, the one production setting it changes, to
register an address without a commerce token.
