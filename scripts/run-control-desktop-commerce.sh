#!/usr/bin/env bash
# Launch Control desktop wired to a REAL commerce issuer, so you can redeem a code
# and mint a real (commerce-signed) entitlement instead of the default mock billing.
# This is the client-side "mint" step you do BEFORE flipping ENTITLEMENT_ENFORCE=true
# on the relay (the staged rollout: mint on a client, confirm it holds an entitlement,
# then enforce).
#
#   ./scripts/run-control-desktop-commerce.sh
#   TENSHU_COMMERCE_URL=https://commerce.service.tenshu.app ./scripts/run-control-desktop-commerce.sh
#   TENSHU_RELAY_URL=https://relay.tenshu.app ./scripts/run-control-desktop-commerce.sh
#
# What it sets (read by apps/control/control-shared-proxy/.../PlatformProxyModule.kt via System.getenv):
#   TENSHU_BILLING_MOCK=false  -> use the real CommercePublisherClient, not the dev-seed
#                                 self-signer. (Default is true = mock, no service.)
#   TENSHU_COMMERCE_URL        -> the deployed issuer (default: commerce.service.tenshu.app, below).
#   TENSHU_RELAY_URL           -> optional; only if you want a non-default relay.
#
# After it launches:
#   1. Onboard as a new user (bootstraps a genesis realm against the relay).
#   2. Open Settings -> Services and enter the redemption code (e.g. FOUNDER-1).
#      The client calls POST /commerce/entitlement/redeem -> a commerce-signed
#      entitlement -> it syncs and the device now holds it.
#   3. Tell the deploy operator the client holds an entitlement; then flip
#      ENTITLEMENT_ENFORCE=true and writes will present X-Entitlement and pass.
#
# NOTE: this launches a GUI; it must be run interactively (not headless).

set -euo pipefail

export TENSHU_BILLING_MOCK=false
export TENSHU_COMMERCE_URL="${TENSHU_COMMERCE_URL:-https://commerce.service.tenshu.app}"
[ -n "${TENSHU_RELAY_URL:-}" ] && export TENSHU_RELAY_URL

echo "Launching Control desktop:"
echo "  billing mock : OFF (real commerce client)"
echo "  commerce URL : ${TENSHU_COMMERCE_URL}"
echo "  relay URL    : ${TENSHU_RELAY_URL:-<app default>}"
echo "  -> after launch: onboard, then Settings > Services > enter a redemption code (e.g. FOUNDER-1)"
echo

# ⚠⚠ A data root and a socket directory of its own, never the installed app's.
#   Every Control on a Mac without `TENSHU_DATA_DIR` keeps its wrap key in ONE Keychain item, and
#   a Control that fails to read that item replaces it: a dev run could leave the installed
#   Control unable to open its secrets, and its device needing to pair again. With an explicit
#   root the key lives in an item of its own (`wrapKeyServiceFor`).
# ⚠ The socket directory is under $HOME because a unix socket path is limited to 104 bytes, which
#   a path inside a worktree or a temp directory overruns.
# ⚠ Any other dev app meant to talk to THIS Control needs the same two variables:
#     TENSHU_DATA_DIR=... TENSHU_IPC_DIR=... ./gradlew :drive-desktop:run
DEV_ROOT="${TENSHU_DEV_ROOT:-$HOME/.tenshu-dev}"
export TENSHU_DATA_DIR="${TENSHU_DATA_DIR:-$DEV_ROOT/data}"
export TENSHU_IPC_DIR="${TENSHU_IPC_DIR:-$DEV_ROOT/ipc}"
mkdir -p "$TENSHU_DATA_DIR" "$TENSHU_IPC_DIR"
chmod 700 "$TENSHU_IPC_DIR"
echo "  data root    : ${TENSHU_DATA_DIR}"
echo "  socket dir   : ${TENSHU_IPC_DIR}"
echo "  other apps   : TENSHU_DATA_DIR=${TENSHU_DATA_DIR} TENSHU_IPC_DIR=${TENSHU_IPC_DIR} ./gradlew :<app>-desktop:run"
echo

cd "$(dirname "$0")/.."
exec ./gradlew :control-desktop:run
