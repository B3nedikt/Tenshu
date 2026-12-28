#!/usr/bin/env bash
# The mail box's deployment, proved on this machine's Docker (docs/proposals/mail-private-email-service.md
# §3.10 *M1b-1 as built*). It runs the real compose file, Caddyfile, image, backup script and restore
# test, with only the outside world swapped out:
#
#   real box                         here
#   ------------------------------   ------------------------------------------------------------
#   MAIL_HOST with a public cert   localhost, on Caddy's own local CA (ports 18080/18443)
#   /mnt/mail_data (block volume)    a Docker volume (ext4 inside Docker's VM), mounted the same way
#   OVH Object Storage               SeaweedFS's S3 gateway in a container
#   the host's sqlite3/python3/docker   an Ubuntu 24.04 container with the same packages and the
#                                    Docker socket, running the scripts unchanged
#   a device's registration          one POST /registry with X-Dev-Sender, which needs DEV_MODE=true:
#                                    ⚠ the one production setting this run changes
#
# What it checks, each a PASS or FAIL line in <work dir>/report.txt:
#   - the container runs, behind Caddy, over TLS;
#   - M1a's test edge delivers to an address through Caddy, and the message lists, fetches and acks;
#   - the queue survives a restart of the server (the data volume);
#   - the anonymous read and ack routes answer 429 past their budget, and the edge's routes do not;
#   - no log, Caddy's or the server's, holds a path, an inbox id or an address;
#   - a backup holds the registry and no queued mail, and the restore test restores it;
#   - the restore test FAILS on a corrupt newest backup (so a green restore test means something).
#
#   deploy/ovh-mail/local-proof.sh            # build, run, check, tear down
#   deploy/ovh-mail/local-proof.sh --keep     # leave the stack up afterwards
#
# ⚠⚠ Never open the LIVE database from this Mac: SQLite's WAL shares memory through the -shm file,
# which is not coherent across Docker Desktop's VM boundary, and doing it produced I/O errors and
# failed commits in the running server. Every read of the live file goes through the Ubuntu "host"
# container, on the same kernel as the server, as the backup on a real box does.
# ⚠ Uses no real account, address or data: everything is made up for the run, under its own compose
# project (tenshu-mail-proof) and its own work dir.
set -uo pipefail

REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
HERE="$REPO/deploy/ovh-mail"
KEEP=0
[[ "${1:-}" == "--keep" ]] && KEEP=1
WORK="${LOCAL_PROOF_DIR:-$HERE/local-proof}"
PROJECT=tenshu-mail-proof
NET=tenshu-mail-proof-backup
TAG=local-proof
IMAGE=ghcr.io/b3nedikt/tenshu-mail:$TAG
BASE=https://localhost:18443
REPORT="$WORK/report.txt"
FAILED=0

rm -rf "$WORK"
mkdir -p "$WORK/opt"
: >"$REPORT"
say() { echo "$*" | tee -a "$REPORT"; }
check() { # check <name> <condition result 0/1> [detail]
  if [ "$2" = 0 ]; then say "PASS  $1${3:+ ($3)}"; else say "FAIL  $1${3:+ ($3)}"; FAILED=1; fi
}
hex() { head -c "$1" /dev/urandom | od -An -tx1 | tr -d ' \n'; }

compose() {
  docker compose -p "$PROJECT" -f "$HERE/stack/docker-compose.yml" -f "$WORK/proof-override.yml" \
    --env-file "$WORK/opt/deploy.env" "$@"
}
DATA_VOLUME=${PROJECT}_maildata
# The one change to the stack itself: /data is a Docker volume instead of the box's /mnt/mail_data.
cat >"$WORK/proof-override.yml" <<'YML'
services:
  mail:
    volumes: !override
      - maildata:/data
volumes:
  maildata:
YML
on_host() { # on_host [docker run options] -- command...: the box's packages, data volume and Docker socket
  local opts=()
  while [ "$#" -gt 0 ] && [ "$1" != "--" ]; do opts+=("$1"); shift; done
  shift
  docker run --rm --network "$NET" -v /var/run/docker.sock:/var/run/docker.sock \
    -v "$DATA_VOLUME:/mnt/mail_data" -v "$WORK/opt:/opt/tenshu" -v "$WORK:/w" \
    -e LOG=- -e WORK=/tmp/work -e MAIL_IMAGE="$IMAGE" ${opts[@]+"${opts[@]}"} tenshu-mail-proof-host "$@"
}
s3py() { # s3py <python>: run against the stand-in bucket
  on_host -e U="$S3_USER" -e P="$S3_PASS" -- python3 -c "import os, boto3, gzip, time
c = boto3.client('s3', endpoint_url='http://s3:8333', aws_access_key_id=os.environ['U'], aws_secret_access_key=os.environ['P'], region_name='us-east-1')
$1"
}
teardown() {
  [ "$KEEP" = 1 ] && { echo "(--keep: the stack is still up; docker compose -p $PROJECT ... down -v to remove it)"; return; }
  compose down -v >/dev/null 2>&1
  docker rm -f "$PROJECT-s3" >/dev/null 2>&1
  docker network rm "$NET" >/dev/null 2>&1
}
trap teardown EXIT

say "== M1b-1 local proof, $(date -u +%FT%TZ), commit $(git -C "$REPO" rev-parse --short=8 HEAD)$(git -C "$REPO" diff --quiet || echo ' (dirty)')"

# ---- the image -------------------------------------------------------------
ARCH=$(docker version --format '{{.Server.Arch}}')
"$REPO/deploy/build-mail-image.sh" --tag "$TAG" --platform "linux/$ARCH" >"$WORK/build.log" 2>&1
check "image builds (prebuilt target, linux/$ARCH)" $?
docker network create "$NET" >/dev/null 2>&1
docker build -q -t tenshu-mail-proof-host - >/dev/null 2>"$WORK/host-image.log" <<'DOCKERFILE'
FROM ubuntu:24.04
RUN apt-get update -qq && DEBIAN_FRONTEND=noninteractive apt-get install -y -qq --no-install-recommends \
      sqlite3 python3-boto3 curl ca-certificates gzip docker.io >/dev/null && rm -rf /var/lib/apt/lists/*
DOCKERFILE
check "a host container with the box's packages builds" $?

# ---- the stack -------------------------------------------------------------
EDGE_SECRET=$(hex 32)
S3_USER=proof$(hex 4)
S3_PASS=$(hex 16)
cat >"$WORK/opt/deploy.env" <<EOF
MAIL_IMAGE_TAG=$TAG
MAIL_HOST=localhost
ACME_EMAIL=proof@example.invalid
MAIL_HTTP_PORT=18080
MAIL_HTTPS_PORT=18443
MAIL_DEV_MODE=true
ENTITLEMENT_ISSUER_PUBKEY=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=
EDGE_CREDENTIAL_SHA256=$(printf %s "$EDGE_SECRET" | shasum -a 256 | cut -d' ' -f1)
READ_RATE_LIMIT_PER_MINUTE=30
ACK_RATE_LIMIT_PER_MINUTE=10
BACKUP_S3_ENDPOINT=http://s3:8333
BACKUP_S3_BUCKET=mail-registry-backups
BACKUP_S3_REGION=us-east-1
BACKUP_S3_ACCESS_KEY=$S3_USER
BACKUP_S3_SECRET_KEY=$S3_PASS
EOF
chmod 600 "$WORK/opt/deploy.env"
compose up -d >"$WORK/compose-up.log" 2>&1
check "compose up" $?

CA="$WORK/caddy-root.crt"
up=1
for _ in $(seq 1 60); do
  if docker cp "$(compose ps -q caddy):/data/caddy/pki/authorities/local/root.crt" "$CA" >/dev/null 2>&1 \
    && curl -fsS --cacert "$CA" "$BASE/health" >/dev/null 2>&1; then up=0; break; fi
  sleep 2
done
check "GET /health answers through Caddy over TLS" $up "$(curl -sS --cacert "$CA" "$BASE/health" 2>&1)"
HTTP_STATUS=$(curl -s -o /dev/null -w '%{http_code}' "http://localhost:18080/health")
[ "$HTTP_STATUS" = 308 ] || [ "$HTTP_STATUS" = 301 ]; check "plain HTTP redirects to HTTPS" $? "$HTTP_STATUS"
on_host -- test -s /mnt/mail_data/mail.db; check "the server's database is on the data volume" $? "$(on_host -- ls /mnt/mail_data | tr '\n' ' ')"

# ---- a delivery through Caddy -----------------------------------------------
ADDRESS="proof$(hex 3)@tenshu.example"
INBOX=$(hex 16)
KEY_ID=$(hex 8)
PUBKEY=$(head -c 32 /dev/urandom | base64)
STATUS=$(curl -s -o /dev/null -w '%{http_code}' --cacert "$CA" -H 'X-Dev-Sender: proof-account' -H 'Content-Type: application/json' \
  -d "{\"address\":\"$ADDRESS\",\"inboxId\":\"$INBOX\",\"keyId\":\"$KEY_ID\",\"publicKey\":\"$PUBKEY\"}" "$BASE/registry")
[ "$STATUS" = 204 ]; check "an address registers through Caddy" $? "$STATUS"

(cd "$REPO" && ./gradlew -q --console=plain :mail-test-edge:installDist) >"$WORK/test-edge-build.log" 2>&1
TRUST="$WORK/truststore.p12"
keytool -importcert -noprompt -alias caddy-local -file "$CA" -keystore "$TRUST" -storetype PKCS12 -storepass proofpass >/dev/null 2>&1
printf 'From: proof-sender@example.invalid\r\nTo: %s\r\nSubject: M1b-1 local proof\r\nMessage-ID: <%s@example.invalid>\r\n\r\n%s\r\n' \
  "$ADDRESS" "$(hex 8)" "$(head -c 300000 /dev/urandom | base64)" >"$WORK/proof.eml"
JAVA_OPTS="-Djavax.net.ssl.trustStore=$TRUST -Djavax.net.ssl.trustStorePassword=proofpass" \
  "$REPO/servers/mail-test-edge/build/install/mail-test-edge/bin/mail-test-edge" \
  --server "$BASE" --credential "$EDGE_SECRET" --to "$ADDRESS" "$WORK/proof.eml" >"$WORK/test-edge.log" 2>&1
check "M1a's test edge delivers through Caddy with the edge credential" $? "$(tail -n1 "$WORK/test-edge.log" | sed "s#$WORK/##")"

LIST=$(curl -sS --cacert "$CA" "$BASE/inbox/$INBOX")
SEQ=$(printf '%s' "$LIST" | python3 -c 'import json,sys; m=json.load(sys.stdin)["messages"]; print(m[0]["seq"] if len(m)==1 else "")')
CHUNKS=$(printf '%s' "$LIST" | python3 -c 'import json,sys; m=json.load(sys.stdin)["messages"]; print(m[0]["chunkCount"] if m else 0)')
[ -n "$SEQ" ]; check "the inbox lists the delivered message" $? "seq $SEQ, $CHUNKS chunks"
BYTES=$(curl -sS --cacert "$CA" "$BASE/inbox/$INBOX/$SEQ/0" | wc -c | tr -d ' ')
[ "${BYTES:-0}" -gt 100000 ]; check "its first chunk fetches" $? "$BYTES bytes of ciphertext"
# A download dropped half-way, as a phone losing signal does: reverse_proxy then logs a WARN with
# the whole request to Caddy's DEFAULT logger (stdout), which the access log's filter never sees.
# From inside the stack's network, with a 2 KB receive buffer: through Docker Desktop's port
# forwarding a 400 KB response fits in its buffers, Caddy finishes writing and logs no abort.
docker run --rm --network "${PROJECT}_mailnet" -v "$WORK:/w" -e P="/inbox/$INBOX/$SEQ/0" tenshu-mail-proof-host python3 -c '
import os, socket, ssl, struct, time
ctx = ssl.create_default_context(cafile="/w/caddy-root.crt")
for _ in range(3):
    s = socket.socket(); s.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 2048); s.connect(("caddy", 443))
    t = ctx.wrap_socket(s, server_hostname="localhost")
    t.sendall(("GET %s HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n" % os.environ["P"]).encode())
    t.recv(1024); time.sleep(2)
    s.setsockopt(socket.SOL_SOCKET, socket.SO_LINGER, struct.pack("ii", 1, 0)); s.close()
' >/dev/null 2>&1
sleep 2
on_host -- grep -rq "M1b-1 local proof" /mnt/mail_data
[ $? = 1 ]; check "the database holds no plaintext of the message" $?

compose restart mail >/dev/null 2>&1
for _ in $(seq 1 30); do curl -fsS --cacert "$CA" "$BASE/health" >/dev/null 2>&1 && break; sleep 2; done
AFTER=$(curl -sS --cacert "$CA" "$BASE/inbox/$INBOX" | python3 -c 'import json,sys; print(len(json.load(sys.stdin)["messages"]))')
[ "$AFTER" = 1 ]; check "the queue survives a restart of the server" $? "$AFTER message(s) after restart"

# ---- the backup and the restore test ----------------------------------------
docker run -d --name "$PROJECT-s3" --network "$NET" --network-alias s3 chrislusf/seaweedfs:4.57 \
  server -s3 -dir=/data >/dev/null 2>&1
check "SeaweedFS's S3 gateway stands in for OVH Object Storage" $?
cp "$HERE/backup-mail-registry.sh" "$HERE/restore-test-mail-registry.sh" "$WORK/opt/"
s3py '
for _ in range(60):
    try:
        c.create_bucket(Bucket="mail-registry-backups"); break
    except Exception: time.sleep(1)
c.head_bucket(Bucket="mail-registry-backups")
' >"$WORK/bucket.log" 2>&1
check "the backup bucket exists" $?

on_host -- bash /opt/tenshu/backup-mail-registry.sh >"$WORK/backup.log" 2>&1
check "the nightly backup runs" $? "$(grep '  OK' "$WORK/backup.log" | sed 's/^ *//')"
s3py '
key = sorted(o["Key"] for o in c.list_objects_v2(Bucket="mail-registry-backups")["Contents"])[-1]
c.download_file("mail-registry-backups", key, "/w/backup.db.gz")
' >/dev/null 2>&1
gunzip -f "$WORK/backup.db.gz"
REG=$(sqlite3 "$WORK/backup.db" "SELECT COUNT(*) FROM inbox_address;")
QUEUED=$(sqlite3 "$WORK/backup.db" "SELECT (SELECT COUNT(*) FROM inbox_message) + (SELECT COUNT(*) FROM inbox_chunk) + (SELECT COUNT(*) FROM inbox_blob) + (SELECT COUNT(*) FROM mail_message);")
LIVE_QUEUED=$(on_host -- sqlite3 /mnt/mail_data/mail.db "SELECT COUNT(*) FROM inbox_blob;")
[ "$REG" = 1 ] && [ "$QUEUED" = 0 ] && [ "$LIVE_QUEUED" -gt 0 ]
check "the backup holds the registry and none of the queued mail" $? "registry $REG, queued rows $QUEUED (live chunks: $LIVE_QUEUED)"
BACKUP_BYTES=$(wc -c <"$WORK/backup.db" | tr -d ' '); [ "$BACKUP_BYTES" -lt 200000 ]; check "the deleted ciphertext is not in the file as free pages" $? "backup $BACKUP_BYTES bytes, with a 400 KB message queued"

on_host -- bash /opt/tenshu/restore-test-mail-registry.sh >"$WORK/restore.log" 2>&1
check "the restore test restores the newest backup into a throwaway server" $? "$(grep -c '  .* OK' "$WORK/restore.log") stages OK"
grep -q "lookup OK" "$WORK/restore.log"; check "the restored server resolves a sampled address to its inbox" $?
! grep -q -e "$ADDRESS" -e "$INBOX" "$WORK/backup.log" "$WORK/restore.log"; check "the backup and restore logs name no address or inbox" $?

# The restore test has to be able to fail: a newer, corrupt object must turn it red.
s3py '
key = sorted(o["Key"] for o in c.list_objects_v2(Bucket="mail-registry-backups")["Contents"])[-1]
meta = c.head_object(Bucket="mail-registry-backups", Key=key)["Metadata"]
c.put_object(Bucket="mail-registry-backups", Key=key.replace(".db.gz", "-zcorrupt.db.gz"), Body=gzip.compress(b"SQLite format 3\x00" + os.urandom(8192)), Metadata=meta)
' >/dev/null 2>&1
on_host -- bash /opt/tenshu/restore-test-mail-registry.sh >"$WORK/restore-corrupt.log" 2>&1
[ $? != 0 ]; check "the restore test fails on a corrupt newest backup" $? "$(grep FAILED "$WORK/restore-corrupt.log" | head -n1 | sed 's/^ *//')"
[ -z "$(docker ps -aq --filter name=tenshu-mail-restore-test)" ]; check "the restore test leaves no container behind" $?

# ---- rate limits -------------------------------------------------------------
OTHER_INBOX=$(hex 16)
codes=""
for _ in $(seq 1 40); do codes="$codes $(curl -s -o /dev/null -w '%{http_code}' --cacert "$CA" "$BASE/inbox/$OTHER_INBOX")"; done
n429=$(tr ' ' '\n' <<<"$codes" | grep -c 429); n200=$(tr ' ' '\n' <<<"$codes" | grep -c 200)
[ "$n429" -gt 0 ] && [ "$n200" -le 30 ]; check "reads past the budget answer 429" $? "$n200 x 200, $n429 x 429 of 40 at a budget of 30/min"
RETRY=$(curl -s -D - -o /dev/null --cacert "$CA" "$BASE/inbox/$OTHER_INBOX" | tr -d '\r' | awk -F': ' 'tolower($1)=="retry-after"{print $2}')
[ -n "$RETRY" ]; check "a 429 carries Retry-After" $? "${RETRY}s"
codes=""
for _ in $(seq 1 15); do codes="$codes $(curl -s -o /dev/null -w '%{http_code}' --cacert "$CA" -H 'Content-Type: application/json' -d '{"seqs":[1]}' "$BASE/inbox/$OTHER_INBOX/ack")"; done
n429=$(tr ' ' '\n' <<<"$codes" | grep -c 429); n204=$(tr ' ' '\n' <<<"$codes" | grep -c 204)
[ "$n204" = 10 ] && [ "$n429" = 5 ]; check "acks past the budget answer 429" $? "$n204 x 204, $n429 x 429 of 15 at a budget of 10/min"
STATUS=$(curl -s -o /dev/null -w '%{http_code}' --cacert "$CA" -X PUT -H "X-Edge-Credential: $EDGE_SECRET" --data-binary 'x' "$BASE/inbox/$OTHER_INBOX/stage/$(hex 16)/0")
[ "$STATUS" = 204 ]; check "the edge's routes are not budgeted" $? "a stage with the read budget spent: $STATUS"

# Drain what was delivered (the ack is budgeted, so wait for one token).
sleep 7
STATUS=$(curl -s -o /dev/null -w '%{http_code}' --cacert "$CA" -H 'Content-Type: application/json' -d "{\"seqs\":[$SEQ]}" "$BASE/inbox/$INBOX/ack")
[ "$STATUS" = 204 ]; check "the delivered message acks" $? "$STATUS"
LEFT=$(on_host -- sqlite3 /mnt/mail_data/mail.db "SELECT COUNT(*) FROM inbox_message WHERE inbox_id='$INBOX';")
[ "$LEFT" = 0 ]; check "the ack deleted it" $? "$LEFT left"

# ---- logs --------------------------------------------------------------------
CADDY=$(compose ps -q caddy)
docker exec "$CADDY" sh -c 'cat /var/log/caddy/*.log' >"$WORK/caddy-logs.txt" 2>/dev/null
compose logs --no-color >"$WORK/compose-logs.txt" 2>&1
LINES=$(grep -c '"status"' "$WORK/caddy-logs.txt")
[ "$LINES" -gt 50 ]; check "Caddy logged this run's requests" $? "$LINES access lines"
! grep -q -e '"uri"' -e '/inbox' -e '/registry' -e '/health' "$WORK/caddy-logs.txt"; check "Caddy's logs hold no URI or path" $?
compose logs --no-color caddy >"$WORK/caddy-stdout.txt" 2>&1
ABORTS=$(grep -c 'aborting with incomplete response' "$WORK/caddy-stdout.txt")
! grep -q -e '"uri"' -e '/inbox' -e '/registry' -e '"headers"' "$WORK/caddy-stdout.txt"
check "Caddy's own stdout (docker logs) holds no URI or header" $?
[ "$ABORTS" -gt 0 ]; check "a dropped download made Caddy log an abort there, so the check above saw one" $? "$ABORTS WARN line(s)"
leaks=0
for needle in "$INBOX" "$OTHER_INBOX" "$ADDRESS" "$EDGE_SECRET" "$KEY_ID"; do
  grep -q -F "$needle" "$WORK/caddy-logs.txt" "$WORK/compose-logs.txt" && leaks=$((leaks + 1))
done
[ "$leaks" = 0 ]; check "no log names an inbox id, an address, the key id or the edge credential" $? "$leaks found"
grep -q '/inbox/{inboxId}' "$WORK/compose-logs.txt"; check "the server's call log names route templates" $?

say ""
if [ "$FAILED" = 0 ]; then say "RESULT: PASS"; else say "RESULT: FAIL"; fi
exit "$FAILED"
