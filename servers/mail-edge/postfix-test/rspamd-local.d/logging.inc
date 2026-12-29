# postfix-test only: rspamd logs to the container's stdout, warnings and errors only, and its
# per-message line, were it ever printed, names no message id, address or subject. By default rspamd
# writes every message's Message-ID and addresses to /var/log/rspamd/rspamd.log, on disk.
# ⚠ Owed to M1b-4's configuration of the box (§3.10 *M1b-2 as built*).
type = "console";
level = "warning";
log_format = "$if_ip{ip: $, }($action): [$scores], len: $len, time: $time_real";
