#!/usr/bin/env python3
"""M1b-0 stub: the SMTP server Postfix's smtpd_proxy_filter talks to.

It reads the whole DATA stream into memory and answers without forwarding or writing it
anywhere. It logs only counts and the XFORWARD attributes, never message bytes.

The behaviour after DATA is the --mode default, overridden per message by the first
recipient's local part when that names a mode:
  deliver  answer 250
  refuse   answer 550 after the message is read
  hang     read the message, then answer nothing for --hang-seconds
  drop     close the connection after the first --drop-after bytes of DATA
"""

import argparse
import socket
import sys
import threading
import time

MODES = ("deliver", "refuse", "hang", "drop")


def log(*parts):
    print(time.strftime("%H:%M:%S"), *parts, flush=True)


class Session:
    def __init__(self, conn, peer, args):
        self.conn = conn
        self.peer = peer
        self.args = args
        self.buf = b""
        self.mode = args.mode
        self.rcpts = 0

    def send(self, line):
        self.conn.sendall(line.encode() + b"\r\n")

    def readline(self):
        while b"\r\n" not in self.buf:
            chunk = self.conn.recv(65536)
            if not chunk:
                return None
            self.buf += chunk
        line, self.buf = self.buf.split(b"\r\n", 1)
        return line

    def read_data(self):
        """Reads DATA up to the lone dot into memory. Returns its size, or None on drop."""
        data = bytearray(self.buf)
        self.buf = b""
        scanned = 0
        while True:
            # A drop session closes once enough has arrived, whether or not the message ended.
            if self.mode == "drop" and len(data) >= self.args.drop_after:
                return None
            if data.startswith(b".\r\n"):
                self.buf = bytes(data[3:])
                return 0
            idx = data.find(b"\r\n.\r\n", max(scanned - 4, 0))
            if idx != -1:
                self.buf = bytes(data[idx + 5 :])
                return idx + 2
            scanned = len(data)
            chunk = self.conn.recv(65536)
            if not chunk:
                log(self.peer, "client closed during DATA after", len(data), "bytes")
                return None
            data += chunk

    def run(self):
        self.send("220 m1b0-stub ESMTP")
        while True:
            line = self.readline()
            if line is None:
                log(self.peer, "connection closed by Postfix")
                return
            verb = line.split(b" ", 1)[0].upper()
            if verb in (b"EHLO", b"HELO"):
                self.send("250-m1b0-stub")
                self.send("250-XFORWARD NAME ADDR PROTO HELO SOURCE PORT IDENT")
                self.send("250-PIPELINING")
                self.send("250-SIZE 26214400")
                self.send("250 8BITMIME")
            elif verb == b"XFORWARD":
                attrs = [a.split(b"=", 1)[0].decode() for a in line.split()[1:]]
                log(self.peer, "XFORWARD received, attributes:", ",".join(attrs))
                self.send("250 2.0.0 Ok")
            elif verb == b"MAIL":
                self.mode, self.rcpts = self.args.mode, 0
                self.send("250 2.1.0 Ok")
            elif verb == b"RCPT":
                local = line.split(b"<", 1)[-1].split(b"@", 1)[0].decode(errors="replace").lower()
                if self.rcpts == 0 and local in MODES:
                    self.mode = local
                self.rcpts += 1
                self.send("250 2.1.5 Ok")
            elif verb == b"DATA":
                self.send("354 End data with <CR><LF>.<CR><LF>")
                size = self.read_data()
                if size is None:
                    log(self.peer, "mode", self.mode, ": closing mid-DATA")
                    self.conn.close()
                    return
                log(self.peer, "mode", self.mode, ": read", size, "bytes into memory")
                if self.mode == "drop":
                    # The whole message fit under --drop-after: still close, never answer 250.
                    log(self.peer, "mode drop : closing mid-DATA")
                    self.conn.close()
                    return
                if self.mode == "refuse":
                    self.send("550 5.7.1 refused by the M1b-0 stub")
                elif self.mode == "hang":
                    log(self.peer, "hanging for", self.args.hang_seconds, "s")
                    time.sleep(self.args.hang_seconds)
                    self.conn.close()
                    return
                else:
                    self.send("250 2.0.0 Ok: held in memory, discarded")
            elif verb == b"RSET":
                self.mode, self.rcpts = self.args.mode, 0
                self.send("250 2.0.0 Ok")
            elif verb == b"NOOP":
                self.send("250 2.0.0 Ok")
            elif verb == b"QUIT":
                self.send("221 2.0.0 Bye")
                self.conn.close()
                return
            else:
                self.send("502 5.5.2 Not implemented")


def serve(conn, peer, args):
    try:
        Session(conn, peer, args).run()
    except OSError as e:
        log(peer, "socket error:", e)
    finally:
        conn.close()


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--listen", default="127.0.0.1:10025")
    p.add_argument("--mode", choices=MODES, default="deliver")
    p.add_argument("--hang-seconds", type=float, default=600)
    p.add_argument("--drop-after", type=int, default=200)
    args = p.parse_args()
    host, port = args.listen.rsplit(":", 1)
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind((host, int(port)))
    srv.listen(16)
    log("listening on", args.listen, "default mode", args.mode)
    while True:
        conn, peer = srv.accept()
        threading.Thread(target=serve, args=(conn, f"{peer[0]}:{peer[1]}", args), daemon=True).start()


if __name__ == "__main__":
    sys.exit(main())
