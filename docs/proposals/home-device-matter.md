# Matter on the Hub — a second device bridge

**Status:** v0.3 (2026-12-27) — **MT-1 built and run on a Pi**: an already-commissioned
bulb is driven from Home through the confined controller. **Pairing a new device with
`matter pair` has not run** (§4.1, §4.2). MT-2..MT-5 not
started. **MT-D2 (the controller listens on the LAN) is settled: accepted with its bounds**
(maintainer, 2026-12-27). ⚖️ **MT-D5's sealing question is still the maintainer's**; MT-D7
follows its recommendation (offline), which the first pairing under it has still to confirm (§4.2). Thread is scoped out to its own phase (§5)
and has not been run at all.

**Scope:** how a Matter device becomes a `HomeDevice` — the controller the hub talks to, how
a device is commissioned, where the fabric's credentials live, and what the hub node is
allowed to do on the home network to make that work. It is the second backend behind
HD-D3's `DeviceBridge` seam and changes none of HD-D1's three rows.

**Not in scope:** Thread beyond §5's outline; cameras over Matter
([`camera-service.md`](camera-service.md)); sharing a device onward to another ecosystem
(multi-admin); firmware updates; scenes and groups. Colour is in the service doc
([`home-device-service.md`](home-device-service.md) §3 HD-6), which covers this bridge too.

---

## 1. What the spike settled, and what it left

Settled, by running it (details in `home-device-service.md` §3 HD-5):

- A Matter controller exists that fits HD-D3's "proven upstream sidecar" rule: the
  **matter.js server** (`matter-server` on npm), successor of the archived
  python-matter-server. It ran unprivileged.
- **The hub node's own Bluetooth commissions a device**, through BlueZ over D-Bus, with no
  root and no extra radio.
- The contract is JSON over a WebSocket: commission, inventory, pushed attribute events,
  commands. Power, level and colour temperature answered in 20–50 ms.

Left open, and the reason this doc exists:

1. The controller **binds listeners on the LAN**. The hub's strongest property is that it
   listens for nothing.
2. Commissioning needs **two secrets** the Zigbee flow never had: the device's setup code and,
   for a Wi-Fi device, the household's Wi-Fi passphrase.
3. The controller holds a **fabric root key**. Lose it and every commissioned device has to be
   factory-reset.
4. It **calls out** to the CSA's ledger, and can fetch firmware.
5. A failed commissioning left BlueZ state that blocked the next attempt.

---

## 2. Decisions

### MT-D1 — The controller is the matter.js server, as a third sidecar

Same shape as HD-2: an upstream service in its own systemd unit beside `tenshu-hub`, under
its own user (`matter`), and the hub JVM a **client** of it. `MatterBridge` implements
`DeviceBridge` over the server's WebSocket.

- **No new JVM dependency.** The JDK's `java.net.http.WebSocket` is enough; the bridge sits
  behind a small `MatterServerClient` interface so tests run against a fake, the way
  `Zigbee2MqttBridge` runs against a fake broker.
- **Pinned.** The spike's `npm install` pulled 211 MB of dependencies. The deploy carries a
  `package.json` + `package-lock.json` with an exact version and installs with `npm ci`.
  ⚠ npm refused the dependency install scripts by default and the D-Bus Bluetooth path
  worked without them; keep it that way (it is what makes the raw-HCI backend, the one that
  needs privileges, unavailable).
- **Bluetooth via `NOBLE_BINDINGS=dbus`**, `--bluetooth-adapter 0`. Never the raw-HCI
  backend, never `setcap` on `node`.
- **Started with:** `--listen-address 127.0.0.1`, `--disable-dashboard`,
  `--primary-interface <the wired interface>`, `--default-fabric-label Tenshu`,
  `--disable-ota`, and a storage path on the encrypted volume (MT-D4).
- Rejected: a controller of our own on the JVM (the same "pure liability" verdict as a
  Zigbee coordinator stack, and Matter is the larger protocol); the Java/CHIP SDK embedded
  in the hub (native code in the process that holds the realm keys).

### MT-D2 — The sidecar listens on the LAN; the hub still does not

**Decided 2026-12-27 (maintainer): accepted, with the four bounds below, and stated in the
threat model when MT-1 lands.** The bounds are part of the acceptance, not hardening to add
later.

What the server binds, observed on the Pi: the loopback WebSocket; **one UDP and one TCP
port on all interfaces** for Matter's operational traffic; **mDNS on 5353**. It also
*advertises* itself as a Matter operational node.

This is not the listener §11.1 of the hub proposal and HD-D2 rejected, and the difference
is the argument:

- **It is how the protocol works on an IP network.** Devices are found by mDNS and report
  to the controller; a controller that hears nothing cannot keep a subscription. There is
  no outbound-only Matter.
- **It is not the hub.** The process holding the realm keys still opens no socket. The
  sidecar holds no realm key and cannot read a realm row.
- **It is not a bootstrap or control surface of ours.** Nothing of Tenshu's is reachable
  through it: an operational session needs a certificate from this fabric (CASE), and
  commissioning needs the device's passcode (PASE). §11.1's reasons — CGNAT, a public
  listener in front of realm keys — do not apply to a LAN-only protocol endpoint in front
  of a light bulb's fabric.
- **HD-D2's rejection stands as written**: that was a phone→hub fast path, a second way
  into the *command* channel. This adds no way to issue a `DeviceCommand`.
- **What it does overturn, and the acceptance covers:** §11.1 also says "nothing requires
  inbound connectivity to a device, so nothing should start requiring it now", and rejects
  a server "on the node". Matter requires it, on the node. The threat model's HD-2
  sub-amendment and T-HD-07 both say the node adds no listener; the MT-1 amendment rewrites
  those two passages. AV-D5's receiver (`audio-and-voice.md`) owes the same argument and
  can cite this decision as its precedent, not as its answer.

Bounds, all part of the decision:

1. **Wired interface only where the server allows it** (`--primary-interface`); MT-1 checks
   what that flag actually restricts, because the spike saw binds on all interfaces with it
   set.
2. **A host firewall rule**, shipped with the deploy: inbound to the operational port only
   from link-local and the LAN's own prefixes; nothing else new inbound.
3. **TCP off if it can be turned off.** The log said `TCP transport enabled (incoming=true)`;
   lights do not need it.
4. **The unit is sandboxed**: own user, `NoNewPrivileges`, and `ProtectSystem=strict` with
   `ReadWritePaths=` its storage path. That is stricter than `zigbee2mqtt.service`, whose
   `ProtectSystem=full` leaves `/var` and `/opt` writable.

There was no narrower variant: without this, Matter is not buildable on the hub.

### MT-D3 — Identity and mapping

- **`bridgeId` = `matter:<hub device id>`**, and the bridge announces itself as an
  inventory row whose `deviceId` is the `bridgeId` — HD-2's shape exactly.
- **One row per application endpoint:** `deviceId` =
  `matter:<hub device id>:<nodeId>:<endpointId>`. Endpoint 0 (the root node) never becomes
  a row; a power strip or a Matter bridge becomes several. Node-level facts that sit on
  endpoint 0 (battery from PowerSource, reachability) are attributed to every row of that
  node.
  ⚠ The node id is minted by the controller at commissioning. A device that is
  factory-reset and commissioned again is a **new row**, and its name and room do not
  follow. Accepted for v1; `BasicInformation.UniqueID` is optional and may change on reset,
  so there is nothing better to key on.
- **Capabilities from clusters**, not from the device-type id: OnOff → `power`;
  LevelControl → `level` (1–254 ↔ 0–100, the same rounding rule as Zigbee's brightness);
  ColorControl with the colour-temperature feature → `colorTemp`, with the hue/saturation or
  the xy feature → `color`; TemperatureMeasurement,
  RelativeHumidityMeasurement, PowerSource (battery) likewise. The device type picks the
  `kind` only.
- **Verbs:** `setPower` → `On`/`Off`, `toggle` → `Toggle`, `setLevel` →
  `MoveToLevelWithOnOff`, `setColorTemp` → `MoveToColorTemperature`, `setColor` →
  `MoveToHueAndSaturation` (`MoveToColor` on a light with xy alone). `execute` returns *accepted* when the server acknowledges; the
  confirmed state arrives as an `attribute_updated` event, so `newState` is `null` — the
  zigbee2mqtt case of the seam, not the simulated one.
- **State is pushed.** `start_listening` returns the inventory and subscribes; no poll.
  `DeviceStatePublishGate` applies unchanged.
- **Everything a device reports is untrusted input** — vendor and product names, node
  labels. T-HD-04's sanitiser and bounds apply as they do to air-sourced Zigbee metadata;
  the source is now the LAN.

### MT-D4 — The fabric key and the Wi-Fi passphrase live on the encrypted sidecar volume

The server's storage holds the fabric's root key, the operational credentials, and the
Wi-Fi passphrase it hands to each new device. That is T-HD-06's class — a household
credential at rest — and gets T-HD-06's answer: an encrypted disk, mounted before first
start, each sidecar's directory owned by its own user, `RequiresMountsFor=` in both units.

- **One sidecar volume instead of one partition per sidecar.** The how-to's second LUKS
  partition becomes `/var/lib/tenshu-sidecars`, with `zigbee2mqtt/` and `matter/` inside,
  each `0700` and owned by its own user, under a root-owned mount point. A third partition
  would mean repartitioning a paired hub.
  ⚠ This is not free. zigbee2mqtt takes its data dir from the `ZIGBEE2MQTT_DATA`
  environment variable (upstream behaviour, not yet used in this tree); the unit's
  `RequiresMountsFor=` and `ReadWritePaths=`, the fstab line, how-to §2.1/§7.3, the comment
  in `zigbee2mqtt-configuration.yaml` and T-HD-06's text all name `/opt/zigbee2mqtt/data`
  today and change with it. A hub deployed before MT-1 needs a one-time move of z2m's
  files from the filesystem root into the subdirectory.
- **Fabric loss is device loss.** A wiped storage path orphans every device: each needs a
  factory reset and a new commissioning. v1 states this in the how-to and backs the path up
  with the node, nothing more.
- *Open (Q2):* escrowing the fabric credentials into the realm, sealed, so a replacement
  hub resumes the same fabric. Attractive, and it makes the realm hold a key that
  commands physical devices; not decided here.

### MT-D5 — ⚖️ Commissioning: the code rides a sealed command; v1 pairs at the box

Matter admission is not a window. It is **a secret the user reads off the device**, plus
network credentials. Two steps, in this order:

**MT-1 — pair at the box.** `tenshu-hub matter pair` in a terminal, as `tenshu-hub pair`
is today: it asks for the code (and once, for the Wi-Fi name and passphrase) and talks to
the local server. No secret enters the realm. This is the spike's flow made a subcommand,
and it is enough to bridge real devices.

**MT-3 — pair from Home.** The bridge row advertises a new `CAP_COMMISSION`; Home's *Add
device* offers "enter or scan the code" for such a bridge and the pairing window for a
`CAP_PERMIT_JOIN` one. The command:

- `VERB_COMMISSION`, addressed to the bridge row, like `permitJoin` — so it inherits the
  consumed journal and the 2-minute window. A replayed commission is inert twice over: the
  window refuses it, and the device's commissioning window is closed once it has joined.
  (The passcode itself is static: a factory reset reopens the device to the same code.)
- **`argValue` is sealed to the hub**, not plaintext. The hub mints an X25519
  *commissioning key* on first start and publishes the public half in its bridge row's
  extras; Home seals `{code}` with `sealToIdentity` (`info =
  "tenshu/home/matter/commission/v1"`, `aad = commandId`). Reason: a `DeviceCommand` is a
  synced row that every realm device stores and no one deletes. Realm devices are trusted
  peers, but "trusted to run the home" is not "should keep the Wi-Fi passphrase forever in
  a browser's IndexedDB".
  ⚠ **Sealing protects against retention, not against an active realm device.** The bridge
  row is writable by any realm device, so T-HD-03's actor can swap in its own key and read
  the next passphrase. Closing that needs the hub to sign the key with an identity the
  roster already vouches for; MT-3 decides whether to.
  Details MT-3 fixes: the blob is base64url in `argValue` (a string field); the private
  half lives in the hub data dir beside `wrap.key`; the host unseals, so a bridge never
  sees a sealed blob.
- **The Wi-Fi passphrase travels the same way, once**: `VERB_SET_NETWORK`, sealed
  `{ssid, passphrase}` under its own `info` (`"tenshu/home/matter/network/v1"`), stored only in the server's storage (MT-D4). Home never reads it
  back; the bridge row says only *whether* a network is set.
- **Progress and failure ride the bridge's state row**: an extras field
  `commissioning = idle | running | failed:<reason>`, never the code.
  ⚠ State extras are outside `DeviceStatePublishGate`'s change comparison, and a bridge
  row's only typed field is `online`, so a progress change alone publishes nothing until
  the hourly heartbeat. MT-3 gives the host a forced publish for the bridge row (as
  `handleCommand` already forces one for a command outcome).
  ⚠ A wrong Wi-Fi passphrase surfaced in the spike only as a four-minute timeout; the UI
  must say "still joining your Wi-Fi" for that long and then name the likely cause.
- **Seam change:** `DeviceBridge` gains `suspend fun commission(request): BridgeCommandResult`
  with a default of `UNSUPPORTED`; `setPermitJoin` stays for radios that have a window. The
  host routes by verb.
  ⚠ **`commission` returns *accepted* as soon as the server takes the request and never
  awaits the commissioning.** The host's command collector is sequential: a call held for
  the 90 s good case or the four-minute timeout would age every other command for that
  bridge past the 2-minute window, and the lights would stop answering during a pairing.
  The command outcome therefore means "started"; the result is the forced publish above.

⚠ **The device has to be within Bluetooth range of the hub.** Phone-assisted commissioning
(the phone does the Bluetooth leg) needs a path from phone to controller: the controller's
WebSocket on the LAN, the control surface MT-D2 and §3 row e keep on loopback. Out of scope; a real limit for a hub in a cupboard.

*The decision for the maintainer:* whether sealing is worth its cost (a new key on the hub, and
a sealing call site: `sealToIdentity` is implemented on all four platforms but today is
called only proxy-side, so MT-3 needs either a new op that seals in the proxy, with the
plaintext crossing the app↔Control IPC, or a `:core-common` dependency in
`:home-shared-logic`) or whether
plaintext in the realm is acceptable for the code alone, with the passphrase set at the box
only. Recommendation: seal both; the passphrase is the one secret here worth more than the
home's lights.

### MT-D6 — A failed commissioning must leave nothing behind

The spike's second attempt died before connecting because BlueZ still held the device
object from the first. A bridge that cannot retry is not shippable.

MT-1 reproduces it and picks the smallest remedy that holds: removing the device through
BlueZ's D-Bus API before each attempt, or a server restart between attempts, or an upstream
fix if it is a bug there. ⚠ The removal belongs in the sidecar's own unit (a helper or
`ExecStartPre=`), not in the hub JVM: `dbus-java` is in the version catalog, but calling
BlueZ from the hub would give the process that holds the realm keys a system-bus client
and a second user needing Bluetooth access. Which one is a finding,
not a decision; that one of them ships with MT-1 is the decision.

### MT-D7 — ⚖️ What the node may fetch

Today the hub node's only destination is the relay. The server adds two:

- **The CSA's ledger (DCL)**, at start and daily, for attestation roots and vendor names.
  **Recommendation: `--dcl-offline` if MT-1 shows attestation still verifies against the
  data the server ships with; otherwise online, listed as an egress in the threat model.**
  The spike did not establish which it is.
- **Firmware (OTA)** from vendor URLs. **Off in v1** (`--disable-ota`): it is both an
  egress and an authority (the node would push code to devices) that nothing here has
  designed.

⚠ A Matter-over-Wi-Fi device also has its **own** route to the internet and may talk to its
vendor regardless of what controls it. That is outside the hub's reach and the docs must
not imply otherwise. Isolating such devices on a separate network usually breaks Matter,
which needs mDNS on one segment.

---

## 3. Threat model

No amendment in this change: nothing is built (House Rule #2 ties the amendment to the
code). It lands with **MT-1**, the first change that ships the sidecar, as a new surface
beside #17b and a new §8 group, cross-referenced from §8.20. What it has to cover:

| | Threat | Defence proposed here |
|---|---|---|
| a | LAN-sourced device metadata becomes hostile realm content | T-HD-04's sanitiser and bounds, source widened to the LAN (MT-D3) |
| b | The controller's LAN listeners | MT-D2's four bounds; CASE/PASE as the admission, not the port |
| c | Fabric root key and Wi-Fi passphrase at rest | T-HD-06's answer, on the sidecar volume (MT-D4) |
| d | Commissioning secrets in synced rows | Sealed to the hub's commissioning key; never read back (MT-D5) |
| e | The local WebSocket as a control surface | T-HD-07's class: loopback only, dashboard off. *Open (Q3):* a unix socket with file permissions would close "any local process" |
| f | A large Node dependency tree parsing LAN input | Own user, sandboxed unit, pinned lockfile, no install scripts (MT-D1) |
| g | New egress: DCL, and OTA if ever enabled | MT-D7 |
| h | A stale or replayed commission | Journal + 2-minute window, inherited (MT-D5) |

The header claim that the hub "listens for nothing" stays true of the hub. The amendment
must state plainly that **the node** now does.

---

## 4. Phasing

- **MT-0 — spike.** Done 2026-12-27.
- **MT-1 — the bridge, paired at the box.** Sidecar unit + pinned install + sidecar volume
  + firewall rule; `MatterBridge` (inventory, state, the three verbs) behind `--matter`;
  `tenshu-hub matter pair`; MT-D6's remedy; the threat-model amendment; how-to §8. Small owed items: a third
  consumed-commands journal, `hasBridges` counting `--matter`, and T-HD-04's sanitiser
  lifted out of the Zigbee contract object into shared hub code. Checks
  owed by this phase: what `--primary-interface` restricts, whether TCP can be turned off,
  what `--dcl-offline` verifies against, and whether a `matter` system user reaches BlueZ
  over D-Bus the way a login user did. Tests hardware-free against a fake server, with the
  spike's recorded payload shapes; then a Pi pass.
- **MT-2 — more than one device.** A second device, a multi-endpoint one, restart of the
  server and of the hub, a device that goes away. Findings only, unless they break MT-1.
- **MT-3 — commissioning from Home.** MT-D5's sealed verbs, the seam change, the *Add
  device* flow on desktop and Android.
- **MT-4 — removal.** Decommissioning a device (`remove_node` in the server's API; not
  exercised) and the realm-row tombstone story HD-2 also still owes; one design for both bridges.
- **MT-5 — Thread.** §5.

MT-1 alone makes the hub drive Matter-over-Wi-Fi devices. Everything after it is
convenience or reach.

### 4.1 MT-1 as built (2026-12-27)

**Code** (`servers/hub`): `Matter` (`MatterContract.kt`, the pure contract), `MatterBridge`,
`MatterServerClient` + `JdkMatterServerClient` (the JDK's WebSocket; no new dependency),
`MatterPairingCli` (`tenshu-hub matter pair`), `--matter` / `--matter-url` in `Main.kt`,
`BridgeText` (T-HD-04's sanitiser, lifted out of the Zigbee contract).
`HomeDevice.BRIDGE_MATTER` is the one addition outside the hub — a constant, no shape, no
version bump.

**Deploy**: `matter-server.service`, `deploy/matter-server/` (`package.json` +
`package-lock.json` pinning matter-server 1.6.2, the Bluetooth clean-up script);
`zigbee2mqtt.service` moved to the sidecar volume; how-to §7.3, §7.7 (the one-time move),
§8. **Threat model**: surface #17c, §8.29 (T-HD-08..13), header sub-amendment.

**What differs from §2, and why:**

- *The bridge's own row advertises no capability.* It can admit nothing from the realm
  until MT-3, and Home must not offer a flow it cannot honour.
- *Events are held until their snapshot is applied.* The answer to `start_listening` and the
  events after it are read on different coroutines; an event applied first would be
  overwritten by the older snapshot.
- *Every message carries its session's number.* A reader can still be handing out the
  previous session's events after a reconnect; applied to the new snapshot they would put
  a device back into a state it has left. The bridge drops what is older than its session.
- *The bridge asks the controller a question every 30 s and reconnects when none is
  answered.* Found by the client's own test: the JDK's WebSocket client (21) drops an end
  of stream that it reads while a message is being delivered, so a controller that died
  could read as connected for good. The same probe covers one that hangs.
- *A row that stops being listed keeps one offline state.* The host never deletes rows, so
  without it a node removed at the controller would stay "online" in the realm for good.
  ⚠ Not covered: a node removed while the hub was down, and a command to such a row gets
  no outcome (it is no longer this bridge's). Both belong to MT-4.
- *A command is bounded at 8 s (send and answer) and refused at once for an unreachable node* — the same
  reasoning as MT-D5's `commission` note, applied to ordinary verbs: the host's collector
  is sequential.
- *`commission` is not on the `DeviceBridge` seam yet.* The pair command talks to the
  controller directly; the seam change belongs to MT-3, with its consumer.
- *The setup code is typed without echo* and checked for shape before it is sent; without a
  terminal that can hide input the command refuses to ask for anything.

**The checks this phase owed:**

| Check | Result |
| --- | --- |
| What `--primary-interface` restricts | **Nothing that is bound.** Its help text says "for link-local addresses", and the spike's controller bound every interface with it set. Bound 1 is `RestrictNetworkInterfaces=` in the unit instead. |
| Whether TCP can be turned off | **No.** 1.6.2 has no switch, and the Matter port is chosen at random (UDP and TCP, all interfaces). Bound 3 could not be had; bound 2 is therefore on addresses (`IPAddressDeny=any` + allow-list), which also needs no firewall package. |
| What `--dcl-offline` verifies against | **A seed the package bundles** (PAA roots, CD signers, vendors), per its help text. MT-D7's recommendation is taken (*offline*), and the unit's address allow-list makes it structural. ⚠ **Not yet run**: the spike commissioned online. |
| Whether a `matter` system user reaches BlueZ | **By policy, yes, on the node it was read on**: its `bluetooth.conf` allows any user to send to `org.bluez` (`context="default"`). Distributions differ here; where it is denied, the unit needs `SupplementaryGroups=bluetooth`. ⚠ **Not yet run** as that user. |
| MT-D6: a failed attempt blocks the next | **Remedy shipped, not reproduced**: the unit's `ExecStartPre=` removes every unpaired BlueZ device, and a failed `matter pair` tells the operator to restart the unit. Reproducing it needs a device in pairing mode and a deliberately failed attempt. |
| Q3: a unix socket instead of loopback TCP | **The server can** (`--listen-address` takes an absolute socket path); **the JDK's WebSocket client cannot**. Loopback TCP stays; closing T-HD-11's residual needs a different client. |

**Verified on a Pi** (against the spike's still-running controller, read-only): the real
`JdkMatterServerClient` + `MatterBridge` connect, read the server info and one commissioned
bulb, and project it as a light with power, level and colour temperature; the pinned
`npm ci --ignore-scripts` installs and starts 1.6.2 on Node 24.

**Tests** (hardware-free; `MatterFixtures` holds payloads recorded from matter-server
1.6.2): `MatterMappingTest` (15), `MatterBridgeTest` (19), `MatterPairingCliTest` (7),
`JdkMatterServerClientTest` (4 — the real client against a real socket),
`MatterSystemTest` (1 — the full loop against a fake controller with real
everything-else, incl. exactly-once), `HubOptionsTest` (+2).

What had not run on a node when this was built is settled or still open in §4.2.

**Known gaps**: an endpoint with no cluster this bridge maps still
becomes a row; a battery on an endpoint of its own is not read.

### 4.2 MT-1 on a node (2026-12-27)

Installed on a Pi 5 (Raspberry Pi OS, systemd 257, Node 24, JDK 21) that already ran the
hub with zigbee2mqtt, following how-to §7.7 and §8. The spike's controller storage was
carried over, so its one commissioned Wi-Fi bulb did not have to be paired again.

| Question | Result |
| --- | --- |
| Does the unit start, and do its bounds apply? | **Yes.** No BPF warning in the journal; `systemctl show` lists the allow-list and the interface restriction. From another host on the LAN the controller's Matter port answers on the node's private IPv4 address and **not** on its global IPv6 address, while SSH answers on both. |
| Does Matter work with global IPv6 blocked? | **Yes.** The controller reaches the bulb at its **link-local** address and re-subscribed within a second of starting. |
| Does the `matter` user work? | **Yes**: storage on the sidecar volume, Bluetooth reported enabled at start. |
| Did the zigbee2mqtt disk move keep the Zigbee network? | z2m started on the moved disk and its bridge reported online to the hub. Its devices were not exercised again in this pass. |
| Hub ↔ controller | `matter: listening; 1 node(s)` on the hub's first connect; the bulb and a Matter bridge row appeared in Home, and power and brightness were set from a phone. |

⚠ **Still not run:** `tenshu-hub matter pair` against a device in pairing mode, and with it
commissioning under `--dcl-offline` and the MT-D6 remedy; the controller's port was not
probed from *outside* the home network (the allow-list makes that a property of the
address ranges, and the IPv6 probe above is the nearest thing to it).

**Found by using it:** Home showed the *old* state for a moment after each switch. The
outcome row was written when the device accepted the command, carrying the state from
before it; the device's own report followed in a second row. Fixed in `DeviceBridgeHost`
for every bridge (`CommandConfirmation`, `DeviceOutcomeSystemTest`):

- An accepted command's outcome is held back, up to 3 s, for the report that shows its
  effect, and is written with that state. **Only the outcome waits**: the next command
  goes to its bridge at once, so a routine over many lights is not slowed down.
- A device that does not report in time gets its outcome with the state it last reported.
  The report it still owes passes the publish rate limit for 30 s; held back, the issuer
  would show the old state for up to the limit's 10 s.
- A further command for a device whose outcome still waits writes that outcome first, so
  outcomes land in command order.
- Nothing waits where no report can come: a device shown offline, a verb the device has
  no capability for, a command the state already satisfies.

- A command that follows one whose report is still owed is not confirmed by the state the
  hub holds, which is older than both: only a report of that device taken in afterwards
  counts. A toggle in that position has no result anyone could predict and waits for the
  whole window.

⚠ Known and left: a state held back by the rate limit is not dropped when the device then
reports the already-published state again, so it is published late and briefly shows a
state the device has left (`offerState`, older than this work).

**Not in this slice**: commissioning from Home (MT-3), removal (MT-4), Thread (MT-5),
commissioning a device that is already on the network (the controller's `network_only`).

---

## 5. Thread, in outline

Not designed. Recorded so that MT-1 does not foreclose it.

- A Thread device needs a **border router** (OpenThread's `ot-br-posix`) and a **radio of
  its own** with OpenThread RCP firmware; the Zigbee coordinator cannot be both.
- The Matter server takes the network's credentials through `set_thread_dataset` and
  commissions over the same Bluetooth leg. The bridge above it would not change.
- ⚠⚠ **A border router makes the node an IPv6 router** between the Thread mesh and the LAN.
  That is a larger posture change than MT-D2's listeners and gets its own decision and its
  own spike before anything is written. The server's own requirements page asks for
  forwarding to be *off* on a host that reaches Thread through a border router elsewhere,
  so running both on one node needs checking first.
- Until then a dual-protocol device can be switched to Zigbee and joined through HD-2.

---

## 6. Open questions

- ~~**Q1 (MT-D2).**~~ Settled 2026-12-27: accepted with bounds.
- **Q2 (MT-D4).** Fabric escrow in the realm, for hub replacement — wanted, and on what
  terms?
- **Q3.** Unix socket instead of loopback TCP between hub and server. The server can; the
  JDK's WebSocket client cannot (§4.1). Is a different client worth it?
- **Q4 (MT-D5).** Seal the commissioning secrets, or plaintext for the code and the
  passphrase at the box only?
- **Q5 (MT-D7).** Built offline, as recommended (§4.1); what that loses is in T-HD-13.
  Confirmed only once a device has been commissioned that way.
- **Q6.** The server uses the test vendor id `0xFFF1` by default. Whether a controller that
  is never certified may keep it, and what devices show for it, was not looked at.

## 7. Pointers

- [`home-device-service.md`](home-device-service.md) — the service, the seam (HD-D3), the
  spike record (§3 HD-5).
- [`hub-hardware-and-management-service.md`](hub-hardware-and-management-service.md) §11.1
  — the no-listener decision MT-D2 argues against extending.
- [`../how-to/hub-pi-deploy.md`](../how-to/hub-pi-deploy.md) §7 — the Zigbee sidecars this
  mirrors.
- `docs/sync/threat-model.md` §8.19–§8.20 — T-HD-01..07, which §3 extends.
