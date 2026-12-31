#!/usr/bin/env bash
# AMENDMENT-1/2: runs one attempt of the local-reader arm on the bench box. Expects the shipped tree at
# /root/work/memory and the four pinned fixture files at /root/work/fixture; writes everything it
# produces under the record's raw/attempt-N and /root/work/audit-N. No secrets are used or needed.
set -euo pipefail
SOURCE_COMMIT="${1:?source commit of the shipped tree}"
ATTEMPT="${2:?attempt number covered by an amendment}"
ROOT=/root/work/memory
RECORD="$ROOT/benchmark-results/2026-12-30-retrieval-quota-sweep"
OUT="$RECORD/raw/attempt-$ATTEMPT"
[[ -e "$OUT/reader-answers.jsonl" ]] && { echo "refusing: attempt $ATTEMPT already ran" >&2; exit 2; }
mkdir -p "$OUT" "/root/work/audit-$ATTEMPT"

export DEBIAN_FRONTEND=noninteractive
apt-get update -qq && apt-get install -y -qq python3-requests curl ca-certificates >/dev/null
JDK=/root/work/jdk
if [[ ! -x "$JDK/bin/java" ]]; then
  curl -fsSL -o /root/work/jdk.tgz \
    https://github.com/adoptium/temurin25-binaries/releases/download/jdk-25.0.3%2B9/OpenJDK25U-jdk_x64_linux_hotspot_25.0.3_9.tar.gz
  mkdir -p "$JDK" && tar -xzf /root/work/jdk.tgz -C "$JDK" --strip-components=1 --no-same-owner
fi
export JAVA_HOME="$JDK" PATH="$JDK/bin:$PATH"

{ echo "## uname -a"; uname -a; echo "## lscpu"; lscpu; echo "## nproc"; nproc; echo "## free -b"; free -b
  echo "## java -version"; java -version 2>&1; echo "## python3"; python3 --version; } > "$OUT/host.txt"

cd "$ROOT"
./gradlew --no-daemon --max-workers=4 -q -I benchmark-results/2026-12-30-occupancy-reader/runtime.init.gradle \
  :memory-bench:occupancyReaderRuntime -PoccupancyClasspath=/root/work/reader-classpath.txt
# Pre-fetch the pinned weights from the marker's own downloadUri (pinned revision) into the
# ModelJars cache, so the reader's 600 s startup budget is not spent downloading. Reader verifies
# size and SHA-256 again before the first request.
if [[ "$ATTEMPT" -ge 4 ]]; then  # AMENDMENT-3: the pinned Qwen3 8B profile
  SHA=$(python3 -c "import json;print(json.load(open('$RECORD/reader-profile-amendment-3.json'))['qwen8']['sha256'])")
  URL=$(python3 -c "import json;print(json.load(open('$RECORD/reader-profile-amendment-3.json'))['qwen8']['downloadUri'])")
else
  SHA=061b54daade076b5d3362dac252678d17da8c68f07560be70818cace6590cb1a
  URL=https://huggingface.co/Qwen/Qwen3-1.7B-GGUF/resolve/90862c4b9d2787eaed51d12237eafdfe7c5f6077/Qwen3-1.7B-Q8_0.gguf
fi
CACHE="$HOME/.modeljars/cache/sha256/${SHA:0:2}/$SHA"
mkdir -p "$CACHE"
[[ -f "$CACHE/model.gguf" ]] || curl -fsSL -o "$CACHE/model.gguf.part" "$URL"
[[ -f "$CACHE/model.gguf" ]] || mv "$CACHE/model.gguf.part" "$CACHE/model.gguf"
echo "$SHA  $CACHE/model.gguf" | sha256sum -c -
cd "$RECORD"
python3 run_reader.py --java "$JDK/bin/java" --reader-classpath /root/work/reader-classpath.txt \
  --fixture /root/work/fixture --audit "/root/work/audit-$ATTEMPT" --attempt "$ATTEMPT" --source-commit "$SOURCE_COMMIT"
