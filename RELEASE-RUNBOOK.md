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
dry-run gate, and the tag *is* the release. This is deliberate: memory has no native-platform
matrix and no multi-jar bundle assembly step, so a single artefact per module is correct.

### 1. Pin the family dependency versions

In `gradle.properties`, verify that `vectorsVersion` and `modelsVersion` point to the releases
that were verified on `main` against the currently-green build:

```
grep '^vectorsVersion=' gradle.properties
grep '^modelsVersion='  gradle.properties
```

Mismatch here is the 2026-10-26 failure mode: publishing a repository that pins a version from
before a family fix. Do not change these at release time; they must already be the released
versions on the branch being tagged.

### 2. Tag

```bash
VERSION=$(grep '^version=' gradle.properties | cut -d= -f2 | tr -d ' ')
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

Create the GitHub Release from the tag with `--generate-notes` so the PRs merged since the last tag
are included automatically:

```bash
gh release create "v${VERSION}" --generate-notes
```

Unlike vectors and models, this step is manual for memory (no workflow creates it), matching the
modeljars pattern until a `github-release.yml` is added.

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
