#!/usr/bin/env python3
"""Drive one Tenshu app window in a GNOME session, for the Linux store captures.

The Linux twin of scripts/lib/desktop_shots.swift (docs/how-to/store-screenshots.md §10). It runs
INSIDE the VM's session: scripts/store-screenshots-linux.sh copies it there and calls it over
`limactl shell`. Compose on Linux exposes no accessibility tree GNOME can read, so it works in
window-relative LOGICAL points (the 1280 x 800 window's own coordinates) instead of labels.

  linux_shots.py wait APP [SECONDS]     until APP's window is mapped
  linux_shots.py place APP W H          un-maximise, resize the frame to W x H points, centre, focus
  linux_shots.py click APP X Y          click at window point X,Y
  linux_shots.py dclick APP X Y         double-click (opens a row: one click only selects it)
  linux_shots.py scroll APP X Y N       N wheel steps (negative = up) at X,Y
  linux_shots.py type TEXT              type into the focused field
  linux_shots.py key COMBO              e.g. Escape, Return, ctrl+a
  linux_shots.py capture APP PATH       PNG of exactly the window's frame (title bar included)
  linux_shots.py scheme light|dark      the desktop's colour scheme (what the apps follow live)

APP is the app id (drive, photos, ...): its window class is `app-tenshu-<app>-MainKt` (§13.4 of
desktop-linux-port.md). Needs GNOME Shell's Eval and Screenshot D-Bus calls, which the session's
`unsafe-mode@tenshu.test` extension opens.

⚠ Points are scaled by the session's scale (GNOME's scaling-factor): run the captures at 2 on Xorg,
so a 1280 x 800 window is 2560 x 1600 pixels, title bar included, like the Mac set.
"""
import json, os, subprocess, sys, time

os.environ.setdefault("XDG_RUNTIME_DIR", f"/run/user/{os.getuid()}")
os.environ.setdefault("DBUS_SESSION_BUS_ADDRESS", f"unix:path={os.environ['XDG_RUNTIME_DIR']}/bus")

PRELUDE = """
const {Clutter, GLib, Meta} = imports.gi;
const seat = Clutter.get_default_backend().get_default_seat();
global._shotsPointer ??= seat.create_virtual_device(Clutter.InputDeviceType.POINTER_DEVICE);
global._shotsKeyboard ??= seat.create_virtual_device(Clutter.InputDeviceType.KEYBOARD_DEVICE);
const P = global._shotsPointer, K = global._shotsKeyboard;
const now = () => GLib.get_monotonic_time();
const scale = () => St.ThemeContext.get_for_stage(global.stage).scale_factor;
const St = imports.gi.St;
const win = (cls) => global.get_window_actors().map(a => a.meta_window).find(w => w.get_wm_class() === cls);
"""


def shell_eval(body):
    js = "(function(){" + PRELUDE + body + "})()"
    out = subprocess.run(["gdbus", "call", "--session", "--dest", "org.gnome.Shell", "--object-path",
                          "/org/gnome/Shell", "--method", "org.gnome.Shell.Eval", js], capture_output=True, text=True)
    text = out.stdout.strip()
    if out.returncode != 0 or not text.startswith("(true"):
        sys.exit(f"linux_shots: shell eval failed: {text or out.stderr.strip()}")
    # (true, '"value"') -> value
    inner = text[len("(true, '"):-2]
    try:
        return json.loads(inner) if inner else None
    except json.JSONDecodeError:
        return inner


def cls(app):
    return f"app-tenshu-{app}-MainKt"


def frame(app):
    """The window's frame rect in stage pixels, and the session scale."""
    rect = shell_eval(f"""
        const w = win({json.dumps(cls(app))});
        if (!w) return null;
        const r = w.get_frame_rect();
        return JSON.stringify([r.x, r.y, r.width, r.height, scale()]);
    """)
    if not rect:
        sys.exit(f"linux_shots: no window for {app}")
    return json.loads(rect)


def to_stage(app, x, y):
    fx, fy, _, _, s = frame(app)
    return fx + float(x) * s, fy + float(y) * s


def button(sx, sy):
    shell_eval(f"P.notify_absolute_motion(now(), {sx}, {sy}); return 1;")
    time.sleep(0.08)
    shell_eval("P.notify_button(now(), Clutter.BUTTON_PRIMARY, Clutter.ButtonState.PRESSED); return 1;")
    time.sleep(0.06)
    shell_eval("P.notify_button(now(), Clutter.BUTTON_PRIMARY, Clutter.ButtonState.RELEASED); return 1;")


MODS = {"ctrl": "Control_L", "alt": "Alt_L", "shift": "Shift_L", "super": "Super_L"}


def key(combo):
    names = [MODS.get(p.lower(), p) for p in combo.split("+")]
    syms = ", ".join(f"Clutter.KEY_{n}" for n in names)
    shell_eval(f"""
        const syms = [{syms}];
        if (syms.some(s => s === undefined)) throw new Error("unknown key in {combo}");
        for (const s of syms) K.notify_keyval(now(), s, Clutter.KeyState.PRESSED);
        for (const s of syms.reverse()) K.notify_keyval(now(), s, Clutter.KeyState.RELEASED);
        return 1;
    """)


def type_text(text):
    for chunk in (text[i:i + 40] for i in range(0, len(text), 40)):
        shell_eval(f"""
            for (const ch of {json.dumps(chunk)}) {{
                const s = Clutter.unicode_to_keysym(ch.codePointAt(0));
                K.notify_keyval(now(), s, Clutter.KeyState.PRESSED);
                K.notify_keyval(now(), s, Clutter.KeyState.RELEASED);
            }}
            return 1;
        """)
        time.sleep(0.05)


def main(argv):
    if not argv:
        sys.exit(__doc__)
    cmd, a = argv[0], argv[1:]
    if cmd == "wait":
        deadline = time.time() + float(a[1] if len(a) > 1 else 120)
        while time.time() < deadline:
            if shell_eval(f"return win({json.dumps(cls(a[0]))}) ? 'up' : '';") == "up":
                return
            time.sleep(0.5)
        sys.exit(f"linux_shots: {a[0]}'s window never came up")
    elif cmd == "place":
        shell_eval(f"""
            const w = win({json.dumps(cls(a[0]))});
            if (!w) throw new Error("no window");
            if (w.get_maximized()) w.unmaximize(Meta.MaximizeFlags.BOTH);
            const s = scale(), W = {int(a[1])} * s, H = {int(a[2])} * s;
            const x = Math.round((global.stage.width - W) / 2), y = Math.round((global.stage.height - H) / 2);
            w.move_resize_frame(false, x, y, W, H);
            w.activate(global.get_current_time());
            return 1;
        """)
        time.sleep(1)
        _, _, fw, fh, s = frame(a[0])
        if (fw, fh) != (int(a[1]) * s, int(a[2]) * s):
            sys.exit(f"linux_shots: {a[0]}'s frame is {fw}x{fh}, not {int(a[1]) * s}x{int(a[2]) * s}")
    elif cmd == "click":
        button(*to_stage(a[0], a[1], a[2]))
    elif cmd == "dclick":
        sx, sy = to_stage(a[0], a[1], a[2])
        button(sx, sy)
        time.sleep(0.05)
        button(sx, sy)
    elif cmd == "scroll":
        sx, sy = to_stage(a[0], a[1], a[2])
        steps = int(a[3])
        direction = "Clutter.ScrollDirection.UP" if steps < 0 else "Clutter.ScrollDirection.DOWN"
        shell_eval(f"P.notify_absolute_motion(now(), {sx}, {sy}); return 1;")
        for _ in range(abs(steps)):
            shell_eval(f"P.notify_discrete_scroll(now(), {direction}, Clutter.ScrollSource.WHEEL); return 1;")
            time.sleep(0.05)
    elif cmd == "type":
        type_text(" ".join(a))
    elif cmd == "key":
        key(a[0])
    elif cmd == "capture":
        # Park the pointer outside the window first: no hover state in a capture.
        shell_eval("P.notify_absolute_motion(now(), global.stage.width - 4, global.stage.height - 4); return 1;")
        time.sleep(0.6)
        fx, fy, fw, fh, s = frame(a[0])
        # ScreenshotArea takes logical points and writes pixels at the session's scale.
        fx, fy, fw, fh = (round(v / s) for v in (fx, fy, fw, fh))
        path = os.path.abspath(os.path.expanduser(a[1]))  # bash 4+ printf %q escapes a leading ~
        os.makedirs(os.path.dirname(path), exist_ok=True)
        out = subprocess.run(["gdbus", "call", "--session", "--dest", "org.gnome.Shell.Screenshot", "--object-path",
                              "/org/gnome/Shell/Screenshot", "--method", "org.gnome.Shell.Screenshot.ScreenshotArea",
                              str(fx), str(fy), str(fw), str(fh), "false", path], capture_output=True, text=True)
        if "(true" not in out.stdout:
            sys.exit(f"linux_shots: capture failed: {out.stdout.strip() or out.stderr.strip()}")
        print(path)
    elif cmd == "scheme":
        value = {"dark": "prefer-dark", "light": "default"}[a[0]]
        subprocess.run(["gsettings", "set", "org.gnome.desktop.interface", "color-scheme", value], check=True)
        time.sleep(1.5)
    else:
        sys.exit(__doc__)


if __name__ == "__main__":
    main(sys.argv[1:])
