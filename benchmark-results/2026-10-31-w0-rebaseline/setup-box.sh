#!/usr/bin/env bash
# Prepare one W0 box: JDK 25, a Python venv for the harness, the server jar, the key. Idempotent.
# usage: setup-box.sh <ip> <jar> <harness-dir>
set -euo pipefail
ip=$1; jar=$2; harness=$3
ssh -o StrictHostKeyChecking=accept-new -o ConnectTimeout=10 root@"$ip" '
  set -e
  apt-get -qq update >/dev/null 2>&1
  apt-get -qq install -y openjdk-25-jre-headless python3-venv python3-pip rsync >/dev/null 2>&1
  [ -d /root/venv ] || python3 -m venv /root/venv
  /root/venv/bin/pip install -q "requests>=2.32" "tiktoken>=0.9" "datasets>=3.0" "openai>=1.60" >/dev/null 2>&1
  java --version | head -1; /root/venv/bin/python --version
'
scp -q "$jar" root@"$ip":/root/memory-server.jar
rsync -az --exclude __pycache__ --exclude results "$harness"/ root@"$ip":/root/harness/
scp -q "$(dirname "$harness")/vps/runarm.sh" root@"$ip":/root/harness/runarm.sh   # the observable, honest-exit wrapper
grep '^OPENAI_API_KEY=' /Users/briansam-bodden/Code/java-ai/projects/.env | cut -d= -f2- | \
  ssh root@"$ip" 'umask 077; cat > /root/.openai_key; chmod 600 /root/.openai_key'
ssh root@"$ip" "printf '%s\n' 'sha256=$(shasum -a 256 "$jar" | cut -d" " -f1)' 'source=chore/deps-2026-10-31 on main 655462a + uncommitted gradle.properties bump' 'deployed=$(date -u +%FT%TZ)' > /root/deployed.txt; cat /root/deployed.txt"
