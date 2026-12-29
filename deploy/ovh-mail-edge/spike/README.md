# M1b-0: Postfix's before-queue proxy writes no message to disk

The spike for step M1b-0 of `docs/proposals/mail-private-email-service.md` §3.10 *M1b: the plan*.
Results and the list of expected non-message writes are in that section's *M1b-0 as built* note.

| File | What it is |
|---|---|
| `main.cf.fragment` | the edge's `main.cf` settings from §3.10 |
| `master.cf.fragment` | `postscreen` on port 25, `smtpd` with `smtpd_proxy_filter` to the stub |
| `stub.py` | the proxy filter: reads `DATA` into memory, answers `250`, `550`, hangs, or drops |
| `client.py` | an SMTP client for a client reset mid-`DATA` and for a large message |
| `run-spike.sh` | installs, configures, traces (fatrace and strace), drives the sessions, greps |
| `analyze.py` | turns the traces into the report |

Run it as root on a throwaway Ubuntu or Debian machine. It replaces `/etc/postfix/main.cf` and
`master.cf`.

```bash
sudo ./run-spike.sh /var/tmp/m1b0
```

The output directory holds the traces, which contain the marker strings; it is left out of the
greps. The report in it, report.md, names files and processes only, never a marker.
