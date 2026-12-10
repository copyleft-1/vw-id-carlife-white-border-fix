#!/bin/sh
# ---------------------------------------------------------------------------
# carlife-border-fix : install the boot hook
#
#   CAR_HOST=root@<ip> HOOK=/data/lge/wlan/hook.sh ./scripts/install_hook.sh
#
# Every root method hooks a different file, so HOOK must be given explicitly.
# The script inserts a marked block, validates with sh -n, and rolls back on
# any failure. It never rewrites your hook in place without a backup.
# ---------------------------------------------------------------------------
set -e

: "${CAR_HOST:?set CAR_HOST first, e.g. export CAR_HOST=root@10.0.0.1}"
REMOTE_DIR=${REMOTE_DIR:-/lge/app_rw/borderfix}
BEGIN='# >>> carlife-border-fix >>>'
END='# <<< carlife-border-fix <<<'
NEWLINE="[ -f $REMOTE_DIR/boot.sh ] && /bin/sh $REMOTE_DIR/boot.sh &"

die() { printf 'ERROR: %s\n' "$*" >&2; exit 1; }

# --- 1. locate the hook -----------------------------------------------------
if [ -z "$HOOK" ]; then
    printf 'HOOK is not set.\n\n'
    printf 'This script refuses to guess, because writing the wrong file can\n'
    printf 'break your head unit boot. Probe found these candidates:\n\n'
    for c in /data/lge/wlan/hook.sh /vw/hmiroot.sh /etc/rc.local; do
        if ssh "$CAR_HOST" "test -f '$c'" 2>/dev/null; then
            printf '  [present] %s\n' "$c"
        else
            printf '  [missing] %s\n' "$c"
        fi
    done
    printf '\nRe-run with the file your root method actually uses:\n\n'
    printf '  CAR_HOST=... HOOK=/path/to/your/hook.sh ./scripts/install_hook.sh\n\n'
    printf 'If unsure, open the file and look for your sshd / adb autostart lines;\n'
    printf 'that is the hook you want.\n'
    exit 1
fi

# --- 2. sanity --------------------------------------------------------------
ssh "$CAR_HOST" "test -f '$HOOK'" || die "no such file on the head unit: $HOOK"
ssh "$CAR_HOST" "test -f '$REMOTE_DIR/boot.sh'" || die "$REMOTE_DIR/boot.sh missing - run install.sh first"
if ssh "$CAR_HOST" "grep -qF '$BEGIN' '$HOOK'"; then
    die "hook already contains carlife-border-fix, nothing to do"
fi

# --- 3. build the patched copy locally --------------------------------------
TMP=$(mktemp 2>/dev/null || echo /tmp/borderfix-hook.$$)
TMP2=${TMP}.new
trap 'rm -f "$TMP" "$TMP2"' EXIT

ssh "$CAR_HOST" "cat '$HOOK'" > "$TMP"

# Insert before the LAST bare "return 0" if there is one: that is the usual
# end-of-function marker in this kind of hook. Otherwise append at the end.
INSERT_AT=$(grep -n '^[[:space:]]*return 0[[:space:]]*$' "$TMP" | tail -1 | cut -d: -f1)

{
    if [ -n "$INSERT_AT" ]; then
        head -n $((INSERT_AT - 1)) "$TMP"
        printf '%s\n' "$BEGIN"
        printf '%s\n' "$NEWLINE"
        printf '%s\n' "$END"
        tail -n +"$INSERT_AT" "$TMP"
    else
        cat "$TMP"
        printf '\n%s\n' "$BEGIN"
        printf '%s\n' "$NEWLINE"
        printf '%s\n' "$END"
    fi
} > "$TMP2"

if [ -n "$INSERT_AT" ]; then
    printf '== inserting before line %s (last "return 0")\n' "$INSERT_AT"
else
    printf '== no "return 0" found, appending at end of file\n'
fi
printf '== diff\n'
diff "$TMP" "$TMP2" || true

# --- 4. upload and validate -------------------------------------------------
ssh "$CAR_HOST" "test -f '$HOOK.bak-borderfix' || cp -p '$HOOK' '$HOOK.bak-borderfix'"
ssh "$CAR_HOST" "cp -p '$HOOK' '$HOOK.new'"
ssh "$CAR_HOST" "cat > '$HOOK.new'" < "$TMP2"

if ssh "$CAR_HOST" "sh -n '$HOOK.new'"; then
    ssh "$CAR_HOST" "mv -f '$HOOK.new' '$HOOK'"
    printf '\n== hook installed at %s\n' "$HOOK"
    printf '   backup: %s.bak-borderfix\n' "$HOOK"
    printf '   reboot the head unit once to confirm it survives.\n'
else
    ssh "$CAR_HOST" "rm -f '$HOOK.new'" || true
    die "sh -n failed on the patched file, hook left untouched"
fi