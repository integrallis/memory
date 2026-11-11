#!/usr/bin/env bash
# #317 asynchronous erasure cost: staged runner. Protocol: README.md in this directory.
#
# Each stage refuses to run until the artifact of the stage before it exists.
#
#   ./run.sh prepare                 # local: build baseline and candidate into $BUNDLE, write MANIFEST
#   ./run.sh machine                 # box (or laptop for smoke): machine spec -> $RESULTS/machine.txt
#   ./run.sh fixtures <tier>         # build every fixture of the tier -> $WORK/fixtures/<cell>/
#   ./run.sh runs <tier>             # every cell x arm of the tier -> $RESULTS/<cell>/<arm>/run.json
#   ./run.sh summarize <tier>        # -> $RESULTS/summary-<tier>.{json,md}
#
# Arms: `baseline` is the frozen pre-erasure main commit (or an explicit BASELINE_COMMIT);
# `candidate` is this checkout's HEAD, which is the async-purge branch plus the bench commits once
# this branch is rebased onto it.
#
# Purge tiers (cells <records>x<records-per-segment>, with the pending-segment counts per pulse):
#   purge-smoke  1000x10     P 1:2,10:2            laptop harness check only; no timing claim
#   purge-small  10000x10    P 1:5,10:5,100:2
#   purge-mid    100000x100  P 1:5,10:5,100:2      the decision cell; refuses until summary-purge-small
#   purge-batch  100000x10   P 1000:1              refuses until summary-purge-small AND ALLOW_BATCH=1
#   purge-large  1000000x100 P 1:2,10:2            refuses until summary-purge-mid exists
#   (P:reps = pending segments per pulse : pulses; the baseline arm runs 1:5, 1:2 in smoke)
#
# #328 tiers (protocol: ../2026-11-09-per-segment-keys-overhead/README.md), run as purge pulses with
# a third arm `keys` (needs KEYS_COMMIT; its own pass, if any, is KEYS_PURGE_CALL):
#   keys-small  10000x100             P 1:5,10:5,100:2
#   keys-mid    100000x10 100000x100  P 1:5,10:5,100:2   refuses until summary-keys-small exists
#   keys-large  1000000x100           P 1:2,10:2         refuses until summary-keys-mid exists
#
# Environment:
#   BUNDLE   where `prepare` puts the builds       (default: $WORK/bundle)
#   WORK     fixtures and scratch copies, never in the repo (default: /root/erasure-work)
#   RESULTS  raw artifacts                          (default: <this dir>/raw/<RESULTS_LABEL>)
#   RESULTS_LABEL                                   (default: box)
#   CONTENT  LongMemEval-S json (sha256 d6f21ea9...a3c442)
#   HEAP     JVM -Xmx, the same for every arm      (default: 24g)
#   SEED     segment order, pulse order, arm order  (default: 1)
#   BASELINE_COMMIT  default: frozen pre-erasure main 7425ebfe1acf3f6ec9454e822410dc5a6626720a
#   PURGE_CALL       the candidate's purge entry point, Class#method on the Memory facade
#                    (required for the candidate in every purge tier but purge-smoke)
#   KEYS_COMMIT      the #328 prototype; when set, `prepare` also builds the `keys` arm
#   KEYS_PURGE_CALL  the prototype's background pass, if it has one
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
BASELINE_COMMIT="${BASELINE_COMMIT:-7425ebfe1acf3f6ec9454e822410dc5a6626720a}"
PURGE_CALL="${PURGE_CALL:-}"
KEYS_PURGE_CALL="${KEYS_PURGE_CALL:-}"
KEYS_COMMIT="${KEYS_COMMIT:-}"

arms_for() {
  case "$1" in
    keys-*) echo "baseline candidate keys" ;;
    *) echo "baseline candidate" ;;
  esac
}

die() { echo "REFUSED: $*" >&2; exit 2; }

cells() {
  case "$1" in
    purge-smoke) echo "1000x10" ;;
    purge-small) echo "10000x10" ;;
    purge-mid) echo "100000x100" ;;
    purge-batch) echo "100000x10" ;;
    purge-large) echo "1000000x100" ;;
    keys-small) echo "10000x100" ;;
    keys-mid) echo "100000x10 100000x100" ;;
    keys-large) echo "1000000x100" ;;
    *) die "unknown tier '$1' (purge-smoke|purge-small|purge-mid|purge-large|keys-small|keys-mid|keys-large)" ;;
  esac
}

# Pending segments per pulse, as P:reps, by tier and arm. The baseline has no purge, so batching
# changes nothing it measures (erase call, disk, residue): it runs single pulses only.
# A cell needs sum(P x reps) erasable segments (90% of its segments).
pending_for() {
  local tier=$1 arm=$2
  if [ "$arm" = baseline ]; then
    case "$tier" in purge-smoke) echo "1:2" ;; *) echo "1:5" ;; esac
    return
  fi
  case "$tier" in
    purge-smoke) echo "1:2,10:2" ;;
    purge-small) echo "1:5,10:5,100:2" ;;
    purge-mid) echo "1:5,10:5,100:2" ;;
    purge-batch) echo "1000:1" ;;
    purge-large|keys-large) echo "1:2,10:2" ;;
    keys-small|keys-mid) echo "1:5,10:5,100:2" ;;
  esac
}

# The stage gate between tiers: a larger tier needs the smaller tier's summary on disk.
require_tier_prerequisite() {
  case "$1" in
    purge-mid) [ -s "$RESULTS/summary-purge-small.json" ] || die "purge-mid needs $RESULTS/summary-purge-small.json" ;;
    purge-batch)
      [ -s "$RESULTS/summary-purge-small.json" ] || die "purge-batch needs $RESULTS/summary-purge-small.json"
      [ "${ALLOW_BATCH:-0}" = 1 ] || die "purge-batch needs ALLOW_BATCH=1, set only after purge-small shows a hide does not commit a whole vector generation (README, Grid)" ;;
    purge-large) [ -s "$RESULTS/summary-purge-mid.json" ] || die "purge-large needs $RESULTS/summary-purge-mid.json (re-project hours from it first)" ;;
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
  # Local. The candidate arm is this checkout; the baseline arm is BASELINE_COMMIT with only this
  # runner and the bench build file copied in. Both are built from clean trees.
  [ -z "$(cd "$repo" && git status --porcelain -- memory-bench memory-core memory-api memory-facade memory-store-embedded memory-store-vectors)" ] \
    || die "uncommitted changes under the measured modules; commit them so the bundle names a commit"
  local runner="memory-bench/src/main/java/com/integrallis/memory/bench/ErasureCost.java"
  local purger="memory-bench/src/main/java/com/integrallis/memory/bench/PurgeCost.java"
  local buildfile="memory-bench/build.gradle.kts"
  # The bench build file may differ from the baseline's only by the facade dependency line.
  local drift
  drift=$(cd "$repo" && git diff "$BASELINE_COMMIT" HEAD -- "$buildfile" | grep '^[+-][^+-]' | grep -v 'memory-facade\|ErasureCost\|PurgeCost' || true)
  [ -z "$drift" ] || die "bench build file drifted from $BASELINE_COMMIT beyond the facade line: $drift"
  mkdir -p "$BUNDLE"
  local base_tree="$BUNDLE/.baseline-tree"
  rm -rf "$BUNDLE/baseline" "$BUNDLE/candidate"
  (cd "$repo" && git worktree remove --force "$base_tree" 2>/dev/null || true)
  (cd "$repo" && git worktree add --detach "$base_tree" "$BASELINE_COMMIT")
  cp "$repo/$runner" "$base_tree/$runner"
  cp "$repo/$purger" "$base_tree/$purger"
  cp "$repo/$buildfile" "$base_tree/$buildfile"
  (cd "$base_tree" && ./gradlew :memory-bench:installDist -q --console=plain)
  (cd "$repo" && ./gradlew :memory-bench:installDist -q --console=plain)
  cp -R "$base_tree/memory-bench/build/install/memory-bench" "$BUNDLE/baseline"
  cp -R "$repo/memory-bench/build/install/memory-bench" "$BUNDLE/candidate"
  local built="baseline candidate"
  if [ -n "$KEYS_COMMIT" ]; then
    local keys_tree="$BUNDLE/.keys-tree"
    rm -rf "$BUNDLE/keys"
    (cd "$repo" && git worktree remove --force "$keys_tree" 2>/dev/null || true)
    (cd "$repo" && git worktree add --detach "$keys_tree" "$KEYS_COMMIT")
    cp "$repo/$runner" "$keys_tree/$runner"
    cp "$repo/$purger" "$keys_tree/$purger"
    cp "$repo/$buildfile" "$keys_tree/$buildfile"
    (cd "$keys_tree" && ./gradlew :memory-bench:installDist -q --console=plain)
    cp -R "$keys_tree/memory-bench/build/install/memory-bench" "$BUNDLE/keys"
    echo "keys_commit=$(cd "$keys_tree" && git rev-parse HEAD)" > "$BUNDLE/.keys-commit"
    (cd "$repo" && git worktree remove --force "$keys_tree")
    built="$built keys"
  fi
  {
    echo "prepared=$(date -u +%FT%TZ)"
    echo "candidate_commit=$(cd "$repo" && git rev-parse HEAD)"
    echo "baseline_commit=$(cd "$base_tree" && git rev-parse HEAD)"
    echo "runner_sha256=$(shasum -a 256 "$repo/$runner" | cut -d' ' -f1)"
    echo "purger_sha256=$(shasum -a 256 "$repo/$purger" | cut -d' ' -f1)"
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
  b=$(grep '^candidate.memory-core=' "$BUNDLE/MANIFEST" | sed 's/.*sha256=//')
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
  if [ "$tier" = purge-large ] || [ "$tier" = keys-large ]; then erasures=5; whz=0; shz=2; rhz=0; quiet=3; fi
  case "$tier" in
    purge-smoke) ;;
    purge-*|keys-*) [ -n "$PURGE_CALL" ] || die "$tier needs PURGE_CALL, the candidate's purge entry point" ;;
  esac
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
      case "$tier" in
        purge-*|keys-*)
          local purge_args=()
          if [ "$arm" = candidate ] && [ -n "$PURGE_CALL" ]; then purge_args=(--purge-call "$PURGE_CALL"); fi
          if [ "$arm" = keys ] && [ -n "$KEYS_PURGE_CALL" ]; then purge_args=(--purge-call "$KEYS_PURGE_CALL"); fi
          java_for "$arm" purge "$copy" --out "$out" --content "$CONTENT" \
            --pending "$(pending_for "$tier" "$arm")" --reps 1 \
            --writer-hz "$whz" --session-hz "$shz" --reader-hz "$rhz" --gap-s 1 \
            --probe-delay-ms 50 --probe-period-ms 200 --quiet-probes "$quiet" --seed "$SEED" \
            --erase-probes-per-pulse 5 \
            --min-free-gb 20 "${purge_args[@]+"${purge_args[@]}"}" 2>&1 | tee "$out.log"
          ;;
        *)
          java_for "$arm" run "$copy" --out "$out" --content "$CONTENT" --erasures "$erasures" \
            --writer-hz "$whz" --session-hz "$shz" --reader-hz "$rhz" --quiet-s 10 --gap-s 1 \
            --probe-delay-ms 50 --quiet-probes "$quiet" --seed "$SEED" --min-free-gb 20 \
            2>&1 | tee "$out.log"
          ;;
      esac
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
  case "$tier" in
    purge-*|keys-*) ARMS="$tier_arms" python3 "$here/summarize_purge.py" "$RESULTS" "$tier" $(cells "$tier") ;;
    *) ARMS="$tier_arms" python3 "$here/summarize.py" "$RESULTS" "$tier" $(cells "$tier") ;;
  esac
}

case "${1:-}" in
  prepare) stage_prepare ;;
  machine) stage_machine ;;
  fixtures) stage_fixtures "${2:?tier}" ;;
  runs) stage_runs "${2:?tier}" ;;
  summarize) stage_summarize "${2:?tier}" ;;
  *) die "usage: $0 prepare|machine|fixtures <tier>|runs <tier>|summarize <tier>" ;;
esac
