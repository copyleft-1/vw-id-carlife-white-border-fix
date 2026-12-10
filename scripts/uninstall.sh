#!/bin/sh
# ---------------------------------------------------------------------------
# carlife-border-fix : uninstall
#
#   CAR_HOST=root@<ip> [HOOK=/data/lge/wlan/hook.sh] ./scripts/uninstall.sh
#
# Removes the boot hook (only if HOOK is given), the install directory, and
# the once-per-boot marker. Does not reboot.
#
# A Java agent cannot be unloaded from a running JVM: until the head unit is
# rebooted the border stays hidden. That is expected, not a failed rollback.
# ---------------------------------------------------------------------------
set -e

: "${CAR_HOST:?set CAR_HOST first, e.g. export CAR_HOST=root@10.0.0.1}"
REMOTE_DIR=${REMOTE_DIR:-/lge/app_rw/borderfix}

cd "$(dirname "$0")"

if [ -n "$HOOK" ]; then
    printf '== removing boot hook\n'
    CAR_HOST="$CAR_HOST" HOOK="$HOOK" REMOTE_DIR="$REMOTE_DIR" ./remove_hook.sh || {
        printf 'WARNING: hook removal failed, continuing anyway\n' >&2
    }
else
    printf '== HOOK not set, leaving the boot hook alone\n'
    printf '   remove the marked block by hand, or re-run with HOOK=...\n'
fi

printf '== removing %s\n' "$REMOTE_DIR"
ssh "$CAR_HOST" "rm -rf '$REMOTE_DIR' && rm -f /tmp/borderfix.done"
printf '== done\n\n'
printf 'Reboot the head unit to fully return to stock behaviour.\n'
printf 'Until then the agent keeps running in the current HMI session.\n'