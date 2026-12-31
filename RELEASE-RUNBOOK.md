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

Gradle stages the allowlisted publications under `build/staging-deploy`; it never uploads them.
JReleaser signs and deploys that staging repository to the Central Publisher Portal. The old
OSSRH staging endpoints are no longer used; see [Sonatype's migration guide](https://central.sonatype.org/publish/publish-maven/).

Run the release workflow with `dry_run=true` and an explicit non-snapshot candidate `version`
before tagging. A dry run validates signing and the bundle without uploading. Live publication
requires a tag matching `gradle.properties`; manual dispatch on a branch cannot publish.
The CLI's native images are built by `native-image.yml` on the tag and attached to a draft
GitHub Release (step 5). Keep #49 open until Central artifacts, the released-coordinate demo and
the release changelog have all been qualified.

### 1. Pin the family dependency versions

In `gradle.properties`, verify that `vectorsVersion`, `modelsVersion` and `modeljarsVersion` point to the releases
that were verified on `main` against the currently-green build:

```
grep -E '^vectorsVersion *=' gradle.properties
grep -E '^modelsVersion *='  gradle.properties
grep -E '^modeljarsVersion *=' gradle.properties
```

Mismatch here is the 2026-10-26 failure mode: publishing a repository that pins a version from
before a family fix. Do not change these at release time; they must already be the released
versions on the branch being tagged.

### 2. Qualify the candidate, then tag

Configure the same release secret names used by the family repositories:
`MAVENCENTRAL_USERNAME`, `MAVENCENTRAL_PASSWORD`, `GPG_PUBLIC_KEY`, `GPG_SECRET_KEY` and
`GPG_PASSPHRASE`. Use a Central Portal user token, not the retired OSSRH credentials. The
workflow checks that all required secrets are present before building or deploying. Never print
their values or copy them into the repository.

For a local unsigned staging check, no credentials are needed:

```bash
./gradlew cleanReleaseStaging
./gradlew publish writeReleaseManifest -Pversion=0.0.0-validation -PreleasedArtifactsOnly=true
python3 tools/release/verify_publication.py
```

This verifies every allowlisted module's POM, main JAR, sources, javadoc, Gradle metadata and
additional JARs (including test fixtures), their declared coordinates, metadata file references
and the absence of stale staged versions. It does not establish a signed bundle or
publication. CI runs this staging check as well as the release helper regression tests.

Dispatch a signed dry run on the candidate branch, using the intended release version:

```bash
gh workflow run release.yml --ref <candidate-branch> -f dry_run=true -f version=<release-version>
```

The build checks the committed version, including README coordinates. The dry-run version
override applies to staging only. A real release requires the committed version to match its tag.

After its checks pass, merge the reviewed candidate and verify main's checks. Set the final
non-snapshot version and changelog through the reviewed release PR before creating its tag. That
PR assembles the changelog fragments into the version's section of `CHANGELOG.md` and deletes
them:

```bash
python3 tools/changelog/changelog.py assemble --version <release-version> --date <YYYY-MM-DD>
```

Label the release PR `changelog-release`. The `changelog` workflow fails any other PR that changes
`CHANGELOG.md`, and fails the release PR too if it edits a published version section or leaves a
fragment in `changelog.d/`, or if a merged fragment or the `## Unreleased` text is missing from
the new section. On a release tag, the Central publish (`release.yml`), the container push
(`container.yml`) and the GitHub release assets (`native-image.yml`) each refuse a version with no
`CHANGELOG.md` section, an empty one, or pending fragments. `.github/CODEOWNERS` assigns
`.github/`, `tools/` and `changelog.d/README.md` to the repository owner, so with code-owner
review required on `main`, a change to a workflow, a release or changelog gate, or the fragment
rules needs the owner's review. Then tag the merged release commit:

```bash
VERSION=$(grep -E '^version *=' gradle.properties | cut -d= -f2 | tr -d ' ')
git tag -a "v${VERSION}" -m "Release memory ${VERSION}"
git push origin "v${VERSION}"
```

The tag is `v` followed by the artifact version in `gradle.properties`. The release workflow
refuses snapshots, mismatches and live version overrides. Do not retag or reuse a published version.

### 3. The workflow publishes

`.github/workflows/release.yml` triggers on `push: tags: v*.*.*`. It:

1. waits for the same framework-compatibility matrix used by PR CI
2. validates the release ref, the version's changelog section and required secrets, then
   builds/checks with released dependencies only
3. clears the generated staging directory, stages every allowlisted publication and verifies it
4. asks JReleaser to sign and deploy one bundle through the Publisher Portal
5. requires the recorded deployment ID to reach `PUBLISHED`; `VALIDATED` alone is insufficient
6. checks every module's POM, JARs and Gradle metadata against the staged bytes and requires their
   armored signature files to be present on Central

The workflow retains the publication manifest, Central verification receipt and JReleaser
deployment artifacts. The signature-presence check is separate from cryptographic signature
verification; do not describe it as verifying the public key or a signature's validity.

### 4. Verify on Central, not by workflow status

A successful upload alone is not a release. Inspect the workflow's `central-verification.json`
and independently run fresh Maven/Gradle consumers using Central only before announcing. The
verifier can be rerun with the retained staging directory, manifest and JReleaser output:

```bash
python3 tools/release/verify_publication.py --central
```

Run the consumer gate from the release commit against its exact release manifest. Expected family
versions come from that commit's `gradle.properties`:

```bash
python3 tools/release/verify_consumers.py --central --output build/consumer-central --run-demo
```

It resolves each module separately through both Maven and Gradle with fresh caches, compares their
runtime graphs and the family pins, and runs the [released demo](demos/released/README.md).
CI and the release workflow also run this gate against staging before any upload. Retain the logs
and `results.json`; staging success is not Central success.

One resolvable POM cannot qualify the other modules. The released-coordinate demo and changelog
must name the actual family pins and all published modules; their acceptance remains tracked in #49.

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

The container workflow builds an OCI image independently of Central publication. #86 remains
open for the qualified release image, demo and measurements.

### Build locally

```bash
memory-server/docker/build-image.sh
memory-server/docker/smoke-test.sh
python3 memory-server/docker/compose-smoke.py
```

### Run with compose

```bash
docker compose up
```

Compose runs the already built `memory-server:local` image, binds `127.0.0.1:8080`, and mounts
separate volumes for persistent data and model weights. To use a published image, set
`MEMORY_IMAGE=ghcr.io/integrallis/memory/memory-server:<qualified-version>` before `docker compose up`.
The registry tag must be qualified on its target platform first.

### Environment variables (documented from MemoryServerConfig)

| Variable | Property | Default | Meaning |
|----------|----------|---------|---------|
| `MEMORY_BIND` | `memory.server.bind` | `0.0.0.0` (in container) | Listen address |
| `MEMORY_TOKEN` | `memory.server.token` | auto-generated | API bearer token |
| `MEMORY_DATA_DIR` | `memory.server.data-dir` | `/var/lib/memory` | Persistent storage |
| `MEMORY_EMBEDDER` | `memory.server.embedder` | `gemma` | Embedder tier (`gemma`, `minilm`) |
| `MEMORY_FACTS` | `memory.server.facts.enabled` | `false` | Fact extraction |
| `MEMORY_RERANK` | `memory.server.rerank.enabled` | `false` | Reranker stage |
| `MEMORY_SUMMARIZER` | `memory.server.summarizer.enabled` | `false` | Summarizer stage |
| `MEMORY_SERVER_ERASURE_ENABLED` | `memory.server.erasure.enabled` | `false` | Erasure endpoint |
| `MEMORY_SERVER_ERASURE_SHARED_SECRET` | `memory.server.erasure.shared-secret` | *(none)* | Erasure credential |

### Publish with a release

The `container.yml` workflow runs on main, PRs, release tags and manual dispatch. It pushes only
outside PRs, to `ghcr.io/integrallis/memory/memory-server`. Tags use the unprefixed artifact version;
`latest` is updated on main. The artifact version resolver refuses a tag/property mismatch before
the image build, so `v0.1.0` selects `memory-server-0.1.0.jar`, not a `v`-prefixed filename.

### Readiness probe

```
GET /actuator/health/readiness
```

Returns `200` when the readiness health checks pass. This is the probe path for orchestrators;
`/api/v1/config` requires authentication and is not suitable as a readiness probe.

### Image properties

- Local development, PR CI and registry publication use `memory-server/docker/build-image.sh`
  and its single Dockerfile: pinned Temurin base, UID `10001`, required Vector API/native-access
  flags, and model-cache volume. The obsolete root Dockerfile has been removed.
- The publishing workflow runs the same runtime smoke plus the Compose recreation test before
  registry access. It tags and pushes that exact local image without rebuilding it and retains
  its image ID, revision label and registry digests as an artifact.
- Model weights are downloaded on first use. Image size and cold-start measurements are still
  outstanding; no size or latency estimate here is release evidence.

### Failure modes

- A failed runtime smoke or Compose persistence check prevents registry login and push.
- Compose requires a built local image or an explicitly selected published image; it does not
  silently rebuild a different Dockerfile. Use `MEMORY_DATA_DIR`, not `MEMORY_SERVER_DATA_DIR`.
- Native support and startup must be checked on each target platform; a working library build
  or a cross-platform base manifest is not a container runtime qualification.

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
- **Signing credentials absent** → release preflight refuses; local staging stays unsigned.
- **Snapshot mistaken for a release** → release version validation refuses it. This workflow
  does not publish snapshots to a remote repository.
- **Stale staging output** → run `cleanReleaseStaging` before staging a candidate; the verifier
  refuses extra publication versions instead of accidentally including them in a bundle.
