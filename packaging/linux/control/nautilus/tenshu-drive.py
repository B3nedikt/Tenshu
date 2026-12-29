# Tenshu Drive in Nautilus (docs/proposals/desktop-linux-file-manager.md §5.6, F4).
#
# Emblems on the files under ~/Tenshu Drive (online only, on this device, kept, syncing, not synced, shared), and four menu items:
# "Keep on this device", "Free up space", "Open in Tenshu Drive" and, on a folder shared with you, "Remove from
# Tenshu Drive" (docs/proposals/drive-shared-placements.md PL2). Everything comes from Control, over its extension
# socket (drive-mount.sock, next to its other sockets); this file decides nothing itself.
#
# ⚠⚠ That socket answers one word per path it is asked about, and nothing else: no bytes, no names. Its peer is not
# attested (Nautilus is not one of our launchers), so it is built to serve only what any process of this user could
# already get from the mount (threat model T-C-21, Linux (d)).
#
# Installed by the tenshu-control package into /usr/share/nautilus-python/extensions; needs python3-nautilus
# (Nautilus 43 or later, extension API 4.0).

import os
import socket
import threading

import gi

gi.require_version("Nautilus", "4.0")
gi.require_version("Gio", "2.0")
from gi.repository import Gio, GLib, GObject, Nautilus  # noqa: E402

SOCKET_NAME = "drive-mount.sock"
DRIVE_DESKTOP_ID = "app.tenshu.drive.desktop"

# A file in one of these states changes by itself, so its emblem is asked again until it settles.
MOVING = {"keeping", "syncing"}

EMBLEMS = {
    "online": "emblem-tenshu-online",
    "local": "emblem-tenshu-local",
    "keeping": "emblem-synchronizing",
    "kept": "emblem-tenshu-kept",
    "syncing": "emblem-synchronizing",
    "unsynced": "emblem-tenshu-unsynced",
}

# Only on this device and not on its way to the realm: a temporary name, or an upload the plan has no room for.
# Nothing in the realm to keep, free or open.
UNSYNCED = "unsynced"

# After the residency word, what else a path is (drive-shared-placements.md PL2): a folder shared with you
# ("placement"), something inside one ("read-only"), or a folder you share ("shared").
SHARED_EMBLEM = "emblem-tenshu-shared"
SHARED_FLAGS = {"placement", "shared"}

POLL_SECONDS = 2
# A file that has not settled in this long stops being asked about; the next time Nautilus draws it asks again.
POLL_GIVE_UP_SECONDS = 600
TIMEOUT_SECONDS = 1.0
# Keep and free can download or walk a large folder, so they run off Nautilus' thread with more time.
ACTION_TIMEOUT_SECONDS = 30.0
# The socket answers at most this many paths per request.
MAX_PATHS = 1000


def socket_path():
    folder = os.environ.get("TENSHU_IPC_DIR") or os.path.join(os.path.expanduser("~"), ".tenshu")
    return os.path.join(folder, SOCKET_NAME)


def split(answer):
    """A status answer as its residency word and the set of what follows it after commas."""
    parts = answer.split(",")
    return parts[0], set(parts[1:])


def encode(fields):
    return b"".join(f.encode("utf-8", "surrogateescape") + b"\0" for f in fields) + b"\0"


class Line:
    """One connection to Control, opened when needed and again after a failure; one request at a time."""

    def __init__(self, timeout=TIMEOUT_SECONDS):
        self.timeout = timeout
        self.sock = None
        self.lock = threading.Lock()

    def ask(self, *fields):
        """Control's answer, the words after "ok"; None when Control is not there or refused."""
        with self.lock:
            for _ in range(2):
                try:
                    if self.sock is None:
                        s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
                        s.settimeout(self.timeout)
                        s.connect(socket_path())
                        self.sock = s
                    self.sock.sendall(encode(fields))
                    answer = self._read()
                    if answer and answer[0] == "ok":
                        return answer[1:]
                    return None
                except OSError:
                    self._drop()
            return None

    def _read(self):
        # No field is empty, so the first two NULs in a row end the answer.
        data = b""
        while b"\0\0" not in data:
            chunk = self.sock.recv(65536)
            if not chunk:
                raise OSError("closed")
            data += chunk
        return [f.decode("utf-8", "replace") for f in data[:data.index(b"\0\0")].split(b"\0")]

    def _drop(self):
        if self.sock is not None:
            try:
                self.sock.close()
            except OSError:
                pass
        self.sock = None


class TenshuDrive(GObject.GObject, Nautilus.InfoProvider, Nautilus.MenuProvider):
    def __init__(self):
        super().__init__()
        self.line = Line()
        self.mount = None
        self.mount_asked = 0
        # Files whose emblem changes on its own (downloading, uploading), by URI.
        self.moving = {}
        self.polling = False

    # --- where the mount is ------------------------------------------------------------------------------

    def mount_point(self):
        """Control's mount point, asked once; asked again every 10 s while Control is not there."""
        now = GLib.get_monotonic_time()
        if self.mount is None and now - self.mount_asked > 10_000_000:
            self.mount_asked = now
            answer = self.line.ask("hello")
            if answer:
                self.mount = answer[0]
        return self.mount

    def path_under_mount(self, file):
        if file.get_uri_scheme() != "file":
            return None
        mount = self.mount_point()
        location = file.get_location()
        path = location.get_path() if location else None
        if not mount or not path:
            return None
        if path == mount or path.startswith(mount + "/"):
            return path
        return None

    # --- emblems -------------------------------------------------------------------------------------------

    def update_file_info(self, file):
        path = self.path_under_mount(file)
        if path is None:
            return Nautilus.OperationResult.COMPLETE
        answer = self.line.ask("status", path)
        if not answer:
            # Control went away: ask where the mount is again when it is back.
            self.mount = None
            return Nautilus.OperationResult.COMPLETE
        state, flags = split(answer[0])
        emblem = EMBLEMS.get(state)
        if emblem:
            file.add_emblem(emblem)
        if flags & SHARED_FLAGS:
            file.add_emblem(SHARED_EMBLEM)
        uri = file.get_uri()
        if state in MOVING:
            since = self.moving.get(uri, (None, None, GLib.get_monotonic_time()))[2]
            self.moving[uri] = (file, state, since)
            self.poll_soon()
        else:
            self.moving.pop(uri, None)
        return Nautilus.OperationResult.COMPLETE

    def poll_soon(self):
        if not self.polling:
            self.polling = True
            GLib.timeout_add_seconds(POLL_SECONDS, self.poll)

    def poll(self):
        """Every file still moving is asked again, in one request, and redrawn once its state is another."""
        now = GLib.get_monotonic_time()
        for uri, (_file, _state, since) in list(self.moving.items()):
            if now - since > POLL_GIVE_UP_SECONDS * 1_000_000:
                del self.moving[uri]
        entries = [(uri, file, state, self.path_under_mount(file)) for uri, (file, state, _since) in self.moving.items()]
        asked = [e for e in entries if e[3]][:MAX_PATHS]
        answer = self.line.ask("status", *[e[3] for e in asked]) if asked else None
        states = answer if answer and len(answer) == len(asked) else [None] * len(asked)
        for (uri, file, state, _path), now_state in zip(asked, states):
            if now_state is not None:
                now_state = split(now_state)[0]
            if now_state != state:
                self.moving.pop(uri, None)
                file.invalidate_extension_info()
        for uri, file, _state, path in entries:
            if not path:
                self.moving.pop(uri, None)
        self.polling = bool(self.moving)
        return self.polling

    # --- the menu ------------------------------------------------------------------------------------------

    def get_file_items(self, files):
        paths = [self.path_under_mount(f) for f in files]
        if not files or len(files) > MAX_PATHS or any(p is None for p in paths):
            return []
        answers = self.line.ask("status", *paths)
        if not answers or len(answers) != len(paths):
            return []
        split_answers = [split(a) for a in answers]
        states = [s for s, _flags in split_answers]
        flags = [f for _s, f in split_answers]
        shared_with_you = [bool(f & {"placement", "read-only"}) for f in flags]
        items = []
        # Nothing shared with you is kept on this device: there is no offline pin for a share yet.
        if not any(shared_with_you) and any(s not in ("kept", "keeping", UNSYNCED) for s in states):
            keep = Nautilus.MenuItem(name="TenshuDrive::keep", label="Keep on This Device")
            keep.connect("activate", self.on_keep, files, paths)
            items.append(keep)
        if any(f.is_directory() or s in ("kept", "keeping", "local") for f, s in zip(files, states)):
            free = Nautilus.MenuItem(name="TenshuDrive::free", label="Free Up Space")
            free.connect("activate", self.on_free, files, paths)
            items.append(free)
        if len(files) == 1 and "placement" in flags[0]:
            remove = Nautilus.MenuItem(name="TenshuDrive::unplace", label="Remove from Tenshu Drive")
            remove.connect("activate", self.on_unplace, files, paths[0])
            items.append(remove)
        if len(files) == 1 and not files[0].is_directory() and states[0] not in ("syncing", UNSYNCED) and not shared_with_you[0]:
            open_item = Nautilus.MenuItem(name="TenshuDrive::open", label="Open in Tenshu Drive")
            open_item.connect("activate", self.on_open, paths[0])
            items.append(open_item)
        return items

    def on_keep(self, _item, files, paths):
        self.act("keep", files, paths)

    def on_free(self, _item, files, paths):
        self.act("free", files, paths)

    def act(self, verb, files, paths):
        """Keep or free on a line of its own, off Nautilus' thread; the emblems are redrawn on it afterwards."""

        def run():
            Line(timeout=ACTION_TIMEOUT_SECONDS).ask(verb, *paths)
            GLib.idle_add(self.redraw, files)

        threading.Thread(target=run, daemon=True).start()

    def redraw(self, files):
        for f in files:
            f.invalidate_extension_info()
        return False

    def on_unplace(self, _item, files, path):
        """The share stays in Drive's "Shared with me", where "Add to Files" brings it back."""

        def run():
            Line(timeout=ACTION_TIMEOUT_SECONDS).ask("unplace", path)
            GLib.idle_add(self.redraw, files)

        threading.Thread(target=run, daemon=True).start()

    def on_open(self, _item, path):
        running = self.line.ask("drive")
        if not running or running[0] != "running":
            # Started from the click, so the desktop lets the new window come to the front.
            app = Gio.DesktopAppInfo.new(DRIVE_DESKTOP_ID)
            if app is None:
                return
            app.launch([], None)
        # Control waits for Drive to connect, so this runs off Nautilus' thread, on a line of its own.
        threading.Thread(target=lambda: Line(timeout=30).ask("open", path), daemon=True).start()
