#!/usr/bin/env bash
# Run one benchmark arm n times on a prepared box -- a fresh server process per replicate, the
# configuration asserted against /api/v1/config before each, the harness run through runarm.sh --
# and summarise the replicates: per-run SubEM/F1, mean, sd, 95% t-interval, per-sample table.
#
# Why. Every headline cell needs n >= 3 on one jar. W0 (benchmark-results/2026-10-31-w0-rebaseline)
# ran its three replicates by hand with two ad-hoc scripts and did the arithmetic by hand; the
# campaign's resolution at n=3 is +-2.9 (E104). This replaces the scripts, keeps what each replicate
# ran beside its number (jar sha, commit, prompt, reader, box type), and reports a replicate that
# dies as MISSING instead of letting a shorter mean pass for the arm's value.
#
# Usage:
#   replicates.sh prepare <ip> <jar>
#       JDK 25, a Python venv for the harness, the harness and runarm.sh, the jar, the OpenAI key
#       (scoped exception: 0600 on an ephemeral box, dies with it), and deployed.txt (jar sha256,
#       commit, branch). Idempotent. The box itself is created and deleted outside this script
#       (bench-box.sh, or hcloud by hand with the control record written first).
#
#   replicates.sh <arm.json> <n> --box <ip> --out <dir> [--box-type <type>] [--start <i>] [--extra "<args>"]
#       Run replicates <start>..<n> of the arm on that box, copying each replicate's evidence into
#       <dir>/r<i>-<box-type>/ and writing <dir>/replicates.json as it goes, then summarise.
#       --extra appends harness arguments (a smoke: --extra "--max-questions 3"); the summary's
#       arm-mismatch warnings then say what differed from the arm file, so a smoke cannot pass for
#       the arm.
#
#   replicates.sh <arm.json> <n> --from <dir>
#       Summarise replicates already on disk (<dir>/replicates.json names them), checking their
#       recorded configuration against the arm. This is how the W0 table is reproduced.
#
# arm.json (see arms/cr-headline-deployable.json): competency; server.env, server.jvm,
# server.workers_by_box (embedder workers per box type; workers x gguf threads must stay under the
# box's cores, E30), server.ready_timeout_seconds; require (asserted on /config before every
# replicate, and passed to preflight and the harness as --require); preflight (extra args, or
# false to skip it -- preflight.py knows MemoryAgentBench, not every dataset); harness (the flags
# that define the arm, including the DATED --model); harness_script (default run_memory_bench.py;
# run_longmemeval.py for the judged LongMemEval arm); competency_flag (false when the script has no
# --competency option); server: false for an arm that needs no server at all (a floor arm).
set -euo pipefail

here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
repo=$(cd "$here/../.." && pwd)
harness_dir=$repo/memory-bench/harness
summarise=$here/summarize_replicates.py
ssh_opts=(-o StrictHostKeyChecking=accept-new -o ConnectTimeout=15 -o ServerAliveInterval=30)

die() { echo "replicates.sh: $*" >&2; exit 2; }
log() { echo "[$(date -u +%FT%TZ)] $*"; }
remote() { ssh "${ssh_opts[@]}" root@"$ip" "$@"; }
jq_() { python3 -c "import json,sys; d=json.load(open(sys.argv[1])); print(eval(sys.argv[2]))" "$@"; }

# ---------------------------------------------------------------------------------------- prepare
if [[ "${1:-}" == "prepare" ]]; then
  ip=${2:?usage: prepare <ip> <jar>}; jar=${3:?usage: prepare <ip> <jar>}
  [[ -s "$jar" ]] || die "no such jar: $jar"
  [[ "$jar" == *-plain.jar ]] && die "$jar is the thin -plain artifact, not the boot jar"
  log "preparing $ip: JDK, venv, harness, jar"
  remote 'set -e; export DEBIAN_FRONTEND=noninteractive
    apt-get -qq update >/dev/null 2>&1
    apt-get -qq install -y openjdk-25-jre-headless python3-venv python3-pip rsync curl >/dev/null 2>&1
    [ -d /root/venv ] || python3 -m venv /root/venv
    /root/venv/bin/pip install -q "requests>=2.32" "tiktoken>=0.9" "datasets>=3.0" "openai>=1.60" "nltk>=3.9" "regex>=2024.1" >/dev/null 2>&1
    mkdir -p /root/results
    java --version | head -1; /root/venv/bin/python --version; nproc'
  rsync -az -e "ssh ${ssh_opts[*]}" --exclude __pycache__ --exclude results "$harness_dir"/ root@"$ip":/root/harness/
  scp -q "${ssh_opts[@]}" "$here/runarm.sh" root@"$ip":/root/harness/runarm.sh
  scp -q "${ssh_opts[@]}" "$jar" root@"$ip":/root/memory-server.jar
  sum=$(shasum -a 256 "$jar" | cut -d" " -f1)
  commit=$(git -C "$repo" rev-parse --short HEAD 2>/dev/null || echo unknown)
  [[ -n "$(git -C "$repo" status --porcelain 2>/dev/null)" ]] && commit="$commit-dirty"
  branch=$(git -C "$repo" rev-parse --abbrev-ref HEAD 2>/dev/null || echo unknown)
  remote "printf '%s\n' 'sha256=$sum' 'commit=$commit' 'branch=$branch' 'jar=$(basename "$jar")' 'deployed=$(date -u +%FT%TZ)' > /root/deployed.txt; cat /root/deployed.txt"
  # The key: scoped exception, owner-authorised 2026-09-03, never in args or logs.
  grep '^OPENAI_API_KEY=' "$repo/../.env" | cut -d= -f2- | remote 'umask 077; cat > /root/.openai_key; chmod 600 /root/.openai_key; test -s /root/.openai_key && echo "key installed (0600)"'
  log "prepared. Next: replicates.sh <arm.json> <n> --box $ip --out <dir>"
  exit 0
fi

# ------------------------------------------------------------------------------------ arguments
arm=${1:?usage: replicates.sh <arm.json> <n> (--box <ip> --out <dir> | --from <dir>)}
n=${2:?usage: replicates.sh <arm.json> <n> (--box <ip> --out <dir> | --from <dir>)}
shift 2
[[ -s "$arm" ]] || die "no such arm file: $arm"
[[ "$n" =~ ^[0-9]+$ && "$n" -ge 1 ]] || die "n must be a positive integer"
ip=""; out=""; from=""; box_type=""; start=1; extra=""
while [[ $# -gt 0 ]]; do
  case "$1" in
    --box) ip=$2; shift 2 ;;
    --out) out=$2; shift 2 ;;
    --from) from=$2; shift 2 ;;
    --box-type) box_type=$2; shift 2 ;;
    --start) start=$2; shift 2 ;;
    --extra) extra=$2; shift 2 ;;
    *) die "unknown option $1" ;;
  esac
done

if [[ -n "$from" ]]; then
  [[ -s "$from/replicates.json" ]] || die "$from/replicates.json not found; write the manifest first"
  exec python3 "$summarise" --manifest "$from/replicates.json" --arm "$arm" --requested "$n"
fi
[[ -n "$ip" && -n "$out" ]] || die "need --box <ip> and --out <dir>, or --from <dir>"
mkdir -p "$out"

name=$(jq_ "$arm" 'd["name"]')
competency=$(jq_ "$arm" 'd["competency"]')
harness_script=$(jq_ "$arm" 'd.get("harness_script","run_memory_bench.py")')
competency_flag=$(jq_ "$arm" 'd.get("competency_flag", True)')
needs_server=$(jq_ "$arm" 'd.get("server", {}) is not False')
run_preflight=$(jq_ "$arm" 'd.get("preflight") not in (None, False)')
ready_timeout=$(jq_ "$arm" 'd.get("server",{}).get("ready_timeout_seconds",900) if d.get("server") else 0')
competency_arg=""; [[ "$competency_flag" == "True" ]] && competency_arg="--competency $competency"
if [[ -z "$box_type" ]]; then
  box_type=$(hcloud server list -o json 2>/dev/null | python3 -c "
import json,sys
for s in json.load(sys.stdin):
    if s['public_net']['ipv4']['ip']=='$ip': print(s['server_type']['name']); break" 2>/dev/null || true)
  [[ -n "$box_type" ]] || box_type="unknown"
fi
workers=$(jq_ "$arm" "(d.get('server') or {}).get('workers_by_box',{}).get('$box_type', 0)")
[[ "$needs_server" != "True" || "$workers" != "0" ]] || die "arm names no embedder workers for box type '$box_type' (server.workers_by_box); pass --box-type or add it"
require_args=$(jq_ "$arm" '" ".join(f"--require {k}={v}" for k,v in d.get("require",{}).items())')
preflight_args=$(jq_ "$arm" '" ".join(d.get("preflight") or [])')
harness_args=$(jq_ "$arm" '" ".join(d.get("harness",[]))')
model=$(jq_ "$arm" 'next((d["harness"][i+1] for i,t in enumerate(d["harness"]) if t=="--model"), "")')
[[ -n "$model" ]] || die "the arm's harness flags must name a dated --model (W1.1)"
jvm_args=$(jq_ "$arm" '" ".join((d.get("server") or {}).get("jvm",[]))')
env_lines=$(jq_ "$arm" '"\n".join(f"export {k}={v}" for k,v in (d.get("server") or {}).get("env",{}).items())')
# The server's API token (#187). The server generates it on its first start, at <data-dir>/token or,
# with no data directory, at /root/.memory/token (it runs as root on the box); it is reused after.
# Every curl below sends it from a header file and the harness reads it through MEMORY_TOKEN_FILE.
# An arm that sets MEMORY_AUTH=none in server.env runs without one, and the harness is told so
# explicitly with MEMORY_AUTH=none: never silently either way.
auth_none=$(jq_ "$arm" '(d.get("server") or {}).get("env",{}).get("MEMORY_AUTH","").strip().lower() == "none"')
token_file=$(jq_ "$arm" '((d.get("server") or {}).get("env",{}).get("MEMORY_DATA_DIR") or "/root/.memory").rstrip("/") + "/token"')
auth_header=/root/memory-auth.header
if [[ "$auth_none" == "True" ]]; then
  harness_auth="export MEMORY_AUTH=none"
else
  harness_auth="export MEMORY_TOKEN_FILE=$token_file"
fi

log "arm $name ($competency) on $ip [$box_type], workers=$workers, replicates $start..$n -> $out"
remote 'cat /root/deployed.txt' || die "box is not prepared (no /root/deployed.txt); run: replicates.sh prepare $ip <jar>"

manifest=$out/replicates.json
if [[ ! -s "$manifest" ]]; then
  python3 - "$manifest" "$name" "$competency" "$n" <<'PY'
import json, sys
json.dump({"arm": sys.argv[2], "competency": sys.argv[3], "requested": int(sys.argv[4]), "replicates": []},
          open(sys.argv[1], "w"), indent=2)
PY
fi
record() {  # record <label> <dir> <box_type> <status> <started> <finished>
  python3 - "$manifest" "$@" <<'PY'
import json, sys
m = json.load(open(sys.argv[1]))
label, d, box, status, started, finished = sys.argv[2:8]
m["replicates"] = [r for r in m["replicates"] if r["label"] != label]
m["replicates"].append({"label": label, "dir": d, "box_type": box, "status": status,
                        "started": started, "finished": finished})
m["replicates"].sort(key=lambda r: r["label"])
json.dump(m, open(sys.argv[1], "w"), indent=2)
PY
}

stop_server() {
  remote 'if [ -s /root/server.pid ]; then kill "$(cat /root/server.pid)" 2>/dev/null || true; for i in $(seq 1 30); do kill -0 "$(cat /root/server.pid)" 2>/dev/null || break; sleep 1; done; kill -9 "$(cat /root/server.pid)" 2>/dev/null || true; rm -f /root/server.pid; fi' || true
}

for i in $(seq "$start" "$n"); do
  tag="$name-r$i"
  rdir="$out/r$i-$box_type"
  mkdir -p "$rdir"
  started=$(date -u +%FT%TZ)
  record "$tag" "r$i-$box_type" "$box_type" "running" "$started" ""
  if [[ "$needs_server" == "True" ]]; then
  log "replicate $i/$n ($tag): fresh server"
  stop_server
  # A fresh process per replicate: no warm index, no residue from the previous run's scope.
  remote "cat > /root/start-server.sh" <<EOS
#!/usr/bin/env bash
export OPENAI_API_KEY=\$(cat /root/.openai_key)
$env_lines
export MEMORY_EMBEDDER_WORKERS=$workers
exec java --add-modules=jdk.incubator.vector --enable-native-access=ALL-UNNAMED $jvm_args -jar /root/memory-server.jar
EOS
  remote "chmod +x /root/start-server.sh; rm -f /root/server-$tag.log; nohup /root/start-server.sh > /root/server-$tag.log 2>&1 & echo \$! > /root/server.pid"
  ready=0
  for t in $(seq 1 $((ready_timeout / 5))); do
    if remote 'curl -sf -m 3 http://localhost:8080/actuator/health/readiness >/dev/null'; then ready=1; break; fi
    if ! remote 'kill -0 "$(cat /root/server.pid)" 2>/dev/null'; then break; fi
    sleep 5
  done
  if [[ $ready -ne 1 ]]; then
    remote "tail -30 /root/server-$tag.log" > "$rdir/server.log" || true
    record "$tag" "r$i-$box_type" "$box_type" "server-failed" "$started" "$(date -u +%FT%TZ)"
    die "server did not become ready for $tag (see $rdir/server.log); stopping -- a misconfigured server would waste every remaining replicate"
  fi
  # The token as a curl header file, owner-only, so it is never on a command line (#187).
  if [[ "$auth_none" == "True" ]]; then
    remote "umask 077; printf 'X-Memory-Auth: none\n' > $auth_header"
  else
    remote "umask 077; test -s $token_file && printf 'Authorization: Bearer %s\n' \"\$(cat $token_file)\" > $auth_header" \
      || die "the server is ready but its token file $token_file is missing; stopping"
  fi
  # Assert the effect, not the declaration: every require key against what the server reports.
  remote "curl -s -m 10 -H @$auth_header http://localhost:8080/api/v1/config" > "$rdir/config-before.json"
  if ! python3 - "$rdir/config-before.json" "$arm" <<'PY'
import json, sys
cfg = json.load(open(sys.argv[1])).get("data", {})
want = json.load(open(sys.argv[2])).get("require", {})
bad = [f"{k}: want {v!r} got {cfg.get(k)!r}" for k, v in want.items() if cfg.get(k) != v]
print("  /config: " + "  ".join(f"{k}={v}" for k, v in cfg.items() if v != "" and not k.startswith("type.")))
if bad:
    print("  REFUSED, server does not report the arm's configuration: " + "; ".join(bad)); sys.exit(1)
print("  /config verified: " + ", ".join(f"{k}={v}" for k, v in want.items()))
PY
  then
    record "$tag" "r$i-$box_type" "$box_type" "config-refused" "$started" "$(date -u +%FT%TZ)"
    die "configuration refused for $tag; stopping"
  fi
  else
    log "replicate $i/$n ($tag): no server (arm declares server: false)"
  fi
  # Preflight, then the arm, on the box under nohup; the exit code lands in a .done file so a
  # dropped ssh session cannot lose a multi-hour run. runarm.sh keeps it observable and honest.
  remote "cat > /root/run-$tag.sh" <<EOS
#!/usr/bin/env bash
set -uo pipefail
export OPENAI_API_KEY=\$(cat /root/.openai_key)
$harness_auth
cd /root/harness
if [ "$run_preflight" = "True" ]; then
  /root/venv/bin/python -u preflight.py --base-url http://localhost:8080 --competency $competency --model $model $require_args $preflight_args 2>&1 | tee /root/preflight-$tag.log
  rc=\${PIPESTATUS[0]}
  if [ \$rc -ne 0 ]; then echo "PREFLIGHT FAILED rc=\$rc" | tee -a /root/preflight-$tag.log; echo "preflight:\$rc" > /root/run-$tag.done; exit \$rc; fi
else
  echo "preflight skipped: the arm declares preflight: false" | tee /root/preflight-$tag.log
fi
bash /root/harness/runarm.sh /root/arm-$tag.log /root/venv/bin/python -u $harness_script $competency_arg $harness_args $require_args $extra --run-tag $tag --output-dir /root/results/$tag
echo "arm:\$?" > /root/run-$tag.done
EOS
  # The tag's results directory starts empty: a smoke run under the same tag on the same box left
  # three results files beside the real one on 2026-11-01, and they were copied as evidence.
  # Likewise the tag's logs: runarm.sh appends, and a smoke under the same tag left its lines at the
  # top of a cell replicate's arm log on 2026-11-01.
  remote "chmod +x /root/run-$tag.sh; rm -f /root/run-$tag.done /root/arm-$tag.log /root/preflight-$tag.log /root/driver-$tag.log; rm -rf /root/results/$tag; mkdir -p /root/results/$tag; nohup /root/run-$tag.sh > /root/driver-$tag.log 2>&1 &"
  log "replicate $i launched; polling every 60s (tail: ssh root@$ip tail -f /root/arm-$tag.log)"
  while ! remote "test -s /root/run-$tag.done"; do
    sleep 60
    remote "tail -1 /root/arm-$tag.log 2>/dev/null | cut -c1-120" || true
  done
  done_rc=$(remote "cat /root/run-$tag.done")
  finished=$(date -u +%FT%TZ)
  # Evidence off the box: results, logs, the deployed manifest and the server log for this run.
  scp -q "${ssh_opts[@]}" root@"$ip":"/root/results/$tag/*.json" "$rdir/" 2>/dev/null || true
  scp -q "${ssh_opts[@]}" root@"$ip":"/root/results/$tag/*.jsonl" "$rdir/" 2>/dev/null || true
  scp -q "${ssh_opts[@]}" root@"$ip":"/root/arm-$tag.log" "$rdir/" 2>/dev/null || true
  scp -q "${ssh_opts[@]}" root@"$ip":"/root/preflight-$tag.log" "$rdir/preflight.log" 2>/dev/null || true
  scp -q "${ssh_opts[@]}" root@"$ip":"/root/driver-$tag.log" "$rdir/arm-driver.log" 2>/dev/null || true
  scp -q "${ssh_opts[@]}" root@"$ip":/root/deployed.txt "$rdir/deployed.txt"
  if [[ "$needs_server" == "True" ]]; then
    remote "curl -s -m 10 -H @$auth_header http://localhost:8080/api/v1/config" > "$rdir/config-after.json" || true
    remote "tail -2000 /root/server-$tag.log" > "$rdir/server.log" || true
    stop_server
  fi
  case "$done_rc" in
    arm:0) status=ok
      # an arm that exits 0 can still have failed questions (a hosted call refused mid-run, e.g. an
      # exhausted account); the summary keeps such a run out of the mean, and the manifest says so too
      qf=$(python3 -c 'import glob,json,sys; f=sorted(glob.glob(sys.argv[1]+"/results_*.json")); print(json.load(open(f[-1])).get("question_failures",0) if f else 0)' "$rdir" 2>/dev/null || echo 0)
      [[ "${qf:-0}" != "0" ]] && status="damaged ($qf questions failed)" ;;
    preflight:*) status="preflight-failed" ;;
    *) status="arm-failed ($done_rc)" ;;
  esac
  record "$tag" "r$i-$box_type" "$box_type" "$status" "$started" "$finished"
  log "replicate $i finished: $status"
done

log "summarising"
python3 "$summarise" --manifest "$manifest" --arm "$arm" --requested "$n"
