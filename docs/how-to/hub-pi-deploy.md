# How-to: Deploy the Tenshu Hub (H1) on a Raspberry Pi 5

The `:hub` module is the headless Hub runtime of
[`hub-hardware-and-management-service.md`](../proposals/hub-hardware-and-management-service.md)
§13 **H1**: `control-desktop`'s production proxy assembly with no UI, run as a systemd
service on an ARM64 Linux node. Pairing is manual for now (terminal QR over the standard
offer flow); H2 replaces it with the printed static-key variant.

## 1. Build the distributable

On the dev machine (any OS; the artifact is portable JVM bytecode):

```bash
./gradlew :hub:distTar
# → servers/hub/build/distributions/tenshu-hub.tar  (bin/tenshu-hub + lib/*.jar)
```

## 2. Prepare the Pi

Raspberry Pi OS (64-bit) or any ARM64 Debian. The hub needs a JRE 21+:

```bash
sudo apt install openjdk-21-jre-headless
sudo useradd --system --home /var/lib/tenshu-hub --create-home --shell /usr/sbin/nologin tenshu
```

⚠ Use Ethernet **or** Wi-Fi, not both on one network. With both up the Pi's two interfaces contend for its mDNS name, and
after a reboot it answers as `<hub-host>-2.local`: every `ssh pi@<hub-host>.local` then hangs. On Ethernet, turn the radio
off (`sudo nmcli radio wifi off`); a DHCP reservation in the router gives it an address that does not depend on mDNS at all.

Copy + unpack:

```bash
scp servers/hub/build/distributions/tenshu-hub.tar pi@<hub-host>:/tmp/
ssh pi@<hub-host>
sudo mkdir -p /opt && sudo tar -xf /tmp/tenshu-hub.tar -C /opt
sudo mv /opt/tenshu-hub* /opt/tenshu-hub   # strip any version suffix
```

### 2.1 Encrypt the data disk, before anything is paired

⚠⚠ **Do this before §3.** Pairing writes the realm's keys (`wrap.key` sits beside `secrets.enc`, protected by POSIX
permissions only), and once the service runs, every file of the realm lands as **plaintext** under
`<data-dir>/content/`. What was ever written to an unencrypted card stays readable on it (§6). The answer is
**LUKS on the data disk** (hub proposal §12.1, threat model T-C-17's hub notes).

Partition the disk first. With Zigbee or Matter devices (§7, §8), leave a second partition of 1 GiB for their sidecars:
making room for it later means formatting this one, and with it the paired hub.

```bash
sudo apt install cryptsetup systemd-cryptsetup     # the second one reads crypttab at boot (Debian 13)
sudo cryptsetup luksFormat /dev/nvme0n1p1          # DESTROYS the partition — pick a strong passphrase
sudo cryptsetup open /dev/nvme0n1p1 tenshu-data
sudo mkfs.ext4 /dev/mapper/tenshu-data
echo 'tenshu-data /dev/nvme0n1p1 none luks,nofail' | sudo tee -a /etc/crypttab
echo '/dev/mapper/tenshu-data /var/lib/tenshu-hub ext4 defaults,nofail 0 2' | sudo tee -a /etc/fstab
sudo mount /var/lib/tenshu-hub && sudo chown tenshu: /var/lib/tenshu-hub
sudo chmod 700 /var/lib/tenshu-hub                 # a fresh filesystem's root is 755, whatever the mount point was
```

⚠ Keep both `nofail`: without them the Pi waits for the passphrase before SSH is up, and a dead disk stops the whole boot.

Note the trade: with a passphrase you must enter it after every reboot and power cut, at the console or over SSH. Until
then the hub is down. At boot systemd reads `crypttab` and asks for the passphrase on the console, and keeps asking; over
SSH, answer that question instead of opening the disk a second time:

```bash
sudo systemd-tty-ask-password-agent --query        # asks for the disk passphrase; in a one-line ssh command, use ssh -t
findmnt /var/lib/tenshu-hub || sudo mount /var/lib/tenshu-hub
sudo systemctl start tenshu-hub
```

Until then `systemctl is-system-running` says `starting` (the question is still open) and, about 90 s after boot, the hub's
start has failed with result `dependency`: the unit refusing to run without its disk. Neither is a fault.

Three wrong passphrases end the question, and the first command then returns without asking. Ask again with
`sudo systemctl restart 'systemd-cryptsetup@tenshu\x2ddata.service'`.

A keyfile on the SD card auto-unlocks but only defends against theft of the NVMe *alone*. Either beats plaintext. (A "retain ciphertext, decrypt
on demand" hub mode is a noted future alternative — not built.)

Only a demo without real data (`--simulated-devices`, a throwaway realm) can skip this.

## 3. First-run pairing (interactive, once)

Check that the encrypted disk is mounted. This must print a `/dev/mapper/…` source; if it prints nothing, the keys would
go to the card:

```bash
findmnt /var/lib/tenshu-hub
```

Run the `pair` subcommand in a terminal **as the service user and with the service's
data dir**, so the keys land where the service will look for them:

```bash
sudo -u tenshu sh -c 'umask 077; TENSHU_HUB_DATA_DIR=/var/lib/tenshu-hub /opt/tenshu-hub/bin/tenshu-hub pair'
```

⚠ Keep the `umask`: pairing writes the realm's keys and database, and the service's own `UMask=0077` does not
apply here. A hub installed before it was there: `sudo chmod -R go= /var/lib/tenshu-hub`.

A QR code prints in the terminal. On a paired Tenshu device: *Add a device → Scan*, scan
it, check the device name, approve. The CLI prints `[approved]` plus the confirmation
code and exits. (`--invert-qr` if your terminal is light-themed and the scan fails;
`--relay-url` to target a non-production relay — then set the same
`TENSHU_RELAY_URL` in the unit.)

## 4. Install the service

```bash
sudo cp /opt/tenshu-hub/…/servers/hub/deploy/tenshu-hub.service /etc/systemd/system/   # or scp it from the repo
sudo systemctl daemon-reload
sudo systemctl enable --now tenshu-hub
journalctl -u tenshu-hub -f     # expect: "paired (owner …)" then "[running] Headless proxy up"
```

The unit does not start while the disk from §2.1 is not mounted (`RequiresMountsFor=`), so it never starts an empty hub on
the card underneath.

## 5. Verify it survives reboot

```bash
sudo reboot
# after it comes back, unlock the disk (§2.1), then:
journalctl -u tenshu-hub -b | grep tenshu-hub:
```

The startup lines must say `paired (owner …)` — not `not paired`. Durable identity is the
point of the hub's file-backed key store (`FileWrappingKeyStore`): unlike a Linux desktop
run of Control, the realm keys survive restarts. Then make a change on another realm
device (create a folder in Drive) and watch it arrive in the journal-quiet background —
verify from the other side: the hub shows up in Control's device list.

## 6. A hub that was paired before its disk was encrypted

Moving the files to an encrypted disk is not enough. An SD card or an SSD keeps what was deleted from it, so
whoever gets the old one still gets the realm's keys and files. Treat that hub as lost:

1. `sudo systemctl disable --now tenshu-hub`
2. Remove the hub in Control's device list, from another device.
3. Destroy the old card or disk, or erase it with the maker's secure-erase tool.
4. Start again at §2, and pair it as a new device.

⚠ Step 3 is the one that counts: removing the hub in Control does not change the realm's key. If zigbee2mqtt's data was on
the same card, its network key is there too. Let the new install make its own (§7.3) and join every device again.

## 7. Zigbee devices (HD-2): mosquitto + zigbee2mqtt beside the hub

[`home-device-service.md`](../proposals/home-device-service.md) HD-D3: the JVM is the brain,
radios are **sidecars**. Two upstream services run next to `tenshu-hub` and the hub talks to
them as an MQTT *client* — outbound-only, even here (it opens a connection to loopback; it
never listens).

```
tenshu-hub ──MQTT client──▶ mosquitto (127.0.0.1:1883) ◀──MQTT client── zigbee2mqtt ──USB──▶ radio
```

### 7.1 The radio

⚠ **The Pi 5 has no Zigbee radio.** Its built-in wireless is Wi-Fi + Bluetooth only — Zigbee
needs separate hardware:

- **USB coordinator (recommended)** — Sonoff ZBDongle-E (EFR32MG21) or the SkyConnect. Plug it
  in, ideally on a short USB *extension* away from the Pi's USB 3 ports: USB 3 is a famous
  2.4 GHz noise source and a dongle sitting right next to one drops packets.
- **GPIO HAT** — no cable, but it occupies the header and sits in the Pi's own RF noise.

Find the device path (prefer the stable one):

```bash
ls -l /dev/serial/by-id/
# → usb-ITead_Sonoff_Zigbee_3.0_USB_Dongle_Plus_… -> ../../ttyUSB0
```

### 7.2 mosquitto — loopback only

```bash
sudo apt install mosquitto
sudo cp /opt/tenshu-hub/…/servers/hub/deploy/mosquitto-tenshu.conf /etc/mosquitto/conf.d/tenshu.conf
sudo systemctl restart mosquitto
ss -ltnp | grep 1883        # MUST show 127.0.0.1:1883 — never 0.0.0.0:1883
```

⚠ The shipped config **binds to 127.0.0.1 and to nothing else**. The broker joins two
processes on one machine; it is not a LAN automation bus. A broker on 0.0.0.0 hands anyone on
the network the ability to switch every device and to watch the household's occupancy in
plaintext. If you genuinely need a LAN listener later, `allow_anonymous false` + a password
file is the *minimum* and TLS is the real answer — set `TENSHU_MQTT_USERNAME` /
`TENSHU_MQTT_PASSWORD` in the hub's unit to match (credentials ride the environment, never
argv: `/proc/<pid>/cmdline` is world-readable).

### 7.3 zigbee2mqtt

Install upstream into `/opt/zigbee2mqtt` (their docs are the reference; the Debian instructions are the ones to
follow on Pi OS), but do not start it yet. ⚠ It needs Node.js 22 or newer and Debian 13 ships 20, so take Node from
NodeSource as their guide does, not from `apt` alone. Their guide runs it as your own user; ours has one of its own:

```bash
sudo useradd --system --home /opt/zigbee2mqtt --no-create-home --shell /usr/sbin/nologin zigbee2mqtt
sudo chown -R zigbee2mqtt: /opt/zigbee2mqtt
```

⚠ Then mount the second encrypted partition from §2.1 as the **sidecar volume**, `/var/lib/tenshu-sidecars`, and give
z2m a directory of its own on it: z2m writes the Zigbee network key there when it starts for the first time. It cannot
share the hub's: `/var/lib/tenshu-hub` is closed to the `zigbee2mqtt` user, and a reset empties it. The mount point
itself stays root's, because the Matter controller (§8) keeps its directory beside this one.

```bash
sudo cryptsetup luksFormat /dev/nvme0n1p2          # DESTROYS the partition
sudo cryptsetup open /dev/nvme0n1p2 sidecar-data
sudo mkfs.ext4 /dev/mapper/sidecar-data
echo 'sidecar-data /dev/nvme0n1p2 none luks,nofail' | sudo tee -a /etc/crypttab
echo '/dev/mapper/sidecar-data /var/lib/tenshu-sidecars ext4 defaults,nofail 0 2' | sudo tee -a /etc/fstab
sudo mkdir -p /var/lib/tenshu-sidecars && sudo mount /var/lib/tenshu-sidecars
findmnt /var/lib/tenshu-sidecars                   # ⚠ must print the mapper device; if not, stop here
sudo install -d -o zigbee2mqtt -g zigbee2mqtt -m 700 /var/lib/tenshu-sidecars/zigbee2mqtt
```

After a reboot the `--query` of §2.1 unlocks this disk too: with the same passphrase on both it asks once, naming whichever
disk comes up first (systemd tries the answer on the other), with different ones it asks for each. Then
`findmnt /var/lib/tenshu-sidecars || sudo mount /var/lib/tenshu-sidecars` and `sudo systemctl start zigbee2mqtt`
(and `matter-server`, with §8).

Then take the Tenshu-shaped config:

```bash
sudo -u zigbee2mqtt cp /opt/tenshu-hub/…/servers/hub/deploy/zigbee2mqtt-configuration.yaml \
    /var/lib/tenshu-sidecars/zigbee2mqtt/configuration.yaml
sudo -u zigbee2mqtt nano /var/lib/tenshu-sidecars/zigbee2mqtt/configuration.yaml   # set serial.port (the /dev/serial/by-id/ path) and adapter
sudo usermod -aG dialout zigbee2mqtt
sudo cp /opt/tenshu-hub/…/servers/hub/deploy/zigbee2mqtt.service /etc/systemd/system/
sudo systemctl daemon-reload && sudo systemctl enable --now zigbee2mqtt
journalctl -u zigbee2mqtt -f    # expect "Coordinator firmware version" then "Zigbee: allowing new devices to join: false"
```

Two settings in that file are load-bearing rather than taste:

- `permit_join: false` — **permanently**. Joining is driven from Home as an explicit,
  time-bounded act (§7.5); a `true` here would leave the household's radio open to the
  neighbourhood forever.
- `advanced.network_key: GENERATE` — z2m mints a random Zigbee network key on first start and
  writes it back into `configuration.yaml`. That file is now a **household credential**, same
  at-rest class as the hub's replica — hence the encrypted disk above.

### 7.4 Point the hub at it

```ini
# /etc/systemd/system/tenshu-hub.service  (ExecStart line)
ExecStart=/opt/tenshu-hub/bin/tenshu-hub run --zigbee2mqtt
```

Defaults: broker `tcp://127.0.0.1:1883` (`--mqtt-url` / `$TENSHU_MQTT_URL`), base topic
`zigbee2mqtt` (`--mqtt-base-topic` / `$TENSHU_MQTT_BASE_TOPIC`). With a bridge enabled the hub
also drops to the HD-D2 fast sync cadence (5 s) unless `--sync-interval-ms` says otherwise, so
a phone tap reaches the radio within about a poll.

```bash
sudo systemctl daemon-reload && sudo systemctl restart tenshu-hub
journalctl -u tenshu-hub -f
# expect: "[devices] zigbee2mqtt bridge up (broker tcp://127.0.0.1:1883, base topic zigbee2mqtt …)"
#         "zigbee2mqtt: connected; subscribed to zigbee2mqtt/#"
#         "zigbee2mqtt: bridge reports online"
```

Order does not matter: the hub reconnects with exponential backoff, and z2m's retained
`bridge/devices` topic replays the whole inventory whenever the hub subscribes.

### 7.5 Your first bulb, end to end

1. **In Home** (desktop today; Android with HD-3): *Devices → Add device*. The dialog names
   the bridge it is pairing through and shows *Open pairing window*.
2. Press it. The hub opens the radio for 60 s (clamped to 5 min however much is asked for) and
   the dialog counts down. `journalctl -u zigbee2mqtt` shows
   `Zigbee: allowing new devices to join: true`.
3. **Put the bulb into pairing mode.** For most bulbs: power-cycle it 5–6 times, ~1 s on / 1 s
   off, until it flashes. (IKEA: hold the remote's pairing button next to it; Hue: use a
   Hue dimmer's on+off, or a fresh-out-of-box bulb joins on its own.)
4. Within a few seconds z2m logs `Successfully interviewed '0x…'`, the device appears in the
   dialog's *Joined* list, and a row lands in the Devices tab — on **every** realm device,
   because it is ordinary synced data.
5. Toggle it from the phone or the desktop. Expect: `zigbee2mqtt/<name>/set` in the z2m log,
   the bulb changing, then the confirmed state coming back on the row.
6. Close the window (or let it expire) and check `journalctl -u zigbee2mqtt` says
   `allowing new devices to join: false` again.

Renaming a device inside zigbee2mqtt is safe — Tenshu keys devices by IEEE address, so a
rename moves the MQTT topics without touching the device's identity, its room, or the name you
gave it in Home. (The reverse also holds: renaming in Home does not rename it in z2m.)

### 7.6 When it does not work

| Symptom | Look at |
| --- | --- |
| Hub logs `connect failed … retrying` | `ss -ltnp \| grep 1883`; is mosquitto up and on loopback? |
| Hub connects, no devices ever appear | `mosquitto_sub -h 127.0.0.1 -t 'zigbee2mqtt/bridge/devices' -v` — is z2m publishing (retained) at all? |
| z2m will not start | `journalctl -u zigbee2mqtt`: wrong `serial.port`, `serial.adapter` not set (`ember` for EFR32 dongles), or the user is not in `dialout` |
| Bulb never joins | The window really was open (z2m log), the bulb really is in pairing mode, and it is within a few metres of the coordinator for the interview |
| Devices drop out constantly | 2.4 GHz interference: move the dongle onto a USB extension away from the Pi and from the Wi-Fi antenna; consider a Zigbee channel away from your Wi-Fi channel |
| A command does nothing after a long offline spell | Expected: commands older than 2 minutes are refused by design (a backlog must not flip lights at 3 a.m.). Issue it again. |

### 7.7 A hub whose zigbee2mqtt disk is mounted at `/opt/zigbee2mqtt/data`

Earlier versions of this page mounted the second partition there, for zigbee2mqtt alone. The unit now expects the
sidecar volume of §7.3. Move it once; the Zigbee network and every paired device are kept, because the files are:

```bash
sudo systemctl stop zigbee2mqtt
sudo umount /opt/zigbee2mqtt/data
sudo sed -i 's#/opt/zigbee2mqtt/data#/var/lib/tenshu-sidecars#' /etc/fstab
sudo mkdir -p /var/lib/tenshu-sidecars && sudo systemctl daemon-reload && sudo mount /var/lib/tenshu-sidecars
findmnt /var/lib/tenshu-sidecars                   # ⚠ must print the mapper device; if not, STOP: what follows
                                                   #   would run on the system disk, and z2m would start with no key
sudo install -d -o zigbee2mqtt -g zigbee2mqtt -m 700 /var/lib/tenshu-sidecars/zigbee2mqtt
sudo find /var/lib/tenshu-sidecars -mindepth 1 -maxdepth 1 ! -name zigbee2mqtt ! -name matter ! -name lost+found \
    -exec mv -t /var/lib/tenshu-sidecars/zigbee2mqtt {} +
sudo chown root:root /var/lib/tenshu-sidecars && sudo chmod 755 /var/lib/tenshu-sidecars
sudo cp /opt/tenshu-hub/…/servers/hub/deploy/zigbee2mqtt.service /etc/systemd/system/
sudo systemctl daemon-reload && sudo systemctl start zigbee2mqtt
```

The name in `/etc/crypttab` (`zigbee-data` on such a hub) is only a label and can stay.

## 8. Matter devices: a matter.js server beside the hub

[`home-device-matter.md`](../proposals/home-device-matter.md): the second bridge. One upstream service, the
**matter.js server**, is the Matter controller; the hub talks to it as a WebSocket *client* on loopback.

```
tenshu-hub ──WebSocket client──▶ matter-server (127.0.0.1:5580) ──Bluetooth (pairing) / home network──▶ devices
```

⚠⚠ **This is the one service on the node that listens on the home network.** Matter devices report to their
controller and are found by mDNS; there is no outbound-only Matter. The hub itself still opens no socket. What the
controller may reach is bounded in its unit (§8.3), and that is not optional hardening: it is the condition the
listener was accepted on (MT-D2).

What works: **Matter over Wi-Fi**, paired through the node's own Bluetooth. Matter over Thread needs a border router
and a radio of its own and is not set up here.

### 8.1 Install the controller, pinned

It needs Node.js 22 or newer (§7.3 has the same requirement) and Bluetooth (`bluetoothctl show` must list a
controller; the Pi 5's own is enough).

```bash
sudo useradd --system --home /opt/matter-server --no-create-home --shell /usr/sbin/nologin matter
sudo install -d /opt/matter-server
sudo cp /opt/tenshu-hub/…/servers/hub/deploy/matter-server/* /opt/matter-server/
cd /opt/matter-server && sudo npm ci --ignore-scripts --omit=dev --no-audit --no-fund
sudo chmod 755 /opt/matter-server/forget-unpaired-bluetooth.sh
```

⚠ `npm ci`, not `npm install`: it installs exactly what `package-lock.json` names. ⚠ Keep `--ignore-scripts`: the
scripts would build the raw Bluetooth backend, which needs privileges the service must not have. The controller uses
BlueZ over D-Bus instead and needs none.

### 8.2 Its storage, on the encrypted sidecar volume

```bash
findmnt /var/lib/tenshu-sidecars                   # §7.3 (or §7.7 on an older hub) — it must be the encrypted disk
sudo install -d -o matter -g matter -m 700 /var/lib/tenshu-sidecars/matter
```

⚠ That directory will hold the **fabric's root key** and your **Wi-Fi passphrase** (the controller hands it to each
new device). ⚠ **Losing it loses every Matter device**: each one has to be factory-reset and paired again. It is
backed up with the node or not at all.

### 8.3 The service

```bash
ip -br link                                        # the name of the WIRED interface
sudo cp /opt/tenshu-hub/…/servers/hub/deploy/matter-server.service /etc/systemd/system/
sudo nano /etc/systemd/system/matter-server.service    # that name, in PRIMARY_INTERFACE= and RestrictNetworkInterfaces=
sudo systemctl daemon-reload && sudo systemctl enable --now matter-server
journalctl -u matter-server -f                     # expect the WebSocket on 127.0.0.1:5580
ss -ltnup | grep -E 'node|MainThread'              # 5580 on 127.0.0.1 only; one other port and 5353 on all
journalctl -u matter-server -b | grep -iE 'bpf|not supported|RestrictNetworkInterfaces|IPAddress'   # ⚠ must print NOTHING
```

⚠⚠ That last line is the check that the bounds below exist. systemd enforces them with BPF, and where it cannot it
says so in the journal and starts the service **without** them. `ss` cannot show it: the limits are on traffic, not on
what is bound.

What the unit holds the controller to:

- **The wired interface only** (`RestrictNetworkInterfaces=`). The controller's own interface flag does not restrict
  what it binds.
- **The home network only** (`IPAddressDeny=any` plus the loopback, link-local, multicast and private ranges). It
  picks its Matter port at random and cannot switch its TCP listener off, so the limit is on addresses. Nothing
  reaches it from the internet and it reaches nothing there.
- **No certificate lookups, no firmware** (`--dcl-offline`, `--disable-ota`): device attestation is checked against
  the certificates the package ships.
- **Its own storage and nothing else** (`ProtectSystem=strict`, its own user, no capabilities).

The WebSocket on 5580 has no authentication: anything that reaches it controls every device. It is on loopback, with
the dashboard off. Do not move it to another address.

### 8.4 Point the hub at it

```ini
# /etc/systemd/system/tenshu-hub.service  (ExecStart line; --zigbee2mqtt stays if you have it)
ExecStart=/opt/tenshu-hub/bin/tenshu-hub run --zigbee2mqtt --matter
```

```bash
sudo systemctl daemon-reload && sudo systemctl restart tenshu-hub
journalctl -u tenshu-hub -f
# expect: "[devices] Matter bridge up (controller ws://127.0.0.1:5580/ws …)"
#         "matter: controller matter-server/1.6.2 (matter.js/0.18.2), schema 15"
#         "matter: listening; 0 node(s)"
```

Order does not matter: the hub reconnects with backoff and reads every device again on each connect. A *Matter
bridge* row appears in Home; it goes offline when the controller is down.

### 8.5 Your first device

Pairing is done **at the node**, not from Home yet. The device has to be powered, in pairing mode (new, or
factory-reset: for most bulbs five or six off/on cycles until it blinks), and within Bluetooth range of the hub.

```bash
/opt/tenshu-hub/bin/tenshu-hub matter pair         # any user; needs no data dir and no sudo
```

It asks for the Wi-Fi name and password the device should join (the first time only; `--set-wifi` asks again) and
for the device's **setup code**: the 11 digits printed on it, or the `MT:…` text behind its QR code. Neither the
password nor the code is shown or stored by the hub; they go to the controller on loopback. It refuses to run without
a terminal for that reason (over SSH: `ssh -t`). Expect one to two
minutes, then `[paired] Node N joined`, and a row in Home on every realm device.

⚠ Matter over Wi-Fi is 2.4 GHz for nearly every device, and the name is case-sensitive.

Then toggle it from Home. Power, brightness and colour temperature are reported; power and brightness can be set.

### 8.6 When it does not work

| Symptom | Look at |
| --- | --- |
| `No Matter controller answered` | `systemctl status matter-server`; is the sidecar volume mounted (§2.1 after a reboot)? |
| Pairing fails after about four minutes | Almost always the Wi-Fi password or a 5 GHz-only network name. `matter pair --set-wifi`, after the restart below |
| Pairing fails at once, the second time | A half-open Bluetooth device from the failed attempt: `sudo systemctl restart matter-server` (its start clears them), then pair again |
| The controller starts and finds no device, ever | The unit names an interface this Pi does not have (two lines, §8.3) |
| A paired device shows offline | It and the hub must be on one network segment: mDNS does not cross a guest network or a VLAN |
| Hub logs `matter: no controller … retrying` | `ss -ltnp \| grep 5580` |
| A command does nothing after a long offline spell | As §7.6: commands older than 2 minutes are refused by design |

⚠ A Matter-over-Wi-Fi device has its own route to the internet and may talk to its maker whatever controls it. The
hub does not change that.

## Notes

- **Data dir**: `/var/lib/tenshu-hub` (unit-set). Everything durable lives there —
  `objects.db`, `secrets.enc`, `wrap.key`, and (H3) the `content/` file-byte replica.
  Wiping it factory-resets the hub (re-pair).
- **The hub exits with code 11** and says why in the journal when `wrap.key` or `secrets.enc` is damaged, missing or not
  readable, or the disk cannot be written. It changes nothing, and systemd keeps trying after that exit, so a disk that comes up late
  cures it. (A disk that is still locked is a different case: the unit never starts, and needs the `systemctl start` of §2.1.) Otherwise restore both files from a backup; without one, move the
  whole data folder aside, start and pair again.
- **At rest**: `wrap.key` protects `secrets.enc` but sits on the same disk — POSIX
  permissions only. With H3 the content replica is plaintext too; §2.1 above (LUKS) is the
  disk-level answer.
- **Backup role (H3)**: once paired, the hub pins its own device-scoped sync policy to
  *keep everything offline* and periodically drains the offline keeper, so every file's
  bytes are fetched to local disk and survive restarts — and relay loss. Cadence:
  `--backup-interval-ms` (default 15 min). Eviction never runs on the hub.
- **A realm larger than the disk** is copied only in part: the hub fetches no file that would leave less than 1 GiB free,
  because its database and command journals need that room. The journal then says
  `OfflineKeeper -> N kept-offline file(s) not fetched`, and Home shows the disk as almost full. Use a larger disk.
- **Sync cadence**: production default 30 s; `--sync-interval-ms` to tune.
- **Management (H4)**: once paired, the hub publishes a `HubStatus` row (name, version,
  uptime anchor, replica figures, the last backup pass after which the hub held everything) any realm device reads locally, and
  consumes `RestartHub` / `RunBackupNow` command rows arriving via sync — at most once,
  with a durable `consumed-commands.log` in the data dir and a 15-min staleness window.
  A `RestartHub(mode="proxy")` exits the process with code **10** (`EXIT_RESTART`); the
  unit's `Restart=always` re-spawns it, so the journal shows a deliberate exit-10 rather
  than a crash. `mode="system"` (node reboot) is not implemented in v1.
- **Devices**: `--simulated-devices` bridges two fake devices (and, in that mode,
  a fake bridge you can "pair" a fake bulb into) for a hardware-free demo; `--zigbee2mqtt`
  bridges the Zigbee radio (§7) and `--matter` the Matter controller (§8). All are OFF by default. Each bridge keeps its own durable
  consumed-command journal in the data dir (`consumed-device-commands.log`,
  `consumed-zigbee-commands.log`, `consumed-matter-commands.log`) — that plus the 2-minute staleness window is what makes a
  physical actuation at-most-once and never replayed from a backlog.
