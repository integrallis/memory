#!/usr/bin/env bash
# Restarts mem0's server (by pid, via mem0-restart.sh) when its thread count passes a ceiling; the
# runner retries an add 5 times, and pairs that still fail are refilled by a resume pass. Logs each act.
W=/root/mem0work; CEIL=${CEIL:-3000}
while [ ! -f $W/runs/stage1-gptoss/finished ]; do
  n=$(ps -o nlwp= -p "$(cat $W/server.pid)" 2>/dev/null | tr -d ' ')
  if [ -z "$n" ] || [ "$n" -gt "$CEIL" ]; then
    echo "$(date -u +%FT%TZ) threads=${n:-dead} -> restart" >> $W/watchdog.log
    bash /root/mem0-restart.sh >> $W/watchdog.log 2>&1
  fi
  sleep 300
done
echo "$(date -u +%FT%TZ) stage 1 finished; watchdog exits" >> $W/watchdog.log
