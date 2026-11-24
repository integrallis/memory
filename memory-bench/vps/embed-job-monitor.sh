#!/bin/bash
# Local, detached watcher for the full embedding job. Needs nothing from the session that started
# it: everything it runs lives in its kit directory ($KIT: monitor.env, app/ = installDist, this
# script). Started by `embed-job.sh monitor`, under caffeinate, with nohup.
#
# Every POLL seconds (30 min) it reads the box's out/full/status.
#   - state=DONE: fetch the cache and its sha256 (checked; retried for up to an hour), check a
#     64-text sample byte for byte against this laptop's embedder, merge with E130's LongMemEval
#     cache into $EMB/longmemeval-full-2026-11-10/, then the identity-guarded delete.
#   - the spend deadline (DEADLINE_EPOCH, set so billed hours stay under the cap) or a failed
#     service: fetch whatever is done, then delete regardless.
# The delete runs whatever happened before it. Every step is appended to $KIT/monitor.log, and the
# final outcome to $KIT/OUTCOME.
set -u
KIT=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
# shellcheck disable=SC1091
source "$KIT/monitor.env" # NAME ID IP DEADLINE_EPOCH PROJECTS JAVA POLL
EMB=$PROJECTS/memory-datasets/embeddings
VEC=8abc2805873cd76c6771768874f08411.vec
MODEL=org.modeljars.huggingface:ggml-org.embeddinggemma-300m-gguf.q8_0:3.0.0-q8_0.1
SSH=(ssh -o ConnectTimeout=20 -o ServerAliveInterval=30 -o BatchMode=yes root@"$IP")
log() { echo "$(date -u +%FT%TZ) $*" >> "$KIT/monitor.log"; }
hc() { HCLOUD_TOKEN=$(grep '^HETZNER_TOKEN=' "$PROJECTS/.env" | cut -d= -f2-) hcloud "$@"; }
jrun() { "$JAVA" --add-modules=jdk.incubator.vector --enable-native-access=ALL-UNNAMED -Xmx8g -cp "$KIT/app/lib/*" "$@"; }

fetch() { # <label>: copies out/full to $KIT/fetch-<label>; 0 if the cache sha checks
  local dest=$KIT/fetch-$1
  mkdir -p "$dest"
  "${SSH[@]}" "cd /root/work/out/full && sha256sum $VEC > fetch.sha256" >> "$KIT/monitor.log" 2>&1
  scp -o ConnectTimeout=20 -o BatchMode=yes -q -r root@"$IP":/root/work/out/full/. "$dest/" >> "$KIT/monitor.log" 2>&1
  (cd "$dest" && shasum -a 256 -c fetch.sha256) >> "$KIT/monitor.log" 2>&1
}

delete_box() { # identity-guarded: only $ID, only if labelled memory-bench, never 147840357
  [[ $ID == 147840357 ]] && { log "refusing protected id"; return 1; }
  for _ in $(seq 1 60); do
    # Gone only when a listing SUCCEEDS without the id: a failed API call is not a deletion.
    if ! hc server list -o noheader -o columns=id > "$KIT/servers.tmp" 2>> "$KIT/monitor.log"; then
      log "server list failed; retrying"; sleep 60; continue
    fi
    if ! grep -qx "$ID" "$KIT/servers.tmp"; then
      log "server $ID is gone"; break
    fi
    labels=$(hc server describe "$ID" -o format='{{.Labels}}' 2>> "$KIT/monitor.log") \
      || { log "describe failed; retrying"; sleep 60; continue; }
    if grep -q memory-bench <<< "$labels"; then
      hc server delete "$ID" >> "$KIT/monitor.log" 2>&1 && log "server $ID deleted"
    else
      log "server $ID lacks the memory-bench label; not deleting"; return 1
    fi
    sleep 30
  done
  for _ in $(seq 1 20); do
    hc firewall delete "$NAME-fw" >> "$KIT/monitor.log" 2>&1 && { log "firewall $NAME-fw deleted"; break; }
    hc firewall describe "$NAME-fw" > /dev/null 2>&1 || break
    sleep 30
  done
  hc server list >> "$KIT/monitor.log" 2>&1
}

verify_and_merge() { # <fetched dir>
  local got=$1/$VEC sample=$KIT/identity
  mkdir -p "$sample"
  jrun com.integrallis.memory.bench.EmbedJob keys "$got" "$KIT/fetched-keys.tsv" >> "$KIT/monitor.log" 2>&1
  jrun -Dembedjob.workers=2 -Dembedjob.seed=20261111 -Dembedjob.count=64 \
    com.integrallis.memory.bench.EmbedJob embed \
    "$PROJECTS/memory-datasets/cache/longmemeval-s.json" \
    "$PROJECTS/memory-datasets/cache/c3c5-2026-11-08/longmemeval-s.jsonl" \
    "$KIT/fetched-keys.tsv" "$sample" "$sample/timing.tsv" 2>&1 | grep -v '^WARNING' >> "$KIT/monitor.log"
  local line
  line=$(jrun com.integrallis.memory.bench.EmbedJob compare "$sample/$VEC" "$got" 2>&1 | grep '^compare:')
  log "identity: $line"
  if [[ $line =~ ([0-9]+)\ shared,\ ([0-9]+)\ byte-identical,\ 0\ differ ]] && [[ ${BASH_REMATCH[1]} == 64 && ${BASH_REMATCH[2]} == 64 ]]; then
    local target=$EMB/longmemeval-full-2026-11-10
    if [[ -e $target/$VEC ]]; then
      log "merge target exists; not merging"; echo IDENTITY_OK_MERGE_SKIPPED; return
    fi
    if jrun com.integrallis.memory.bench.MergeEmbeddingCaches "$MODEL" 768 "$target" \
        "$EMB/q184-2026-11-05/gemma-300m/none/longmemeval/$VEC" "$got" >> "$KIT/monitor.log" 2>&1; then
      (cd "$target" && shasum -a 256 "$VEC" > SHA256SUMS)
      log "merged into $target"; echo IDENTITY_OK_MERGED
    else
      log "merge failed"; echo IDENTITY_OK_MERGE_FAILED
    fi
  else
    log "identity check FAILED; cache kept unmerged in $1"; echo IDENTITY_FAILED
  fi
}

# Sourced with MONITOR_LIB=1, only the functions load (for testing verify_and_merge and delete_box).
[[ ${MONITOR_LIB:-} == 1 ]] && return 0
log "monitor start:$NAME id $ID ip $IP deadline $(date -u -r "$DEADLINE_EPOCH" +%FT%TZ) poll ${POLL}s"
while true; do
  now=$(date +%s)
  status=$("${SSH[@]}" 'cat /root/work/out/full/status 2>/dev/null; echo "service=$(systemctl is-active embed-job)"' 2>/dev/null)
  log "poll: $(echo "$status" | tr '\n' ' ')"
  if grep -q '^state=DONE' <<< "$status" && "${SSH[@]}" 'test -s /root/work/out/full/cache.sha256'; then
    ok=1
    for attempt in 1 2 3 4; do
      fetch done && { ok=0; break; }
      log "fetch attempt $attempt failed"; sleep 900
      [[ $(date +%s) -ge $DEADLINE_EPOCH ]] && break
    done
    if [[ $ok -eq 0 ]]; then
      outcome=$(verify_and_merge "$KIT/fetch-done")
    else
      outcome=FETCH_FAILED
    fi
    delete_box
    echo "DONE $outcome $(date -u +%FT%TZ)" > "$KIT/OUTCOME"; log "outcome DONE $outcome"; exit 0
  fi
  if [[ $now -ge $DEADLINE_EPOCH ]] || grep -q '^service=failed' <<< "$status"; then
    reason=$([[ $now -ge $DEADLINE_EPOCH ]] && echo DEADLINE || echo SERVICE_FAILED)
    fetch partial && got=FETCHED || got=FETCH_FAILED
    delete_box
    echo "$reason $got $(date -u +%FT%TZ)" > "$KIT/OUTCOME"; log "outcome $reason $got"; exit 0
  fi
  left=$((DEADLINE_EPOCH - now))
  sleep $((left < POLL ? (left > 0 ? left : 1) : POLL))
done
