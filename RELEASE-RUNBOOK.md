# Release runbook: memory

The operational mechanics of publishing the memory library to Maven Central. This is the memory
repository's section; the family ordering rule (Vectors → Models → ModelJars → memory) lives in the
top-level `RELEASE-RUNBOOK.md`.

## Publishing order

**Vectors → Models → ModelJars → memory, bottom-up, always.**

Never publish `memory` while `vectors`, `models`, or `modeljars` has unreleased changes that
`memory` needs. The dependency direction is `vectors ← models ← modeljars ← memory`, and each
repository pins the one below by version in `gradle.properties` (`vectorsVersion`, `modelsVersion`).

## How memory publishes

memory follows the **vectors pattern**: a tag push triggers the release workflow, there is no
dry-run gate, and the tag *is* the release of the Maven artefacts. The CLI's native images are
built by `native-image.yml` on the same tag and attached to a draft GitHub Release (step 5).

### 1. Pin the family dependency versions

In `gradle.properties`, verify that `vectorsVersion` and `modelsVersion` point to the releases
that were verified on `main` against the currently-green build:

```
grep -E '^vectorsVersion *=' gradle.properties
grep -E '^modelsVersion *='  gradle.properties
```

Mismatch here is the 2026-10-26 failure mode: publishing a repository that pins a version from
before a family fix. Do not change these at release time; they must already be the released
versions on the branch being tagged.

### 2. Tag

```bash
VERSION=$(grep -E '^version *=' gradle.properties | cut -d= -f2 | tr -d ' ')
git tag -a "v${VERSION}" -m "Release memory ${VERSION}"
git push origin "v${VERSION}"
```

The tag must match `version` in `gradle.properties` exactly. The release workflow validates this
and fails if they differ, so a mismatched tag is a build failure, not a mis-release.

### 3. The workflow publishes

`.github/workflows/release.yml` triggers on `push: tags: v*.*.*`. It:

1. runs `build` and `check` on every published module
2. runs `publish` with the Sonatype repository configured
3. polls `central.sonatype.com/api/v1/publisher/status` until `PUBLISHED`
4. verifies that the POM resolves on Maven Central repo1

The GPG signing key is stored as `SIGNING_KEY` and `SIGNING_PASSWORD` repository secrets. The
Sonatype credentials are `SONATYPE_USERNAME` and `SONATYPE_PASSWORD`.

### 4. Verify on Central, not by workflow status

A green workflow means "uploaded", not "released". Verify before announcing:

```bash
VERSION=0.1.0  # as tagged
curl -s "https://repo1.maven.org/maven2/com/integrallis/memory-api/${VERSION}/memory-api-${VERSION}.pom" | head -3
```

If the POM resolves, the artefacts are live. The workflow performs this check automatically, but
a human should confirm it independently the first time a new machine runs the release.

### 5. GitHub Release

The tag push also runs `native-image.yml`. Once every platform cell passes, its `release-assets` job
creates a **draft** GitHub Release with `--generate-notes` (or attaches to the release if it already
exists) and uploads `memory-v${VERSION}-<os>-<arch>` for linux-x86_64, linux-aarch64,
darwin-aarch64 and windows-x86_64 (`.exe`), the JVM build `memory-v${VERSION}-jvm.tar.gz` that
`install.sh` falls back to where Java 25 is installed, and `checksums.txt`. There is no Intel macOS
image: no GraalVM 25 release builds darwin-x86_64. A draft is not served by
`install.sh`, so nothing is installable yet. After Central is verified (step 4), check the five
assets and the checksums, then publish it:

```bash
gh release view "v${VERSION}" --json isDraft,assets --jq '{isDraft, assets: [.assets[].name]}'
gh release edit "v${VERSION}" --draft=false
```

If a platform cell failed, no draft exists. Fix it and re-run the workflow for the tag; do not
publish a release without the CLI assets.

## Server container image (#86)

The `memory-server` module is also published as an OCI image beside the library release.

### Build locally

```bash
./gradlew :memory-server:bootJar
docker build -t memory-server:latest --build-arg VERSION=0.0.1-SNAPSHOT .
```

### Run with compose

```bash
docker compose up
```

The compose file binds port `8080` and mounts a volume for the data directory.

### Environment variables (documented from MemoryServerConfig)

| Variable | Property | Default | Meaning |
|----------|----------|---------|---------|
| `MEMORY_BIND` | `memory.server.bind` | `0.0.0.0` (in container) | Listen address |
| `MEMORY_TOKEN` | `memory.server.token` | auto-generated | API bearer token |
| `MEMORY_SERVER_DATA_DIR` | `memory.server.data-dir` | `/var/lib/memory/data` | Persistent storage |
| `MEMORY_SERVER_EMBEDDER` | `memory.server.embedder` | `gemma` | Embedder tier (`gemma`, `minilm`) |
| `MEMORY_SERVER_FACTS_ENABLED` | `memory.server.facts.enabled` | `false` | Fact extraction |
| `MEMORY_SERVER_RERANK_ENABLED` | `memory.server.rerank.enabled` | `false` | Reranker stage |
| `MEMORY_SERVER_SUMMARIZER_ENABLED` | `memory.server.summarizer.enabled` | `false` | Summarizer stage |
| `MEMORY_SERVER_ERASURE_ENABLED` | `memory.server.erasure.enabled` | `false` | Erasure endpoint |
| `MEMORY_SERVER_ERASURE_SHARED_SECRET` | `memory.server.erasure.shared-secret` | *(none)* | Erasure credential |

### Publish with a release

The `container.yml` workflow triggers on release tags (`v*`). It builds the image,
tags it with the version and `latest`, and pushes to `ghcr.io/integrallis/memory-server`.

### Readiness probe

```
GET /actuator/health/readiness
```

Returns `200` when the Spring context is up. This is the probe path for orchestrators;
`/api/v1/config` requires authentication and is not suitable as a readiness probe.

### Image properties

- **Base**: `eclipse-temurin:21-jre` (pinned)
- **User**: `memory` (uid 1000), non-root
- **JVM**: `-XX:+UseContainerSupport -XX:MaxRAMPercentage=75.0`
- **Size**: ~190 MB uncompressed (JRE + 52 MB boot jar + model weights cache)
- **Cold start**: model weights download on first use; pre-pull with `memory up` inside the container

### Failure modes

- **Model weights download on first start** → first cold start can take 30–120 s depending on
  bandwidth. The health probe `start_period` is 60 s with retries.
- **Native libraries on non-x86_64** → the ModelJars runtime includes JNI libraries for x86_64
  Linux only. ARM builds need a separate image or emulation.

## Published modules

The `publishedModuleNames` set in `build.gradle.kts` is the single source of truth for what ships:

```
memory-api
memory-core
memory-facade
memory-inference
memory-langchain4j
memory-mcp
memory-security
memory-spring-ai
memory-spring-ai-session
memory-store-embedded
memory-store-vectors
```

The server and bench modules are intentionally excluded — they are runnable applications, not
libraries.

## Failure modes we have already met

- **POM leaks a framework groupId** → `verifyPomFrameworkGroups` catches this under `check`.
  Framework deps must be `compileOnly`.
- **Javadoc errors break the jar** → `spotlessCheck` and `javadoc` are part of `check`.
- **Signing key not configured** → `sign` is conditional; publish tasks work when secrets are
  present and skip signing silently when absent (development builds remain unsigned).
- **Snapshot vs release URL confusion** → the Sonatype URL is selected automatically by the
  `version` string ending: `SNAPSHOT` → snapshots repo, anything else → staging repo.
