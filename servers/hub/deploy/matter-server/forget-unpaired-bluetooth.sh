#!/bin/sh
# Remove every Bluetooth device BlueZ remembers but is not paired with.
#
# A Matter commissioning opens a Bluetooth connection to a device it never
# pairs with. When the attempt fails, BlueZ can keep the device object, and
# the controller's next attempt fails on it before it connects
# (home-device-matter.md MT-D6). Run before the controller starts
# (matter-server.service, ExecStartPre). Paired devices are left alone.
# Every call is bounded: without a running bluetoothd, bluetoothctl waits.
set -u
command -v bluetoothctl >/dev/null 2>&1 || exit 0
devices=$(timeout 10 bluetoothctl devices 2>&1) || {
    echo "forget-unpaired-bluetooth: could not list Bluetooth devices: $devices" >&2
    exit 0
}
printf '%s\n' "$devices" | while read -r _ mac _; do
    case "$mac" in
        ??:??:??:??:??:??) ;;
        *) continue ;;
    esac
    if ! timeout 5 bluetoothctl info "$mac" 2>/dev/null | grep -q "Paired: yes"; then
        timeout 5 bluetoothctl remove "$mac" >/dev/null 2>&1 ||
            echo "forget-unpaired-bluetooth: could not remove $mac" >&2
    fi
done
exit 0
