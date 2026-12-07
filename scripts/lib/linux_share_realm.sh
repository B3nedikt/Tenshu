#!/bin/bash
# linux_share_realm.sh ROLE APP [LOCALE] — runs INSIDE the VM (store-screenshot-stories.md §5f, Linux).
# Launches the INSTALLED app for a throwaway realm (ROLE = owner|member) against the Mac's
# local-commerce-stack.sh on ports 28080-28083 (TENSHU_LOCAL_*_PORT), with a data root and socket
# dir of its own, so the capture realm is untouched.
# ⚠ Always the /opt launcher: the Linux peer gate admits only launchers under /opt/tenshu, so a
#   copied Control is refused by Drive. The packaged build trusts the local issuer (tenshu.dev) anyway.
# ⚠ Run one ROLE's apps at a time: both use the same window class, and linux_shots.py clicks the first.
#   The handshake and grant travel through the relay mailbox, so switching sets is safe.
role=$1 app=$2 loc=${3:-en_US.UTF-8}
root=$HOME/sharestory/$role
mkdir -p $root/data $root/ipc; chmod 700 $root/ipc
bin="Tenshu${app^}"
exe=/opt/tenshu/$app/bin/$bin
systemctl --user stop tenshu-share-$role-$app 2>/dev/null
systemd-run --user --unit=tenshu-share-$role-$app --collect -E DISPLAY=:0 -E GDK_SCALE=2 \
  -E LANG=$loc -E LC_ALL=$loc -E LANGUAGE=${loc%%_*} \
  -E TENSHU_DATA_DIR=$root/data -E TENSHU_IPC_DIR=$root/ipc \
  -E TENSHU_BILLING_MOCK=false -E TENSHU_RELAY_URL=http://host.lima.internal:28080 \
  -E TENSHU_COMMERCE_URL=http://host.lima.internal:28081 -E TENSHU_MAIL_URL=http://host.lima.internal:28083 \
  $exe
