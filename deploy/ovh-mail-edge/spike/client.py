#!/usr/bin/env python3
"""M1b-0 client: one SMTP session against Postfix, for the cases swaks does not cover.

  --drop-mid-data   send half of the message after DATA, then reset the connection
  --stall-mid-data SECONDS  send half of the message after DATA, then send nothing for SECONDS
  --size BYTES      pad the body to about this size (the marker is at both ends)

Prints each server reply; exits 0 when the session went as asked.
"""

import argparse
import socket
import struct
import sys


def reply(f):
    lines = []
    while True:
        line = f.readline()
        if not line:
            raise SystemExit("server closed the connection")
        lines.append(line.decode(errors="replace").rstrip())
        if line[3:4] != b"-":
            print("S:", " | ".join(lines), flush=True)
            return int(lines[-1][:3])


def message(marker, to, size):
    head = (
        f"From: <sender@example.net>\r\nTo: <{to}>\r\nSubject: {marker}\r\n"
        f"X-M1b0-Marker: {marker}\r\n\r\n{marker} first line of the body\r\n"
    ).encode()
    tail = f"{marker} last line of the body\r\n".encode()
    pad = b""
    if size > len(head) + len(tail):
        line = b"x" * 76 + b"\r\n"
        pad = line * ((size - len(head) - len(tail)) // len(line))
    return head + pad + tail


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--server", default="127.0.0.1:25")
    p.add_argument("--to", required=True)
    p.add_argument("--marker", required=True)
    p.add_argument("--size", type=int, default=0)
    p.add_argument("--drop-mid-data", action="store_true")
    p.add_argument("--stall-mid-data", type=float, default=0)
    args = p.parse_args()

    host, port = args.server.rsplit(":", 1)
    s = socket.create_connection((host, int(port)), timeout=120)
    f = s.makefile("rb")
    reply(f)
    for cmd in ("EHLO client.example.net", "MAIL FROM:<sender@example.net>", f"RCPT TO:<{args.to}>"):
        s.sendall(cmd.encode() + b"\r\n")
        if reply(f) >= 400:
            return 1
    s.sendall(b"DATA\r\n")
    if reply(f) != 354:
        return 1
    body = message(args.marker, args.to, args.size)
    if args.drop_mid_data:
        s.sendall(body[: len(body) // 2])
        # SO_LINGER 0 makes close() send a reset, as a client that crashes would.
        s.setsockopt(socket.SOL_SOCKET, socket.SO_LINGER, struct.pack("ii", 1, 0))
        s.close()
        print("C: reset the connection mid-DATA after", len(body) // 2, "bytes", flush=True)
        return 0
    if args.stall_mid_data:
        s.sendall(body[: len(body) // 2])
        print("C: sent", len(body) // 2, "bytes of DATA, then nothing for", args.stall_mid_data, "s", flush=True)
        s.settimeout(args.stall_mid_data)
        try:
            code = reply(f)
        except (SystemExit, socket.timeout):
            print("C: no reply; connection closed or still open", flush=True)
            return 2
        s.close()
        return 0 if code >= 400 else 2
    s.sendall(body + b".\r\n")
    code = reply(f)
    s.sendall(b"QUIT\r\n")
    reply(f)
    s.close()
    return 0 if code < 400 else 2


if __name__ == "__main__":
    sys.exit(main())
