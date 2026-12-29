#!/usr/bin/env bash
# M1b-2's exit test over Postfix in a container (docs/proposals/mail-private-email-service.md §3.10
# *M1b-2 as built*). Needs Docker. From the repository root:
#
#   servers/mail-edge/postfix-test/run.sh
#
# 1. builds the two fat jars and an image with Postfix 3.8, rspamd and a JRE (Ubuntu 24.04);
# 2. starts the mail server, and the edge box (rspamd, :mail-edge, Postfix with the spike's
#    configuration) publishing Postfix's port 25 on 127.0.0.1:2525;
# 3. runs PostfixContainerTest against them: every reply through Postfix, a multi-recipient message,
#    the crash test (the edge killed mid-DATA);
# 4. checks the edge box: no file holds a message's marker, and no line the edge logged holds an
#    address.
#
# BASE_IMAGE overrides the base (e.g. mirror.gcr.io/library/ubuntu:24.04 when Docker Hub limits
# pulls). KEEP=1 leaves the containers up. The report is in $OUT (default build/postfix-test).
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../../.." && pwd)"
HERE="$ROOT/servers/mail-edge/postfix-test"
OUT="${OUT:-$ROOT/servers/mail-edge/build/postfix-test}"
BASE_IMAGE="${BASE_IMAGE:-ubuntu:24.04}"
IMAGE=tenshu-mail-edge-postfix-test
NET=mail-edge-test
BOX=mail-edge-test-box
MAILSERVER=mail-edge-test-mailserver
EDGE_SECRET="postfix-test-edge-credential"
SMTP_PORT="${SMTP_PORT:-2525}"
HTTP_PORT="${HTTP_PORT:-18083}"

say() { printf '== %s\n' "$*"; }
fail() { printf 'FAIL: %s\n' "$*" | tee -a "$OUT/report.txt"; FAILED=1; }
FAILED=0

cleanup() {
  if [ "${KEEP:-0}" != 1 ]; then
    docker rm -f "$BOX" "$MAILSERVER" >/dev/null 2>&1 || true
    docker network rm "$NET" >/dev/null 2>&1 || true
  fi
}
trap cleanup EXIT

rm -rf "$OUT" && mkdir -p "$OUT"
: > "$OUT/report.txt"

say "building the fat jars"
(cd "$ROOT" && ./gradlew -q :mail-edge:buildFatJar :mail-server:buildFatJar)

say "building the image on $BASE_IMAGE"
CTX="$(mktemp -d)"
cp "$HERE/Dockerfile" "$HERE/main.cf.test" "$HERE"/entrypoint-*.sh "$CTX/"
cp -r "$HERE/rspamd-local.d" "$CTX/"
cp "$ROOT/deploy/ovh-mail-edge/spike/main.cf.fragment" "$ROOT/deploy/ovh-mail-edge/spike/master.cf.fragment" "$CTX/"
cp "$ROOT/servers/mail-edge/build/libs/mail-edge-all.jar" "$ROOT/servers/mail-server/build/libs/mail-server-all.jar" "$CTX/"
docker build --network host -q --build-arg "BASE_IMAGE=$BASE_IMAGE" -t "$IMAGE" "$CTX" >/dev/null
rm -rf "$CTX"

cleanup
docker network create "$NET" >/dev/null

say "starting the mail server"
EDGE_SHA="$(printf '%s' "$EDGE_SECRET" | sha256sum | cut -d' ' -f1)"
docker run -d --name "$MAILSERVER" --network "$NET" --network-alias mailserver -p "127.0.0.1:$HTTP_PORT:8083" \
  -e DEV_MODE=true -e BIND_HOST=0.0.0.0 -e PORT=8083 -e MAIL_DOMAIN=tenshu.example \
  -e DATABASE_URL=jdbc:sqlite:/tmp/mail.db -e EDGE_CREDENTIAL_SHA256="$EDGE_SHA" \
  -e MAX_INBOX_MESSAGES=3 -e READ_RATE_LIMIT_PER_MINUTE=0 -e ACK_RATE_LIMIT_PER_MINUTE=0 \
  "$IMAGE" /opt/tenshu/entrypoint-mailserver.sh >/dev/null

say "starting the edge box"
# MAX_RECIPIENTS=3 so the recipient cap is reached with three registered addresses.
docker run -d --name "$BOX" --network "$NET" -p "127.0.0.1:$SMTP_PORT:25" \
  -e DEV_MODE=true -e MAIL_SERVER_URL=http://mailserver:8083 -e EDGE_CREDENTIAL="$EDGE_SECRET" \
  -e MAIL_DOMAIN=tenshu.example -e EDGE_HOSTNAME=mx.tenshu.example -e MAX_RECIPIENTS=3 \
  "$IMAGE" /opt/tenshu/entrypoint-edge.sh >/dev/null

say "waiting for the mail server, rspamd, the edge and Postfix"
for _ in $(seq 1 120); do
  if curl -fsS --noproxy '*' "http://127.0.0.1:$HTTP_PORT/health" >/dev/null 2>&1 &&
     docker exec "$BOX" bash -c 'exec 3<>/dev/tcp/127.0.0.1/10025 && exec 4<>/dev/tcp/127.0.0.1/11333' 2>/dev/null; then
    break
  fi
  sleep 1
done
docker exec "$BOX" postconf mail_version | tee -a "$OUT/report.txt"
docker exec "$BOX" rspamd --version | head -1 | tee -a "$OUT/report.txt"

say "running PostfixContainerTest"
if (cd "$ROOT" && MAIL_EDGE_POSTFIX_SMTP="127.0.0.1:$SMTP_PORT" \
      MAIL_EDGE_POSTFIX_MAIL_SERVER="http://127.0.0.1:$HTTP_PORT" \
      MAIL_EDGE_POSTFIX_CONTAINER="$BOX" MAIL_EDGE_POSTFIX_MAIL_SERVER_CONTAINER="$MAILSERVER" \
      ./gradlew -q :mail-edge:test --tests '*PostfixContainerTest*' --rerun) > "$OUT/gradle.txt" 2>&1; then
  echo "PostfixContainerTest: passed" | tee -a "$OUT/report.txt"
else
  fail "PostfixContainerTest (see $OUT/gradle.txt and servers/mail-edge/build/test-results)"
fi
RESULT="$ROOT/servers/mail-edge/build/test-results/test/TEST-org.tenshu.mail.edge.PostfixContainerTest.xml"
if [ -f "$RESULT" ]; then
  grep -o 'tests="[0-9]*" skipped="[0-9]*" failures="[0-9]*" errors="[0-9]*"' "$RESULT" | head -1 | tee -a "$OUT/report.txt"
  grep -q 'skipped="0"' "$RESULT" || fail "PostfixContainerTest skipped tests: the stack was not seen"
else
  fail "no PostfixContainerTest result"
fi

say "checking the edge box's disk and logs"
docker logs "$BOX" > "$OUT/box.log" 2>&1 || true
# Every message the test sent carries this marker in its subject and body.
MARKER=PFXMARKER
# The grep must be able to find one: a planted file is the self-check, and is the only hit allowed.
docker exec "$BOX" sh -c "echo $MARKER > /var/tmp/planted-marker"
HITS="$(docker exec "$BOX" sh -c "grep -rl --exclude-dir=proc --exclude-dir=sys --exclude-dir=dev $MARKER / 2>/dev/null | grep -v '^/opt/tenshu/' || true")"
docker exec "$BOX" rm -f /var/tmp/planted-marker
if ! printf '%s\n' "$HITS" | grep -qx /var/tmp/planted-marker; then
  fail "the disk grep did not find the planted marker, so it proves nothing"
fi
HITS="$(printf '%s\n' "$HITS" | grep -vx /var/tmp/planted-marker || true)"
if [ -n "$HITS" ]; then
  fail "a file on the edge box holds a message marker: $HITS"
else
  echo "no file on the edge box holds a message marker" | tee -a "$OUT/report.txt"
fi
if grep -q "$MARKER" "$OUT/box.log"; then fail "the edge box's log holds a message marker"; else echo "no log line holds a message marker" | tee -a "$OUT/report.txt"; fi
EDGE_LINES="$(grep 'org.tenshu.mail.edge' "$OUT/box.log" || true)"
if printf '%s\n' "$EDGE_LINES" | grep -q '@'; then
  fail "a line the edge logged holds an address"
else
  echo "the edge logged $(printf '%s\n' "$EDGE_LINES" | grep -c 'outcome=') outcome lines, none with an address" | tee -a "$OUT/report.txt"
fi
QUEUE="$(docker exec "$BOX" postqueue -p 2>&1 | tail -1)"
echo "postqueue: $QUEUE" | tee -a "$OUT/report.txt"
case "$QUEUE" in *"Mail queue is empty"*) ;; *) fail "Postfix queued something" ;; esac

if [ "$FAILED" = 0 ]; then echo "VERDICT: PASS" | tee -a "$OUT/report.txt"; else echo "VERDICT: FAIL" | tee -a "$OUT/report.txt"; exit 1; fi
