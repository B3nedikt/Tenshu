# Bringing the desktop suite to Linux: Ubuntu LTS first, a signed APT repository first

**Status:** v0.5, 2026-12-07. **Tenshu 1.0.5 is published for Linux (2026-12-04): the ten apps and `tenshu-archive-keyring`, arm64 and amd64, in the signed APT repository at `https://releases.tenshu.app/apt` (§15.6).**
Built: the Linux gate lane, L1 (§6), the peer gate, both halves (§3.1, §12), the key at rest (§3.2, §9), the tray (§3.4), start at
login (§3.3, measured once in a packaged build) and the indexing probe (§11). Measured: developer-mode runs in §8 to §11, and a root-owned install of app
images in §12, and the packages in §13 (arm64; built, installed and started without a desktop on x86-64, §13.3 and §14.3). L4 is built and has run once (§15).
Not built: the rest of L3 that §13 lists, and L6's Snap and Flatpak. Every decision in §0 is still a
recommendation awaiting the maintainer.

**Scope:** what it takes for someone who is not the maintainer to install Tenshu Control and Tenshu
Drive on a Linux desktop, pair them, keep them updated and have them stay safe. Then the other desktop
apps over the same pipeline. Covers which distribution to target, the platform layer (IPC peer gate, key
storage, tray, autostart, notifications), packaging, and the order of distribution channels.

**Relates to:** [`desktop-windows-port.md`](desktop-windows-port.md) (the twin this mirrors, and the
source of the install-location argument in §4); [`desktop-macos-distribution.md`](desktop-macos-distribution.md)
(suite lockstep, `releases.tenshu.app`, one copy per app); [`desktop-ipc-client-identity.md`](desktop-ipc-client-identity.md)
P4 (Linux was out of scope "until Linux is a target", and this doc makes it one);
[`desktop-ipc.md`](../protocol/desktop-ipc.md) §3; [`desktop-masterkeystore.md`](desktop-masterkeystore.md)
Phase 3; [`core-background-processing.md`](core-background-processing.md) §5.3 (the resident daemon);
[ADR 0025](../adr/0025-forward-to-control-surface.md) (Linux answers `SameChannelAsThisApp`);
[`threat-model.md`](../sync/threat-model.md) A14, A15, A20, A21, T-C-11, T-C-13, T-C-15.

**How to read the evidence.** *Read*: taken from the cited file at `e3fe43e81`, or in §8 to §12 at the commit each section names (§11 and §12: the commit that added them). *External*: a published
policy or document, with a link, read on 2026-11-22. *Not verified*: inference or general knowledge about
Linux; each names what must be checked and the phase that checks it. *Measured*: observed in the VM that
§8 describes. No packaged build has been run on Linux; the desktop sessions of §8 to §10 are
developer-mode runs. The desktop and JVM test suites do run on Linux: `.github/workflows/android.yml`
runs `./gradlew check` on `ubuntu-24.04`, and `scripts/run-gate.sh --linux` runs them locally (§6, L1
as built).

---

## 0. Decisions

| # | Recommendation | Why, in one line |
|---|---|---|
| D1 | **Target Ubuntu 24.04 LTS and 26.04 LTS on x86-64 first**, GNOME session. Debian 13, Mint and Pop!_OS come along unsupported-but-expected. arm64 later. | The largest desktop install base with a stable ABI for five years, and Ubuntu's GNOME ships the AppIndicator extension, so a tray icon is visible there (§3.4). |
| D2 | **The first channel is our own signed APT repository** on `releases.tenshu.app`, carrying one `.deb` per app. | No sandbox in the way of a resident sync daemon, OS-native updates through `apt` and Software Updater, and nobody else's review queue (§5.1). |
| D3 | **Each app's `.deb` depends on the exact same version of `tenshu-control`** (`Depends: tenshu-control (= <version>)`). | `apt` then enforces the suite lockstep HR #9 needs, while people can still install only the apps they want, as on macOS and Windows (§4.2). |
| D4 | **Per-machine, root-owned install only** (`/opt/tenshu/<app>`). No AppImage, no tarball, no `~/.local` install, on any channel. | A same-user adversary can rewrite a user-writable install, so the peer gate cannot hold there. This is Windows D3 again (§4.1). |
| D5 | **Flatpak and Snap come later, each as its own phase with its own peer-gate arm.** Flathub is not a launch channel. | Both sandbox the apps, which changes how Control learns who is calling, and Flathub's current AI and build-from-source rules are a poor fit for this repository (§5.3). |
| D6 | **No official distribution repositories** (Debian, Ubuntu universe, Fedora). Community packages (AUR) are welcome but unsupported. | Their release cadence cannot follow a lockstep suite, and a stale Control fences every app (`core-schema-skew-surface.md`). |
| D7 | **Pairing uses the manual code at first.** No camera QR scanner on Linux. | The wizard already renders the fallback (`desktop-qr-scanning.md` option A), and V4L2 is a separate project. |

---

## 1. The short version

The logic already runs: Control and the apps are Compose-Desktop JVM programs, and the transport is
AF_UNIX, which Linux has natively (`desktop-ipc.md` §4). What is missing is the same layer Windows had to
build: proving who is on the other end of the socket, keeping the master key at rest, staying resident,
and packaging. Then a channel.

⚠⚠ **A packaged Linux build was inert when this was written, not merely incomplete** (*Read*,
`apps/control/control-desktop/.../Main.kt`): the verifier was chosen by `onWindows`, so Linux fell into the macOS
branch, `AttestedPeerCredentialVerifier` → `MacPeerAttestation`, which cannot attest anything on Linux.
With the strict policy every app was refused. The client side had the same shape: `ControlServerCheck` in
`:ui-core` checked the server with `MacPeerAttestation` off Windows, so every packaged app would also have
refused the genuine Control. **Since built** (§12): each OS names its own branch on both sides.

⚠ **A packaged Linux Control would also lose its pairing on every restart**: `DesktopMasterKeyStore` had no
Linux wrapping-key store and fell back to in-memory secrets (*Read*; threat model A21). **Since built**
(§9): the key is kept where a login keyring is open; elsewhere Control still falls back to in-memory
secrets, and says so.

---

## 2. What already carries over (*Read*; the test suites and the native libraries *measured*, no app run on Linux yet)

- **Transport.** `UnixSocketServer` and the JSON bridge are AF_UNIX. `SocketPathResolver` falls back to
  `~/.tenshu` off a signed macOS build, and `SocketDirectory` holds that directory at `700`.
- **Shell honesty.** `DesktopShellSupport.forOs` already answers *no tray, no start at login* for Linux, so
  closing the window quits rather than hiding Control with no way back, and the start-at-login switch is
  not offered. The two Windows defects of `desktop-windows-port.md` §3.4 do not recur. (Since §3.4 was
  built it answers *a tray* where a StatusNotifierItem host is on the session bus, and since §3.3 was
  built *start at login* in a packaged build.)
- **Install route.** `rememberControlInstallRoute` answers `SameChannelAsThisApp` on Linux (ADR 0025),
  which is exactly right for an APT repository: "install Control the way you installed this app".
- **Native libraries.** Compose is pulled as `compose.desktop.currentOs`, so a Linux build host gets the
  Linux Skiko natives. *Measured* 2026-11-29 on Ubuntu 24.04.5 x86-64 (glibc 2.39, OpenJDK 25.0.5, a
  cloud VM with no display), with the jars the build resolves, by a probe outside Gradle. The gate's
  tests load all three as well (for ONNX Runtime, `OnnxSessionFactoryTest` builds real session options;
  no test runs a model, the `*RealTest` suites need a model file):
  - `sqlite-jdbc` 3.53.4.0 opens a database and answers a query (its x86-64 library needs glibc 2.3).
  - ONNX Runtime 1.22.0 creates an environment with the CPU provider (needs glibc 2.27 and libstdc++
    `GLIBCXX_3.4.22`).
  - Skiko 0.150.1 (`skiko-awt-runtime-linux-x64`) loads and renders a raster surface with no display
    (needs glibc 2.17). ⚠ It links `libGL.so.1`, `libX11.so.6` and `libfontconfig.so.1`, which a minimal
    install does not have: the `.deb` must depend on them (L3).
  - There are no others to load: MapLibre's native renderer resolves for macOS arm64 only, so Linux has
    no live map (since changed: its OpenGL runtime, §14.4), and HEIC decoding goes through a macOS helper with no Linux backend (*Read*).

  arm64 is answered in §8 and §10.1; there are no codecs to load (§10.2). ⚠ Still *not verified*:
  Ubuntu 26.04.
- **Drive without OS integration.** The in-app browser, uploads and Synced Folders do not need a file
  manager extension.

---

## 3. The platform layer

### 3.1 IPC peer gate (ship-blocking)

> **As built (2026-11-30):** §12. It is stricter than the steps below in four places (`bin/` only, the
> same file by inode, no symbolic link, the same mount namespace), it judges `GTK_MODULES` by value
> where step 4 would refuse every app of a stock Ubuntu session, and it leaves one route open that this
> section did not list (`exec` after `connect`, Q4).

Both halves are needed, as Windows found (`desktop-windows-port.md` §3.2): Control checks each client, and
each app checks the server before sending a byte.

**What Linux offers.** `SO_PEERCRED` gives the peer's pid, uid and gid, and the kernel fills it at
`connect()` time. There is no code signature to check, so identity has to come from **where the running
binary lives**, and the install location is what makes that meaningful (§4.1).

**Proposed check** for the APT channel:

1. The peer uid equals ours (already implied by the `700` directory, checked anyway).
2. The peer is pinned with a pidfd (`SO_PEERPIDFD`) taken at accept. Steps 3 and 4 still read
   `/proc/<pid>` by number, so the verifier confirms **after** those reads that the pidfd still refers to a
   live process. Only then can it know the pid was not recycled in between. This narrows the race more
   than Windows can (Windows holds a handle and compares creation times, which only narrows it), but it
   is a design to test, not a closed question. ⚠ *Not verified*: `SO_PEERPIDFD` needs Linux 6.5 or later.
   Ubuntu 24.04's GA kernel is 6.8, so the floor holds for D1. Older kernels need a fallback (bare pid plus
   start time from `/proc/<pid>/stat`), or the gate refuses there.
3. `/proc/<pid>/exe` resolves to a launcher under `/opt/tenshu/<app>/`, and every directory on that path
   is owned by root and not group- or world-writable. The `<app>` component maps to the identifier the
   gate admits. That needs a new `ClientBinding` variant beside `MacCodeSignature` and `WindowsPackage`
   in `BundledAppCatalogue`. ⚠ The catalogue gates **registration**, not access (`desktop-ipc.md` §3).
4. A cheap filter on how the peer was started. Its initial environment (`/proc/<pid>/environ`) carries
   none of the JVM injection variables (`JAVA_TOOL_OPTIONS`, `_JAVA_OPTIONS`, `JDK_JAVA_OPTIONS`) or the
   loader and toolkit ones (`LD_PRELOAD`, `LD_LIBRARY_PATH`, `LD_AUDIT`, `GTK_MODULES`, `GTK_PATH`; AWT
   loads GTK). It is also not traced at connect time (`TracerPid: 0` in `/proc/<pid>/status`).

⚠⚠ **Our processes must stay dumpable.** `PR_SET_DUMPABLE` 0 would block same-user ptrace, but it also
makes `/proc/<pid>/exe` and `environ` unreadable to a same-uid reader without `CAP_SYS_PTRACE`. The gate
would then refuse every genuine peer, in both directions, since apps read Control's entry too. The
ptrace exposure below is therefore accepted, not mitigated.

⚠⚠ **This is weaker than macOS, and the threat model must say so.** The hardened runtime makes macOS
refuse to let same-user code inject into our processes. Linux does not:

- Under Ubuntu's default Yama `ptrace_scope = 1` a process may trace its own children. A same-user
  adversary (AD3) can therefore launch our genuine binary as a child, inject, and detach before it
  connects. `TracerPid: 0` at connect time proves little.
- The JVM Attach API (`/tmp/.java_pid<pid>`, a dynamically loaded agent) is a same-user route into a
  running genuine process that needs no ptrace and shows in neither check. **Packaged builds must pass
  `-XX:+DisableAttachMechanism`** beside `PEER_GATE_JVM_ARGS` (`apps/control/control-desktop/build.gradle.kts`).

The honest framing is *the gate proves the peer is our root-installed binary, started without injection
variables*. That stops a casual impostor, not determined same-user malware. The T-C-11 Windows paragraph
already concedes the same for injection through a running package.

**Work:** a `LinuxPeerAttestation` (FFM, in a new `:linux-helpers` module like `:windows-helpers`), a
`LinuxPeerCredentialVerifier`, a Linux arm in `ControlServerCheck`, and `Main.kt`'s selection turned from
`onWindows` into a three-way `when` so no OS silently falls into another's branch. **Threat-model
amendment owed in the same PR** (HR #2): A14, A20 carve-out (b), T-C-11, T-C-15.

### 3.2 Master key at rest (ship-blocking)

The threat model already has the design (A15): Secret Service preferred, an Argon2id file without it.

- **Phase 1 (built 2026-11-29, §9):** a `SecretServiceWrappingKeyStore` holding the 32-byte wrapping key
  in the login keyring through the **Secret Service D-Bus API** (`dbus-java`, not libsecret: §9.1),
  beside `secrets.enc` as on macOS and Windows. GNOME Keyring and KWallet both serve it on Ubuntu and
  Kubuntu. *Measured* against GNOME Keyring 46 in a headless session (§9.3); KWallet is *not verified*.
  ⚠ Auto-login **does** leave the keyring locked in at least one case: the L0 VM (a passwordless user,
  GDM auto-login) logged `gkr-pam: couldn't unlock the login keyring` (§8). So a locked keyring is a
  normal state, and the store handles it (§9.2). *Measured* on the L0 VM (§9.6): a password login
  opens the keyring before Control starts, and auto-login for a user who has a password leaves it
  locked. The key survives a quit and a reboot.
- **Without a usable Secret Service** (built): today's in-memory fallback is kept, and **Settings says
  so**, as does the *Protected by your device* onboarding step, which no longer promises secure storage
  or survival across a restart in that state (§9.2). The Argon2id passphrase file of A15 and T-C-13 is a
  later phase and is **not built**.
- No per-access biometric gate on Linux (`desktop-masterkeystore.md` §5 already records this).

### 3.3 Autostart and the resident daemon

Use an **XDG autostart entry** (`~/.config/autostart/app.tenshu.control.desktop`) written and removed by
Control's own switch. It works across GNOME, KDE and the others, and appears in the desktop's own
"Startup Applications" list, so the user can see and undo it. `DesktopShellSupport` then reports start at
login as available on Linux.

⚠ **This departs from `core-background-processing.md` §5.3**, which records a `systemd --user` unit
generated at first run as the Linux daemon. The unit adds restart-on-crash, but it is invisible in the
desktop's own settings and harder for a user to switch off. It can come later, once the daemon crashes
often enough to need restarting. If this is accepted, §5.3 is amended to match.

> **As built (2026-11-30): the switch and its entry.** *Measured* once, in a packaged build on
> Ubuntu (the *Measured* bullet below); everything else is *Read* or covered by unit tests over a
> temporary directory. `LinuxAutostartEntry` (`control-shared`, desktop) writes and removes
> `app.tenshu.control.desktop` in `$XDG_CONFIG_HOME/autostart`, or in `~/.config/autostart` when the
> variable is unset, empty or relative. `DesktopStartAtLoginManager` has a Linux branch over it, and
> `DesktopShellSupport.forOs` takes a `linuxAutostart` answer.
> - **Where the switch is offered.** Only in a packaged build: the launcher is the JVM property
>   `jpackage.app-path`, and it must be a file. A developer run offers nothing, as before. It does
>   not depend on the tray. A launcher path that is relative or holds a control character gets no
>   switch, because an entry cannot name it safely.
> - **The entry.** `Type=Application`, `Name`, `Comment` (the store listing's subtitle, in English
>   and German), `Exec`, `TryExec`, `Terminal=false` and
>   `X-GNOME-Autostart-enabled=true`, plus `Icon` when the app image has `lib/<Launcher>.png`.
>   `Exec` is the launcher alone, always quoted, with `"`, `` ` ``, `$` and `\` escaped inside the
>   quotes, `%` doubled, and every backslash doubled again because `Exec` is also a string value
>   (the Desktop Entry specification's two layers). `TryExec` is the same path: the specification lets
>   a session skip an entry whose `TryExec` is missing, so one left behind when the package is
>   removed should not fail at each login (*Not verified* on GNOME). A package cannot clean a file
>   in a home directory.
> - **Writing.** A temporary file in the same directory, synced, then renamed over the target.
>   The file is `0600` and directories it has to create are `0700`; a directory that exists keeps
>   its permissions. ⚠ A symbolic link at the path is replaced and never written through, and a
>   directory there makes the write fail. The autostart directory itself may be a link (dotfile
>   managers make it one), and that link is followed.
> - **What the switch shows.** What is on disk, read each time Settings opens and after each
>   change, on `Dispatchers.IO` like the Windows row. It is on only for a regular file whose
>   `[Desktop Entry]` group is `Type=Application`, whose `Exec` starts with this launcher as its
>   first argument, and which carries neither `Hidden=true` nor `X-GNOME-Autostart-enabled=false`
>   (the two ways a desktop's own startup list switches an entry off). ⚠⚠ An entry that names
>   another launcher (a second copy of Control), one that wraps the launcher (`env … launcher`) and a
>   symbolic link all read as **off**, and turning the switch off leaves them alone. Turning it on
>   replaces whatever is there with this launcher's entry.
> - ⚠⚠ **A login start opens the window; it does not start in the tray.** `Exec` carries no
>   `TENSHU_CONTROL_START_HIDDEN`, which is how the macOS login item and the Windows agent start
>   Control hidden. On those two the tray exists before Control does. On Linux the tray is an item a
>   host has to take, and two things make a hidden start unsafe today. `Main.kt` hides the window
>   from that variable alone, and where no host was on the bus at startup no tray is composed, so
>   nothing would bring a hidden window back. And the host is looked for once, at startup (§3.4,
>   *Limits*), so a Control that the session starts before the shell's tray host is up has no tray
>   for that run. A window too many is the cheaper mistake than a Control nobody can reach. The
>   settings row says what happens: *Open Tenshu Control when you sign in*. With a tray and
>   close-to-tray on, closing that window leaves Control in the tray.
>   **Starting in the tray is owed**, and needs three things together: more than the one login
>   measured below to say that the host is on the bus when autostart entries run (or a tray that
>   waits for it); `Main.kt`
>   dropping the hidden start where `DesktopShellSupport.current.statusNotifierTray` is false; and
>   the marker in `Exec`. ⚠ The last one changes what "names this launcher" has to read, since a
>   wrapped `Exec` is foreign today, so the reader changes in the same step.
> - **No default and no first-run question.** macOS turns it on at first run outside the App Store
>   and Windows asks once. Linux does neither: the switch in Settings is the only way in.
> - **Settings wording.** The close-to-tray row has a Linux wording, *Close to system tray*, and a
>   neutral icon (the gap §10.2 recorded). English and German.
> - **Tests.** `LinuxAutostartEntryTest`, on any host: create, read back, remove; the exact file;
>   quoting of a path with a space and of every reserved character; another launcher's entry; a
>   wrapped or malformed `Exec`; an entry switched off in the desktop's settings, and one rewritten
>   the way GNOME's tool does it; a link at the
>   path, to a file and to nothing; a linked directory; a directory at the path; an oversized file;
>   permissions; `XDG_CONFIG_HOME`; the switch over the entry. Plus the Linux cases of
>   `DesktopShellSupportTest`.
> - *Measured* (2026-11-30) on the VM of §8: Ubuntu 24.04.5 arm64, GNOME Shell 46 on Wayland. The
>   app image from `createDistributable`, copied root-owned to `/opt/tenshu/control` and started
>   from the session.
>   - **The rows.** Settings shows *Close to system tray* with the neutral icon, and *Start at
>     login* with *Open Tenshu Control when you sign in*, off.
>   - **The file.** Turning it on wrote `~/.config/autostart/app.tenshu.Control.desktop` (the id's spelling then; lowercase since, §4.2) with mode
>     `600`, in an `autostart` directory it created with mode `700`; `~/.config` existed and kept
>     its mode. `Exec` is `"/opt/tenshu/control/bin/TenshuControl"`, `TryExec` the same path
>     unquoted, and `Icon` is `/opt/tenshu/control/lib/TenshuControl.png`, which exists in the
>     jpackage app image. `desktop-file-validate` accepts the file without a message.
>   - **The switch.** Off removed the file and on wrote it again.
>   - **GNOME's own list.** *Startup Applications* (`gnome-session-properties`) lists the entry as
>     *Tenshu Control*, ticked. Unticking it rewrites the same file with every key kept, `Exec`
>     still quoted, and `X-GNOME-Autostart-enabled=false` in place of `true`; it does not write
>     `Hidden=true`. Ticking it again writes `true`. With the key at `false` the row in Control's
>     settings read as off when Settings was opened again, so the key this reads as off is the one
>     GNOME 46's tool writes. The rewritten file has mode `664` (the user's umask); the entry holds
>     no secret, and turning the switch on in Control writes a `600` file again (unit-tested).
>     ⚠ The measured build had no `Comment`, and the tool showed *No description* under the name.
>     The `Comment` was added after that and has not been seen in the tool.
>   - **A login.** The display manager was restarted with the entry in place (the VM logs in
>     automatically). GNOME started Control 12 seconds later, in the scope
>     `app-gnome-app.tenshu.Control-<pid>.scope`, with `GIO_LAUNCHED_DESKTOP_FILE` naming the entry
>     and `DESKTOP_AUTOSTART_ID` set. Its environment was the stock session's
>     (`GTK_MODULES=gail:atk-bridge`, no `TENSHU_*`), so the session does run an entry that only
>     its owner can read.
>   - **The tray at login.** The host was up by then: Control's item was registered with
>     `org.kde.StatusNotifierWatcher` and the icon was in the top bar. ⚠ One login on one machine:
>     measured once, not established.
>   - ⚠ **The keyring at login.** The login keyring was locked, as §9.6 found for automatic login,
>     so GNOME showed its unlock prompt before any window. After the prompt was cancelled the window
>     opened, on the keyring notice. A login start does open the window, and on a machine that logs
>     in automatically the first thing the user sees at login is the keyring prompt.
> - ⚠ **Still owed.** *Not verified*: the `Comment` line in *Startup Applications*; a password
>   login, where the keyring is open; a login with the launcher
>   removed (`TryExec`); a session that starts entries through `systemd`'s generator; KDE; whether
>   the tray host is up at every login, not one. A developer run was not looked at on the VM: that
>   it offers no switch is *Read* and unit-tested.

### 3.4 Tray

AWT's `SystemTray`, and therefore Compose's `Tray`, uses the legacy XEmbed tray, which vanilla GNOME does
not display (*Not verified*, but long-standing). ⚠ Ubuntu's extension does display it, badly: §8.1
measured a clipped icon on an opaque square. The modern protocol is **StatusNotifierItem over D-Bus**:
native on KDE, and shown on Ubuntu's GNOME by the bundled AppIndicator extension. Vanilla GNOME
(Fedora, Debian's GNOME) shows nothing without an extension.

- **Proposal:** an in-process StatusNotifierItem published over D-Bus from the JVM, with a short menu
  (Open, Pause sync, Quit). The closer precedent is Windows's in-process Compose `Tray` fallback
  (`desktop-windows-port.md` D5), not a third native agent. Both existing agents are meant to be thin
  renderers of bridge state, and a third language multiplies that cost.
- `DesktopShellSupport` must report the tray only when a StatusNotifierWatcher is actually present on the
  session bus, so close-to-tray never hides Control on a desktop that cannot show it.

> **As built (2026-11-29): the tray, ahead of the rest of L5.** `LinuxStatusNotifierTray`
> (`control-shared`, desktop) publishes the item and its `com.canonical.dbusmenu` menu from Control's own
> process, through **dbus-java 5.2.2** (MIT, pure Java, `slf4j-api` its only dependency, the JDK's own
> unix-socket channel as transport). The D-Bus interface types are Java files beside it
> (`lifecycle/sni/*.java`): dbus-java reads each signature from reflected generics, and Kotlin's variance
> turns `Map<String, Variant<*>>` into a wildcard type it cannot map.
> - **When it is on.** `DesktopShellSupport.statusNotifierTray` is true only on Linux with a watcher on
>   the session bus at startup (`StatusNotifierHost.present()`). AWT is not asked (§8.1). The session
>   bus is asked on the main thread before the first frame, never in a composition. ⚠ The watcher
>   alone decides this, not its host: KDE's watcher is up before its panel registers as a host, and
>   asking for the host here would leave a Control started at login with no tray for the whole run.
> - ⚠⚠ **A watcher is not a host.** The watcher keeps the list of items and a host draws them. On KDE
>   they are two processes, and a watcher with no host (the panel's tray removed, or the daemon started
>   by a KDE program under another desktop) accepts a registration that nothing shows. So `hosted`
>   also needs the watcher's `IsStatusNotifierHostRegistered`, read after each registration and again
>   on the watcher's two host signals. While the item is not hosted and a watcher is there, the
>   registration is also tried again once a second, because the one sent when a watcher returns can
>   fail. *Measured*: Ubuntu's AppIndicator extension answers `true`. ⚠ *Not verified* on KDE.
> - ⚠⚠ **The host can leave while Control runs.** `hosted` turns false when the watcher's name loses its
>   owner, its host leaves, or the bus connection is lost, and closing the window hides it only while
>   `hosted`. The item registers again when a watcher returns, and a registration reply that crosses
>   the watcher's departure is dropped rather than believed. A hidden window is brought back once the
>   host has **stayed away for 5 s with the screen in use** (`awaitTrayHostGoneForGood`).
> - ⚠⚠ **GNOME's host leaves at every blank screen and every lock.** The shell switches its extensions
>   off while its screen shield is up, the AppIndicator extension among them, and the watcher's name is
>   gone until the shield is down (*measured*: `org.gnome.ScreenSaver.SetActive true` takes the name
>   away, `false` brings it back). The first build showed the hidden window for that, so Control was on
>   screen after every lock. The 5 s therefore count only while `org.gnome.ScreenSaver.GetActive` is
>   false, and start again when it is true (`showWindowWhenTrayHostIsGone`). A shell that does not
>   answer neither counts nor resets, for up to 30 answers in a row. *Measured* with the fix: a Control
>   closed to the tray stays hidden through 30 s of screen shield and its item is registered again
>   afterwards; with the extension disabled by hand the window is back within 10 s. ⚠ The shield was
>   raised and lowered with `SetActive`, since this VM has the lock switched off. *Not verified*: a
>   real idle blank, and a lock with a password unlock, after which the extension may take longer to
>   return than the 5 s allow.
> - **What it shows.** The three actions of the other two trays, with *Open Control* also on `Activate`.
>   The icon goes as `IconPixmap` at 22, 24, 32 and 48 px, dimmed with pause bars while sync is paused;
>   `NewIcon`, `NewToolTip` and `LayoutUpdated` make the host read it again.
> - **The menu is the flyout** (2026-11-30). Ubuntu's host opens only the menu on a click (§8.1), so the
>   menu carries what the other trays show in theirs: a state line on top (the `getSyncState` code, in
>   the macOS agent's words), then up to four recent events under *Recent*, then the actions. The two
>   information rows are disabled; an event row opens Control. Both are read in this process from what
>   the bridge methods answer (`ControlSyncState`, `recentEvents`), polled every 10 s like the agents.
>   ⚠ No app launcher yet: a Linux app has nothing installed to launch until L3 packages it.
>   ⚠⚠ Event text is free text in a dbusmenu label: a single `_` there is an access-key marker and is not
>   drawn, so each is doubled (`ControlTrayModel.menuLabel`), control characters become a space and the
>   cut counts code points. Each poll is bounded at 15 s, the Windows agent's bridge timeout: a read that
>   hangs or throws empties the two information parts rather than leaving the last state on screen
>   (`TrayStatusPoller`). The read runs on a thread of the poller's own and the caller waits on a
>   `Future`, so the bound holds for a read stuck where an interrupt does not reach; while that read
>   is still out, later polls show nothing and start no second read behind it.
> - *Measured* on the VM of §8 (Ubuntu 24.04.5 arm64, Wayland session, developer-mode run): the icon and
>   the menu draw; *Pause sync* flips the row to *Resume sync* and dims the icon; closing the window hides
>   it with the process alive and *Open Control* brings it back; disabling the AppIndicator extension
>   while the window is hidden brings the window back, and enabling it again registers the item again;
>   *Quit Tenshu Control* exits cleanly.
> - ⚠ **A session-bus item has no peer gate.** Any program of the same user can call it, so it can open
>   the window, flip the pause switch or quit Control. That is no more than the same user can do with a
>   signal or the settings file, and the item returns no data and takes no path. ⚠ *Not verified*: under
>   a sandboxed channel (§5.2, §5.3) the app needs permission to reach the watcher at all.
> - **Tests.** `ControlTrayModelTest` (menu, icon, pixel order), `LinuxStatusNotifierTrayTest` (a private
>   `dbus-daemon` with a stand-in watcher as a second peer: registration, properties, menu clicks, the
>   pause rewrite, a host leaving and returning, a host leaving mid-registration, the bus dying, a tray
>   closed before it starts; it skips by name off Linux), and the Linux cases of `DesktopShellSupportTest`.
> - ⚠ **Limits of this build.** The transport reaches `unix:path=` bus addresses only. The address is
>   found the way the key store finds it (`SessionBusSecretService.sessionBusAddress`): the session's
>   variable, else the user bus under `XDG_RUNTIME_DIR`, so a session that offers its bus only as an
>   abstract socket uses the user bus where there is one. Whether a tray is composed at all is decided
>   once, at startup: a Control started at login before the shell's tray host is up has no tray for
>   that run. ⚠ A Control asked to start hidden shows its window when no tray is available, since
>   nothing could bring a hidden one back.
> - **Owed.** KDE, an Xorg session, x86-64 and a packaged build. ⚠ *Not verified*: Plasma 6 on Wayland
>   may raise a window on `Activate` only for an item that implements `ProvideXdgActivationToken`, which
>   this one does not. dbus-java now also rides in the macOS and Windows packages, where nothing calls
>   it. Notifications (§3.5) are not built; they need a connection of their own or a shared owner
>   for this one. Start at login is built (§3.3, *As built*) and opens the window.

### 3.5 Notifications

`org.freedesktop.Notifications` over D-Bus, which every mainstream desktop implements. Scheduled
reminders fire from the resident Control, which has to be running anyway.

### 3.6 Wayland

Compose Desktop draws through X11, so on a Wayland session it runs under XWayland (*measured* for CMP
1.12.1 on Ubuntu 24.04 arm64, §8). L0 checks fractional scaling, input methods, drag-and-drop from the
file manager and clipboard on both an Ubuntu Wayland and an Xorg session.

### 3.7 Drive in the file manager (later)

Linux has no counterpart to File Provider or the Cloud Files API. A FUSE mount served by Control is the
likely route and is a separate track like Windows §7, with its own threat-model entry, since it puts
plaintext behind a mount point other processes can read. Not part of the first release. The design, phases
F0 to F4, is [`desktop-linux-file-manager.md`](desktop-linux-file-manager.md).
*As of 2026-12-07* F0 to F5 are built there (F5: the packaged run), off by default (F-D3); the heading's
"later" is history.

---

## 4. Install location and lockstep, why D3 and D4

### 4.1 The install directory is what protects the gate

This is `desktop-windows-port.md` §4.1 restated for Linux. A jpackage app is a launcher, a bundled runtime,
jars and a `.cfg`. If the same user can write any of them, they can run their own code under our path and
pass any path-based check. A `.deb` installs under `/opt` as root, so only an administrator can change what
runs there, and `apt` verifies each package against the repository's signed index before it is installed.
An AppImage, a tarball or a `~/.local` install has no such property, so they are excluded on every
channel (D4), not just deferred.

⚠⚠ **Native libraries unpacked at run time undercut this.** The apps' SQLite driver (`androidx.sqlite`'s
bundled one; `sqlite-jdbc` is only in the servers), Skiko and ONNX Runtime extract their `.so` files into
a user-writable temp or home directory and `dlopen` them from there. §8 measured the first into `/tmp` and
the second into `~/.skiko`. That is code the same user can swap, outside `/opt`. The package must ship
them pre-extracted under `/opt/tenshu/<app>/lib` and point each library at that path, as
`desktop-macos-distribution.md` §2.4 option 3 already requires for the store build. Part of L3, and
built: §13.1.

### 4.2 One package per app, lockstep by dependency

macOS and Windows ship each app as its own package and live with a Control the store has not updated yet
(`desktop-macos-distribution.md` §2.12). On Linux the package manager can do better: each app's `.deb`
declares `Depends: tenshu-control (= <version>)`, so `apt` installs and upgrades the suite together or not
at all. ⚠ The version must be the **suite version**, bumped together for every app, as on the other
desktops. ⚠⚠ Publishing must be **atomic**: every package of a version goes into `pool/` first, then one
signed `Release` swap makes them visible together. Otherwise `apt upgrade` sees a half-published suite and
holds Control back.

- **Package names:** `tenshu-control`, `tenshu-drive`, …; app ids for desktop files and D-Bus follow
  reverse DNS, **all lowercase**: `app.tenshu.control`, `app.tenshu.drive` (decided 2026-12-01). The
  specifications disagree on the last element: AppStream "strongly encourage[s]" lowercase and Flatpak
  recommends it, the Desktop Entry spec and the D-Bus guidelines write it in CamelCase. Lowercase is
  what the metadata validators ask for, and it is how every other Tenshu identifier is spelled. The
  keyring item's schema follows: `app.tenshu.control.WrappingKey`.
  *Measured* on the VM of §8 with Control, Drive and Maps repackaged: `appstreamcli validate` accepts
  the three with no remark (the capitalised ids drew a pedantic one each), and GNOME matches the
  windows to `app.tenshu.control.desktop` and `app.tenshu.drive.desktop`.
  ⚠ Package names and app ids are permanent once published, the Linux twin of a bundle id or an
  UpgradeCode.
- **Desktop integration:** a `.desktop` file, a hicolor icon set and an AppStream MetaInfo file per app,
  so Ubuntu's App Center and GNOME Software describe it properly when installed.
- **Uninstall:** `apt remove` leaves the home directory alone, which is correct and what every
  Linux package does. An in-app "Remove Tenshu from this PC" was planned here and dropped for Linux:
  §13.5 has the reasoning and what stays behind.

---

## 5. Distribution channels

### 5.1 First: our own signed APT repository (D2)

- A static repository (`dists/`, `pool/`) in the existing release bucket behind `releases.tenshu.app`,
  signed with a dedicated repository key held like the Android and macOS keys.
- Users install it with a keyring under `/etc/apt/keyrings/` and a deb822 `.sources` file scoped to that
  keyring with `Signed-By:`, never a key added to the global trust store. The download page gives the
  commands. From then on the `tenshu-archive-keyring` package keeps that key current (§15.4).
- Updates then arrive through `apt upgrade` and Ubuntu's Software Updater with no updater of our own.
- ⚠ App Center lists Debian packages once they are installed but does not browse third-party repositories
  (*External*, [Ubuntu 26.04 packaging guide](https://computingforgeeks.com/ubuntu-2604-snap-flatpak-apt-guide/)),
  so discovery comes from our website, not from the store.

### 5.2 Later: Snap Store

Snap is what Ubuntu's App Center browses, so it is the reach play on Ubuntu. Strict confinement changes
the gate. A snap's process carries an AppArmor label the kernel assigns (`snap.tenshu-drive.drive`), which
is a stronger identity than a path and readable over the socket. Classic confinement needs a manual store
review. ⚠ *Not verified*: whether the AppArmor label is reachable through `SO_PEERSEC` from a JVM, and
whether two strictly confined snaps can share a socket directory at all (snap interfaces). This is its
own phase, with its own gate arm.

### 5.3 Later: Flatpak, our own remote before Flathub

Flatpak reaches Fedora, the immutable distributions and the Steam Deck. Two things make it harder than it
looks:

- **The sandbox splits the suite.** Each Flatpak runs in its own pid namespace with a private view of the
  file system, so Control cannot read a client's `/proc` entry the way §3.1 does, and the apps need a
  shared socket location explicitly granted. ⚠ *Not verified*: the likely answer is a single Flatpak
  (`app.tenshu.tenshu`) carrying Control and the apps as extra exported desktop entries, which makes the
  first-party apps one trust domain, the same choice iOS made (threat model A4, Decision C). That trades
  away per-app least privilege, and the threat model would have to record it.
- **Background sync, keys and tray become portal calls**: the Background portal for autostart, the Secret
  portal for the wrapping key, the document portal for Synced Folders outside the sandbox.

**Flathub is a poor fit today** (*External*, [Flathub requirements](https://docs.flathub.org/docs/for-app-authors/requirements),
read 2026-11-22; the policy was revised in September 2026, per
[GamingOnLinux](https://www.gamingonlinux.com/2026/10/flathub-walked-back-their-generative-ai-ban-replaced-with-a-disclosure-policy/)):

- AI-generated code must be disclosed, and reviewers may reject an app for its extent. Much of this
  repository is agent-written.
- The manifest itself must contain no AI-generated or AI-assisted content, and AI tools or agents must not
  open or automate the submission PR. **The maintainer would have to write and submit it by hand.**
- Everything builds from source with no network during the build, including every Gradle dependency of
  this KMP graph. That is a large one-off job.
- Static permissions must be minimal, with portals mandatory where one exists.

A self-hosted Flatpak remote (`.flatpakref` on our site) avoids all of that and still reaches every distro
with Flatpak installed. Flathub is revisited once the suite is stable and the policy has settled.

### 5.4 Not planned

| Channel | Why not |
|---|---|
| Official distro repositories (D6) | Release cadence cannot follow the suite lockstep, and distro policy generally expects shared system libraries rather than a bundled JVM (*Not verified* per distro). |
| AppImage, tarball (D4) | User-writable, so the gate cannot hold, and no update path. |
| AUR | Welcome as a community package, unsupported. It repackages our `.deb`, so it inherits the gate. |

---

## 6. Phases

| Phase | Work | Exit |
|---|---|---|
| **L0** | Spike: a developer-mode `run` of Control and Drive on Ubuntu 24.04 and 26.04, in a VM, on Wayland and Xorg. List what breaks (§2 natives, §3.6). | A measured list in this doc, replacing the *Not verified* markers it answers. |
| **L1** | Linux gate lane. It starts from what exists: `android.yml` already runs `./gradlew check` on `ubuntu-24.04`, which covers the KMP desktop and JVM tests, and `desktop-ipc.md` §3 records Unix-socket tests that once failed only there. CI is dark for cost, so the lane is first a local script over a Linux VM or container, then a workflow when CI returns. | `run-gate.sh`'s desktop tasks green on Linux, with tests that only hold on macOS skipped by name. |
| **L2** | Platform: the peer gate's both halves (§3.1) and the Secret Service key store (§3.2). Threat-model amendment in the same PR. | Packaged Control and Drive, strict gate: pair, restart, still paired. |
| **L3** | Packaging: `targetFormats(Deb)`, `/opt/tenshu/<app>`, desktop files, icons, MetaInfo, the exact-version dependency and atomic publishing (§4.2), native libraries pre-extracted under `/opt` (§4.1), `-XX:+DisableAttachMechanism` (§3.1). | Install, upgrade and remove on a clean Ubuntu 24.04 VM. |
| **L4** | Release: the signed APT repository and a `scripts/linux-release.sh` that publishes the suite into it, plus the download page. | A tester outside the project installs from the instructions and gets the next version through Software Updater. |
| **L5** | Resident polish: XDG autostart (§3.3), StatusNotifierItem tray (§3.4), notifications (§3.5). | Control survives logout and login, and the tray shows on Ubuntu GNOME and KDE. |
| **L6** | The other desktop apps join the repository, then arm64, then Snap and Flatpak as separate assessments (§5.2, §5.3). | Each channel lands with its own gate arm and threat-model entry. |

> **L1 as built (2026-11-29).** `scripts/run-gate.sh --linux` is the lane: every `desktopTest` and
> `jvmTest` and the `test` of the pure-JVM modules, with the gate's own executed-task floor, failing-test
> list and module-loss ledger (`docs/testing.md` §7a.0).
> - *Measured* on Ubuntu 24.04.5 x86-64 (kernel 6.18 in a cloud microVM, glibc 2.39, JDK 17 and 25, as
>   root, no display): **102 test tasks executed, 2113 test classes, 15,146 tests, 0 failed.** Nothing
>   had to be fixed in product code. The 2026-11-13 run (`tech-debt.md`, "Every JVM test on Linux") had
>   already found the Unix-socket refusal and the two test defects; this is the first run through Gradle
>   itself, and the first on x86-64.
> - ⚠⚠ **Green was hiding 56 tests that checked nothing.** The macOS-only and Windows-only tests began
>   with `if (!mac) return` and reported *passed* on Linux. They now skip with `assumeTrue`, and the lane
>   ends by naming every skipped test and why (67 on this host: those 56, six Windows-ACL and POSIX
>   cases that already skipped properly, and five `@Ignore`d ones). No test was deleted and no assertion
>   changed. A platform-only test written with an early `return` cannot appear in that list.
> - **Sandbox, not Linux:** the two Android host-test tasks that use Robolectric fail in the cloud
>   sandbox with HTTP 429 from Maven Central (`tech-debt.md`, same entry). They are not part of this lane.
> - ⚠ The lane's commerce Postgres suites need `COMMERCE_TEST_DATABASE_URL` or Docker, like the full
>   gate. Measured against the sandbox's own PostgreSQL 16.
> - **Not verified here:** arm64, Ubuntu 26.04, a non-root user, and anything with a display. No test in
>   the lane opens a window, so a green lane says nothing about §3.4–§3.6. The workflow for when CI
>   returns is not written.

---

## 7. Open questions

- **Q1.** Is a path-based gate with the residual of §3.1 acceptable for a public release, or should Linux
  ship only once a sandboxed channel gives a kernel-assigned identity? This doc recommends shipping the
  APT channel with the residual documented, because the alternative is no Linux release for a long time.
- **Q2.** Whether the repository key should be a new key or an existing release key. A new key keeps the
  blast radius of a Linux mistake to Linux.
- **Q4.** Should the gate judge the process that **writes each frame**, not the one that connected? The
  kernel's credentials follow the connecting process through an `exec`, so a process can connect, leave
  the socket with a child, and `exec` our launcher (§12.3). Closing that means `SO_PASSCRED` on every
  frame, a transport change. Not built; the threat model carries it as an accepted residual.
- **Q3.** Which desktop apps join in L6, and in what order. Photos and Timeline lean on platform media and
  location features that have no Linux backend yet. §10 measures what Maps and Photos owe.
  ⚠ All ten are packaged now (§13.7), which settles that they build and start, not that they are
  ready to be offered: the question stands for what a release contains.

---

## 8. L0 findings, first pass (measured 2026-11-29)

*Measured* here means observed on this machine: Ubuntu 24.04.5 LTS **arm64** (kernel 6.8.0-142, glibc
2.39, GNOME Shell 46.0) in a Lima `vz` VM on an Apple-silicon Mac, OpenJDK 25.0.5.1 as the app runtime,
master at `238dc2a64` (also the commit every *Read* in this section was taken at). Two kinds of run: one
plain `./gradlew :control-desktop:run`, taken no further than the welcome screen because it points at
production; then everything else through `scripts/run-control-desktop-local-commerce.sh` (billing mock
off, a data root and socket directory of its own) against `scripts/local-commerce-stack.sh` in the same
VM, with Drive started by `:drive-desktop:run` on the same `TENSHU_DATA_DIR` and `TENSHU_IPC_DIR`.
⚠ **This is not D1's target architecture**: it says nothing about x86-64, and nothing about Ubuntu
26.04. Both are still owed, as is real hardware.

**What works**

- **Control and Drive build and run**, on a Wayland session and on an Xorg session. Control reaches its
  home screen through *Start fresh on this device*; Drive connects over the AF_UNIX socket, lists, and
  uploads a 3.8 MB JPEG with a rendered thumbnail.
- **On Wayland both run through XWayland** (§3.6): Mutter reports each window as an X11 client.
- **Natives that loaded** (§2): Skiko (`libskiko-linux-arm64.so`, extracted to `~/.skiko`), the bundled
  `androidx.sqlite` JNI driver (extracted to `/tmp`), and `sqlite-jdbc` in the relay and the mail
  server. ⚠ ONNX Runtime and the video codecs were **not** exercised in this pass; the image path (JPEG
  decode, thumbnail) was. (ONNX Runtime since: §10.1.) ⚠ §2 names `sqlite-jdbc` as the apps' SQLite; it is the servers'. The apps' driver is
  the one that lands in a world-writable `/tmp`, which is §4.1's hazard in a worse place.
- **The file picker is the native GTK chooser** (AWT `FileDialog`), and it opened and returned a file.
  ⚠ *Read, not run*: **Folder upload** opens the same `FileDialog` and relies on
  `apple.awt.fileDialogForDirectories` to pick a directory (`apps/drive/drive-desktop/.../Main.kt`), a property
  only macOS honours. It probably cannot select a folder on Linux; L0 has to try it.
  **Confirmed 2026-12-12, and fixed**: GTK's chooser opened in file mode, where Open on a folder only goes
  into it. Folder upload now asks the XDG Desktop Portal (`FileChooser.OpenFile`, `directory: true`) over
  dbus-java (`LinuxFolderPicker`), and falls back to Swing's `JFileChooser` in directory mode where there is
  no session bus, no portal, or a FileChooser below version 3 (which ignores `directory`). Both routes
  returned the folder in the VM (portal version 3). ⚠ dbus-java needs `jdk.security.auth`, so Drive's
  build now lists it, as Control's does: on Linux Drive runs on Control's shared runtime (§14.2), which
  has it, and Drive's own module set must stay within Control's. ⚠ The portal dialog has no parent
  window, so it is not modal to Drive's: Drive ignores *Folder upload* while one is open, or a second
  dialog would upload twice. ⚠ The Swing fallback runs only when nothing was shown. A portal dialog that
  was shown and then failed (or timed out, and is then closed) reports an error, never a second dialog.
- **The socket directory is tightened to `700`** at start, as §2 reads. Seen on the plain run, where no
  script had set the mode first: `[ipc] tightened socket directory ~/.tenshu from rwxrwxr-x to rwx------`.
- **The session offers what §3 needs**: on a default Ubuntu 24.04 desktop the session bus carries
  `org.kde.StatusNotifierWatcher` (the AppIndicator extension is enabled by default),
  `org.freedesktop.secrets` and `org.freedesktop.Notifications`.

**What breaks, or is wrong**

- ⚠⚠ **Both halves of the peer gate take the macOS path, as §1 reads.** Control logs
  `peer unattested: getsockopt(LOCAL_PEERTOKEN) failed (rc=-1)` for each client, and Drive logs
  `the server is not Tenshu Control: getsockopt(LOCAL_PEERTOKEN) failed (rc=-1)`. Only developer mode
  admits them: `-Dtenshu.release=false` outside a jpackage launcher, which is what `run` sets. (The log
  line cites threat model A16; the switch that fired here is this build-time one.)
- ⚠⚠ **A restart loses the key but keeps the data, and Control does not say so.** After stopping and
  starting Control it shows *Welcome to Tenshu* again. Choosing *Start fresh* then gives a new device
  identity over the **old** local rows: Drive lists the earlier upload, while Control reports the earlier
  outbound blocks as undecryptable (`PendingBlockRestamper: … 9 left untouched (undecryptable …)`). That
  is §1's "loses its pairing on every restart", seen from the user's side, and it is worse than a clean
  reset because the two halves disagree.
- ⚠⚠ **Onboarding promises what Linux cannot keep.** The *Protected by your device* screen says the keys
  are in "this device's secure storage" and that syncing continues "even after a restart". With
  `NoWrappingKeyStore` neither is true. §3.2 plans a notice in Settings; this screen needs a Linux
  variant too, or L2's key store has to land before anyone outside the project sees it. *Read*: the seam
  exists and nothing uses it, `DesktopMasterKeyStore.isPersistent()` is called only by tests.
- ⚠ **The window class is `java-lang-Thread`** for both apps, so GNOME shows a generic icon and cannot
  match the window to a `.desktop` file. L3 has to set the AWT application class name and a matching
  `StartupWMClass`. Done: §13.4.
- ⚠ **Skiko cannot create a GL context** (`RenderException: Cannot create Linux GL context`, on Wayland
  and on Xorg) and falls back to its next renderer. **Explained 2026-12-15:** the VM's only OpenGL is
  Mesa's `llvmpipe`, and Skiko refuses `llvmpipe` and `virgl` by name with that same message. GLX hands
  out contexts there. A machine with a real GPU driver gets OpenGL (`photos-places-map.md` §6.1).
- ⚠ **A developer-mode `run` points at the production relay** unless `TENSHU_RELAY_URL` or
  `-Dtenshu.relayUrl` is set (`PlatformProxyModule`, desktop). Not Linux-specific, but an L0 run that
  presses *Start fresh* without the local stack registers a device there. Use
  `scripts/run-control-desktop-local-commerce.sh`.
- ⚠ **A local-only realm still attempts content `PUT`s.** With sync never turned on, Control logged
  `file-content chunk PUT failed … 401 Unauthorized` against the enforcing local relay for the upload.
  The refusal is what an enforcing relay owes a device with no account; the attempt is the finding. Not
  Linux-specific and *not investigated*: worth a look, because the *You're set up* screen says "Nothing
  leaves this device".
- No tray icon, as expected: `DesktopShellSupport` offers none on Linux (§2), so Control never asks for
  one and this run says nothing about §3.4. §8.1 measures the ways to get one.

**Building on Linux at all** needs JDK 17 and JDK 25 and an Android SDK path just to configure
(`docs/how-to/claude-web-environment.md` names the same JDKs and the same SDK requirement). ⚠ Only the
Android platform directory was provided, with no build-tools, and no Android task was run. *Not verified*:
whether Android's Linux build-tools run on arm64 at all.

**Still owed for L0's exit:** x86-64; Ubuntu 26.04; real hardware (GL, fractional scaling); input methods;
drag-and-drop from the file manager; clipboard; video (§10.2; ONNX Runtime is answered in §10.1); and the
keyring question of §3.2. ⚠ On that last one, this pass had a first observation only: this VM logs in
automatically with no password, and PAM reports `gkr-pam: couldn't unlock the login keyring`. The repeat
it asked for, with a real password login and with auto-login for a user who has one, is §9.6.

### 8.1 Tray options on Ubuntu (measured 2026-11-29, same VM, Wayland session)

Two throwaway probes, each drawing a magenta disc with a three-item menu: a single-file Java program
using `java.awt.SystemTray`, and a Python script publishing a bare `org.kde.StatusNotifierItem` with a
`com.canonical.dbusmenu` menu through Gio. The shell side is Ubuntu's default
`gnome-shell-extension-appindicator` 58, with its `legacy-tray-enabled` setting at the default `true`.

| Option | What Ubuntu 24.04 does with it | Verdict |
|---|---|---|
| **AWT `SystemTray`** (what Compose's `Tray` uses) | `SystemTray.isSupported()` is `true` and the icon **appears**, through the extension's legacy-tray support. But it is **clipped to one quadrant on an opaque light square** at every size tried (22, 24, 48 with auto-size), and the menu is the unstyled AWT popup. Left click delivers `ActionEvent`, right click opens the menu. | Works, looks broken. Not shippable. *Not verified*: it should vanish wherever the extension or its legacy option is off. |
| **StatusNotifierItem over D-Bus** (§3.4's proposal) | The icon renders cleanly from `IconPixmap` alone, so **no icon-theme file has to be installed**. The menu is drawn by the shell in its own style. Left click opens the menu (`Event(0, "opened")`, then `Event(id, "clicked")` for the chosen row); **double click calls `Activate`**; middle click calls `SecondaryActivate`. | ✅ The one to build. |
| **`libayatana-appindicator3` through FFM** | Not tried. The library is installed by default (`0.5.93`), but it needs a GTK main loop in our process and a JDK-25 module. | Only if the D-Bus route fails. |
| **A native helper process**, as on macOS and Windows | Not tried. | Rejected in §3.4: a third language for a thin renderer. |

What this fixes for the design:

- **"Open" belongs on double click and in the menu, not on left click.** Ubuntu's extension always opens
  the menu on a single left click, so a flyout-on-click like the macOS and Windows agents is not
  available here. *Not verified* on KDE, where a left click calls `Activate` directly.
- **The menu has to be `com.canonical.dbusmenu`**: `GetLayout`, `GetGroupProperties`, `AboutToShow` and
  `Event` were all called. A StatusNotifierItem with no menu was not tried.
- **`DesktopShellSupport` can ask the bus, not AWT.** `SystemTray.isSupported()` answers `true` here for
  the tray that renders badly, so it must not be what switches the Linux tray on. The honest test is an
  owner for `org.kde.StatusNotifierWatcher` on the session bus, as §3.4 says, re-checked when that name
  changes owner (the extension can be disabled while Control runs).
- **The D-Bus client is shared with the key store** (§3.2) and notifications (§3.5), so the library
  choice is made once, in whichever of the three lands first.

---

## 9. L2 as built: the key at rest (2026-11-29)

The §3.2 half of L2. The peer gate (§3.1) is separate work, and L2's exit (*packaged Control and Drive,
strict gate: pair, restart, still paired*) needs both, so it is **not** met by this alone.

### 9.1 The binding: the Secret Service over D-Bus, through `dbus-java`

`SecretServiceWrappingKeyStore` (`control-shared-proxy`, `desktopMain`) talks to
`org.freedesktop.secrets` on the session bus with
[`dbus-java`](https://github.com/hypfvieh/dbus-java) 5.2.2 and its
`dbus-java-transport-native-unixsocket`.

| Question | Answer |
|---|---|
| Why not libsecret through FFM | FFM needs JDK 22 or later, and the store lives in `:control-shared-proxy`, a JDK-17 module. It would also mean driving GLib and GObject by hand from FFM and a run-time dependency on `libsecret-1.so.0`. The D-Bus API is the interface libsecret itself speaks, so nothing is lost. |
| Why not a hand-written D-Bus client | That is the wire marshalling and the SASL handshake written afresh on the key path. The tray (§3.4) also needs to *export* objects, which a minimal client would have to grow. |
| Licence | MIT. Copyright lines are in `config/oss-licences/copyrights.json`; the jars carry no licence file. |
| Maintenance | 13 releases since 4.0.0 on Maven Central; the latest, 5.2.2, was built 2026-09-26. Needs Java 17, which the shared modules already are. |
| Transitive dependencies | `slf4j-api` only, already on the desktop graph. The two jars are about 390 KB together. |
| How it reaches the bus | The JDK's own AF_UNIX channel (`UnixDomainSocketAddress`, JEP 380). No JNI and no native library of its own. It authenticates with SASL `EXTERNAL`, taking the uid from the JDK's `com.sun.security.auth.module.UnixSystem`. |
| Limits that follow | No file-descriptor passing and no abstract sockets. Neither is needed: Ubuntu's session bus is `unix:path=$XDG_RUNTIME_DIR/bus`. An address list with only `unix:abstract=` entries falls through to the user bus at `$XDG_RUNTIME_DIR/bus` where that exists, and is no bus otherwise. |

⚠ **L3 owes one line for this:** `UnixSystem` is in the `jdk.security.auth` module. A jlink runtime
image without it fails at class load. The store catches that and runs in memory, so the symptom would be
a packaged Control that forgets its key again, with `the D-Bus client could not load` on stderr.

⚠ `:hub` depends on `:control-shared-proxy`, so the two jars reach the hub's runtime classpath too. The
hub never constructs this store (it keeps `FileWrappingKeyStore`).

**The tray and notifications (§3.4, §3.5) use the same library.** §8.1 asked for the D-Bus client to be
chosen once, by whichever of the three landed first; this is that choice. What §8.1 measured the tray to
need is an exported `org.kde.StatusNotifierItem` with properties, an exported `com.canonical.dbusmenu`,
and a watch on who owns `org.kde.StatusNotifierWatcher`. *Read* in the library, not run: it exports
objects (`exportObject`), serves properties, and delivers `NameOwnerChanged`.
⚠ They need a connection that stays open; the key store opens one at start and closes it again, on
purpose, so nothing of the key path stays resident on the bus.

**How the key crosses the bus: Diffie-Hellman where offered, plain otherwise.** The spec's
`dh-ietf1024-sha256-aes128-cbc-pkcs7` session (the 1024-bit group of RFC 2409, HKDF-SHA256, AES-128-CBC)
is implemented on JDK crypto alone and is what GNOME Keyring negotiates. ⚠ It buys one thing: the key
does not appear in a capture of the session bus (`dbus-monitor`, a trace attached to a bug report). It is
unauthenticated, and any process in the session can open its own session and ask for the item, so it is
not a boundary (threat model T-C-17, Linux). A provider that answers `NotSupported` gets `plain`, which
is no worse against anyone who can already ask. ⚠ Providers differ on padding a shared secret that begins
with a zero byte, about one exchange in 256; such a session is dropped and another opened.

### 9.2 The rules the store keeps

These answer two of §8's findings as far as a key store can: the restart that lost the key, and the
onboarding step that promised what Linux could not keep. The third, a new identity over old rows, is
§9.4. (§8 reads `DesktopMasterKeyStore.isPersistent()` as a seam nothing used; `keyAtRest()` beside it
is now what Settings and onboarding read.)

- **A locked keyring is not "no key yet".** A locked keyring hides what it holds. The store asks the
  service to unlock, which raises the desktop's own password prompt, and waits up to two minutes. A key is
  minted only when the service answered, the default keyring is open and no item under our attributes
  holds a key. Anything short of that (no service, no default keyring, a prompt dismissed or unanswered,
  a failed call) gives no key: the launch runs in memory and the item, if there is one, is as it was.
- **Nothing is replaced or deleted by a start.** A new key is added with `replace = false`. This is the
  failure the macOS notes in `scripts/run-control-desktop-local-commerce.sh` describe (a Control that
  cannot read the shared item replaces it), made impossible by construction instead of by naming.
- **The oldest key wins, and a key is used only once the keyring hands it back.** Two Controls racing on
  a first run both add an item and both end on the same key, as long as each one's search after its own
  write sees both items and the provider's item paths sort the same for both (GNOME Keyring's do; a
  provider with random paths and two writes in one second could split them). ⚠ That is the rule of a
  first run only, and the instance guard keeps two Controls off one data root in the first place.
- ⚠⚠ **Saved secrets are the witness** (`KeyWitness`, added after a second review). `secrets.enc` is
  authenticated, so it tells this device's key from any other and a set-up device from a new one. Once
  it exists:
  - the key is the one that **opens it**, whichever item is oldest;
  - **no keyring to ask** (no session bus, a provider that is not running, a D-Bus client that could not
    load) is `KEYRING_UNREADABLE`, not `NO_KEYRING`. Before, a set-up device started from a shell with
    no bus got the plain Welcome screen with *Start fresh* on it;
  - **an open keyring with no key that opens it** is `KEY_MISSING`, and **nothing is minted**. The
    key may be in another desktop's keyring (GNOME Keyring one day, KWallet the next), in a password
    manager's other database, or behind a read the provider answered with an empty secret. Before,
    the store minted a second key without a word, `secrets.enc` was moved aside as unreadable, and the
    first desktop's next launch found no file to open;
  - **saved secrets that cannot be read from disk** (no permission, an IO error, something at that
    path that is not a file) prove nothing about any key, and read as `KEYRING_UNREADABLE`. "No key
    opens them" would be a guess, and the step it offers would move a good file aside.
  The file is read once at start, and that one read is what the key is proved against and what is
  loaded.
- **An item that opens but is not a key** (edited by hand, damaged) is left where it is and a new key is
  added beside it: one re-pair, as on Windows, never a device that can save nothing.
- **One item per data root.** The `service` attribute is `wrapKeyServiceFor`'s name, so a dev run with
  `TENSHU_DATA_DIR` never shares the installed app's key. ⚠ The attributes (`xdg:schema`
  `app.tenshu.control.WrappingKey`, `service`, `account`) are permanent once a build ships, like the
  package names of §4.2.
- **The OS selection is a `when` over every OS** (`desktopWrappingKeyStore`). Linux no longer arrives
  through an `else`.
- **A test never reaches a real keyring.** The connector is its own DI binding
  (`SecretServiceConnector`). The two integration harnesses that assemble the real desktop proxy module
  bind "no Secret Service", so a run on a developer's Linux desktop neither adds an item to their login
  keyring nor raises its unlock prompt. Only `SecretServiceIntegrationTest` talks to a real service, and
  only to items it names itself.
- **A service that answered and then failed is not "no keyring" either** (`KEYRING_UNREADABLE`): a
  keyring that locked between two calls, a read that was refused or timed out, or an item of ours with
  no default keyring beside it. The store mints nothing in any of them, and the screens treat them like
  a locked keyring, because the key may be there. Only a service that cannot be reached, or one with no
  default keyring and nothing of ours, reads as `NO_KEYRING`.
- ⚠ **One locked item is enough to run this launch in memory**, even when another, open keyring holds a
  readable key under our attributes. That is the cautious reading (the locked one may be the older
  key), and it is deliberate.
- ⚠ **The start waits on the keyring.** Up to 120 s per prompt, and an unlock prompt can be followed by
  one for creating the item. The wait is inside the proxy graph's construction, so the window paints
  after it. A screen that asked for the key state before that would block on it: nothing does today.
- **Honest copy.** `KeyAtRest` says whether the key is kept, and if not, whether there is no usable
  keyring or one that could not be opened. On Linux, Settings shows a row for either, and the onboarding
  step swaps its title and body. ⚠ macOS and Windows copy is unchanged **even in their own in-memory fallback**
  (`security` or DPAPI unavailable): that is the same untruth on those platforms and is owed its own
  change, with wording that does not speak of a keyring.

### 9.3 What was run, and what was not

*Measured* in a cloud container: Ubuntu 24.04.5 **x86-64**, no display, `gnome-keyring` 46.1 and `dbus`
1.14.10 under `dbus-run-session`, the keyring opened with `gnome-keyring-daemon --unlock`.

- `SecretServiceIntegrationTest` ran against that real keyring: mint and read back across two launches,
  an existing item surviving a new key, removal, and the Diffie-Hellman transfer (4 tests), then the
  locked keyring in its own pass (1 test).
- GNOME Keyring lists a locked keyring's items as *locked* in a search, refuses `CreateItem` in a locked
  keyring, and answers `Unlock` with a prompt. With no display its prompter exits and the prompt
  completes as dismissed within a fraction of a second, so a headless start does not wait two minutes.
- `dbus-run-session` gives a `unix:path=` address, which the JDK can open.

**Not verified:**

- A real desktop login, and Control itself restarting with its pairing intact. No Control was run here.
- The unlock prompt being **shown and answered**. Only the dismissed path ran.
- Whether the keyring is open at login with a password, and with auto-login for a user who has one (§3.2).
- A session with **no default keyring** at all. The store reports that as "no usable keyring" and does
  not offer to create one; whether that is the L0 VM's case is not known.
- KWallet (`ksecretd`), KeePassXC, and any provider without the Diffie-Hellman session.
- arm64, Ubuntu 26.04, and a packaged build (the `jdk.security.auth` note in §9.1).
- That a screen lock leaves the keyring open.

To repeat the test on a real desktop, from a terminal inside the session:

```bash
scripts/secret-service-test.sh
```

It adds and removes items of its own in the default keyring, never locks it, and fails unless four tests
actually ran. `scripts/secret-service-test.sh --private` is the throwaway-keyring run measured above.

### 9.4 A device that has rows but no key

L0 found this (§8): after a key loss Control shows *Welcome to Tenshu*, and *Start fresh on this device*
gives a **new identity over the old rows**. The key store makes the cause rarer on Linux, but does not
remove the state. It is reachable on every desktop:

- one launch with the keyring locked or unreachable (Linux), after which the next launch has the **old**
  identity back over whatever the keyless launch wrote;
- a keyring, Keychain item or DPAPI blob that is gone for good, where `secrets.enc` is kept aside;
- any build with no credential store at all.

The mechanism is the same each time: the landing check asks only whether the secret bucket has a realm
(`TenshuLandingStateRepository`, `SyncManager.residentOwnerId`), so a device whose bucket is empty looks
like a first run however much the object store holds.

**What should happen** (a recommendation, not built):

1. **The landing check also asks the store.** "No owner in the secret bucket" over an object store that
   holds rows, a queued outbound block or a cached device id is a fourth landing state, *this device has
   data but not its key*. It is not `FirstTime`.
2. **That state gets its own screen**, which says what happened and never offers a bare *Start fresh*:
   - *The keyring is locked* (`KeyAtRest.KEYRING_LOCKED`): unlock it and reopen Tenshu Control. Nothing
     else is offered first, because the key is most likely still there.
   - *Recover with the recovery phrase*, or *pair again from another device*: both rejoin the **same**
     realm, which is what makes the old rows and the queued blocks meaningful again.
   - *Erase this device's Tenshu data and start fresh*: runs the wipe *Forget this device* already has
     (`SyncManager.wipeLocalStore`) **before** genesis, behind a confirmation that names the data.
3. **A keyless launch writes nothing it cannot take back.** While the device is in that state the proxy
   should refuse new realm writes, so the one-launch case cannot interleave two identities.

The smallest guard that is clearly correct is a part of step 2: *Start fresh* **refuses to run genesis
over a non-empty object store** and says why, pointing at recovery, pairing and the wipe. It needs the
"store is not empty" probe of step 1 and no new flow. It is **not built**, because the probe and its
copy touch the landing path on every platform.

> **Built for the one case that is easy to reach (2026-11-30).** With a keyring that stayed locked or
> could not be read (`DeviceKeyStorage.KeyringLocked`), `WelcomeScreen` no longer opens on its three
> choices. It shows *Tenshu could not open your keyring*, says the setup is still there and how to get it
> back (quit, make sure the keyring is unlocked, reopen),
> and offers one deliberate step, *This device is new. Set it up anyway*, which then shows the choices.
> §9.6 measured why this one comes first: not answering the unlock prompt is all it takes to land here.
> ⚠ It is a notice, not the guard above: after that step *Start fresh* still runs over whatever the store
> holds, and the no-credential-store case is untouched.
>
> **Widened (2026-11-30, after a second review).** The same notice now also covers a set-up device
> with no keyring to ask at all, which the store reports as `KEYRING_UNREADABLE` once secrets are
> saved (§9.2). And the lost-for-good case has a screen of its own, `DeviceKeyStorage.KeyMissing`:
> *This device's key is not in your keyring*, where the key may be (another desktop, another password
> manager), and one deliberate step, *The key is gone. Set this device up again*. Only that step calls
> `DesktopMasterKeyStore.startOver`, which works in an order that loses nothing on a failure:
>
> 1. It asks the keyring **once more** with the saved secrets as witness. A key that opens them now
>    (the right database was opened meanwhile, a refused read is allowed this time) means the setup
>    is not gone: nothing is changed, and the screen says to quit and reopen.
> 2. It takes a key from the keyring with nothing to match: the oldest one there, or a new one.
> 3. Only then is the old `secrets.enc` moved aside, kept under another name, and this launch's keys
>    saved under that key. The choices appear.
>
> A step that did not start over stays on the notice and says why, since nothing would be saved.
> ⚠ It is still not the guard above: the object store's old rows stay, and *Start fresh* runs over
> them. ⚠ **A device whose keyring is gone for good has no way out inside the app**: saved secrets
> with no Secret Service to ask read as `KEYRING_UNREADABLE` on every launch, the deliberate step
> there sets the device up in memory only, and only removing `secrets.enc` by hand ends it. Nothing
> can be minted without a keyring, so the passphrase file of §9.5 is what would close this.
>
> *Measured* (the VM of §8, a developer-mode Control, two throwaway `gnome-keyring` instances on
> private session buses standing in for two desktops' keyrings):
>
> | Launch of a device set up against keyring A | What happened |
> |---|---|
> | With a session-bus address that leads nowhere | *Tenshu could not open your keyring*, not the Welcome choices. `secrets.enc` unchanged. |
> | Against keyring B, open and empty | *This device's key is not in your keyring*. Nothing added to B, `secrets.enc` unchanged, nothing moved aside. |
> | Against keyring A again | The home screen, set up as before. |
> | Against B, then *The key is gone. Set this device up again* | The old file kept as `secrets.enc.unreadable-…`, a key added to B, the Welcome choices; after setup and a restart against B, the home screen. |
>
> ⚠ `secrets.enc` exists from the first launch on, before any setup: Control mints its device key at
> start. So a device that was only ever opened once is in this state too, which is why the screen
> speaks of *saved keys from an earlier launch* and not of a setup. ⚠ *Not run against KWallet or KeePassXC*; the
> rules themselves are pinned over a fake keyring (`SavedSecretsWitnessTest`).

### 9.5 Still owed for §3.2

- ⚠ **An unanswered unlock prompt stays on screen** after Control has stopped waiting for it (§9.6).
  Nothing safe takes it down.

- The Argon2id passphrase file for a session with no Secret Service (A15, T-C-13).
- Creating a default keyring where the service has none.
- Nothing calls the store's `clear()` today, as on the other desktops, so the keyring item outlives
  the device and each explicit data root leaves its item behind (§13.5).
- The macOS and Windows in-memory fallback saying so (§9.2).
- The state of §9.4.

### 9.6 Measured on a real desktop (2026-11-30)

The VM of §8: Ubuntu 24.04.5 arm64, GNOME 46 on Wayland, `gnome-keyring` 46.1-2ubuntu0.2, a
developer-mode Control against the local stack. The maintainer set the VM user's password and typed it
where a prompt asked; nothing else was entered by hand.

| Case | What happened |
|---|---|
| **No login keyring** (a user with no password) | The service has only its `session` collection. `scripts/secret-service-test.sh` skips all its cases by name and exits 1. Control logs *no default keyring; secrets will not persist*, raises no prompt, and onboarding shows *This device will forget its keys*. |
| **Password login** | PAM logs `gkr-pam: unlocked login keyring`; the default alias is `login`, unlocked. The script runs 4 cases, 0 failed, and leaves no item behind. Control stores one item, *Tenshu Control device key*, writes `secrets.enc`, and after a quit comes back on its home screen with the same device id and no undecryptable block. |
| **Reboot, auto-login, user has a password** | PAM logs `no password is available for user` and `couldn't unlock the login keyring`. Control's start raises GNOME's own prompt (*Authentication required. The login keyring did not get unlocked when you logged into your computer*), before its window paints. Answered: Control comes back set up, same device id. |
| **The prompt is not answered** | After 120 s Control starts without its key, logs *the keyring is locked and was not unlocked*, and (as built now) shows the notice of §9.4. A later launch with the keyring open has the original device id back. |

⚠⚠ **`Prompt.Dismiss` must never be called on an unlock prompt.** The first build dismissed the prompt when
its wait ran out, and `gnome-keyring-daemon` aborted every time (three of three, once from a bare
D-Bus script with no Tenshu code):
`ERROR:daemon/dbus/gkd-secret-unlock.c:243:perform_next_unlock: assertion failed: (!self->current)`.
systemd restarts the daemon, the desktop shows its crash dialog, and a core dump of the keyring daemon
lands in `/var/crash`. The call is gone from `SecretPromptApi`, so nothing can make it.

What replaces it, each measured with the daemon surviving (same pid, no new abort):

- **Stop waiting and leave the prompt up.** Closing the connection afterwards does **not** take the
  prompt down; it stays until it is answered or cancelled.
- **Quit Control with the prompt up**, and **start it again** behind the leftover prompt.
- Answering the leftover prompt later opens the keyring for the next launch.

⚠ The prompt is GNOME's and never names Tenshu. *Not verified*: KWallet, and any desktop whose prompter
is not GNOME Shell's.

---

## 10. Maps, Photos and the AI features (measured 2026-11-30)

The VM of §8 (Ubuntu 24.04.5 **arm64**, GNOME 46 on Wayland), master at `89082c765`, a developer-mode
Control against the local stack, with `:maps-desktop:run` and `:photos-desktop:run` on the same data root
and socket directory. The realm held one photo, a JPEG uploaded through Drive. ⚠ One photo, one
architecture: nothing here says how fast indexing is, or that any of it holds on x86-64.

### 10.1 What works

- **Maps and Photos build, start, and are admitted by Control.** Maps draws its four tabs and its
  settings. Photos shows the grid, opens the photo full size in the viewer, and draws Collections
  (Favourites, Duplicates, Albums, Years, Trash).
- **A model installs.** Control's *Settings → Models* offers one model on Linux, *SigLIP base
  (multilingual)*, and it downloaded and installed (365.2 MB).
- **ONNX Runtime 1.22.0 loads on Ubuntu 24.04 arm64**, which answers §2's open marker for this
  architecture. With *Search photos by description* turned on and *Index now* pressed, Control logged
  `MediaIndexPass -> visited=1 … embedded=1 … embedFailed=0`, with `libonnxruntime.so` and
  `libonnxruntime4j_jni.so` mapped from `/tmp/onnxruntime-java<random>/`. ⚠ That is the same
  world-writable `/tmp` as §8's SQLite driver, so §4.1's pre-extraction has to cover it.
- **Search by description works in both directions.** In Photos, *water with clouds* returned the photo,
  labelled *looks like this*, and *invoice spreadsheet* returned *No photos match*. So the image encoder
  and the text encoder both run.

### 10.2 What Linux does not have

Each row is a feature that some other platform has. *Seen* means the absence was on screen or in the log
in this run; *Read* means it was taken from the code and not run.

| Gap | What happens on Linux today | What it needs |
|---|---|---|
| ⚠⚠ **Scheduled indexing never runs** (**since built**, §11) | *Seen*: the Models screen says *Runs when this device is idle and charging.* *Read*: `desktopIndexingConditions` supplies a probe on Windows only; Linux keeps the default, which is the macOS probe and answers *unknown* there, and unknown is no. `allowArrivalIndexing` needs a known battery state too, so a new photo is not indexed on arrival either. Only *Index now* indexes. | A Linux `DesktopIndexingConditions.Probe`: power and battery from UPower, idle time from the session. Both are D-Bus services and `dbus-java` is already in `:control-shared-proxy` (§9.1). *Not verified*: which idle interface holds across GNOME and KDE. Until it exists the sentence on the Models screen is a promise the machine does not keep, the same kind of defect as §8's onboarding text. |
| ⚠ **People and Pets** | *Seen*: no face or pet model is offered in Models, Collections has no People row, and Photos logs `no backend claims faceClustering on this device` and the same for `petRecognition`. Nothing is offered that cannot run, which is the intended behaviour. *Read*: People's detector is Apple Vision (`MacFaces`). Pets detect on ONNX Runtime but decode through macOS ImageIO, and both are gated on `MacFaces.runsHere`. No desktop, macOS included, is offered a pet model from the catalogue. | For People, a detector that is not Vision. For Pets, an upright decoder, which overlaps the HEIC row. Windows has the same gaps, so each is one piece of work for both. Not part of the Linux port. |
| ⚠ **The live map** (renderer **since built**, `photos-places-map.md` §6.1) | *Seen* 2026-12-15: MapLibre's OpenGL runtime draws, pans and zooms an interactive route in a Compose window in this VM, through a VM-only shim over Skiko's `llvmpipe` refusal. Without it the window is drawn in software and the map says "Map not available". | Fit, Maps, Timeline and Photos carry it in their packages, natives staged into the image; a packaged x86-64 build loads all three from `/opt` (§14.4). ⚠ The GL stack is opened by name, so those packages depend on it by hand. *Not verified*: a map drawn on real GPU hardware, on x86-64 or from a package, Wayland, the arm64 packages. Windows still has the gap. |
| ⚠ **HEIC** | *Read, not run*: Skia and `javax.imageio` carry no HEIF codec, and the thumbnail and viewer fallback (`MacImageDecoder`) is macOS only. A HEIC uploaded from Linux gets no thumbnail, and the viewer cannot show a HEIC original. An iPhone upload carries a transcoded preview, so its thumbnail is not affected. The indexer (`AwtImageDecoder`) has no fallback on any desktop, macOS included, and reads the original whenever it is on the device, so a HEIC original that has synced here is indexed as unreadable, an iPhone's too. | A HEIF decoder for Linux and Windows, wired into the indexer on every desktop. *Not verified*: which one, and its licence. |
| ⚠ **Video** | *Read, not run*: `isVideoPlaybackSupported()` is true on macOS only (AVFoundation). The JVM ships no video decoder, so there are no "video codecs" to load on Linux (§2, §8). The file is handed to the desktop's own player through `Desktop.open`. | First: try the hand-off on GNOME. An in-app player would be a project of its own. |
| **Photos has no route to Models** | *Read*: `ModelSetupOpener` is bound on macOS only, so Photos on Linux offers no button that opens Control's Models screen and never shows the first-run offer for the feature either (`FeatureOfferCard`). The user has to know to go to Control's settings. | Control on Linux routing a settings topic. Windows has the same gap. |
| **Metered networks** (**since built**, and measured against a real NetworkManager) | *Read*: on Linux `DesktopNetworkStateProvider` now asks NetworkManager: the `Metered` property of `org.freedesktop.NetworkManager` on the system bus (`LinuxMachineDBus.readMetered`), which is the `NMMetered` of the device behind the primary connection. *External* ([NetworkManager's D-Bus types](https://networkmanager.dev/docs/api/latest/nm-dbus-types.html), read 2026-11-30): 1 (*yes*) and 3 (*guessed yes*) are metered, 2 (*no*) and 4 (*guessed no*) are not, 0 is unknown. A guess counts, as that reference advises: it is NetworkManager taking a connection nobody has marked for a metered one. *Not verified*: which connections it guesses that for (a phone's hotspot is the case that matters). ⚠ Unknown stays **unmetered**, because the gate has no third answer and refusing sync for want of a reading is the worse default: value 0 or one with no name, no system bus, no NetworkManager (a server, a desktop run by another network manager), or no answer within 2 s. There the switch still holds nothing back, as on macOS. The bus is read under §11's rules through one `BoundedSample` for the process, so the sync scheduler never waits more than 2 s and ⚠ a hotspot joined is noticed up to 3 s late. The same reading serves the metered refusal of mint-on-view and of keep-offline downloads. | *Measured* (2026-11-30, the VM of §8, where NetworkManager manages `eth0` through a netplan connection): `LinuxMachineDBusTest` ran its five cases, none skipped, the two for NetworkManager among them (200 reads in 0.34 s, within the test's bound on threads and descriptors left behind). The production read and provider then followed the connection's setting as it was changed while the connection was up (`nmcli device modify eth0 connection.metered …`): as found, NetworkManager said 4 (*guessed no*) and the provider answered unmetered; marked metered, 1 and metered; marked not metered, 2 and unmetered; restored, 4 and unmetered. ⚠ **Not observed: file content waiting** in a syncing realm with Wi-Fi-only on. The VM's realms are local-only, so nothing is uploaded there; what turns a metered reading into held content is the gate Windows already uses. *Not verified*: value 3 (*guessed yes*) was not produced on the VM, so that answer rests on NetworkManager's reference and the mapping test. *Read, not part of this*: offline-region downloads take no metered signal on any desktop (`DownloadRegion` is wired with one on Android only). |
| **Control's settings use the Mac's words** | *Seen*: *Close to menu bar* with a Mac icon. *Read*: `PlatformSettingsSection.desktop.kt` chooses between a Windows wording and everything else. It was unreachable on Linux until the tray of §3.4 existed. | A third wording. Ubuntu has a tray in the top bar, not a menu bar. **Since built** (§3.3, *As built*). |

One more thing was seen and **not investigated**, and is probably not about Linux: the first time Photos'
search opened after the feature was turned on, its hint read *Search by file name.* On the next opening it
read *Search by file name or by what's in a photo.*

### 10.3 Not measured

x86-64, beyond the library load: *measured* in the sandbox of §12.4, ONNX Runtime 1.22.0's `linux-x64`
library loads on Ubuntu 24.04.5 (glibc 2.39) and builds session options, mapped from
`/tmp/onnxruntime-java<random>/` as on arm64. No model and no app was run there. Indexing speed, and a
library of more than one photo. A HEIC and a video file (both rows above are *Read*). Any screen with a
map on it. The other desktop apps (Timeline, Calendar, Contacts, Fit, Home, Mia) were not started.
(`:mail-desktop` is a developer shell in no release set and was not considered.)

### 10.4 What this changes in the plan

Nothing in §6 moves. The scheduled-indexing probe was the gap that made shipped text most plainly untrue,
and it is built (§11). The Wi-Fi-only switch
(untrue on macOS as well; built for Linux since, §10.2) and the menu-bar wording are smaller cases of the same defect. The others are
shared with Windows (People, Pets, the live map, HEIC, the Models route) or fall back honestly (video).

---

## 11. The indexing probe, as built (2026-11-30)

§10.2's first row. `desktopIndexingConditions` now hands Linux a probe of its own, `LinuxIndexingProbe`
(`:control-shared-proxy`, `di/DesktopIndexingProbe.kt`), over three facts read from D-Bus
(`data/LinuxMachineFacts.kt`). The policy is unchanged and shared with macOS and Windows: on external
power, no low-battery warning, five minutes without input, and **every unknown is a no**.

| Fact | Read from | How it is read |
|---|---|---|
| On external power | UPower, system bus: `OnBattery` | `false` is external power. A machine with no battery answers `false` too. |
| Battery low | UPower's display device: `WarningLevel` and `IsPresent` | 3, 4 and 5 (*low*, *critical*, *action*) are low. 1 (*none*) and 2 (*discharging*, UPower's word for a UPS on battery) are not. 0 (*unknown*) and any other value are unknown, unless `IsPresent` is false: with no battery there is none to be low. |
| Seconds since input | `org.gnome.Mutter.IdleMonitor`, session bus: `GetIdletime` | Milliseconds, divided. |

**Rules**

- ⚠⚠ **Idle time is GNOME's only.** The idle monitor is GNOME Shell's interface. *Measured*: GNOME's
  `org.freedesktop.ScreenSaver` refuses `GetSessionIdleTime` (*This method is not part of the idle
  inhibition specification*), so no single call covers GNOME and KDE. On a desktop without the monitor
  idle time is unknown, and nothing is indexed on the schedule there. New arrivals still are, because
  that bar asks only about the battery. *Not verified*: KDE.
- ⚠⚠ **One bounded read serves many questions** (`BoundedSample`). The indexer asks its conditions before
  every image, under a lock that a session teardown joins. So an answer is kept for 3 s from the moment
  it was read, and a read that does not answer within 2 s is unknown. A read that is stuck costs one
  thread, and later questions answer unknown at once until it returns. A read that fails is unknown for
  the same 3 s and is not repeated per image. ⚠ Someone back at the keyboard is therefore noticed up to
  3 s late.
- **Power and idle time are two samples.** A slow UPower cannot blank the idle time, and the arrivals
  bar, which asks only about the battery, never opens the session bus.
- ⚠ **Each read opens its own connection and closes it**, unshared, so that a read stuck in one
  connection cannot hold up the key store or the tray. Nothing is held between reads, so a bus that
  restarts leaves nothing dead behind.
- A UPS on battery is `OnBattery`, so nothing is scheduled; its level 2 is not *low*, so arrivals still
  index.

**Measured** (the VM of §8, which has no battery; UPower 1.90.3)

- UPower answers `OnBattery = false` and, for the display device, `IsPresent = false` and
  `WarningLevel = 1`. The idle monitor answers.
- `LinuxMachineDBusTest` ran its three cases against those services, none skipped. On a host without
  them (macOS, a container with no system bus) each is skipped by name. One of the three makes 200
  reads, 400 connections, and passes only if at most 8 threads and 8 descriptors more are open
  afterwards than before, an allowance for what the last read or two is still closing (0.6 s in all).
- **A new photo is indexed without a press.** With *Search photos by description* on, a JPEG uploaded
  through Drive was embedded two minutes later, which is the arrival debounce: `MediaIndexPass ->
  visited=1 … embedded=1 … deferred=false`. Before the probe that bar could not pass on Linux
  (*Read*: it needs a known battery state).
- **A scheduled pass runs with nobody at the machine.** Control started with someone clicking, so its
  first pass was refused; a refused pass says nothing and is asked again every 15 minutes
  (`MEDIA_INDEX_RETRY_MS`). With the VM left alone, the next one ran by itself once the idle monitor
  read more than five minutes: `MediaIndexPass -> visited=2 … current=2 … deferred=false`.
  Seen twice: on the first build of the probe, and again after a restart on the build that merged.
  ⚠ Both photos were already indexed, so that pass had nothing to embed. What it shows is that the
  bar opened, not how an hours-long index behaves.

⚠ **Not measured: a laptop.** The VM has no battery, so the on-battery and low-battery answers rest on
UPower's documented values and on the mapping test, not on a discharge. Real hardware owes that.

⚠ **x86-64: the logic only.** *Measured* in the sandbox of §12.4, which has no D-Bus: the mapping,
sampling and wiring tests pass (`LinuxMachineFactsTest`, `BoundedSampleTest`,
`DesktopIndexingProbeWiringTest`), and `LinuxMachineDBusTest` skips its three cases by name.
*Not verified* there: UPower and the idle monitor themselves.

---

## 12. The peer gate, as built and measured (2026-11-30)

§3.1. The work was begun in a cloud session whose sandbox was lost before it could be committed; what
it left was finished, compiled and run here. `:linux-helpers` is the Linux twin of `:macos-helpers` and
`:windows-helpers`: the kernel calls over FFM, the `/proc` reads and the install-path rules.

### 12.1 What it checks

`LinuxPeerAttestation`, the same code in both directions (Control checks each client; each app checks
the process serving `ipc.sock` through `ControlServerCheck`):

1. `SO_PEERCRED`: the peer's pid and uid. Another user's process is refused before anything of its is
   opened.
2. A pin on that process: `SO_PEERPIDFD`, or on a kernel before 6.5 the pid plus its start time.
3. The reads, by pid number: `/proc/<pid>/exe` and the install path it must be, the mount namespace and
   root directory, `environ`, `status`.
4. **Then** the pin is asked whether the process is still alive. `/proc` is addressed by a number that
   is reused, so only a pin that still holds after the last read says every read described one process.

The install path (`LinuxInstallLayout`) must be exactly `/opt/tenshu/<app>/bin/<name>`:

- **`bin/` and nothing deeper.** The bundled runtime sits under the same `<app>`, and its own `java`
  would be a root-owned file that runs whatever jar it is handed.
- Every directory from `/` down and the launcher itself is root-owned, not group- or world-writable,
  and not a symbolic link.
- The running image is that file by device and inode. An upgrade that replaces the launcher leaves a
  running app at `… (deleted)`, which is refused until the app restarts.
- The peer shares **this process's mount namespace and root directory**. The install checks run here;
  a same-user process can make itself a namespace where the genuine launcher loads its jars from
  somewhere else.

The `<app>` directory is the attested identity, a `ClientBinding.LinuxInstallDir` in
`BundledAppCatalogue`. ⚠ The names `drive` and `control` are provisional until a `.deb` fixes them
(L3); a mismatch admits nothing.

### 12.2 The environment, and what a stock session sets

⚠⚠ **A stock Ubuntu session sets `GTK_MODULES=gail:atk-bridge` for every desktop process**
(`/etc/X11/Xsession.d/90atk-adaptor`, *measured*: GNOME Shell and everything it starts). §3.1 step 4
as written would have refused every app started from the dock. So the two GTK module lists are judged
by value, and the rest by name (`LinuxPeerDecision.INJECTION_VARIABLES`).

*Measured* on Ubuntu 24.04's GTK 3.24, with copies of a harmless system library as stand-ins and `strace`:

| Started with | What GTK or GLib did |
|---|---|
| `GTK_MODULES=gail:atk-bridge` (stock) | Opened no module file. No directory under the home directory was searched for a module named in the environment. |
| The stock value plus `GTK_PATH=<dir>` | **Opened `<dir>/modules/libgail.so`**, before deciding not to use it. |
| The stock value plus `GTK_EXE_PREFIX=<dir>` | **Opened `<dir>/lib/gtk-3.0/modules/libgail.so`.** |
| `GTK_MODULES=<name>` with `GTK_PATH`, or `GTK_MODULES=/abs/path.so` | Opened the file. |
| `GTK3_MODULES=<name>` | Read like `GTK_MODULES`. |
| `GIO_EXTRA_MODULES=<dir>`, `GIO_MODULE_DIR=<dir>` | Opened the library in `<dir>`. |

So: `GTK_MODULES` and `GTK3_MODULES` pass only when every entry of every occurrence is `gail` or
`atk-bridge`, and `GTK_PATH`, `GTK_EXE_PREFIX`, `GIO_EXTRA_MODULES` and `GIO_MODULE_DIR` are refused
beside the JVM's and the loader's variables. ⚠ The exemption is sound only **together** with the
refusal of `GTK_PATH` and `GTK_EXE_PREFIX`. ⚠ The reader keeps every occurrence of a judged variable:
the C library answers with the first of two entries of one name.

⚠⚠ **The exemption is for GTK 3 only.** In GTK 2 `gail` is a module on disk, and GTK 2 looks under
the home directory. *Measured*: the bundled runtime's `libawt_xawt.so` (JDK 25) names `libgtk-3`
and no GTK 2 library, although GTK 2 is installed on this machine. A runtime that could fall back to
GTK 2 would need the exemption withdrawn; `GTK2_MODULES` is refused by name regardless.

**Refused on documentation, not on a measurement here**: `GCONV_PATH` (the C library loads a
conversion module from it), `GDK_PIXBUF_MODULE_FILE`, `GDK_PIXBUF_MODULEDIR` and
`GTK_IM_MODULE_FILE` (a list of loader or input-method libraries of the starter's choosing), and
`LIBGL_DRIVERS_PATH`, `__EGL_VENDOR_LIBRARY_FILENAMES` and `__EGL_VENDOR_LIBRARY_DIRS` (a GL driver
from a chosen path; Skiko renders through GL). ⚠ An earlier probe here did not see the pixbuf and
input-method ones load. That probe decoded no SVG and focused no text field, which is when they
would, so it showed nothing either way. *Measured*: a stock session sets none of these.
⚠ *Not tested*: a `gtk-modules` key in the user's own `settings.ini`. The list is a deny-list and
will stay incomplete (§12.3).

### 12.3 What it does not stop

The gate establishes that the process that connected **now runs our root-installed launcher here,
shows none of those variables and has no tracer attached at this instant**. It does not establish that
our code is what uses the socket. The threat model (A14, T-C-11) accepts these as residuals:

- A parent may write into its own child under Ubuntu's default `ptrace_scope = 1`, and `TracerPid`
  shows an attached tracer only. ⚠ The gate assumes that default. With `ptrace_scope = 0` any process
  of the user may attach to any running app of ours.
- The JVM Attach API. Packaged builds pass `-XX:+DisableAttachMechanism` (§13), and `jcmd` was
  refused by an installed app there.
- ⚠⚠ **`exec` after `connect`**, which §3.1 did not list. The kernel's credentials name the process
  that connected and follow it through an `exec`: a process can connect, leave the socket with a
  child, and `exec` our launcher with a clean environment. No `ptrace`, no injection.
  `LinuxPeerSocketTest` does exactly this (it is how that suite gets a peer that looks installed). Q4.
- The deny-list is not a model of everything a desktop process loads. Per-user configuration loads
  code too, and code that got in through a listed variable can erase it from what the kernel shows.

Because of that weakness, **`bridge.sock` does not serve the file methods on Linux**
(`bridgeServesFileMethods`): they hand out file plaintext, and nothing on Linux calls them. ⚠ That
only shrinks the surface. A process that borrows Drive's launcher is attested as Drive on `ipc.sock`,
where file contents are served as they are to the real Drive.

### 12.4 Measured

Ubuntu 24.04.5 arm64, kernel 6.8.0-142, the VM of §8. The x86-64 run is at the end of this section.

- **`:linux-helpers:test`, 79 tests.** As the user: 0 failed, 2 skipped by name. With unprivileged
  user namespaces allowed for one run (`kernel.apparmor_restrict_unprivileged_userns=0`, then set
  back): the mount-namespace case ran and a same-user peer in its own namespace was refused. As root:
  all 79, none skipped. `SO_PEERPIDFD` answers on 6.8, and the pin kind on a real socket is `pidfd`.
- **A root-owned install.** `createDistributable` builds the app images on Linux (it needs `binutils`
  for `objcopy`). Copied to `/opt/tenshu/control` and `/opt/tenshu/drive`, owned by root, started from
  the session against the local stack:

  | Case | Result |
  |---|---|
  | Installed Drive, stock session environment | `peer attested: drive (installed at /opt/tenshu/drive/bin/TenshuDrive, pinned by pidfd)`; Drive lists and works. |
  | The same build run from a user-owned directory | Refused: *is not under /opt/tenshu*. |
  | Installed Drive started with `JAVA_TOOL_OPTIONS` | Refused, variable named. |
  | Installed Drive started with `GTK_MODULES=gail:evil` | Refused, variable named. |
  | Installed Drive started with `GTK_PATH` set | Refused, variable named. |
  | Installed Drive against a Control that is not installed | Drive refuses the server: *the server is not Tenshu Control … is not under /opt/tenshu*. |
  | Developer-mode Control and Drive (`gradlew run`) | Unattested, *admitted under developer mode (A16)*, as before. |

- ⚠⚠ **The packaged Control had no tray, no key in the keyring and no indexing probe.** jlink left
  `jdk.security.auth` out of the runtime, and `dbus-java` authenticates to the bus through a class in
  it (`NoClassDefFoundError: com/sun/security/auth/module/UnixSystem`). Each feature logged that it
  could not load and carried on without. A developer-mode `run` never shows this. Fixed
  (`modules("jdk.security.auth")` in `apps/control/control-desktop/build.gradle.kts`), and with it the packaged
  Control reaches the keyring and shows its tray icon. ⚠ This is why §9 to §11 have to be read as
  measured in developer mode only, and why packaged runs belong in every later phase.

**x86-64 (2026-11-30).** *Measured* in a cloud sandbox at `b45b55946`, not in the VM: Ubuntu 24.04.5
x86-64, glibc 2.39, JDK 17.0.21.1 and 25.0.5.1, running as root, with no display and no D-Bus (no
system bus and no session bus). ⚠ The kernel is the sandbox's own, 6.18.44, not Ubuntu's 6.8. It is
built without Yama and without AppArmor, so `ptrace_scope` and the user-namespace restriction of the
arm64 run do not exist there.

- **`:linux-helpers:test`, 79 tests, 0 failed, none skipped.** The two cases a normal user skips both
  ran: a component owned by another user is refused, and a peer running the installed launcher in its
  own mount namespace is refused. `SO_PEERPIDFD` answers, and the pin kind on a real socket is `pidfd`.
- **The wiring on both sides**: `DesktopPeerGateTest` (7 tests), `ControlServerCheckTest` (8) and
  `LinuxDesktopPeersTest` (5), 0 failed, none skipped.
- **`createDistributable` builds both app images** (`binutils` 2.42 was already installed). The
  launchers are `TenshuControl/bin/TenshuControl` and `TenshuDrive/bin/TenshuDrive`, x86-64 ELF
  executables. Control's bundled runtime lists `jdk.security.auth`. Drive's does not, and Drive bundles
  no `dbus-java`.
- The whole test line of `scripts/run-gate.sh` ran there too. Every desktop and JVM test task was
  green, `:linux-helpers` included. Its only reds were the sandbox's network: in two Android host
  test tasks Robolectric could not download its Android runtime, and the JS test line could not
  fetch its test runner.
- *Not verified* on x86-64: every row of the table above. No app was started, because there is no
  display, so nothing was installed under `/opt/tenshu`. Also the suite as a normal user, and Ubuntu's
  own kernel.

### 12.5 Still owed

On x86-64, a root-owned install run from a desktop session on Ubuntu's own kernel (§12.4 has the
tests only); a kernel before 6.5 on a real machine (the start-time pin is tested against fixture
trees only); L2's own exit, *pair, restart, still paired*, on a packaged build
with the keyring open (the keyring in this VM was locked, so the device was set up without a kept key);
Q4. The `.deb`, its directory names, `-XX:+DisableAttachMechanism` and the readable launcher are in §13.
⚠ The launcher has to stay **world-readable**: one installed execute-only makes its process
non-dumpable, so the gate on the other side cannot read it and refuses every genuine peer.

---

## 13. Packaging, first cut (L3, measured 2026-11-30)

`scripts/linux-package.sh` builds one `.deb` per app from the app image `createDistributable` makes:
`tenshu-control` and `tenshu-drive`, for the architecture it runs on. It does not use jpackage's own
`deb` type, which gives no say over the directory name, the dependency line or the files beside the
app.

- **Layout.** `/opt/tenshu/<app>/` holds the app image as it is; `control` and `drive` are the names the
  peer gate admits (§12.1), now fixed by the package. Every file is root-owned
  (`dpkg-deb --root-owner-group`), nothing is group- or world-writable or carries a setuid, setgid or
  sticky bit, and the launcher is readable: the script sets the modes and does not leave them to the
  build host's umask. `bin/` may hold the launcher alone, because the gate admits any file there.
- **Desktop integration.** `/usr/share/applications/app.tenshu.<app>.desktop`, a hicolor icon set from
  16 to 512 px cut from the app's 1024 px icon, and `/usr/share/metainfo/app.tenshu.<app>.metainfo.xml`.
  The sources are in `packaging/linux/<app>/`.
- **Lockstep.** `tenshu-drive` declares `Depends: tenshu-control (= <version>)`, and the script refuses
  to build when the two modules do not carry one version, or when an app image was built as another
  version than the one it would be shipped under. The other dependencies are read from what the
  image's native libraries link against on the build host, each with that host's upstream version as
  its floor (`libc6 (>= 2.39)` from Ubuntu 24.04). ⚠ So the release a package is built on is the
  oldest it installs on. A library that belongs to no package fails the build.
- **`-XX:+DisableAttachMechanism`** is in the launcher's options when the image is built on Linux
  (§12.3). ⚠ It reaches a Linux developer `run` as well.

*Measured* on the VM of §8 (Ubuntu 24.04.5 arm64), with packages of 263 MB (Control) and 116 MB (Drive),
134 MB and 113 MB once §13.1 took the other platforms' libraries out:

| Case | Result |
|---|---|
| `apt install` of Drive alone | Refused: *Depends: tenshu-control (= 1.0.5) but it is not installable*. |
| `apt install` of both | Installed. `appstreamcli validate` and `desktop-file-validate` accept the metadata. |
| Both started in the desktop session | Control attests Drive (*installed at /opt/tenshu/drive/bin/TenshuDrive, pinned by pidfd*), Drive is admitted, both windows open, the tray item registers. `jcmd` cannot attach to the running app. |
| Upgrade of Drive alone to a newer version | Refused: it needs the same version of Control. Both stay as they were. |
| Upgrade of both, with both running | Installed. The running processes keep running from the replaced files (`… (deleted)`). |
| A new Drive against the Control from before the upgrade | Drive refuses the server: *the launcher was replaced or removed after it started*. The old Control still admits the new Drive. |
| `apt remove tenshu-control` | Removes Drive with it. `/opt/tenshu` and the desktop files are gone; `~/.tenshu` stays. |

⚠ The newer version in the upgrade rows was the same build repacked under another version number.

**Still owed for L3**

- A support page with the uninstall steps of §13.5.
- x86-64: all ten packages build, install, start and remove in a container, in the shared layout
  (§14.3; §13.3 is the earlier run of Control and Drive alone). Owed there: a real desktop session on
  Ubuntu's own kernel as a normal user, with a keyring and a tray host, and the upgrade rows of the
  table above.
- L4: the signed APT repository and atomic publishing.

### 13.1 Native libraries are in the image, not in `/tmp`

`scripts/linux_stage_natives.py`, called by the packaging script on the staged image, closes the gap of
§4.1. For each jar it takes the host architecture's libraries out, writes them to
`lib/app/native/<library>/`, and points the launcher there with the property the library itself reads:

| Library | In the image | Launcher option |
|---|---|---|
| AndroidX SQLite (bundled driver) | `native/sqlite/libsqliteJni.so` | `-Dandroidx.sqlite.driver.bundled.path` |
| ONNX Runtime (Control only) | `native/onnxruntime/libonnxruntime.so`, `libonnxruntime4j_jni.so` | `-Donnxruntime.native.path` |
| Skiko | `libskiko-linux-<arch>.so`, put there by the Compose plugin | `-Dskiko.library.path` |
| LWJGL, for the live map (Fit, Maps, Timeline, Photos; §14.4) | `native/lwjgl/liblwjgl.so`, `liblwjgl_opengl.so`, from two jars | `-Dorg.lwjgl.librarypath` |
| MapLibre's engine (the same four) | `native/maplibre/libmaplibre-native-c.so` | `-Dtenshu.maplibre.library` (`-Dorg.maplibre.nativeffi.library.path` before maplibre-compose 0.22, `desktop-basemap-renderer.md` §10), ⚠ the file, not its directory |

- **The jar loses the whole native tree**, the other platforms' with it. With a wrong path the first
  database open or model load then fails. Neither loader falls back to unpacking (read in the
  sources of `sqlite-bundled` 2.7.1 and ONNX Runtime 1.22.0). ⚠ MapLibre's engine falls back to
  unpacking into `/tmp` only when its property is absent. ⚠⚠ LWJGL prefers a copy **on the classpath**,
  which it unpacks, over its property: it is safe only because the jar no longer holds anything to
  unpack, so an LWJGL natives jar must never be kept whole (LWJGL 3.4.2's `SharedLibraryLoader`, and `NativeLibrary` of `maplibre-native-ffi` 0.202610.0 read
  in its bytecode; §14.4).
- **It fails on native code it does not know**: an ELF, Mach-O or PE file by its first bytes, or a
  library by its suffix, in a jar or in an archive nested in one, and a host library beside the staged
  ones that the table does not list. A new dependency that brings a library has to be added to the
  script's table on purpose. ⚠ A compressed library or a helper script is not recognised.
  `scripts/test_linux_stage_natives.py` holds the cases.

*Measured* on the same VM, with the packages installed and both apps running from the desktop session:

- Control maps `libsqliteJni.so` and Skiko from `/opt/tenshu/control/lib/app`. Drive maps Skiko from
  its own directory and opens no store. Neither maps a library from outside `/opt` and `/usr`.
- Nothing new appears in `/tmp` except the JVM's `hsperfdata_<user>/<pid>`, which is counters, not code.
  ONNX Runtime will add an empty `onnxruntime-java*` directory once a model loads: it makes one before
  it reads the option.
- ONNX Runtime, loaded from the installed jar by a small program with the launcher's option, maps both
  libraries from `/opt/tenshu/control/lib/app/native/onnxruntime`. Without the option it fails to load
  and unpacks nothing. ⚠ Not seen loading inside the running Control: nothing in this run started a model.
- Control still attests Drive under the strict gate.

### 13.2 Control restarts itself after an upgrade

`apt upgrade` renames a new launcher over the one a running Control was started from. The kernel then
reports that process's image as `… (deleted)`, and the gate of every app started from the new files
refuses it (§13's table). Control is resident and starts at login, so without help it would stay that
way until the next login.

- `LinuxOwnLauncher` (`:linux-helpers`) reads this process's own `/proc` entry and says whether the
  file at its install path is still the one it runs: current, replaced, removed, or not installed.
- `LinuxUpgrade` (`:ui-core`, shared with the apps' notice of §13.6) polls that every 5 s in a packaged Control. Once a new
  launcher has been in place **unchanged for 20 s**, Control quits the way the tray's Quit does and,
  after it has released the instance lock, starts the new launcher. A Control that sat in the tray
  comes back in the tray; one that was on screen comes back on screen.
- ⚠ The 20 s are for the package manager. `dpkg` writes every new file beside the old one first and
  then renames them into place and removes the obsolete ones, so the launcher appears moments before
  the last jar does. Each change to the launcher starts the wait again.
- ⚠⚠ **The successor is not handed this process's environment as it is.** The launcher puts
  `LD_LIBRARY_PATH` into the running process, where no gate sees it. Inherited, it would be in the new
  Control's environment from the start, and every app would refuse that Control (§12.2). The names
  the gate refuses are removed before the start.
- A quit the person asked for is never followed by a restart, and a shutdown that throws still ends
  the process: after an upgrade the old Control shuts down with its jars already replaced.
- ⚠ Not run: a session where the entry that started Control is a systemd service whose unit ends with
  its main process (systemd before 250, Ubuntu 22.04). The successor would be stopped with it.
- ⚠ Control does not wait for running apps to close. An old Control refuses nothing they hold, but
  every app opened from then on refuses it, and that is the state nothing on screen explains.
- ⚠ A removed package is left alone: the running Control keeps running until it is quit.

*Measured* on the VM of §8, with Control (hidden) and Drive running from 1.0.5 and both packages
upgraded to a repacked 1.0.6:

| Step | Result |
|---|---|
| `dpkg` finishes | 23:37:56. |
| Control restarts | It logs the restart, and a new process started from the new launcher is up by 23:38:17, with `TENSHU_CONTROL_START_HIDDEN=true` and no `LD_LIBRARY_PATH` in its environment. |
| The Drive that ran through the upgrade | Refused by the new Control on every retry: *the launcher was replaced or removed after it started (an upgrade?); restart the app*. |
| A Drive started after the restart | Attested and admitted (*installed at /opt/tenshu/drive/bin/TenshuDrive, pinned by pidfd*). Its window opens. |

⚠ Control ran in a transient systemd service with `ExitType=cgroup`, as the autostart generator of
systemd 250 and later writes it. Not run: a Control started from the dock, one whose window was on
screen, and an upgrade to a build that really differs.

### 13.3 x86-64

*Measured* 2026-12-01 in a cloud sandbox at `ebd7e59ff`, not in the VM: Ubuntu 24.04.5 x86-64
(`dpkg --print-architecture` = `amd64`), glibc 2.39, dpkg 1.22.6, JDK 17.0.21.1 and 25.0.5.1, running
as root. ⚠ The kernel is the sandbox's own, 6.18.44, not Ubuntu's 6.8 (§12.4 has what it lacks). The
display was `Xvfb` and the session bus a bare `dbus-run-session`: no desktop, no window manager, no
Secret Service, no tray host, no accessibility bus.

**No change to either script was needed.** `scripts/test_linux_stage_natives.py` passes (15 tests) and
`scripts/linux-package.sh` builds both packages. The amd64 directory names in the staging table
(`linux-x64`, `linux_x64`) are the ones the jars carry.

| Case | Result |
|---|---|
| `scripts/linux-package.sh` | `tenshu-control_1.0.5_amd64.deb`, 136 MB (installed 270 MB), and `tenshu-drive_1.0.5_amd64.deb`, 114 MB (installed 231 MB). |
| Control fields | `Architecture: amd64`. Drive: `Depends: tenshu-control (= 1.0.5)` first, then the same 31 library packages as Control, `libc6 (>= 2.39)` among them. |
| Contents (`dpkg-deb -c`) | Every entry `root/root`. No file or directory group- or world-writable, none setuid, setgid or sticky. `bin/` holds the launcher alone, mode 755. |
| Staged libraries | `native/sqlite/libsqliteJni.so` in both, `native/onnxruntime/libonnxruntime.so` and `libonnxruntime4j_jni.so` in Control: all ELF64 x86-64 shared objects by `readelf -h`, as is each launcher. |
| Launcher `.cfg` | `-Dandroidx.sqlite.driver.bundled.path=$APPDIR/native/sqlite` in both, `-Donnxruntime.native.path=$APPDIR/native/onnxruntime` in Control, `-XX:+DisableAttachMechanism` in both. |
| Native entries left in a jar | None, in all 212 jars of Control and 132 of Drive (the staging script's own detector, nested archives included). |
| `desktop-file-validate`, `appstreamcli validate --no-net` | Both accept the installed files of both apps. |
| `apt-get install` of Drive alone | Refused: *Depends: tenshu-control (= 1.0.5) but it is not installable*. Nothing installed. |
| `apt-get install` of both | Installed. Under `/opt/tenshu` nothing is owned by another user or group, nothing is group- or world-writable; `/opt`, `/opt/tenshu`, each `<app>`, each `bin` and each launcher are `root:root 755`. |
| Control, then Drive, started from `/opt/tenshu` | Control logs `peer attested: drive (installed at /opt/tenshu/drive/bin/TenshuDrive, pinned by pidfd)`. Drive's schema announce is admitted and its window draws *Set up Tenshu Control*, which is right for a device that was never set up. |
| Libraries mapped (`/proc/<pid>/maps`) | Control: 115 `.so` files, Drive: 111, **none from outside `/opt` and `/usr`**. Control maps `libsqliteJni.so` and Skiko from `/opt/tenshu/control/lib/app`; Drive maps Skiko from its own directory and opens no store. |
| Other files mapped | The JVM's `/tmp/hsperfdata_<user>/<pid>`, fontconfig's caches under `/var/cache`, Mesa's shader cache index under the home directory, and Control's own `objects.db-shm`. Data, not code. |
| `apt-get remove tenshu-control` | Removes Drive with it. `/opt/tenshu`, the desktop files, the metainfo and the icons are gone. |

How the apps were started: a clean environment (`env -i`) with `DISPLAY`, a throwaway `HOME`,
`TENSHU_DATA_DIR` and `TENSHU_IPC_DIR` in a temporary directory, and `TENSHU_RELAY_URL` pointed at a
closed local port, so no relay was reached and no device was set up or paired.

- ⚠ The sandbox itself exports `JAVA_TOOL_OPTIONS` and `_JAVA_OPTIONS`, both on the gate's list
  (§12.2). They were left out of the apps' environment. The run says nothing about a start with them.
- **Without a Secret Service** Control logs *no Secret Service on the session bus; secrets will not
  persist* and carries on. **Without a tray host** it logs nothing about the tray and keeps running;
  whether an item would register was not seen. Without an accessibility bus GTK prints one `dbind`
  warning.
- Skiko logs *Cannot create Linux GL context* in both apps and falls back to software rendering; the
  window draws. That is the virtual display, not a finding about x86-64.
- ⚠ **A long `TENSHU_IPC_DIR` ends Control with an uncaught exception.** With a directory whose
  `bridge.sock` path passed the kernel's limit for a socket address (108 bytes), Control bound
  `ipc.sock`, then died in `NativeBridgeServer.start` with *Unix domain path too long*, and Drive
  retried against nothing. The default directory is nowhere near the limit. Not fixed here.
- The first run of the build failed while Gradle configured a project (*Problems writing to Binary
  store* in its own cache directory) and passed unchanged on the second. The sandbox, not the script.

**Not run on x86-64**

- The window class and the icons of §13.4, which came after this run.

- A real desktop session, Ubuntu's own kernel, and a normal user: everything here ran as root, so the
  gate's ownership checks compared root with root.
- A keyring, a tray host, start at login, `jcmd` against a running app.
- Both upgrade rows of §13's table and all of §13.2.
- ONNX Runtime loading: no model was started, so its two libraries were checked in the package only.
- A device that is set up or paired, and any relay.
- The refusals of §12.4's table (a user-owned copy, a listed variable, a Control that is not installed).

### 13.4 Each app's windows carry its own class, and its own icon

- **The class.** AWT's X11 toolkit names a process's windows after the class at the bottom of the
  stack of the thread that first touches the toolkit, with dashes for dots. That thread was a worker,
  hence `java-lang-Thread` for every app (§8). `LinuxWindowClass.claim()` (`:ui-core`) touches the
  toolkit as the first statement of each desktop app's `main`, so the class is the app's main class:
  `app-tenshu-control-MainKt`, `app-tenshu-drive-MainKt`. All eleven desktop apps call it.
  ⚠⚠ It has to stay first and on the main thread; moved, it stops working and the app still runs.
  `LinuxWindowClassTest` reads the eleven `Main.kt` files and the desktop entries and fails on both.
- **The desktop entry** names the same in `StartupWMClass`, and the packaging script refuses a package
  where the entry and the launcher's main class disagree.
- **The icon.** No Linux icon was configured, so the packages carried the toolkit's default one.
  Control and Drive now set `linux { iconFile }` to a 1024 px tile in `icons/linux/`, which the
  packaging script cuts the hicolor set from. The other eight packaged apps follow in §13.7.

*Measured* on the VM of §8 with both packages installed and both apps started in the session, read
from GNOME Shell:

| | Before | After |
|---|---|---|
| Window class | `java-lang-Thread` for both | `app-tenshu-control-MainKt`, `app-tenshu-drive-MainKt` |
| App the shell matched | none (`window:4`) | `app.tenshu.Control.desktop`, `app.tenshu.Drive.desktop` (the ids' spelling then; measured again in lowercase, §4.2) |
| Dock | one generic entry | one entry per app, with the app's icon |

⚠ Not run: a native Wayland toolkit (the JDK's default on Linux is still X11, through XWayland), KDE,
and whether a pinned launcher and its running window share one dock entry.

### 13.5 Uninstalling: what stays, and no removal action

**Decision (maintainer, 2026-12-01): Linux gets no "Remove Tenshu from this PC" action.** A package
manager removes what the package installed and nothing in a home folder: Debian policy forbids a
package's scripts from touching one, and no `.deb` of a desktop app does. What apps offer instead is
an account-level "leave on this device", and Control has that already as *Forget this device*.

So the uninstall is two steps the user takes, and a third for whoever wants every byte gone:

1. **Settings, *Forget this device*.** The device leaves the realm and its store is emptied.
2. **`sudo apt remove tenshu-control`**, which removes every Tenshu app with it (§13).
3. **Delete `~/.tenshu`** by hand.

*Measured* on the VM of §8, a packaged Control on a fresh data folder, set up with *Start fresh*, with
the keyring locked and no relay reachable:

| | After *Forget this device* | After `apt remove` as well |
|---|---|---|
| The realm's rows in the store | Gone: the store holds the 13 objects of a new, unpaired device. | The same. |
| The device's identity | A new one (`sync_device_id` changed). | The same. |
| The data folder and its files | Still there: `objects.db`, its `-wal` and `-shm`, `local-store.properties`, the lock files. | Still there. |
| `/opt/tenshu`, desktop entries, icons | Still there. | Gone. |
| Control | Still running, on its Welcome screen. | Not installed. |

- ⚠ **The wipe is logical.** `objects.db-wal` was larger after the forget than before it (1.7 MB against
  0.8 MB): SQLite appends, and the old pages stay in the file until it is checkpointed and reused.
  Someone handing the machine on should take step 3. *Not verified*: whether the old rows can be read
  back out of that file.
- ⚠ With no relay reachable the forget said so: *this device is still listed in your realm, remove it
  from another device*. The store was emptied all the same.
- **Not measured here: the keyring item and the autostart entry**, because this run had neither (the
  keyring was locked, and start at login was off). *Read*: nothing removes the keyring item, on a
  forget or on an uninstall. It is a 32-byte key that opens nothing once the data folder is gone. The
  autostart entry stays too, and its `TryExec` makes the session skip it once the launcher is gone
  (§3.3).

### 13.6 An app that ran through an upgrade says so

The new Control refuses an app whose package was upgraded under it (§13.2). Such an app only showed
that it could not reach Control, which no waiting and no opening of Control changes.

- `UpgradedAppNotice` (`:ui-core`) wraps the window content of all ten apps. In a packaged Linux app
  it watches the app's own launcher the way Control does, and once a new one has settled it shows a
  line above the content: *This app was updated. Restart it to keep working.*, with a **Restart**
  button. A no-op elsewhere.
- ⚠ A line above the content, not a wall in its place: what the window holds may still be wanted.
- **Restart** goes through the app's own way out, and the new launcher is started by a shutdown hook
  as the process ends. The successor's environment is cleaned as in §13.2.
- ⚠⚠ **An app that refuses to quit refuses for good after an upgrade.** Mail will not quit over an
  unsaved draft, and saving goes through Control, which now refuses this Mail. So the first press asks
  the app, and a second press ends the process without asking. In between the draft is still on
  screen to be copied out. *Read* from Mail's code, not run.
- ⚠ Once pressed, the new launcher starts whenever the process ends, a logout included.
- A test reads the ten `Main.kt` files and fails for an app that does not wrap its window.

*Measured* on the VM of §8, Control (hidden) and Drive running from 1.0.5, both upgraded to a repacked
1.0.6:

| Step | Result |
|---|---|
| About 45 s after `dpkg` finished | Control had restarted itself. Drive showed the line with the Restart button, above its own *Couldn't load this folder*. |
| Restart pressed | The old Drive ended, and a new one was running from the new launcher, with no `LD_LIBRARY_PATH` in its environment. |
| The new Drive | Attested and admitted by the new Control; one window, no line. |

⚠ Not run: Mail's refusal to quit, any app but Drive, and how long after the upgrade the line appears
(it was first looked at after 45 s; by the code it takes 20 to 25 s). Also not run: a Restart pressed
in the few seconds before the new Control is up. The app and Control settle on the same clock, and
Control then still has to quit and start.

### 13.7 The other eight apps

Calendar, Contacts, Fit, Home, Maps, Mia, Photos and Timeline are packaged like Drive: the ten apps
the macOS suite ships. ⚠ Mail is not: it has no icon on any platform and is in no release.

Per app: a 1024 px icon in `icons/linux/`, a desktop entry and a MetaInfo file in
`packaging/linux/<app>/` (the summaries are the store subtitles; Home has none and takes its Play
listing's line), `-XX:+DisableAttachMechanism`, a row
in the packaging script, and a `ClientBinding.LinuxInstallDir("<app>")` in Control's app catalogue,
without which Control's gate admits nothing from `/opt/tenshu/<app>`.
`scripts/linux-package.sh <app> …` builds only the named ones.

*Measured* on the VM of §8 (arm64), all ten built from source and installed together:

| Case | Result |
|---|---|
| Build | Ten packages, 1.1 GB together: Control 134 MB, the others 105 to 113 MB each. No app carries a native library the staging table does not know; each stages SQLite. |
| Install | All ten installed. Nothing under `/opt/tenshu` is group- or world-writable, setuid or owned by anyone but root. `desktop-file-validate` and `appstreamcli validate` accept all ten. |
| Each of the eight, started alone against a set-up Control | Attested and admitted (`peer attested: <app>`), no refusal in Control's log. Its window has the class `app-tenshu-<app>-MainKt` and GNOME matches it to `app.tenshu.<App>.desktop` (capitalised then; the ids are lowercase since, §4.2, and only Control, Drive and Maps were measured again). No library mapped from outside `/opt` and `/usr`. |
| `apt remove tenshu-control` | Removes all ten. `/opt/tenshu` is gone. |

⚠ Each app was started and left for 17 s on its first screen. Nothing was done in any of them, so this
says they start and connect, not that they work. ⚠ A hundred megabytes each, almost all of it the
same runtime and the same jars ten times: §14 measures it and lays out the options. ⚠ On x86-64 the ten were run in the shared layout only (§14.3).

⚠ A Compose `MenuBar` off macOS is an in-window Swing strip that ignores the app's theme, so Timeline
installs its File menu on macOS only. Off macOS, Settings → Import and the empty state open the same
how-to-export guide before the picker; only the menu route's place-name-lookup offer stays macOS-only. Fit
still installs its menu on every OS, localised but unthemed, because it is desktop Fit's only import
route: no desktop `HealthFilePicker` is bound, so the in-app import rows are hidden there.

### 13.8 Dark mode follows the desktop (2026-12-05)

Up to 1.0.5 every app stayed light on Linux whatever the desktop said: Compose reads the system theme
through Skiko, which reports it as unknown there. `:ui-core`'s `systemInDarkTheme()` (the default of
`TenshuTheme`, and what Maps' palettes read) now asks the XDG desktop portal for
`org.freedesktop.appearance color-scheme` (1 = dark, 2 = light), which GNOME, KDE and others publish,
and follows its `SettingChanged` signal, so a switch in the system settings applies at once.

- It goes through the system's `gdbus` (one `ReadOne`, then one `gdbus monitor` per app), not a D-Bus
  library: every app links `:ui-core`, and dbus-java would need `jdk.security.auth` in every app's
  packaged runtime.
- ⚠ The read tries `ReadOne`, then the deprecated `Read`: `ReadOne` is Settings v2 (xdg-desktop-portal
  1.17+), which Ubuntu 22.04 (1.14) and Debian 12 (1.16) lack. `Read` answers `(<<uint32 1>>,)`.
- ⚠ No portal, no `gdbus`, or "no preference" (0) falls back to Compose's reading, which is light.
- ⚠ A direct `isSystemInDarkTheme()` call still reads light on Linux: use `systemInDarkTheme()`.

---

## 14. Package size: what is shared, and the options (awaiting the maintainer)

*Measured* 2026-12-01 on the VM of §8 (arm64), the ten app images of one tree, compressed with
`zstd -19` as `dpkg-deb` does:

| Part | Installed | Compressed | In |
|---|---|---|---|
| The Java runtime | 110.7 MB (Control: 112.7 MB, it adds `jdk.security.auth`) | 24 MB | every package; byte-identical in the nine apps |
| Files identical in all ten app directories (89 files: Compose, Skiko, BouncyCastle, the shared Tenshu modules) | 107.9 MB | 82 MB | every package |
| An app's own files | 2 to 11 MB; Control 27 MB plus 19 MB of ONNX Runtime | 2 to 10 MB; Control 25 MB | that package |

So about 220 MB of the roughly 230 MB an app installs is the same in all ten. ⚠ Two files are most of
the shared part: `material-icons-extended` (36 MB) and Skiko's native library (27 MB).

| Option | Download, all ten | Installed, all ten | Control and Drive only |
|---|---|---|---|
| **A.** As built: every package complete | 1,105 MB | about 2.3 GB | 246 MB |
| **B.** One shared runtime package | about 890 MB | about 1.3 GB | about 222 MB |
| **C.** A shared runtime package and a shared common-files package | about 185 MB | about 320 MB | about 150 MB |
| **D.** One package holding all ten apps | about 185 MB | about 320 MB | not possible |

⚠ A is measured. B, C and D are **computed from the measured parts, not built.**

- **A** needs nothing and every package stands alone. A full install downloads 1.1 GB on every upgrade.
- **B** saves the smaller half for the same mechanical risk as C.
- **C** adds two packages (`tenshu-runtime`, `tenshu-common`, names to be decided and then permanent),
  each tied to the suite's exact version like the apps. An app package shrinks to a few megabytes.
- **D** has the simplest dependencies and no per-app install. ⚠ It needs the peer gate to tell apps
  apart by launcher name and no longer by directory (§12.1), a change to what identifies a peer.

**What C needs:**

- The jpackage launcher reading its jars from a shared directory and its runtime from a shared one.
  **It does** (§14.1): two keys in the launcher's `.cfg`, no links.
- One runtime for all ten, so Control's extra module goes into it. Drive ran on Control's in §14.1.
- The gate: the shared directories are root-owned under `/opt/tenshu` and are no app in Control's
  catalogue, so nothing in them is ever admitted as a peer. But "everything an app loads is below its
  own directory" (§4.1, `LinuxInstallLayout`) stops being true and has to be restated and tested.
- An upgrade replaces the shared jars under every running app at once. Today it replaces each app's
  own, so §13.2 and §13.6 already cover the case; it was not run with shared files.

**Recommendation:** C. The spike of §14.1 removed the one unknown, and §14.2 is C as built, in a
simpler form: the shared files are in `tenshu-control`, so there is no new package and no new name. Independent of the choice, trimming `material-icons-extended` to the icons the
apps use would take up to 36 MB out of every app on every desktop; how much it saves compressed was
not measured.

### 14.1 Spike: one shared runtime and one shared jar directory (measured 2026-12-01)

Hand-built on the VM of §8 from the Control and Drive packages, not by the packaging script:

```
/opt/tenshu/runtime     Control's runtime, once                       113 MB
/opt/tenshu/common      the 125 files Control and Drive both carry    112 MB
/opt/tenshu/control     launcher, .cfg, its own jars, its natives      40 MB
/opt/tenshu/drive       launcher, .cfg, its own jars                    6 MB
```

Everything root-owned, nothing group- or world-writable. Each launcher's `.cfg` was changed in three
ways and nothing else: `app.runtime=/opt/tenshu/runtime` under `[Application]`, each shared jar's
`app.classpath=$APPDIR/<jar>` to `/opt/tenshu/common/<jar>`, and `-Dskiko.library.path` to
`/opt/tenshu/common`. No symbolic link anywhere.

| | Result |
|---|---|
| Control and Drive started from the session | Both start and draw their windows. |
| The gate | Control attests Drive (*installed at /opt/tenshu/drive/bin/TenshuDrive, pinned by pidfd*), and Drive accepts Control: no *not connected* line in its log. |
| Where each process's files come from | The runtime's libraries from `/opt/tenshu/runtime`, 123 open jars from `/opt/tenshu/common`, Skiko from `/opt/tenshu/common`, the app's own jars from its own directory. Nothing from outside `/opt` and `/usr`. |

⚠ Not done: the packaging script building this, the two shared packages and their dependencies, the
other eight apps (the common set of all ten is 89 files, not these 125), an upgrade with shared files,
x86-64, and the restated gate invariant with its test. ⚠ The desktop entries were not installed, so the
window-to-app match of §13.4 was not looked at here.

### 14.2 As built: the shared files are in Control's package (measured 2026-12-01)

`scripts/linux_share_files.py`, run by the packaging script once every app is staged, moves into
Control's package **one runtime** (`/opt/tenshu/runtime`, Control's, which has every module the
others need: an app that needed more fails the build) and **every file all ten apps carry, byte for
byte** (`/opt/tenshu/common`). Each launcher's `.cfg` is pointed there, as in §14.1.

- **No new package.** Every app already depends on `tenshu-control (= <version>)`, so the shared files
  can never be of another build than the app, and removing Control still removes everything.
- **What is shared is decided by content over all ten**, so every run packages all ten. Named apps on
  the command line now limit what is *built*, not what is packaged.
- An app's `resources/` stays its own, and a `native/` directory moves whole or not at all, because a
  launcher option names the directory.
- **The gate.** `LinuxInstallLayout` no longer says an app loads only from below its own directory:
  it loads from below `/opt/tenshu`, which the walk already shows only root can alter. The two shared
  directories have no `bin/`, and a test keeps `runtime` and `common` from ever being an app's name.

- ⚠⚠ **An upgrade has a window it did not have before.** Jar names carry a hash of their content,
  and `dpkg` unpacks one package at a time. Once the new Control is unpacked, an app whose package is
  still the old one names jars that are gone; an app unpacked before Control names jars that are not
  there yet. `Depends` orders the configuring, not the unpacking. So an app *started* while `apt` is
  still working can fail to start, and after an interrupted upgrade every app does until
  `dpkg --configure -a` finishes it. Before this each package was complete in itself. *Read* from how
  `dpkg` works, not run. A `Pre-Depends` would close one half and is not set.
- A launcher option that names a path in the app directory in a form the script cannot follow fails
  the build, and so does one that names a directory only part of which is shared.

*Measured* on the VM of §8 (arm64), all ten packaged from the images of §13.7:

| | Before (§13.7) | Shared |
|---|---|---|
| Download, all ten | 1,105 MB | **180 MB** |
| Installed, all ten | about 2.3 GB | **319 MB** |
| `tenshu-control` | 134 MB | 133 MB: the same content, with the runtime and the 90 shared files now in the shared directories |
| Each app | 105 to 113 MB | 2.0 to 9.8 MB |
| Packaging time, images built | not timed | 58 s |

| Case | Result |
|---|---|
| Install of Drive alone | Refused, as before. |
| Install of all ten | Installed. `/opt/tenshu` holds the ten apps, `runtime` (113 MB) and `common` (107 MB). Nothing group- or world-writable, setuid, or owned by anyone but root. |
| Each of the nine apps, started alone against a set-up Control | Attested and admitted, matched to its desktop entry. Its runtime libraries come from `/opt/tenshu/runtime`, Skiko and 87 open jars from `/opt/tenshu/common`, 12 to 49 jars from its own directory, nothing from outside `/opt` and `/usr`. |
| Control | Maps Skiko and the SQLite driver from `/opt/tenshu/common`. |
| All ten replaced under a running Control (hidden) and Drive | Control restarted itself 25 s after `dpkg` finished. Drive showed the notice of §13.6; Restart started a new Drive that the new Control admitted. |
| `apt remove tenshu-control` | Removes all ten. `/opt/tenshu` and the desktop entries are gone. |

⚠ The replacement was a reinstall of the other version number of the same build. ⚠⚠ In a first try
Control did not come back, and that was the test's doing, not the layout's: its systemd unit ended
with its main process and took the successor with it, the case §13.2 already names for systemd
before 250. ⚠ Not run: an app left running through the replacement and then *used*
(its jars are gone from under it; §13.6's notice is what it has). x86-64 is §14.3: built, installed,
started and removed in a container, with no upgrade.

### 14.3 The shared layout on x86-64

*Measured* 2026-12-01 in a cloud sandbox at `b3ffb122f`, not in the VM: Ubuntu 24.04.5 x86-64
(`dpkg --print-architecture` = `amd64`), glibc 2.39, dpkg 1.22.6, JDK 17.0.21.1 and 25.0.5.1, running
as root. ⚠ The kernel is the sandbox's own, 6.18.44, not Ubuntu's 6.8. The display was `Xvfb` and the
session bus a bare `dbus-run-session`, as in §13.3: no desktop, no window manager, no Secret Service,
no tray host, no accessibility bus.

**No change to any script was needed.** `scripts/test_linux_stage_natives.py` (15 tests) and
`scripts/test_linux_share_files.py` (23 tests) pass, and `scripts/linux-package.sh` built all ten
from source on its first run. No app needs a runtime module Control's runtime lacks, no launcher
option was one the script cannot follow, and `native/sqlite` is identical in all ten.

| | arm64 (§14.2) | x86-64 |
|---|---|---|
| What the script reports as shared | the runtime and 90 files | the runtime and 90 files (107 MB) |
| Download, all ten | 180 MB | **182 MB** |
| Installed, all ten (`du -sm /opt/tenshu`) | 319 MB | **324 MB**: `runtime` 114 MB, `common` 108 MB, Control's own 49 MB, the nine apps 3 to 12 MB each |
| `tenshu-control` | 133 MB | 136 MB, `Installed-Size` 275,676 kB |
| Each app | 2.0 to 9.8 MB | 2.0 MB (Contacts) to 11 MB (Drive) |
| Build of the ten images and the packages, from a cold Gradle daemon | not timed | 11 min 47 s on 4 cores |
| Packaging time, images built | 58 s | 71 s |

| Case | Result |
|---|---|
| Control fields | `Architecture: amd64` in all ten. Control depends on the same 31 library packages as in §13.3, `libc6 (>= 2.39)` among them. Each app: `tenshu-control (= 1.0.5)` first, then `libc6`, `libgcc-s1` and `libstdc++6`, which is what its launcher links against. |
| Contents of `tenshu-control` | `/opt/tenshu/runtime` (the modules of §14, `jdk.security.auth` among them), `/opt/tenshu/common` (87 jars, Skiko's library with its checksum file, `native/sqlite/libsqliteJni.so`) and `/opt/tenshu/control`. Neither shared directory has a `bin/`. |
| Contents of each app | The launcher in `bin/`, `libapplauncher.so`, the icon, the `.cfg`, `.jpackage.xml` and 12 (Calendar) to 49 (Timeline) jars of its own. No runtime, no native library. *Read in full* for Drive and Maps, counted for the others. |
| Owners and modes, all ten | Every entry `root/root`. Nothing group- or world-writable, setuid, setgid or sticky. The only symbolic links are 34 relative ones inside `runtime/legal`. |
| Launcher `.cfg`, all ten | `app.runtime=/opt/tenshu/runtime`; 87 `app.classpath=/opt/tenshu/common/…` entries and the rest `$APPDIR/…`; `-Dskiko.library.path=/opt/tenshu/common`; `-Dandroidx.sqlite.driver.bundled.path=/opt/tenshu/common/native/sqlite`. Control keeps `-Donnxruntime.native.path=$APPDIR/native/onnxruntime`. No `/opt/tenshu` path in any `.cfg` names a file the packages do not install. *Read line by line* for Control, Drive and Maps. |
| Native libraries | The 39 `.so` files in the ten packages, the ten launchers and the runtime's `jspawnhelper`: all ELF64 x86-64 by `readelf -h`. |
| Native entries left in a jar | None in all 492 jars (the staging script's own detector, nested archives included). |
| `apt-get install` of Drive alone | Refused: *Depends: tenshu-control (= 1.0.5) but it is not installable*. Nothing installed. |
| `apt-get install` of all ten | Installed. Under `/opt/tenshu` nothing is owned by another user or group, nothing is group- or world-writable, setuid, setgid or sticky; `/opt/tenshu`, `runtime`, `common`, each `<app>`, each `bin` and each launcher are `root:root 755`. |
| `desktop-file-validate`, `appstreamcli validate --no-net` | Both accept the installed files of all ten. |
| Control started from `/opt/tenshu` | Stays up for the whole run. Maps Skiko and `libsqliteJni.so` from `/opt/tenshu/common`, 15 libraries from `/opt/tenshu/runtime`, and holds 87 jars open from `common` and 124 from its own directory. |
| Each of the nine apps, started alone against that Control | `peer attested: <app> (installed at /opt/tenshu/<app>/bin/<Launcher>, pinned by pidfd)` in Control's log, once per app, and `TenshuSchemaAnnounce: app.tenshu.<app> admitted=true` in the app's. A window of class `app-tenshu-<app>-MainKt` is mapped. No exception in any app's log but Skiko's *Cannot create Linux GL context*. |
| Where each app's files come from | 14 or 15 libraries from `/opt/tenshu/runtime`, Skiko from `/opt/tenshu/common`, 87 open jars from `common`, 12 to 49 from its own directory, the same counts as on arm64. No jar from anywhere else, **no library from outside `/opt` and `/usr`**, and nothing from another app's directory. |
| Other files mapped | As in §13.3: the JVM's `/tmp/hsperfdata_<user>/<pid>`, fontconfig's caches under `/var/cache`, Mesa's shader cache index under the home directory, an X shared-memory segment, and Control's own `objects.db-shm`. Data, not code. |
| `apt-get remove tenshu-control` | Removes all ten. `/opt/tenshu`, the desktop entries, the metainfo and the icons are gone. |

How the apps were started: as in §13.3, a clean environment (`env -i`) with `DISPLAY`, `XAUTHORITY`,
the session bus address, a throwaway `HOME`, `TENSHU_DATA_DIR` and `TENSHU_IPC_DIR` in a short
temporary directory, and `TENSHU_RELAY_URL` pointed at a closed local port. Control first, then each
app for 20 s on its first screen, one at a time, with nothing done in any of them. The device was
never set up: Drive's window draws *Set up Tenshu Control*, the only one looked at.

- ⚠ The sandbox's `JAVA_TOOL_OPTIONS` and `_JAVA_OPTIONS` were left out, as in §13.3. Nothing here
  says what a start with them does.
- Without a Secret Service Control logs *no Secret Service on the session bus; secrets will not
  persist* and carries on. Without a tray host it logs nothing about the tray. Without an
  accessibility bus GTK prints one `dbind` warning. All as in §13.3.
- The apps open no store of their own on their first screen, so the shared `libsqliteJni.so` was
  seen loaded in Control only.
- The *Problems writing to Binary store* failure of §13.3 did not happen in this run.

**Not run on x86-64**

- A real desktop session, a window manager, Ubuntu's own kernel, and a normal user: everything ran as
  root, so the gate's ownership checks compared root with root. Whether a desktop matches each window
  to its desktop entry (§13.4) was not seen; only the window class was read.
- An upgrade of any kind: the rows of §13's table, §13.2, §13.6, and the unpacking window §14.2 names.
- A keyring, a tray host, start at login, `jcmd` against a running app.
- ONNX Runtime loading: no model was started, so its two libraries were checked in the package only.
- A device that is set up or paired, and any relay.
- The refusals of §12.4's table, and an app started with no Control running.
- Any other distribution or release: the packages were built and installed on the same Ubuntu 24.04.

### 14.4 The live map in the packages (x86-64, measured 2026-12-15)

Fit, Maps, Timeline and Photos now depend on `:ui-map-maplibre` on Linux too (`photos-places-map.md`
§6.1; Photos since PM-3 made it a map app), which brings MapLibre's OpenGL runtime and its native code into their images.

**What the runtime brings**, read from the resolved runtime classpath of `maps-desktop` on x86-64 and
from the arm64 module metadata on Maven Central (`maplibre-compose-runtime-opengl-linux-{x64,arm64}`
0.20.0): three jars carry native code, `lwjgl` and `lwjgl-opengl` 3.4.2 `natives-linux[-arm64]`, and
`maplibre-native-ffi-runtime-opengl-jvm` 0.202610.0 `natives-linux-{x64,arm64}` (the engine, 14.6 MB
unpacked on x86-64). The LWJGL EGL, GLES and Vulkan bindings carry none: they open the system's
libraries. `location-runtime-linux` and `dbus-java` carry none either.

**How each finds its library**, and so what the launcher is given (§13.1's table):

- ⚠⚠ LWJGL's `Library.loadSystem` looks on the **classpath first** and unpacks a copy it finds there
  into `/tmp`, whether `org.lwjgl.librarypath` is set or not; only with no classpath copy does it try
  the property's directory (`<dir>/org/lwjgl/opengl/liblwjgl_opengl.so`, then the bare name). Staging
  works because it empties the jar. Both its libraries go to `native/lwjgl/`, flat, though the opengl
  one sits a directory deeper in its jar; `Library` refuses two staged files of one name.
- The engine's loader (`org.maplibre.nativeffi.internal.loader.NativeLibrary`) reads
  `org.maplibre.nativeffi.library.path` first, then `MAPLIBRE_NATIVE_FFI_LIBRARY_PATH`, then unpacks
  from the classpath. ⚠⚠ **True of 0.20 only**: since maplibre-compose 0.22 (runtime
  `maplibre-compose-runtime-linux-*`, engine `maplibre-native-ffi-runtime-jvm` `natives-linux-*`) the loader
  reads neither, and the launcher passes Tenshu's `tenshu.maplibre.library` instead
  (`desktop-basemap-renderer.md` §10). ⚠ The property names **the library file itself**. `linux_stage_natives.py` grew
  a `names_file` for it, and a library may now be spread over several jars: its files are required
  over the image, each from exactly one jar (`test_linux_stage_natives.py`).

**What the libraries need.** The engine, `liblwjgl.so` and `liblwjgl_opengl.so` link only libc, libm,
libpthread and libdl, so `depends_of` adds nothing for them. ⚠⚠ They open the GL stack by name when a
map starts: LWJGL's EGL `libEGL.so.1`, its GL `libGLX.so.0`, and the engine, whose strings name
`libOpenGL.so.0`, `libGL.so.1`, `libEGL.so.1` and `libGLESv2.so.2`. `linux-package.sh` therefore adds
`libegl1, libglx0, libopengl0 | libgl1` to any package whose launcher names the engine. *Read, not
measured*: which of `libOpenGL.so.0` and `libGL.so.1` the engine takes. It does not open
`libGLESv2.so.2` on Linux: maplibre-compose 0.20.0's `DesktopEglContext` binds the GLES API only for a
Metal device, and desktop GL otherwise. Those are glvnd's dispatchers only; the driver behind them (Mesa's, a vendor's) is
the machine's and is not declared.

*Measured* in a cloud sandbox as in §14.3: Ubuntu 24.04.5 x86-64, 4 cores, Xvfb, a bare
`dbus-run-session`, no GPU, root.

| Case | Result |
|---|---|
| `scripts/linux-package.sh` | Built all ten from source and packaged them. ⚠ It first failed in `depends_of`: this sandbox's `libfreetype.so.6.20.1` is under a **local** diversion, whose `local diversion from/to:` lines `dpkg-query -S` prints before the owner. The script skipped only `diversion by` lines; it now skips both. |
| Staged | `native/lwjgl` and `native/maplibre/libmaplibre-native-c.so` in Fit, Maps and Timeline (Photos was wired after this run; arm64 below), beside `native/sqlite` |
| Shared (§14) | The runtime and 87 files, as before. MapLibre's jars and natives are in three apps, not ten, so each of the three keeps its own copy. |
| Depends, the three map apps | `tenshu-control (= 1.0.7), libc6 (>= 2.39), libgcc-s1 (>= 14.2.0), libstdc++6 (>= 14.2.0), libegl1, libglx0, libopengl0 \| libgl1`. The other seven are unchanged. |
| Size | Maps 28 MB, Fit 27 MB, Timeline 30 MB to download; 40 to 43 MB each installed. `/opt/tenshu` with all ten: 428 MB (324 MB in §14.3). ⚠ About 30 MB of each map app is the same MapLibre, three times over. |
| Native entries left in a jar | None in all 600 installed jars. All 48 `.so` files are ELF64 x86-64. |
| The natives, loaded from the installed package | A probe class run by a copy of the `TenshuMaps` launcher, with the installed `.cfg` (its `$APPDIR` spelled out) and only the main class changed, so the packaged runtime and the launcher's own options: LWJGL's debug loader says *Loaded from org.lwjgl.librarypath: /opt/tenshu/maps/lib/app/native/lwjgl/liblwjgl.so*, and the same for `liblwjgl_opengl.so`; MapLibre's loader reports `/opt/tenshu/maps/lib/app/native/maplibre/libmaplibre-native-c.so (org.maplibre.nativeffi.library.path)`, render backends `[OPENGL]`, GL context providers `[EGL]`. An EGL 1.5 display came up on Mesa. No library mapped from a temporary directory, and nothing new in `/tmp` but Xvfb's own lock files. |
| Fit, Maps and Timeline from `/opt` | Started against Control as in §14.3, 25 s each: *peer attested* for each, `admitted=true`, a window drawn. Skiko logs *Cannot create Linux GL context* and falls back to software, the `llvmpipe` refusal of `photos-places-map.md` §6.1. Every library mapped is from `/opt` or `/usr`. No `UnsatisfiedLinkError` or `NoClassDefFoundError`. |

**arm64, the four map apps** (measured 2026-12-15 in the Lima VM, Ubuntu 24.04.5 arm64, the
branch with Photos wired):

| Case | Result |
|---|---|
| `scripts/linux-package.sh` | Built and packaged all ten. `native/lwjgl` and `native/maplibre/libmaplibre-native-c.so` staged in Fit, Maps, Timeline and Photos, and only those four declare `libegl1, libglx0, libopengl0 \| libgl1`. |
| Size | Fit 27 MB, Maps 28 MB, Photos 29 MB, Timeline 30 MB to download; 40 to 43 MB each installed. `/opt/tenshu` with all ten: 456 MB. ⚠ The same MapLibre four times over. |
| Native entries left in a jar | None in all 635 installed jars. All 50 `.so` files are ELF64 aarch64. |
| Installed over a 1.0.5 suite, started from `/opt` | Control, Photos and Maps started; Control logged *peer attested* for Photos and Maps (`/opt/tenshu/<app>/bin/…`, pinned by pidfd) and each was `admitted=true`. Skiko fell back to software (*Cannot create Linux GL context*), so no map screen and no engine load; the device was not set up (the login keyring stayed locked), so each app stopped at *Set up Tenshu Control*. Nothing of LWJGL or MapLibre appeared in `/tmp`. |

**Not seen**

- ⚠⚠ **A map drawn by a packaged build, on any machine.** With no GPU, Skiko draws in software and
  `MapLibreDesktopHost` refuses the map before any engine class loads, so the running apps never
  mapped the MapLibre natives: only the probe did. And the device was never set up, so each app
  stopped at *Set up Tenshu Control*; "Map not available" was not on screen either.
- That the engine creates a context and renders on EGL from `/opt`: the probe stopped at loading it.
- The arm64 packages: staged by the same table, whose arm64 paths were read from Maven Central's jars,
  but not built.
- Real GPU hardware, Wayland, a desktop session, a normal user (§14.3's list applies).

---

## 15. L4: the APT repository

### 15.1 The design

One static repository, one suite (`stable`), one component (`main`), holding **exactly one version of
the whole suite** for every architecture it carries. `scripts/linux-release.sh`, run on the Linux host
that built the packages, makes it under `build/linux-release/apt/`, unsigned; `scripts/linux-sign-release.sh`
signs it on the Mac that holds the key and adds the files marked *signed*:

```
pool/main/<package>_<version>_<arch>.deb
dists/stable/main/binary-<arch>/Packages{,.gz,.xz}
dists/stable/main/binary-<arch>/by-hash/{SHA256,SHA512}/<hex>
dists/stable/Release
dists/stable/{Release.gpg, InRelease}                       signed
tenshu-archive-keyring.gpg     the public key, for /etc/apt/keyrings/   signed
tenshu.sources                 the deb822 source, `Signed-By:` that keyring
```

- **One version, whole.** A missing package, a second version, or a package outside the suite fails the
  build. `apt upgrade` must never see a Control its apps do not match (§4.2).
- ⚠⚠ **Switched by one file.** The Release says `Acquire-By-Hash: yes`, so apt fetches every index by
  its hash and the indexes are as immutable as the packages: `InRelease` is what moves apt from one
  release to the next (§4.2's requirement). ⚠ The plain `Packages*`, `Release` and `Release.gpg` are
  rewritten too, for a client that does not fetch by hash or falls back to the plain path, so
  publishing keeps an order: **the packages, the by-hash copies, `InRelease`, then `Release`,
  `Release.gpg` and the plain indexes**, and the previous release's packages and by-hash copies stay
  for a grace period, because a client that read the old `InRelease` a moment ago still asks for them.
- **The key.** The scripts name the key by its primary's full fingerprint, never make one and never
  read a passphrase. The signing script checks its own output the way apt does: against the exported
  public key alone. The Release names the primary in `Signed-By`, which tells apt which key may sign
  the **next** Release, and apt accepts a signature by a subkey of it (measured, §15.3). The release
  is signed by the subkey; a signature by the primary itself is refused.
- **Weak hashes are left out**: no MD5 or SHA1 lists in the Release or the indexes.
- **A test repository is asked for by name** (`--test-uri`) and said in the last line, so one that
  names a test server is not published by mistake.
- **On a user's machine** the key goes to `/etc/apt/keyrings/` and the source names it, so the key is
  trusted for this repository only, never system-wide (§5.1).

### 15.2 Measured (2026-12-01)

On the VM of §8, with the ten packages of §14.2, a **throwaway** ed25519 key in a temporary keyring,
and the repository served by a local HTTP server. Nothing was published.

| Case | Result |
|---|---|
| Build | One `stable/main/binary-arm64` index of the ten packages, signed. `gpgv` against the exported key accepts `InRelease` and `Release.gpg`. |
| Keyring in `/etc/apt/keyrings/`, `tenshu.sources` in `sources.list.d`, `apt-get update` | The source is read; `tenshu-drive` has a candidate. |
| `apt-get install tenshu-drive` | Installs Control with it. |
| ⚠ The first build | Gave only SHA256 copies under `by-hash/`. apt asks by **SHA512**, the strongest hash the Release lists, found nothing, and fell back to the plain index (`Ign:` then a second `Get:`). The script now writes both. |
| A 1.0.6 release published into the served tree, every file but `InRelease` first | `apt-get update` still saw 1.0.5. |
| `InRelease` replaced last | `apt-get update` fetched the new index through `by-hash/SHA512/<hex>`, and only that. `apt-get install --only-upgrade` took Control and Drive to 1.0.6 from the pool. |
| `InRelease` edited after signing | Refused: *BADSIG*, the old index kept. |
| `InRelease` signed by another key | Refused: *NO_PUBKEY*, the old index kept. |

⚠ The 1.0.6 packages were the 1.0.5 ones under another version number.

### 15.3 Owed

- **The key, decided (2026-12-01):** a primary key that only certifies, kept offline, and a signing subkey
  in gpg's keyring on the maintainer's Mac, passphrase in the Keychain through pinentry-mac; no expiry
  on either (a user's keyring is the copy they downloaded once). `scripts/linux-release.sh` builds the
  repository unsigned on Linux; `scripts/linux-sign-release.sh` signs it on the Mac and refuses a
  signature by the primary. *Measured* in the VM with a throwaway key in that shape (the primary's
  secret removed, `sec#`): signed by the subkey, and `apt update` accepted it with the primary's
  fingerprint in `Signed-By`. Runbook §1 has the commands that make the key. The key exists since 2026-12-02: primary
  `959E7123ED14766CB3AEB53AA1AA56B261F8D126`, signing subkey `8EB885DDF4794064489B584FAF92C8AA7C1C8A14`.
  ⚠ The primary's offline backup is runbook §1, steps 4 to 6; until it is made, the Mac holds the only copy.
- **Which apps a release offers:** whatever `linux-package.sh` made. 1.0.5 offers all ten.
- **Publishing: built, and run for 1.0.5 (§15.6).** `scripts/linux-direct-publish.sh` (runbook `docs/how-to/linux-release.md`)
  uploads in the order of §15.1 with long caching on the packages and by-hash copies and a minute on the
  rest, deletes nothing, writes `store/linux-release.json` last, and has `--dry-run` and `--verify`.
  Its checks need no gpg: every file the signed Release covers is hashed against it, and the keyring's
  primary fingerprint is read from the key packet (exactly one key: apt trusts every key in the file)
  and compared with the Release's `Signed-By`. It enforces what the download pages accept (an x.y.z
  version, amd64 or arm64, the suite's package names), so no upload can leave a manifest the site
  refuses. A package already in the bucket is kept only if the hash stored with it matches.
  `--verify` also checks that the served `InRelease` names the manifest's version and key. *Measured*:
  its tests (`scripts/test_linux_publish.py`, a real gpg key as the fingerprint fixture), and its dry run
  on a repository `linux-release.sh` made in the VM with a throwaway key (24 uploads, in order). Deleting a
  previous release after the grace period is not built.
- ⚠ **Key rotation.** Once a Release names a key in `Signed-By`, apt accepts the next Release only from
  that key. Moving to a new key takes one transition Release that names both. A new **subkey** of
  the same primary needs none: the keyring package brings it (§15.4).
  ⚠ Neither script builds a transition Release yet: both expect exactly one fingerprint in `Signed-By`.
- ⚠ **No expiry has a cost.** A subkey that leaks stays valid for a machine until a revocation reaches
  it, which the keyring package does with that machine's next upgrade (§15.4), not sooner.
- **Both architectures in one release.** The script takes several package directories; one build host
  makes one architecture, so a release is assembled from two hosts' output. For 1.0.5: amd64 from the
  public repository's `linux-packages.yml` workflow, arm64 from an arm64 Ubuntu 24.04 host.
- `Valid-Until`, which stops a server from serving an old, validly signed `InRelease` for ever (new
  installs would get the old version), but needs a re-signing schedule.
- Beyond the grace period older versions are not kept: a downgrade through apt is not possible.
- The download page (§5.1) is built: `web/apex/support-pages/linuxDownload.ts`, one page per app and
  language at `/apps/<app>/download/linux/<lang>`, read at build time from a committed
  `store/linux-release.json` (schema 1), which the publish step writes and which names 1.0.5 since
  2026-12-04. Without it every page says "not available yet"; a malformed one fails the apex build.
  ⚠ Read at build time: a new release reaches the pages only with the next apex deploy. ⚠ The page pastes the manifest's keyring and
  source URLs into a root shell, so the loader admits only `https://releases.tenshu.app/` and plain path
  characters. The app pages' platform switch has a Linux tab (2026-12-05): `platforms.ts platformOffer`
  reads the same manifest (`Releases`, threaded from the generator), so an app is "Install on Linux"
  exactly when its package is listed and "Coming soon" otherwise; the button opens this download page.
  The tab carries no "install Control first" note, since apt brings `tenshu-control` as a dependency.
  Auto-detect sends a Linux visitor to the Linux tab, but ChromeOS (which `detect` counts as Linux) to
  the web, and a browser whose client hint says Android (Chrome on a tablet sends a desktop Linux user
  agent) to Android. The six tabs fit one row on a 375px phone (measured in German, the widest).

### 15.4 The keyring package

`tenshu-archive-keyring` keeps every machine's copy of the repository key current, so a new signing
subkey or a revoked one reaches users with an ordinary upgrade instead of by hand.

- **The key is committed** at `packaging/linux/keyring/tenshu-archive-keyring.gpg`, the public half only.
  It is the repository's key: `scripts/linux-package.sh` builds the keyring package from it,
  `scripts/linux-release.sh` takes the fingerprint for `Signed-By` from it and refuses a keyring
  package that carries anything else, and `scripts/linux-sign-release.sh` checks both signatures against
  it alone, refusing a subkey it does not hold. The download page serves the same file.
- **The package** is `Architecture: all`, in every architecture's index, one version with the suite.
  It carries the key in `/usr/share/tenshu-archive-keyring/` and its `postinst` copies it to
  `/etc/apt/keyrings/tenshu-archive-keyring.gpg` on every install and upgrade: the path the download
  page's first, hand-made copy went to and the source names. So no second source or second key file
  ever exists, and the page's commands are unchanged.
- **Control depends on it, in the same version**, so any machine with any Tenshu app has it. ⚠ The
  download page installs it **by name** as well (`apt install tenshu-archive-keyring tenshu-<app>`): as a
  mere dependency it would be marked automatic and autoremoved with the apps, leaving the key in place,
  still trusted and never updated again.
- **Every build host makes it**; a release of two architectures keeps the first copy (the two differ in
  timestamps only, and the key in it is checked).
- **Purging it stops using the repository**: its `postrm` removes the key and the source. A plain
  remove keeps them, as Debian expects of configuration. The page's uninstall section says
  `sudo apt purge tenshu-archive-keyring`.
- The upload manifest records it as `keyringPackage`, outside `packages`, which the download pages read
  as the apps to offer. `--verify` downloads it like the others.

A change of subkey is carried by a release still signed by the subkey users have; the signing script
checks the signature against the **published** key, so a release signed too early is refused. ⚠⚠ The
repository holds one release, so the switch to the new subkey waits a few releases and months: a machine
that was off while the carrying release was current would otherwise skip it and refuse the next one
(runbook §4). Signing with two subkeys at once would remove the wait and is not built. ⚠ A revocation
protects a machine only once it has upgraded.

*Measured* 2026-12-02 on the VM of §8, the ten app packages of §14.2 and the keyring package built by the
scripts, a **throwaway** key (certify-only primary, signing subkey S1) in place of the committed one,
served locally:

| Release | What changed | Result on the user's machine |
|---|---|---|
| 1.0.5, signed by S1 | First install with the download page's commands | `apt install tenshu-drive` installs the keyring package and Control with it; the key in `/etc/apt/keyrings/` is the packaged one. |
| 1.0.6, signed by S1 | A second subkey S2 added to the committed key | The upgrade brings it: the machine trusts S1 and S2. |
| 1.0.7, signed by S2 alone | | Accepted and upgraded. A machine with only the page's first key could not have verified it (`gpgv`: no). |
| 1.0.8, signed by S2 | S1 revoked in the committed key | Upgraded; the machine now holds S1 as revoked. |
| 1.0.9, signed by S1 (an attacker holding the old subkey) | | Refused: *REVKEYSIG*, the machine stays on 1.0.8. |
| `apt purge tenshu-archive-keyring` | | The key and the source are gone. |

⚠ The later releases were the 1.0.5 packages under other version numbers, with the keyring package
rebuilt around each changed key.

### 15.5 Rehearsal with the real key (2026-12-02)

The whole chain once with the maintainer's key, nothing uploaded:

| Step | Result |
|---|---|
| `linux-package.sh` and `linux-release.sh` in the VM, committed key | Ten app packages and `tenshu-archive-keyring`, 180 MB; the Release names `959E7123ED14766CB3AEB53AA1AA56B261F8D126`. |
| `linux-sign-release.sh` on the maintainer's Mac | Signed by the subkey `8EB885DDF4794064489B584FAF92C8AA7C1C8A14`, SHA512; both signatures verify against the committed key alone. |
| `linux-direct-publish.sh --dry-run` | Accepted: 25 uploads in the order of §15.1 and the manifest it would commit. |
| The signed repository served in the VM, added with the page's steps, `apt install tenshu-archive-keyring tenshu-drive` | `apt update` accepted the signature; Drive, Control and the keyring package installed, the two named ones marked as asked for; the key apt reads is the packaged one. Purge removed key and source. |

⚠ Served from the VM itself, not from the bucket: the upload, the caching and `--verify` have not run.
⚠ When this ran, the key's primary was still on the Mac and no backup existed (runbook §1, steps 4 to 6).

### 15.6 Published: 1.0.5 (2026-12-04)

The first release to the live repository, built from public `d768497f` (internal `38de38484`) and
recorded in `store/linux-release.json`:

| Step | Result |
|---|---|
| `linux-sign-release.sh` | Both signatures by the subkey `8EB885DD…`, verified against the committed key. |
| `linux-direct-publish.sh`, then `--verify` | 24 objects read back from the public URLs, `InRelease` included. |
| apt on Ubuntu 24.04 arm64, with the download page's key and source | `apt update` accepted the live repository and offered 1.0.5. |

⚠ The live install was checked on arm64 only; amd64 was built by the workflow and verified by hash.
