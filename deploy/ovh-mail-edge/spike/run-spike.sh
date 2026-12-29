#!/usr/bin/env bash
# M1b-0: does Postfix's before-queue proxy path ever write message bytes to disk?
#
# Usage (as root, on a throwaway Ubuntu/Debian machine; it rewrites /etc/postfix):
#   ./run-spike.sh [OUTDIR]
#
# Installs Postfix, swaks, fatrace and strace; configures Postfix from main.cf.fragment and
# master.cf.fragment; starts stub.py as the proxy filter; runs Postfix under strace and the
# whole machine under fatrace; drives the sessions below, each with its own marker string;
# greps the filesystem for the markers; and writes OUTDIR/report.md (analyze.py).
# OUTDIR (default /var/tmp/m1b0-<time>) holds the traces, which do contain the markers, so
# it and this directory are left out of every grep.
set -euo pipefail

HERE=$(cd "$(dirname "$0")" && pwd)
OUT=${1:-/var/tmp/m1b0-$(date +%Y%m%dT%H%M%S)}
DOMAIN=tenshu.example
SMTP=127.0.0.1:25
TIMEOUT_RUN_PROXY_TIMEOUT=10s
IDLE_RUN_SMTPD_TIMEOUT=10s

[ "$(id -u)" = 0 ] || { echo "run as root" >&2; exit 1; }
mkdir -p "$OUT"
OUT=$(cd "$OUT" && pwd)
say() { echo "[m1b-0] $*"; }
# Puts back the two timeouts a session lowers, however the script ends.
restore_timeouts() {
  postconf -P "smtpd/pass/smtpd_proxy_timeout=300s" "smtpd/pass/smtpd_timeout=300s" 2>/dev/null || true
}
trap restore_timeouts EXIT

# --- packages -------------------------------------------------------------------------------
need=()
for p in postfix swaks fatrace strace openssl python3; do
  dpkg -s "$p" >/dev/null 2>&1 || need+=("$p")
done
if [ ${#need[@]} -gt 0 ]; then
  say "installing ${need[*]}"
  echo "postfix postfix/main_mailer_type select No configuration" | debconf-set-selections
  DEBIAN_FRONTEND=noninteractive apt-get update -qq
  DEBIAN_FRONTEND=noninteractive apt-get install -y -qq "${need[@]}" >/dev/null
fi

# --- stop anything left from an earlier run --------------------------------------------------
postfix stop >/dev/null 2>&1 || true
pkill -f "$HERE/stub.py" 2>/dev/null || true
pkill -x fatrace 2>/dev/null || true
sleep 1

# --- Postfix configuration -------------------------------------------------------------------
cp "$HERE/main.cf.fragment" /etc/postfix/main.cf
if [ ! -f /etc/postfix/spike-tls.crt ]; then
  openssl req -x509 -newkey rsa:2048 -nodes -days 7 -subj "/CN=mx.$DOMAIN" \
    -keyout /etc/postfix/spike-tls.key -out /etc/postfix/spike-tls.crt 2>/dev/null
  chmod 600 /etc/postfix/spike-tls.key
fi
# Spike-only settings: names, the test relay domain and the self-signed certificate.
postconf -e \
  "myhostname = mx.$DOMAIN" \
  "inet_protocols = ipv4" \
  "relay_domains = $DOMAIN" \
  "smtpd_tls_cert_file = /etc/postfix/spike-tls.crt" \
  "smtpd_tls_key_file = /etc/postfix/spike-tls.key"
# The package's master.cf minus its "smtp inet ... smtpd" line, plus the edge's services.
grep -v '^smtp[[:space:]]\+inet' /usr/share/postfix/master.cf.dist > /etc/postfix/master.cf
cat "$HERE/master.cf.fragment" >> /etc/postfix/master.cf
# No chroot, so traced paths are the real paths.
postconf -F '*/*/chroot = n'
postfix check
postconf mail_version > "$OUT/postfix-version.txt"
postconf -n > "$OUT/postconf-n.txt"
postconf -M > "$OUT/postconf-M.txt"
postconf -P > "$OUT/postconf-P.txt"

# Every mounted filesystem that can hold files: the root, a separate /var, the tmpfs mounts
# (/tmp, /run, /dev/shm, and the spool if it is put on one). Pseudo-filesystems are left out.
mounts() {
  findmnt -rn -o TARGET,FSTYPE | awk '$2 !~ /^(proc|sysfs|cgroup2?|devpts|devtmpfs|mqueue|debugfs|tracefs|securityfs|pstore|bpf|configfs|fusectl|hugetlbfs|autofs|binfmt_misc|efivarfs|nsfs|ramfs|squashfs|overlay|fuse\..*)$/ {print $1}' | sort -u
}
# Regular files on every mount, minus the output and spike directories; newer than $1 if given.
files() {
  local m
  while read -r m; do
    if [ -n "${1:-}" ]; then
      find "$m" -xdev \( -path "$OUT" -o -path "$HERE" \) -prune -o -type f -newer "$1" -print0
    else
      find "$m" -xdev \( -path "$OUT" -o -path "$HERE" \) -prune -o -type f -print0
    fi
  done < <(mounts) 2>/dev/null
}

# --- before ----------------------------------------------------------------------------------
mounts > "$OUT/mounts.txt"
listing() {
  find /var/spool/postfix /var/lib/postfix /tmp /run /dev/shm -printf '%TY-%Tm-%Td %TH:%TM:%.8TS %y %10s %p\n' 2>/dev/null | sort
}
listing > "$OUT/listing-before.txt"

# --- the stub, fatrace and Postfix under strace ------------------------------------------------
python3 "$HERE/stub.py" --listen 127.0.0.1:10025 --hang-seconds 60 --drop-after 2000 \
  > "$OUT/stub.log" 2>&1 &
STUB=$!

FATRACE=none
if fatrace -s 1 -o "$OUT/fatrace-probe.log" 2>"$OUT/fatrace-probe.err"; then
  # Write-type events only (modify, create, delete, move): the per-session grep reads every
  # changed file, and read events would only fill fanotify's queue.
  fatrace -t -t -f 'W+D<>' -o "$OUT/fatrace.log" 2>"$OUT/fatrace.err" &
  FATRACE=$!
  say "fatrace running (pid $FATRACE)"
else
  say "fatrace refused here: $(head -1 "$OUT/fatrace-probe.err")"
fi

TRACED='openat,open,creat,write,pwrite64,writev,pwritev,pwritev2,rename,renameat,renameat2,link,linkat,symlink,symlinkat,mkdir,mkdirat,unlink,unlinkat,truncate,ftruncate,fallocate,copy_file_range,sendfile'
# Postfix's stdout is a pipe, as it is under a container runtime, so maillog_file=/dev/stdout
# never names a regular file.
( strace -f -ttt -y -Y -s 65536 -o "$OUT/strace.log" -e trace="$TRACED" postfix start-fg 2>&1 \
    | cat > "$OUT/postfix.log" ) &
listening() { (exec 3<>"/dev/tcp/${1%:*}/${1##*:}") 2>/dev/null; }
for _ in $(seq 60); do
  listening 127.0.0.1:10025 && listening "$SMTP" && break
  sleep 1
done
listening "$SMTP" || { say "Postfix did not start; see $OUT/postfix.log"; exit 1; }
sleep 2

# --- sessions ----------------------------------------------------------------------------------
: > "$OUT/sessions.tsv"
: > "$OUT/grep-per-session.txt"
begin() {
  NAME=$1
  MARKER="M1B0-$NAME-$(openssl rand -hex 8)"
  touch "$OUT/stamp-$NAME"
  START=$(date +%s.%N)
  say "session $NAME"
}
finish() {
  sleep 3
  END=$(date +%s.%N)
  printf '%s\t%s\t%s\t%s\n' "$NAME" "$MARKER" "$START" "$END" >> "$OUT/sessions.tsv"
  # Every regular file changed since the session began, anywhere, searched for its marker.
  {
    echo "== $NAME"
    files "$OUT/stamp-$NAME" | xargs -0 -r grep -l --binary-files=text -F "$MARKER" 2>>"$OUT/grep-errors.txt" || true
  } >> "$OUT/grep-per-session.txt"
}
swaks_send() { # rcpt-local-part, extra swaks args...
  local to=$1; shift
  swaks --server "$SMTP" --from sender@example.net --to "$to@$DOMAIN" --helo client.example.net \
    --header "Subject: $MARKER" --header "X-M1b0-Marker: $MARKER" \
    --body "$MARKER body line one
$(printf 'padding line %s\n' $(seq 1 60))
$MARKER body line last" --timeout 120 "$@"
}

begin delivered;   swaks_send deliver          > "$OUT/session-$NAME.log" 2>&1 || true; finish
begin delivered-tls; swaks_send deliver --tls  > "$OUT/session-$NAME.log" 2>&1 || true; finish
begin refused;     swaks_send refuse           > "$OUT/session-$NAME.log" 2>&1 || true; finish

# Timed out: smtpd_proxy_timeout is lowered for this session only, then put back to 300s.
postconf -P "smtpd/pass/smtpd_proxy_timeout=$TIMEOUT_RUN_PROXY_TIMEOUT"
postfix reload >/dev/null 2>&1; sleep 3
begin timed-out;   swaks_send hang             > "$OUT/session-$NAME.log" 2>&1 || true; finish
restore_timeouts
postfix reload >/dev/null 2>&1; sleep 3

# Idle client: the client goes quiet mid-DATA; smtpd_timeout is lowered for this session only.
postconf -P "smtpd/pass/smtpd_timeout=$IDLE_RUN_SMTPD_TIMEOUT"
postfix reload >/dev/null 2>&1; sleep 3
begin idle-client
python3 "$HERE/client.py" --server "$SMTP" --to "deliver@$DOMAIN" --marker "$MARKER" \
  --size 65536 --stall-mid-data 30 > "$OUT/session-$NAME.log" 2>&1 || true
finish
restore_timeouts
postfix reload >/dev/null 2>&1; sleep 3

begin client-drop
python3 "$HERE/client.py" --server "$SMTP" --to "deliver@$DOMAIN" --marker "$MARKER" \
  --size 65536 --drop-mid-data > "$OUT/session-$NAME.log" 2>&1 || true
finish
begin stub-drop
python3 "$HERE/client.py" --server "$SMTP" --to "drop@$DOMAIN" --marker "$MARKER" \
  --size 65536 > "$OUT/session-$NAME.log" 2>&1 || true
finish
begin oversize
python3 "$HERE/client.py" --server "$SMTP" --to "deliver@$DOMAIN" --marker "$MARKER" \
  --size 30000000 > "$OUT/session-$NAME.log" 2>&1 || true
finish
begin delivered-20mib
python3 "$HERE/client.py" --server "$SMTP" --to "deliver@$DOMAIN" --marker "$MARKER" \
  --size 20000000 > "$OUT/session-$NAME.log" 2>&1 || true
finish

# --- stop and look --------------------------------------------------------------------------
postfix stop >/dev/null 2>&1 || true
sleep 3
kill "$STUB" 2>/dev/null || true
[ "$FATRACE" != none ] && { kill -INT "$FATRACE" 2>/dev/null || true; wait "$FATRACE" 2>/dev/null || true; }
wait 2>/dev/null || true
listing > "$OUT/listing-after.txt"
postqueue -p > "$OUT/postqueue.txt" 2>&1 || true

say "searching the whole filesystem for every marker"
cut -f2 "$OUT/sessions.tsv" > "$OUT/markers.txt"
files | xargs -0 -r grep -l --binary-files=text -F -f "$OUT/markers.txt" \
  > "$OUT/grep-final.txt" 2>>"$OUT/grep-errors.txt" || true
# Postfix's own log output, which went to a pipe here and to the journal on the real box.
grep -c -F -f "$OUT/markers.txt" "$OUT/postfix.log" > "$OUT/postfix-log-marker-lines.txt" || true

python3 "$HERE/analyze.py" "$OUT" > "$OUT/report.md"
say "report: $OUT/report.md"
grep -E '^\*\*Verdict' "$OUT/report.md" || true
