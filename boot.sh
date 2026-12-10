#!/bin/sh
# ---------------------------------------------------------------------------
# carlife-border-fix : boot-time launcher
#
# Called in the background from the head unit's boot hook:
#
#   [ -f /lge/app_rw/borderfix/boot.sh ] && /bin/sh /lge/app_rw/borderfix/boot.sh &
#
# Never run this in the foreground of a boot script: it waits up to 3 minutes
# for the HMI and then 45 more seconds before attaching.
# ---------------------------------------------------------------------------

DIR=$(cd "$(dirname "$0")" && pwd)
LOG=$DIR/boot.log
AGENT_LOG=$DIR/agent.log
AGENT=$DIR/border-fix.jar
JAVA=/lge/hmi/jvm/bin/java
TOOLS=/lge/hmi/jvm/lib/tools.jar
MARK=/tmp/borderfix.done
HMI_MARK=de.vw.mib.installation

# Once per boot is enough.
if [ -f "$MARK" ]; then
    exit 0
fi

echo "=== boot start $(date -u +%FT%TZ) ===" >> "$LOG"

# One agent log per boot. A stale "watching" line from a previous boot must
# never be able to fake a success, so rotate and truncate first.
if [ -f "$AGENT_LOG" ]; then
    mv -f "$AGENT_LOG" "$AGENT_LOG.1" 2>/dev/null
fi
: > "$AGENT_LOG"

# 1) wait for the HMI java process (max ~3 minutes)
i=0
PID=""
while [ "$i" -lt 90 ]; do
    PID=$(ps -eo pid,args 2>/dev/null | grep "$HMI_MARK" | grep -v grep | awk '{print $1}' | head -1)
    [ -n "$PID" ] && break
    sleep 2
    i=$((i+1))
done
if [ -z "$PID" ]; then
    echo "no hmi pid after ${i}x2s, abort" >> "$LOG"
    exit 1
fi
echo "hmi pid=$PID after ${i}x2s" >> "$LOG"

# 2) let OSGi and the widget framework come up.
#    45s is what we measured on 2976 / H48.6728.13. Attaching earlier still
#    "succeeds" but walks an empty widget tree, so nothing gets patched.
sleep 45

# 3) attach, retrying until the agent reports that it is watching
BASE=$(wc -l < "$AGENT_LOG" 2>/dev/null || echo 0)
i=0
while [ "$i" -lt 12 ]; do
    "$JAVA" -cp "$TOOLS:$DIR/attach-loader.jar" carplay.loader.AttachLoader \
        --pid "$PID" --agent "$AGENT" \
        --options "log=$AGENT_LOG" >> "$LOG" 2>&1
    sleep 6
    if tail -n +$((BASE + 1)) "$AGENT_LOG" 2>/dev/null | grep -q 'watching'; then
        echo "installed ok (try $i)" >> "$LOG"
        : > "$MARK"
        exit 0
    fi
    i=$((i+1))
done
echo "attach failed after $i tries" >> "$LOG"
exit 1