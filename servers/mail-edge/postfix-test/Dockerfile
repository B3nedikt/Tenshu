# The Postfix-in-a-container stack for M1b-2's exit test (docs/proposals/mail-private-email-service.md
# §3.10 *M1b-2 as built*): Postfix configured as M1b-0 proved it, rspamd, and :mail-edge, in one
# container as on the edge box; the same image runs :mail-server in a second container.
# Built and run by run.sh, from a context it assembles (the jars, the spike's fragments, this folder).
# ⚠ A test image, not the edge box's: M1b-4 owns the box, its TLS and its rspamd configuration.
ARG BASE_IMAGE=ubuntu:24.04
FROM ${BASE_IMAGE}
RUN apt-get update -qq && \
    DEBIAN_FRONTEND=noninteractive apt-get install -y -qq --no-install-recommends \
      postfix rspamd openjdk-17-jre-headless procps ca-certificates >/dev/null && \
    rm -rf /var/lib/apt/lists/*

# Postfix: the spike's main.cf and master.cf fragments, then the test's own lines.
COPY main.cf.fragment master.cf.fragment main.cf.test /tmp/postfix/
RUN cp /tmp/postfix/main.cf.fragment /etc/postfix/main.cf && \
    cat /tmp/postfix/main.cf.test >> /etc/postfix/main.cf && \
    grep -v '^smtp[[:space:]]\+inet' /usr/share/postfix/master.cf.dist > /etc/postfix/master.cf && \
    cat /tmp/postfix/master.cf.fragment >> /etc/postfix/master.cf && \
    postconf -F '*/*/chroot = n' && \
    postfix check

COPY rspamd-local.d/ /etc/rspamd/local.d/
COPY mail-edge-all.jar mail-server-all.jar /opt/tenshu/
COPY entrypoint-edge.sh entrypoint-mailserver.sh /opt/tenshu/
RUN chmod +x /opt/tenshu/*.sh
