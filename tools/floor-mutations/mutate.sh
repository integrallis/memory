#!/bin/bash
# The object-store floor's mutation check (#455 reviews): reintroduces, one at a time, each defect
# the reviews found, runs FloorFaultSimulationTest's CI seeds, and reports whether at least one seed
# fails (it must). Each mutated file is restored from a copy taken before the mutation.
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

mutate() { # name file old new
  cp "$2" "build/mutation-backup"
  python3 - "$2" "$3" "$4" <<'PY' || { echo "$1: anchor not found"; return 9; }
import sys
p, old, new = sys.argv[1:4]
s = open(p).read()
assert s.count(old) == 1, "anchor count %d" % s.count(old)
open(p, "w").write(s.replace(old, new))
PY
  ./gradlew --no-daemon -q :memory-store-vectors:test --tests '*FloorFaultSimulationTest*' \
    > "build/mutation-$1.log" 2>&1
  local exit=$?
  cp "build/mutation-backup" "$2"
  cp "$RESULTS" "build/mutation-$1.xml" 2>/dev/null
  local failures
  failures=$(python3 - "$RESULTS" <<'PY'
import sys, re, xml.etree.ElementTree as ET
root = ET.parse(sys.argv[1]).getroot()
causes = set()
for case in root.iter("testcase"):
    failure = case.find("failure")
    if failure is not None:
        found = re.findall(r"Caused by: [^\n]*?(\[[^\]]*\]|AssertionError: [^\n]*)", failure.text or "")
        if found:
            causes.add(found[-1][:120])
print(root.get("failures"), "of", root.get("tests"), "|", "; ".join(sorted(causes))[:600])
PY
)
  if [ "$exit" -ne 0 ]; then
    echo "$1: caught (gradle exit $exit; seeds failing: $failures)"
  else
    echo "$1: NOT CAUGHT (every seed passed)"
  fi
}

mkdir -p build
want=${1:-all}
[ "$want" = all ] || [ "$want" = E1 ] && mutate E1 "$FLOOR" \
  '            || inheritedAttempts.contains(found.writer()))) {' \
  '            || false)) {'
[ "$want" = all ] || [ "$want" = E3 ] && mutate E3 "$STORE" \
  '        out.write(
            record(INCARNATION, "", nextIncarnation + " " + java.util.UUID.randomUUID(), null));' \
  ''
[ "$want" = all ] || [ "$want" = F1 ] && mutate F1 "$FLOOR" \
  '        if (!ours) {
          throw stale(current, marker, chain.name, "an unshipped compaction");
        }' \
  ''
[ "$want" = all ] || [ "$want" = F2 ] && mutate F2 "$FLOOR" \
  '        || !(found.writer().startsWith(writer + "." + session + ".")' \
  '        || !(found.writer().startsWith(writer + ".")'
