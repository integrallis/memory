#!/bin/bash
# The object-store floor's mutation check (#455 reviews): reintroduces, one at a time, each defect
# the reviews found, runs FloorFaultSimulationTest's CI seeds, and reports whether at least one seed
# fails with the invariant that mutation breaks (it must; alternatives separated by |): a compile error, a dead run or an unrelated
# failure reports BROKEN / NOT CAUGHT. Each mutated file is restored from a copy taken before.
#
#   tools/floor-mutations/mutate.sh            # every mutation
#   tools/floor-mutations/mutate.sh F2         # one
#
# E1  a late-applied commit attempt of this directory's previous process fences the writer
# E3  compactions write no incarnation record (a compacted log can pass for a lost tail)
# F1  a later local incarnation is shipped whole although another writer has committed since
# F2  any attempt with this directory's writer id counts as this process's own (no session)
set -u
cd "$(dirname "$0")/../.."
FLOOR=memory-store-vectors/src/main/java/com/integrallis/memory/store/vectors/ObjectStoreFloor.java
STORE=memory-store-embedded/src/main/java/com/integrallis/memory/store/embedded/FileDocumentStore.java
RESULTS=memory-store-vectors/build/test-results/test/TEST-com.integrallis.memory.store.vectors.FloorFaultSimulationTest.xml

mutate() { # name expected-message file old new
  local name=$1 expected=$2 file=$3
  cp "$file" "build/mutation-backup"
  python3 - "$file" "$4" "$5" <<'PY' || { echo "$name: BROKEN (anchor not found)"; return 9; }
import sys
p, old, new = sys.argv[1:4]
s = open(p).read()
assert s.count(old) == 1, "anchor count %d" % s.count(old)
open(p, "w").write(s.replace(old, new))
PY
  rm -f "$RESULTS"
  ./gradlew --no-daemon -q :memory-store-vectors:test --tests '*FloorFaultSimulationTest*' \
    > "build/mutation-$name.log" 2>&1
  local exit=$?
  cp "build/mutation-backup" "$file"
  if [ ! -f "$RESULTS" ]; then
    echo "$name: BROKEN (no test results: the mutant did not compile or the run died; gradle exit $exit)"
    return
  fi
  cp "$RESULTS" "build/mutation-$name.xml"
  # Caught only when a seed fails with the invariant this mutation breaks.
  python3 - "$RESULTS" "$name" "$expected" "$exit" <<'PY'
import sys, xml.etree.ElementTree as ET
results, name, expected, exit_code = sys.argv[1:5]
root = ET.parse(results).getroot()
matching, other = [], []
for case in root.iter("testcase"):
    failure = case.find("failure")
    if failure is None:
        failure = case.find("error")
    if failure is None or not case.get("name", "").startswith("seed"):
        continue
    text = failure.text or ""
    hit = any(alternative in text for alternative in expected.split("|"))
    (matching if hit else other).append(case.get("name"))
if matching:
    print(f"{name}: caught ({len(matching)} seed(s) fail with '{expected}'; {len(other)} other failure(s))")
elif other:
    print(f"{name}: NOT CAUGHT / BROKEN ({len(other)} seed(s) fail, none with '{expected}')")
else:
    print(f"{name}: NOT CAUGHT (every seed passed; gradle exit {exit_code})")
PY
}

mkdir -p build
want=${1:-all}
[ "$want" = all ] || [ "$want" = E1 ] && mutate E1 "fenced itself" "$FLOOR" \
  '            || inheritedAttempts.contains(found.writer()))) {' \
  '            || false)) {'
[ "$want" = all ] || [ "$want" = E3 ] && mutate E3 "readable on disk" "$STORE" \
  '        out.write(
            record(INCARNATION, "", nextIncarnation + " " + java.util.UUID.randomUUID(), null));' \
  ''
[ "$want" = all ] || [ "$want" = F1 ] && mutate F1 "(old directory back)" "$FLOOR" \
  '        if (!ours) {
          throw stale(current, marker, chain.name, "an unshipped compaction");
        }' \
  ''
[ "$want" = all ] || [ "$want" = F2 ] && mutate F2 "sharing the writer id committed|with its id had committed" "$FLOOR" \
  '        || !(found.writer().startsWith(writer + "." + session + ".")' \
  '        || !(found.writer().startsWith(writer + ".")'
