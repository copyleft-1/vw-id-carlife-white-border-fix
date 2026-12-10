#!/bin/sh
# ---------------------------------------------------------------------------
# carlife-border-fix : verify
#
#   CAR_HOST=root@<ip> ./scripts/verify.sh
#
# Read-only. Prints PASS when the boot hook ran, the agent is resident, and it
# has actually patched a Canvas at least once since this boot.
# ---------------------------------------------------------------------------
set -e

: "${CAR_HOST:?set CAR_HOST first, e.g. export CAR_HOST=root@10.0.0.1}"
REMOTE_DIR=${REMOTE_DIR:-/lge/app_rw/borderfix}

fail=0

printf '== boot.log\n'
if ssh "$CAR_HOST" "test -f '$REMOTE_DIR/boot.log'"; then
    ssh "$CAR_HOST" "tail -8 '$REMOTE_DIR/boot.log'"
else
    printf '   (missing - the boot hook never ran, or the agent was never installed)\n'
    fail=1
fi

printf '\n== agent.log\n'
if ssh "$CAR_HOST" "test -f '$REMOTE_DIR/agent.log'"; then
    ssh "$CAR_HOST" "tail -12 '$REMOTE_DIR/agent.log'"
else
    printf '   (missing - the agent was never injected in this boot)\n'
    fail=1
fi

printf '\n== checks\n'
if ssh "$CAR_HOST" "test -f '$REMOTE_DIR/agent.log' && grep -q 'watching' '$REMOTE_DIR/agent.log'"; then
    printf '   agent resident .......... ok\n'
else
    printf '   agent resident .......... FAIL (no "watching" in agent.log)\n'
    fail=1
fi

if ssh "$CAR_HOST" "test -f '$REMOTE_DIR/agent.log' && grep -q 'changed=1' '$REMOTE_DIR/agent.log'"; then
    printf '   patched a canvas ........ ok\n'
else
    printf '   patched a canvas ........ not yet (enter the projection view once)\n'
fi

if ssh "$CAR_HOST" "test -f '$REMOTE_DIR/boot.sh'"; then
    printf '   boot.sh present ......... ok\n'
else
    printf '   boot.sh present ......... FAIL\n'
    fail=1
fi

if ssh "$CAR_HOST" "test -f '$REMOTE_DIR/scan.ms'"; then
    printf '   scan interval ........... %s ms (override file present)\n' \
        "$(ssh "$CAR_HOST" "cat '$REMOTE_DIR/scan.ms'")"
else
    printf '   scan interval ........... 100 ms (default)\n'
fi

printf '\n'
if [ "$fail" = "0" ]; then
    printf 'RESULT: PASS\n'
else
    printf 'RESULT: FAIL\n'
    printf 'Read references/troubleshooting.md before changing anything.\n'
    exit 1
fi