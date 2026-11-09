#!/usr/bin/env bash
# Start the server on a prepared W0 box, verify its configuration, run preflight, then the arm.
# usage: run-arm.sh <ip> <run-tag> <embedder-workers>
# Workers x gguf threads (3) must stay under the box's cores: 2 on an 8-core ccx33, 5 on a 16-vCPU cpx62.
set -euo pipefail
ip=$1; tag=$2; workers=$3
sed "s/__WORKERS__/$workers/" <<'EOS' | ssh root@"$ip" "cat > /root/start-server.sh"
#!/usr/bin/env bash
export OPENAI_API_KEY=$(cat /root/.openai_key)
export MEMORY_FACTS=true MEMORY_GRAPH_HOPS=3 MEMORY_EMBEDDER=gemma MEMORY_EMBEDDER_WORKERS=__WORKERS__
exec java --add-modules=jdk.incubator.vector --enable-native-access=ALL-UNNAMED -Xmx12g \
  -Dvectors.gguf.threads=3 -jar /root/memory-server.jar
EOS
ssh root@"$ip" 'chmod +x /root/start-server.sh; nohup /root/start-server.sh > /root/server.log 2>&1 & sleep 1; echo server-started'
# Updated for #187 (after W0 ran): a current jar requires the API token it generates at
# /root/.memory/token, and serves readiness without it. The jar W0 measured had neither; against it,
# use the /api/v1/config readiness poll and no token, as this script did when W0 ran.
for i in $(seq 1 90); do ssh root@"$ip" 'curl -sf -m 3 http://localhost:8080/actuator/health/readiness >/dev/null' && break; sleep 5; done
ssh root@"$ip" 'umask 077; printf "Authorization: Bearer %s\n" "$(cat /root/.memory/token)" > /root/memory-auth.header; curl -s -H @/root/memory-auth.header http://localhost:8080/api/v1/config'; echo
# Updated for #255 (after W0 ran): the harness no longer defaults its reader to a hosted model, so the
# reader the harness defaulted to before #255 is named here, prefixed. W0's own runs asked for the
# alias gpt-4o-mini (results reader_model), which the harness has refused since 2026-10-31. Against a
# current jar the server's extractor is local unless MEMORY_FACTS_MODEL names openai:<id> (#201); the
# jar W0 measured predates that and extracted with its hosted default.
ssh root@"$ip" "cat > /root/run-arm-remote.sh" <<EOS
#!/usr/bin/env bash
set -uo pipefail
export OPENAI_API_KEY=\$(cat /root/.openai_key)
export MEMORY_TOKEN_FILE=/root/.memory/token
cd /root/harness
/root/venv/bin/python -u preflight.py --base-url http://localhost:8080 --competency Conflict_Resolution --arm walk --model openai:gpt-4o-mini-2024-07-18 --require facts=true --require graphHops=3 --require supersede=true 2>&1 | tee /root/preflight.log
test \${PIPESTATUS[0]} -eq 0 || { echo "PREFLIGHT FAILED"; exit 2; }
exec bash /root/harness/runarm.sh /root/arm-$tag.log /root/venv/bin/python -u run_memory_bench.py --competency Conflict_Resolution --model openai:gpt-4o-mini-2024-07-18 --prompt production-example --retrieve-num 40 --chunk-size 1000 --chunk-overlap 100 --max-answer-tokens 10 --max-questions 100 --store-workers 4 --graph-walk --require facts=true --require graphHops=3 --require supersede=true --run-tag $tag --output-dir /root/results
EOS
ssh root@"$ip" 'chmod +x /root/run-arm-remote.sh; nohup /root/run-arm-remote.sh > /root/arm-driver.log 2>&1 & sleep 2; echo arm-launched'
