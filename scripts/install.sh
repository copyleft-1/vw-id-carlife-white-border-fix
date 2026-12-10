#!/bin/sh
# ---------------------------------------------------------------------------
# carlife-border-fix : install
#
#   CAR_HOST=root@<ip> ./scripts/install.sh [--dry-run]
#
# Uploads the agent to the head unit and injects it into the running HMI
# right away. Does NOT reboot and does NOT restart vw-hmi.
# ---------------------------------------------------------------------------
set -e

: "${CAR_HOST:?set CAR_HOST first, e.g. export CAR_HOST=root@10.0.0.1}"
REMOTE_DIR=${REMOTE_DIR:-/lge/app_rw/borderfix}
DRY=0
[ "$1" = "--dry-run" ] && DRY=1

cd "$(dirname "$0")/.."
PKG=$(pwd)

say() { printf '%s\n' "$*"; }
die() { printf 'ERROR: %s\n' "$*" >&2; exit 1; }

say "== target  $CAR_HOST:$REMOTE_DIR"

# --- 0. reachability and prerequisites -------------------------------------
ssh -o ConnectTimeout=10 -o BatchMode=yes "$CAR_HOST" true 2>/dev/null \
    || die "cannot ssh to $CAR_HOST (key auth required, no password prompt)"

ssh "$CAR_HOST" 'test -x /lge/hmi/jvm/bin/java' \
    || die "/lge/hmi/jvm/bin/java not found - not a VW MEB head unit?"
ssh "$CAR_HOST" 'test -f /lge/hmi/jvm/lib/tools.jar' \
    || die "/lge/hmi/jvm/lib/tools.jar not found - attach will not work"
say "== prereq ok"

JAR_FIX=$PKG/assets/agent/border-fix.jar
JAR_LDR=$PKG/assets/agent/attach-loader.jar
BOOT=$PKG/boot.sh
[ -f "$JAR_FIX" ] || die "missing assets/agent/border-fix.jar"
[ -f "$JAR_LDR" ] || die "missing assets/agent/attach-loader.jar"
[ -f "$BOOT" ]    || die "missing boot.sh"

if [ "$DRY" = "1" ]; then
    say "== dry run, nothing written"
    say "   would upload: border-fix.jar ($(wc -c < "$JAR_FIX") B)"
    say "                 attach-loader.jar ($(wc -c < "$JAR_LDR") B)"
    say "                 boot.sh ($(wc -c < "$BOOT") B)"
    say "   would create: $REMOTE_DIR"
    exit 0
fi

# --- 1. create dir and upload ----------------------------------------------
ssh "$CAR_HOST" "mkdir -p '$REMOTE_DIR'"

put() { # put <local> <remote-name> <mode>
    ssh "$CAR_HOST" "cat > '$REMOTE_DIR/$2' && chmod $3 '$REMOTE_DIR/$2'" < "$1"
}
put "$JAR_FIX" border-fix.jar      644
put "$JAR_LDR" attach-loader.jar   644
put "$BOOT"    boot.sh             755
say "== uploaded"

# --- 2. inject into the running HMI (no reboot needed) ---------------------
ssh "$CAR_HOST" "REMOTE_DIR='$REMOTE_DIR' sh -s" <<'EOS'
set -e
PID=$(ps -eo pid,args 2>/dev/null | grep 'de.vw.mib.installation' | grep -v grep | awk '{print $1}' | head -1)
if [ -z "$PID" ]; then
    echo "== HMI is not running; the agent will load on next boot"
    exit 0
fi
echo "== HMI pid=$PID, injecting"
/lge/hmi/jvm/bin/java -cp "/lge/hmi/jvm/lib/tools.jar:$REMOTE_DIR/attach-loader.jar" \
    carplay.loader.AttachLoader \
    --pid "$PID" \
    --agent "$REMOTE_DIR/border-fix.jar" \
    --options "log=$REMOTE_DIR/agent.log" || true
sleep 2
echo "== last lines of agent.log"
tail -5 "$REMOTE_DIR/agent.log" 2>/dev/null || echo "(no log yet)"
EOS

say ""
say "== install done"
say "   If CarLife is on screen, the border should be gone already."
say "   If not, leave the projection view and enter it again."
say ""
say "   Next: run scripts/install_hook.sh to make it survive a reboot."
say "   Rollback: scripts/uninstall.sh"