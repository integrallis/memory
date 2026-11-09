#!/usr/bin/env bash
# #325 erasure cost: staged runner. Protocol: README.md in this directory.
#
# Each stage refuses to run until the artifact of the stage before it exists.
#
#   ./run.sh prepare                 # local: build both arms into $BUNDLE, write MANIFEST
#   ./run.sh machine                 # box (or laptop for smoke): machine spec -> $RESULTS/machine.txt
#   ./run.sh fixtures <tier>         # build every fixture of the tier -> $WORK/fixtures/<cell>/
#   ./run.sh runs <tier>             # every cell x arm of the tier -> $RESULTS/<cell>/<arm>/run.json
#   ./run.sh summarize <tier>        # -> $RESULTS/summary-<tier>.{json,md}
#
# Tiers (cells are <records>x<records-per-segment>):
#   smoke  1000x10 1000x100                      laptop pilot only; proves the harness, no timing claim
#   small  1000x10 1000x100 10000x10 10000x100 10000x1000
#   mid    100000x10 100000x100 100000x1000      refuses to run until summary-small exists
#   large  1000000x10 1000000x100 1000000x1000   refuses to run until summary-mid exists, so the
#                                                owner can re-project hours from mid before large
#   keys-small  10000x100                        #328 overhead (third arm `keys`); needs KEYS_COMMIT
#   keys-mid    100000x10 100000x100             refuses until summary-keys-small exists
#   keys-large  1000000x100                      refuses until summary-keys-mid exists
#   (protocol: ../2026-11-09-per-segment-keys-overhead/README.md)
#
# Environment:
#   BUNDLE   where `prepare` puts the two builds   (default: $WORK/bundle)
#   WORK     fixtures and scratch copies, never in the repo (default: /root/erasure-work)
#   RESULTS  raw artifacts                          (default: <this dir>/raw/<RESULTS_LABEL>)
#   RESULTS_LABEL                                   (default: box)
#   CONTENT  LongMemEval-S json (sha256 d6f21ea9...a3c442)
#   HEAP     JVM -Xmx, the same for both arms       (default: 24g)
#   SEED     erasure order and arm order            (default: 1)
#   BASELINE_COMMIT  the arm without compaction     (default: the #325 branch's parent, 76e8a92e)
#   KEYS_COMMIT      the #328 prototype; when set, `prepare` also builds the `keys` arm
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
repo="$(cd "$here/../.." && pwd)"
WORK="${WORK:-/root/erasure-work}"
BUNDLE="${BUNDLE:-$WORK/bundle}"
RESULTS_LABEL="${RESULTS_LABEL:-box}"
RESULTS="${RESULTS:-$here/raw/$RESULTS_LABEL}"
CONTENT="${CONTENT:-$WORK/longmemeval-s.json}"
CONTENT_SHA256="d6f21ea9d60a0d56f34a05b609c79c88a451d2ae03597821ea3d5a9678c3a442"
HEAP="${HEAP:-24g}"
SEED="${SEED:-1}"
BASELINE_COMMIT="${BASELINE_COMMIT:-76e8a92e}"
KEYS_COMMIT="${KEYS_COMMIT:-}"
ARMS="baseline rewrite"

arms_for() {
  case "$1" in
    keys-*) echo "baseline rewrite keys" ;;
    *) echo "baseline rewrite" ;;
  esac
}

die() { echo "REFUSED: $*" >&2; exit 2; }

cells() {
  case "$1" in
    smoke) echo "1000x10 1000x100" ;;
    small) echo "1000x10 1000x100 10000x10 10000x100 10000x1000" ;;
    mid) echo "100000x10 100000x100 100000x1000" ;;
    large) echo "1000000x10 1000000x100 1000000x1000" ;;
    keys-small) echo "10000x100" ;;
    keys-mid) echo "100000x10 100000x100" ;;
    keys-large) echo "1000000x100" ;;
    *) die "unknown tier '$1' (smoke|small|mid|large|keys-small|keys-mid|keys-large)" ;;
  esac
}

# The stage gate between tiers: a larger tier needs the smaller tier's summary on disk.
require_tier_prerequisite() {
  case "$1" in
    mid) [ -s "$RESULTS/summary-small.json" ] || die "mid needs $RESULTS/summary-small.json" ;;
    large) [ -s "$RESULTS/summary-mid.json" ] || die "large needs $RESULTS/summary-mid.json (re-project hours from it first)" ;;
    keys-small) [ -d "$BUNDLE/keys/lib" ] || die "$1 needs the keys arm: run prepare with KEYS_COMMIT set" ;;
    keys-mid) [ -s "$RESULTS/summary-keys-small.json" ] || die "keys-mid needs $RESULTS/summary-keys-small.json" ;;
    keys-large) [ -s "$RESULTS/summary-keys-mid.json" ] || die "keys-large needs $RESULTS/summary-keys-mid.json" ;;
    *) ;;
  esac
}

java_for() {
  local arm=$1
  shift
  java -Xmx"$HEAP" -Xms"$HEAP" --add-modules=jdk.incubator.vector --enable-native-access=ALL-UNNAMED \
    -cp "$BUNDLE/$arm/lib/*" com.integrallis.memory.bench.ErasureCost "$@"
}

stage_prepare() {
  # Local. The rewrite arm is this checkout; the baseline arm is BASELINE_COMMIT with only this
  # runner and the bench build file copied in. Both are built from clean trees.
  [ -z "$(cd "$repo" && git status --porcelain -- memory-bench memory-core memory-api memory-facade memory-store-embedded memory-store-vectors)" ] \
    || die "uncommitted changes under the measured modules; commit them so the bundle names a commit"
  local runner="memory-bench/src/main/java/com/integrallis/memory/bench/ErasureCost.java"
  local buildfile="memory-bench/build.gradle.kts"
  # The bench build file may differ from the baseline's only by the facade dependency line.
  local drift
  drift=$(cd "$repo" && git diff "$BASELINE_COMMIT" HEAD -- "$buildfile" | grep '^[+-][^+-]' | grep -v 'memory-facade\|ErasureCost' || true)
  [ -z "$drift" ] || die "bench build file drifted from $BASELINE_COMMIT beyond the facade line: $drift"
  mkdir -p "$BUNDLE"
  local base_tree="$BUNDLE/.baseline-tree"
  rm -rf "$BUNDLE/baseline" "$BUNDLE/rewrite"
  (cd "$repo" && git worktree remove --force "$base_tree" 2>/dev/null || true)
  (cd "$repo" && git worktree add --detach "$base_tree" "$BASELINE_COMMIT")
  cp "$repo/$runner" "$base_tree/$runner"
  cp "$repo/$buildfile" "$base_tree/$buildfile"
  (cd "$base_tree" && ./gradlew :memory-bench:installDist -q --console=plain)
  (cd "$repo" && ./gradlew :memory-bench:installDist -q --console=plain)
  cp -R "$base_tree/memory-bench/build/install/memory-bench" "$BUNDLE/baseline"
  cp -R "$repo/memory-bench/build/install/memory-bench" "$BUNDLE/rewrite"
  local built="baseline rewrite"
  if [ -n "$KEYS_COMMIT" ]; then
    local keys_tree="$BUNDLE/.keys-tree"
    rm -rf "$BUNDLE/keys"
    (cd "$repo" && git worktree remove --force "$keys_tree" 2>/dev/null || true)
    (cd "$repo" && git worktree add --detach "$keys_tree" "$KEYS_COMMIT")
    cp "$repo/$runner" "$keys_tree/$runner"
    cp "$repo/$buildfile" "$keys_tree/$buildfile"
    (cd "$keys_tree" && ./gradlew :memory-bench:installDist -q --console=plain)
    cp -R "$keys_tree/memory-bench/build/install/memory-bench" "$BUNDLE/keys"
    echo "keys_commit=$(cd "$keys_tree" && git rev-parse HEAD)" > "$BUNDLE/.keys-commit"
    (cd "$repo" && git worktree remove --force "$keys_tree")
    built="$built keys"
  fi
  {
    echo "prepared=$(date -u +%FT%TZ)"
    echo "rewrite_commit=$(cd "$repo" && git rev-parse HEAD)"
    echo "baseline_commit=$(cd "$base_tree" && git rev-parse HEAD)"
    echo "runner_sha256=$(shasum -a 256 "$repo/$runner" | cut -d' ' -f1)"
    if [ -f "$BUNDLE/.keys-commit" ] && [ -n "$KEYS_COMMIT" ]; then cat "$BUNDLE/.keys-commit"; fi
    for arm in $built; do
      for jar in memory-core memory-store-embedded memory-store-vectors memory-facade memory-bench; do
        f=$(ls "$BUNDLE/$arm/lib/$jar"-*.jar | head -1)
        echo "$arm.$jar=$(basename "$f") sha256=$(shasum -a 256 "$f" | cut -d' ' -f1)"
      done
    done
  } > "$BUNDLE/MANIFEST"
  (cd "$repo" && git worktree remove --force "$base_tree")
  # The arms must differ in memory-core (MemoryStore.erase) or there is nothing to compare.
  local a b
  a=$(grep '^baseline.memory-core=' "$BUNDLE/MANIFEST" | sed 's/.*sha256=//')
  b=$(grep '^rewrite.memory-core=' "$BUNDLE/MANIFEST" | sed 's/.*sha256=//')
  [ "$a" != "$b" ] || die "both arms carry the same memory-core jar"
  cat "$BUNDLE/MANIFEST"
}

stage_machine() {
  [ -s "$BUNDLE/MANIFEST" ] || die "no $BUNDLE/MANIFEST: run prepare (locally) and copy the bundle"
  if [ -f "$CONTENT" ]; then
    local sum
    sum=$( (sha256sum "$CONTENT" 2>/dev/null || shasum -a 256 "$CONTENT") | cut -d' ' -f1)
    [ "$sum" = "$CONTENT_SHA256" ] || die "$CONTENT sha256 $sum, expected $CONTENT_SHA256"
  else
    die "no content file at $CONTENT"
  fi
  mkdir -p "$RESULTS"
  {
    echo "recorded=$(date -u +%FT%TZ)"
    echo "--- uname (no host name)"; uname -srvm
    echo "--- cpu"; (lscpu 2>/dev/null || sysctl -n machdep.cpu.brand_string hw.physicalcpu hw.logicalcpu)
    echo "--- memory"; (free -b 2>/dev/null || sysctl -n hw.memsize)
    echo "--- disk under WORK"; df -h "$WORK" 2>/dev/null | awk '{print $1, $2, $3, $4, $5}' || true
    (lsblk -o NAME,SIZE,ROTA,TYPE,MODEL 2>/dev/null || true)
    (findmnt -no SOURCE,FSTYPE,OPTIONS -T "$WORK" 2>/dev/null || mount | grep " on / " || true)
    echo "--- java"; java -version 2>&1
    echo "--- bundle"; cat "$BUNDLE/MANIFEST"
    echo "--- hetzner metadata (empty off-box)"
    (curl -s -m 2 http://169.254.169.254/hetzner/v1/metadata/instance-id 2>/dev/null && echo) || true
  } > "$RESULTS/machine.txt"
  cat "$RESULTS/machine.txt"
}

stage_fixtures() {
  local tier=$1
  [ -s "$RESULTS/machine.txt" ] || die "no $RESULTS/machine.txt: run the machine stage"
  require_tier_prerequisite "$tier"
  for cell in $(cells "$tier"); do
    local n=${cell%x*} r=${cell#*x} dir="$WORK/fixtures/$cell"
    if [ -s "$dir/fixture.json" ]; then echo "fixture $cell exists"; continue; fi
    rm -rf "$dir"
    # Built by the baseline jar: the on-disk formats are identical between arms (same vectors
    # version, same codecs); which arm built a fixture does not change it.
    java_for baseline fixture "$dir" --records "$n" --per-segment "$r" --turns 10 \
      --content "$CONTENT" --dim 768 --seed "$SEED"
    mkdir -p "$RESULTS/$cell"
    cp "$dir/fixture.json" "$RESULTS/$cell/fixture.json"
  done
  # The keys arm writes ciphertext, so it cannot open the plaintext fixture: it builds its own,
  # from the same content, sizes and seed.
  case "$tier" in
    keys-*)
      for cell in $(cells "$tier"); do
        local n=${cell%x*} r=${cell#*x} dir="$WORK/fixtures/$cell-keys"
        if [ -s "$dir/fixture.json" ]; then echo "fixture $cell-keys exists"; continue; fi
        rm -rf "$dir"
        java_for keys fixture "$dir" --records "$n" --per-segment "$r" --turns 10 \
          --content "$CONTENT" --dim 768 --seed "$SEED"
        cp "$dir/fixture.json" "$RESULTS/$cell/fixture-keys.json"
      done
      ;;
  esac
}

stage_runs() {
  local tier=$1
  require_tier_prerequisite "$tier"
  local i=0
  # 5 erasures per arm at large bound its cost; with 5 samples the p95 is the max.
  # Background load: every memory write and every touching recall commits a whole new vector
  # generation (a full copy), which the baseline never deletes, so their rates set how fast the
  # baseline fills the disk. The stall itself is measured by the per-erasure probes.
  local erasures=20 whz=0.5 shz=5 rhz=0.5 quiet=10
  if [ "$tier" = large ] || [ "$tier" = keys-large ]; then erasures=5; whz=0; shz=2; rhz=0; quiet=3; fi
  local tier_arms
  tier_arms=$(arms_for "$tier")
  for cell in $(cells "$tier"); do
    local dir="$WORK/fixtures/$cell"
    [ -s "$dir/fixture.json" ] || die "no fixture for $cell: run the fixtures stage"
    # Arm order alternates by cell, from SEED, so neither arm always runs on a warmer box.
    local order="$tier_arms"
    if [ $(( (i + SEED) % 2 )) -eq 1 ]; then order=$(echo "$tier_arms" | awk '{for (k = NF; k > 0; k--) printf "%s ", $k}'); fi
    i=$((i + 1))
    for arm in $order; do
      local out="$RESULTS/$cell/$arm"
      if [ -s "$out/run.json" ]; then echo "run $cell/$arm exists"; continue; fi
      local copy="$WORK/scratch/$cell-$arm"
      rm -rf "$copy" "$out"
      mkdir -p "$WORK/scratch"
      local source="$dir"
      if [ "$arm" = keys ]; then source="$dir-keys"; fi
      [ -s "$source/fixture.json" ] || die "no fixture at $source"
      cp -a "$source" "$copy"
      sync
      mkdir -p "$(dirname "$out")"
      # The runner's own exit status, not tee's: a failed arm must not read as a finished one.
      set +e
      java_for "$arm" run "$copy" --out "$out" --content "$CONTENT" --erasures "$erasures" \
        --writer-hz "$whz" --session-hz "$shz" --reader-hz "$rhz" --quiet-s 10 --gap-s 1 \
        --probe-delay-ms 50 --quiet-probes "$quiet" --seed "$SEED" --min-free-gb 20 \
        2>&1 | tee "$out.log"
      local status=${PIPESTATUS[0]}
      set -e
      rm -rf "$copy"
      if [ "$status" -ne 0 ]; then
        echo "=== RUN FAILED: $cell/$arm exit $status; partial log at $out.log ===" >&2
        exit "$status"
      fi
    done
  done
}

stage_summarize() {
  local tier=$1
  local tier_arms
  tier_arms=$(arms_for "$tier")
  for cell in $(cells "$tier"); do
    for arm in $tier_arms; do
      [ -s "$RESULTS/$cell/$arm/run.json" ] || die "no $RESULTS/$cell/$arm/run.json"
    done
  done
  ARMS="$tier_arms" python3 "$here/summarize.py" "$RESULTS" "$tier" $(cells "$tier")
}

case "${1:-}" in
  prepare) stage_prepare ;;
  machine) stage_machine ;;
  fixtures) stage_fixtures "${2:?tier}" ;;
  runs) stage_runs "${2:?tier}" ;;
  summarize) stage_summarize "${2:?tier}" ;;
  *) die "usage: $0 prepare|machine|fixtures <tier>|runs <tier>|summarize <tier>" ;;
esac
