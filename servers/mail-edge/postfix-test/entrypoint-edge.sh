#!/bin/sh
# The edge box in one container: rspamd, the edge (restarted whenever it dies, so the crash test can
# kill it), and Postfix in the foreground, logging to this container's stdout.
set -e
mkdir -p /run/rspamd && chown _rspamd:_rspamd /run/rspamd 2>/dev/null || true
rspamd -u _rspamd -g _rspamd
(
  while true; do
    java -XX:-CreateCoredumpOnCrash -Xmx512m -jar /opt/tenshu/mail-edge-all.jar || true
    sleep 1
  done
) &
exec postfix start-fg
