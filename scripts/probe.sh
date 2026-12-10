#!/bin/sh
# ---------------------------------------------------------------------------
# carlife-border-fix : read-only probe
#
#   CAR_HOST=root@<ip> ./scripts/probe.sh
#
# Injects a throwaway read-only probe into the running HMI, dumps the parts of
# the widget tree we care about, and pulls the result back to ./probe.txt.
#
# Keep CarPlay or CarLife on screen while running this: on the home screen the
# App-Connect widgets do not exist yet and the probe reports hits=0.
# ---------------------------------------------------------------------------
set -e

: "${CAR_HOST:?set CAR_HOST first, e.g. export CAR_HOST=root@10.0.0.1}"
REMOTE_DIR=${REMOTE_DIR:-/lge/app_rw/borderfix}

cd "$(dirname "$0")/.."
PKG=$(pwd)
PROBE=$PKG/assets/agent/probe-readonly.jar
OUT=$PKG/probe.txt

die() { printf 'ERROR: %s\n' "$*" >&2; exit 1; }

[ -f "$PROBE" ] || die "missing assets/agent/probe-readonly.jar"

printf '== uploading probe\n'
ssh "$CAR_HOST" "mkdir -p '$REMOTE_DIR' && cat > '$REMOTE_DIR/attach-loader.jar'" \
    < "$PKG/assets/agent/attach-loader.jar"
ssh "$CAR_HOST" "cat > '$REMOTE_DIR/probe-readonly.jar'" < "$PROBE"

printf '== injecting (read-only, writes one text file)\n'
ssh "$CAR_HOST" "REMOTE_DIR='$REMOTE_DIR' sh -s" <<'EOS'
set -e
PID=$(ps -eo pid,args 2>/dev/null | grep 'de.vw.mib.installation' | grep -v grep | awk '{print $1}' | head -1)
if [ -z "$PID" ]; then
    echo "ERROR: HMI process not found"
    exit 1
fi
echo "hmi pid=$PID"
rm -f "$REMOTE_DIR/probe.txt"
/lge/hmi/jvm/bin/java -cp "/lge/hmi/jvm/lib/tools.jar:$REMOTE_DIR/attach-loader.jar" \
    carplay.loader.AttachLoader \
    --pid "$PID" \
    --agent "$REMOTE_DIR/probe-readonly.jar" \
    --options "status=$REMOTE_DIR/probe.txt" || true
sleep 3
test -f "$REMOTE_DIR/probe.txt"
EOS

ssh "$CAR_HOST" "cat '$REMOTE_DIR/probe.txt'" > "$OUT"

printf '\n== result written to %s\n\n' "$OUT"
cat "$OUT"

printf '\n== verdict\n'
if grep -q 'get_borderImageMode' "$OUT"; then
    printf '   Canvas with borderImageMode found -> this head unit is supported.\n'
    printf '   Next: ./scripts/install.sh\n'
elif grep -q 'de.vw.mib.widgets.Canvas' "$OUT"; then
    printf '   Canvas found but no borderImageMode getter -> different HMI build.\n'
    printf '   Do not install; report the dump back to the pack author.\n'
else
    printf '   No Canvas node. Either the projection view was not on screen,\n'
    printf '   or this head unit draws the border differently. Do not install.\n'
    exit 1
fi