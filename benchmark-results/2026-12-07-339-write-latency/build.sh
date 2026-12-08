#!/usr/bin/env bash
# #339 write latency: builds both arms LOCALLY into dist/ (not committed).
#   dist/main/lib    — this commit's runtime classpath (write log on, as main ships it)
#   dist/logoff/lib  — the same, from a detached worktree of this commit with logoff.patch applied
#   dist/harness.jar — WriteLatencyBench compiled with JMH's annotation processor (one jar, both arms)
# Refuses a dirty tree, so the commit recorded is the code built.
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
DIST="$HERE/dist"
if [[ -n "$(git -C "$ROOT" status --porcelain)" ]]; then
  echo "refusing: the tree is dirty" >&2; git -C "$ROOT" status --short >&2; exit 2
fi
COMMIT="$(git -C "$ROOT" rev-parse HEAD)"
rm -rf "$DIST"; mkdir -p "$DIST"
OFF="$(mktemp -d)/memory-339-logoff"
git -C "$ROOT" worktree add --detach "$OFF" "$COMMIT" >/dev/null
trap 'git -C "$ROOT" worktree remove --force "$OFF"' EXIT
git -C "$OFF" apply "$HERE/logoff.patch"
[[ "$(grep -c 'bench339: write log forced off' "$OFF/memory-store-vectors/src/main/java/com/integrallis/memory/store/vectors/VectorCollectionIndex.java")" == 3 ]] \
  || { echo "logoff.patch did not apply at all three sites" >&2; exit 1; }

for arm in main logoff; do
  src="$ROOT"; [[ "$arm" == logoff ]] && src="$OFF"
  "$src/gradlew" -p "$src" --max-workers=2 -q -PreleasedArtifactsOnly=true \
    -I "$HERE/benchlibs.init.gradle" "-Pbench339.out=$DIST/$arm/lib" bench339Libs
done

LIB="$DIST/main/lib"
CP="$(ls "$LIB"/*.jar | tr '\n' ':')"
mkdir -p "$DIST/classes"
javac --release 25 -proc:full -cp "$CP" -processorpath "$CP" -d "$DIST/classes" \
  "$HERE/harness/bench339/WriteLatencyBench.java"
jar --create --file "$DIST/harness.jar" -C "$DIST/classes" .
rm -rf "$DIST/classes"
echo "$COMMIT" > "$DIST/commit"
(cd "$DIST" && shasum -a 256 harness.jar main/lib/*.jar logoff/lib/*.jar > jars.sha256)
# The arms must differ in exactly one jar: memory-store-vectors.
diff <(cd "$DIST/main/lib" && shasum -a 256 *.jar) <(cd "$DIST/logoff/lib" && shasum -a 256 *.jar) \
  | grep -E '^[<>]' | grep -v 'memory-store-vectors' && { echo "arms differ beyond memory-store-vectors" >&2; exit 1; }
echo "built $COMMIT into $DIST"
