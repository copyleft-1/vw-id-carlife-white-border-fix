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

# 2) give the JVM a moment to settle, then inject.
#    The agent does NOT need a fully started widget framework: if the dispatcher
#    is not usable yet it keeps waiting inside its own loop and starts scanning
#    the moment the HMI comes up. That is why this used to be sleep 45 and is now
#    6: on a cold boot the border used to stay visible for ~47s.
#
#    Measured on ID.3 / 2976: boot 10:43:40, injected 10:43:47, dispatcher ready
#    10:43:55 -- well before the HMI UI becomes usable.
sleep 6

# 3) attach, retrying until the agent reports that it is watching
BASE=$(wc -l < "$AGENT_LOG" 2>/dev/null || echo 0)
i=0
while [ "$i" -lt 18 ]; do
    "$JAVA" -cp "$TOOLS:$DIR/attach-loader.jar" carplay.loader.AttachLoader \
        --pid "$PID" --agent "$AGENT" \
        --options "log=$AGENT_LOG" >> "$LOG" 2>&1
    sleep 5
    if tail -n +$((BASE + 1)) "$AGENT_LOG" 2>/dev/null | grep -q 'watching'; then
        echo "installed ok (try $i)" >> "$LOG"
        : > "$MARK"
        exit 0
    fi
    i=$((i+1))
done
echo "attach failed after $i tries" >> "$LOG"
exit 1