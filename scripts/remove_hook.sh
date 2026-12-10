#!/bin/sh
# ---------------------------------------------------------------------------
# carlife-border-fix : remove the boot hook
#
#   CAR_HOST=root@<ip> HOOK=/data/lge/wlan/hook.sh ./scripts/remove_hook.sh
# ---------------------------------------------------------------------------
set -e

: "${CAR_HOST:?set CAR_HOST first, e.g. export CAR_HOST=root@10.0.0.1}"
: "${HOOK:?set HOOK to the file you passed to install_hook.sh}"

BEGIN='# >>> carlife-border-fix >>>'
END='# <<< carlife-border-fix <<<'

die() { printf 'ERROR: %s\n' "$*" >&2; exit 1; }

ssh "$CAR_HOST" "test -f '$HOOK'" || die "no such file: $HOOK"

if ! ssh "$CAR_HOST" "grep -qF '$BEGIN' '$HOOK'"; then
    printf 'no carlife-border-fix block in %s, nothing to do\n' "$HOOK"
    exit 0
fi

TMP=$(mktemp 2>/dev/null || echo /tmp/borderfix-hook-rm.$$)
TMP2=${TMP}.new
trap 'rm -f "$TMP" "$TMP2"' EXIT

ssh "$CAR_HOST" "cat '$HOOK'" > "$TMP"

awk -v b="$BEGIN" -v e="$END" '
    $0 == b { inside = 1; next }
    $0 == e { inside = 0; next }
    !inside
' "$TMP" > "$TMP2"

printf '== diff\n'
diff "$TMP" "$TMP2" || true

ssh "$CAR_HOST" "cp -p '$HOOK' '$HOOK.new'"
ssh "$CAR_HOST" "cat > '$HOOK.new'" < "$TMP2"

if ssh "$CAR_HOST" "sh -n '$HOOK.new'"; then
    ssh "$CAR_HOST" "mv -f '$HOOK.new' '$HOOK'"
    printf '\n== hook cleaned\n'
else
    ssh "$CAR_HOST" "rm -f '$HOOK.new'" || true
    die "sh -n failed, hook left untouched"
fi