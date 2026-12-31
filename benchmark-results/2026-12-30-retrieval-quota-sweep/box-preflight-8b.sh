#!/usr/bin/env bash
set -euo pipefail
export DEBIAN_FRONTEND=noninteractive
apt-get update -qq && apt-get install -y -qq python3-requests curl ca-certificates >/dev/null
JDK=/root/work/jdk
mkdir -p "$JDK"
[ -x /root/work/jdk/bin/java ] || curl -fsSL -o /root/work/jdk.tgz https://github.com/adoptium/temurin25-binaries/releases/download/jdk-25.0.3%2B9/OpenJDK25U-jdk_x64_linux_hotspot_25.0.3_9.tar.gz
[ -x /root/work/jdk/bin/java ] || tar -xzf /root/work/jdk.tgz -C "$JDK" --strip-components=1 --no-same-owner
export JAVA_HOME="$JDK" PATH="$JDK/bin:$PATH"
cd /root/work/memory
./gradlew --no-daemon --max-workers=4 -q -I benchmark-results/2026-12-30-occupancy-reader/runtime.init.gradle \
  :memory-bench:occupancyReaderRuntime -PoccupancyClasspath=/root/work/reader-classpath.txt
SHA=d98cdcbd03e17ce47681435b5150e34c1417f50b5c0019dd560e4882c5745785
CACHE="$HOME/.modeljars/cache/sha256/${SHA:0:2}/$SHA"; mkdir -p "$CACHE"
[ -f "$CACHE/model.gguf" ] || curl -fsSL -o "$CACHE/model.gguf.part" https://huggingface.co/Qwen/Qwen3-8B-GGUF/resolve/7c41481f57cb95916b40956ab2f0b139b296d974/Qwen3-8B-Q4_K_M.gguf
[ -f "$CACHE/model.gguf" ] || mv "$CACHE/model.gguf.part" "$CACHE/model.gguf"; echo "$SHA  $CACHE/model.gguf" | sha256sum -c -
cd benchmark-results/2026-12-30-retrieval-quota-sweep
python3 preflight_reader.py --java "$JDK/bin/java" --reader-classpath /root/work/reader-classpath.txt \
  --model org.modeljars.huggingface:qwen.qwen3-8b-gguf.q4_k_m:3.0.0-q4_k_m.3 --threads 16 --heap 8g \
  --out raw/amendment-3-preflight
