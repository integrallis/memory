#!/usr/bin/env bash
# Builds the memory-server image (#86). Local and CI run this same script.
#
# The jar is built against released artifacts only (-PreleasedArtifactsOnly=true), so a same-version
# build in ~/.m2 cannot end up in an image that claims a Central coordinate. It is built on the
# host, not inside Docker, because the build commit it records (META-INF/memory-server-build.properties,
# reported as buildCommit by /api/v1/config) is read with git, and the image build context holds
# only the jar.
#
# Usage: memory-server/docker/build-image.sh [tag]     (default tag: memory-server:local)
# Builds for the host's platform only. Nothing is pushed.
set -euo pipefail

tag="${1:-memory-server:local}"
root="$(cd "$(dirname "$0")/../.." && pwd)"
context="$root/memory-server/build/docker-context"

cd "$root"
./gradlew :memory-server:bootJar -PreleasedArtifactsOnly=true --max-workers=2 --console=plain

jars=()
for jar in memory-server/build/libs/memory-server-*.jar; do
  case "$jar" in *-plain.jar) ;; *) jars+=("$jar") ;; esac
done
if [ "${#jars[@]}" -ne 1 ] || [ ! -f "${jars[0]}" ]; then
  echo "expected exactly one boot jar in memory-server/build/libs, found: ${jars[*]}" >&2
  exit 1
fi

rm -rf "$context"
mkdir -p "$context"
cp "${jars[0]}" "$context/memory-server.jar"
commit="$(unzip -p "$context/memory-server.jar" META-INF/memory-server-build.properties | sed -n 's/^commit=//p')"
echo "jar: ${jars[0]} commit=$commit"

docker build \
  --file memory-server/docker/Dockerfile \
  --label "org.opencontainers.image.revision=$commit" \
  --label "org.opencontainers.image.source=https://github.com/integrallis/memory" \
  --label "org.opencontainers.image.licenses=Apache-2.0" \
  --tag "$tag" \
  "$context"

docker image inspect "$tag" --format 'image: {{.Id}} size={{.Size}} bytes'
