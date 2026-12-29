#!/usr/bin/env python3
"""M1b-0: turns run-spike.sh's traces into report.md (printed to stdout).

Reads OUTDIR/{sessions.tsv,fatrace.log,strace.log,grep-*.txt,listing-*.txt,session-*.log}.
The report names files and processes, never a marker, so it can be pasted anywhere.
"""

import collections
import os
import re
import sys

POSTFIX = {
    "master", "postscreen", "smtpd", "cleanup", "qmgr", "pickup", "tlsmgr", "tlsproxy",
    "anvil", "dnsblog", "postlogd", "proxymap", "trivial-rewrite", "bounce", "showq",
    "verify", "scache", "flush", "postdrop", "sendmail", "postqueue", "postsuper",
    "postfix", "postconf", "postlog", "postmap", "postalias", "local", "virtual", "smtp",
    "lmtp", "error", "discard", "oqmgr", "postmulti", "postfix-script", "sh", "cmp",
}
QUEUE_DIRS = ("incoming", "active", "deferred", "maildrop", "hold", "corrupt", "bounce",
              "defer", "trace", "saved")
WRITE_FLAGS = set("W+D<>")
# Files Postfix writes that hold no message: pid files and locks, postscreen's IP cache, the TLS
# random seed, and the IPC sockets under private/ and public/. A Postfix write to any other file
# during a session fails it.
EXPECTED_WRITES = re.compile(
    r"^/var/spool/postfix/pid/[^/]+$"
    r"|^/var/lib/postfix/(master\.lock|prng_exch|postscreen_cache\.(db|lmdb)(\.lock)?)$"
    r"|^/var/spool/postfix/(private|public)/[^/]+$"
)
# fatrace names the directory, not the file, for a create, delete or move inside it. These are the
# directories the expected files above live in; one anywhere else fails the session.
EXPECTED_DIRS = {"/var/lib/postfix", "/var/spool/postfix/pid", "/var/spool/postfix/private",
                 "/var/spool/postfix/public"}


def expected_write(path, flags=""):
    if EXPECTED_WRITES.match(path):
        return True
    return path in EXPECTED_DIRS and bool(set(flags) & set("+D<>")) and "W" not in flags
# What each session must show to count as having happened: a pattern over the client's log,
# plus one over Postfix's or the stub's log where the client alone cannot tell.
EXPECT = {
    "delivered": (r"250 2\.0\.0 Ok: held in memory", None, None),
    "delivered-tls": (r"250 2\.0\.0 Ok: held in memory", None, None),
    "delivered-20mib": (r"250 2\.0\.0 Ok: held in memory", None, None),
    "refused": (r"550 5\.7\.1 refused by the M1b-0 stub", None, None),
    "timed-out": (r"\b451\b", None, r"hanging for"),
    "stub-drop": (r"\b451\b", None, r"mode drop : closing mid-DATA"),
    "client-drop": (r"reset the connection mid-DATA", r"lost connection after DATA", None),
    "idle-client": (r"sent \d+ bytes of DATA, then nothing", r"timeout after DATA", None),
    "oversize": (r"\b552\b", None, None),
}
WRITE_CALLS = {"write", "pwrite64", "writev", "pwritev", "pwritev2", "ftruncate", "fallocate",
               "copy_file_range", "sendfile"}
NAME_CALLS = {"rename", "renameat", "renameat2", "link", "linkat", "symlink", "symlinkat",
              "mkdir", "mkdirat", "unlink", "unlinkat", "truncate", "creat"}


def read(path, default=""):
    try:
        with open(path, errors="replace") as f:
            return f.read()
    except FileNotFoundError:
        return default


def happened(name, client_log, postfix_log, stub_log):
    """Whether the session did what it was set up to do, judged from the logs."""
    want = EXPECT.get(name)
    if want is None:
        return False
    client, postfix, stub = want
    return (re.search(client, client_log) is not None
            and (postfix is None or re.search(postfix, postfix_log) is not None)
            and (stub is None or re.search(stub, stub_log) is not None))


def is_file_path(p):
    return p.startswith("/") and (not p.startswith("/dev/") or p.startswith("/dev/shm/"))


def in_queue(p):
    return any(p.startswith(f"/var/spool/postfix/{d}/") or p == f"/var/spool/postfix/{d}"
               for d in QUEUE_DIRS)


def main(out):
    sessions = []
    for line in read(f"{out}/sessions.tsv").splitlines():
        name, marker, start, end = line.split("\t")
        sessions.append((name, marker, float(start), float(end)))
    markers = [s[1] for s in sessions]

    def window(t):
        for name, _, start, end in sessions:
            if start <= t <= end:
                return name
        if sessions and t < sessions[0][2]:
            return "startup"
        if sessions and t > sessions[-1][3]:
            return "shutdown"
        return "between sessions"

    # fatrace: "<epoch> comm(pid): FLAGS path"
    fat_ok = os.path.exists(f"{out}/fatrace.log")
    fat = []
    for line in read(f"{out}/fatrace.log").splitlines():
        m = re.match(r"^([\d.]+) (.+?)\((\d+)\): (\S+)\s+(.*)$", line)
        if m:
            t, comm, pid, flags, path = m.groups()
            fat.append((float(t), comm, int(pid), flags, path))

    # strace: "<pid><comm> <epoch> call(args) = ret"
    st = []
    for line in read(f"{out}/strace.log").splitlines():
        m = re.match(r"^(\d+)<([^>]*)> ([\d.]+) (\w+)\((.*)$", line)
        if not m:
            continue
        pid, comm, t, call, rest = m.groups()
        st.append((float(t), comm, int(pid), call, rest))

    st_file_writes = []  # (t, comm, call, path, has_marker)
    st_socket_marker = 0
    st_pipe_marker = 0
    for t, comm, pid, call, rest in st:
        has_marker = any(mk in rest for mk in markers)
        if call in WRITE_CALLS:
            m = re.match(r"(\d+)<([^>]*)>", rest)
            path = m.group(2) if m else "?"
            if is_file_path(path):
                st_file_writes.append((t, comm, call, path, has_marker))
            elif has_marker and path.startswith("pipe:"):
                st_pipe_marker += 1
            elif has_marker:
                st_socket_marker += 1
        elif call in ("openat", "open", "creat"):
            writable = call == "creat" or re.search(r"O_WRONLY|O_RDWR|O_CREAT|O_TRUNC|O_APPEND|O_TMPFILE", rest)
            if writable:
                ret = re.search(r"= \d+<([^>]*)>\s*$", rest)
                arg = re.search(r'"([^"]*)"', rest)
                path = ret.group(1) if ret else (arg.group(1) if arg else "?")
                if not path.startswith("/") and not path.startswith(("pipe:", "socket:")):
                    # A relative path: resolve it against the directory fd strace annotates.
                    base = re.match(r"(?:AT_FDCWD|\d+)<([^>]*)>", rest)
                    if base:
                        path = os.path.normpath(os.path.join(base.group(1), path))
                if is_file_path(path) or not path.startswith("/"):
                    st_file_writes.append((t, comm, call + "(w)", path, has_marker))
        elif call in NAME_CALLS:
            base = re.match(r"(?:AT_FDCWD|\d+)<([^>]*)>", rest)
            paths = [p if p.startswith("/") or not base else os.path.normpath(os.path.join(base.group(1), p))
                     for p in re.findall(r'"([^"]*)"', rest)]
            st_file_writes.append((t, comm, call, " -> ".join(paths) or "?", has_marker))

    grep_session = collections.defaultdict(list)
    cur = None
    for line in read(f"{out}/grep-per-session.txt").splitlines():
        if line.startswith("== "):
            cur = line[3:]
        elif line.strip() and cur:
            grep_session[cur].append(line.strip())
    grep_final = [l for l in read(f"{out}/grep-final.txt").splitlines() if l.strip()]

    postfix_log = read(f"{out}/postfix.log")
    stub_log = read(f"{out}/stub.log")
    log_marker_lines = sum(1 for line in postfix_log.splitlines() if any(mk in line for mk in markers))
    fat_err = read(f"{out}/fatrace.err")
    fat_overflow = re.search(r"overflow|lost|dropped", fat_err, re.I) is not None

    p = print
    version = read(f"{out}/postfix-version.txt").strip()
    p("# M1b-0 report\n")
    p(f"- Postfix: `{version}`")
    p(f"- fatrace: {'ran over the whole filesystem' if fat_ok and fat else 'did not run: ' + read(f'{out}/fatrace-probe.err').strip()[:200]}"
      f" ({len(fat)} events)")
    p(f"- strace: {len(st)} traced calls from Postfix and its children;"
      f" {st_socket_marker} socket writes carried a marker (the message passing through memory),"
      f" {st_pipe_marker} pipe writes did (log output)")
    p(f"- fatrace queue overflow reported: {'yes' if fat_overflow else 'no'}")
    p(f"- Postfix log lines holding a marker: {log_marker_lines}")
    p(f"- whole-filesystem grep for every marker after the run: {len(grep_final)} file(s)"
      + ("".join(f"\n  - `{g}`" for g in grep_final)))
    p("")

    overall = bool(sessions) and not grep_final and not st_pipe_marker and not log_marker_lines
    overall &= not fat_overflow and bool(fat)
    p("## Sessions\n")
    for name, marker, start, end in sessions:
        log = read(f"{out}/session-{name}.log").splitlines()
        replies = [l.strip() for l in log
                   if re.match(r"^\s*(<-|<~|<\*\*|\*\*\*|S:|C:)", l) and marker not in l]
        fwin = [(t, c, fl, pa) for t, c, _, fl, pa in fat
                if start <= t <= end and c in POSTFIX and WRITE_FLAGS & set(fl) and is_file_path(pa)]
        swin = [w for w in st_file_writes if start <= w[0] <= end]
        smark = [w for w in st_file_writes if w[4] and start <= w[0] <= end + 120]
        gh = grep_session.get(name, [])
        queue = [f for f in fwin if in_queue(f[3])] + [w for w in swin if in_queue(w[3])]
        # Pipes and sockets are not files: what Postfix writes to them is checked for markers above.
        unexpected = sorted({f"{f[3]} ({f[2]})" for f in fwin if not expected_write(f[3], f[2])}
                            | {w[3] for w in swin
                               if not w[3].startswith(("pipe:", "socket:", "anon_inode:"))
                               and (not w[3].startswith("/") or is_file_path(w[3].split(" -> ")[0]))
                               and not all(expected_write(x) for x in w[3].split(" -> "))})
        took_place = happened(name, "\n".join(log), postfix_log, stub_log)
        ok = took_place and not smark and not gh and not queue and not unexpected
        overall &= ok
        p(f"### {name}: {'PASS' if ok else 'FAIL'}\n")
        p("Server replies seen by the client (last lines):\n")
        for r in replies[-6:]:
            p(f"    {r}")
        p("")
        p(f"- file writes by Postfix processes in the window (fatrace): {len(fwin)}")
        for (c, fl, pa), n in collections.Counter((c, fl, pa) for _, c, fl, pa in fwin).most_common():
            p(f"  - `{c}` {fl} `{pa}` x{n}")
        p(f"- file opens-for-write / writes / renames by Postfix processes in the window (strace): {len(swin)}")
        for (c, call, pa), n in collections.Counter((c, call, pa) for _, c, call, pa, _ in swin).most_common():
            p(f"  - `{c}` {call} `{pa}` x{n}")
        p(f"- file writes carrying this session's marker (strace): {len(smark)}")
        p(f"- files holding the marker (grep): {len(gh)}")
        p(f"- writes under a queue directory: {len(queue)}")
        p(f"- the session did what it was set up to do: {'yes' if took_place else 'NO'}")
        p(f"- Postfix writes to files outside the expected list: {len(unexpected)}"
          + "".join(f"\n  - `{u}`" for u in unexpected))
        p("")

    p("## Every file Postfix touched for writing, whole run\n")
    p("fatrace, Postfix processes, write/create/delete/rename events, by window:\n")
    agg = collections.Counter()
    for t, c, _, fl, pa in fat:
        if c in POSTFIX and WRITE_FLAGS & set(fl) and is_file_path(pa):
            agg[(window(t), c, fl, pa)] += 1
    for (w, c, fl, pa), n in sorted(agg.items()):
        p(f"- [{w}] `{c}` {fl} `{pa}` x{n}")
    p("\nstrace, Postfix and its children, file writes and name changes, by window:\n")
    agg = collections.Counter()
    for t, c, call, pa, _ in st_file_writes:
        agg[(window(t), c, call, pa)] += 1
    for (w, c, call, pa), n in sorted(agg.items()):
        p(f"- [{w}] `{c}` {call} `{pa}` x{n}")

    p("\n## Other processes fatrace saw writing during the sessions\n")
    other = collections.Counter()
    for t, c, _, fl, pa in fat:
        if c not in POSTFIX and WRITE_FLAGS & set(fl) and window(t) not in ("startup", "shutdown"):
            top = "/".join(pa.split("/")[:3])
            other[(c, top)] += 1
    for (c, top), n in sorted(other.items()):
        p(f"- `{c}` under `{top}` x{n}")

    p("\n## /var/spool/postfix, /var/lib/postfix, /tmp: before and after\n")
    def entries(f):
        d = {}
        for line in read(f).splitlines():
            parts = line.split(None, 4)
            if len(parts) == 5:
                d[parts[4]] = (parts[0] + " " + parts[1], parts[2], parts[3])
        return d
    before, after = entries(f"{out}/listing-before.txt"), entries(f"{out}/listing-after.txt")
    for path in sorted(set(before) | set(after)):
        b, a = before.get(path), after.get(path)
        if b == a:
            continue
        what = "new" if not b else "gone" if not a else "changed"
        info = a or b
        p(f"- {what}: `{path}` ({info[1]}, {info[2]} bytes, {info[0]})")
    p(f"\n`postqueue -p` after the run: `{read(f'{out}/postqueue.txt').strip().splitlines()[-1:] }`")

    p(f"\n**Verdict: {'PASS, no message bytes written to disk in any session' if overall else 'FAIL, see above'}**")


if __name__ == "__main__":
    main(sys.argv[1])
