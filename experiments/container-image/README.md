# Server container image (#86)

**Frozen:** 2026-11-16
**Issue:** #86

## Hypothesis

A containerized memory server starts and serves recall within 60 seconds on a standard
4-CPU/8-GB cloud instance, with zero hosted calls (in-JVM embedder, facts off) as the default
configuration.

## Decision rule

- Image builds and health probe passes on CI: ship.
- Cold start > 120 s on target instance: investigate model pre-download or slimmer base.
- Image size > 300 MB uncompressed: investigate layer optimization or JRE trimming.

## Kill criteria

- Health probe never passes on CI.
- `/api/v1/config` does not report `embedder=gemma` and `facts=false` on first start.
- Build requires non-public credentials.

## Arms

| Arm | Base | Pre-download models | Notes |
|-----|------|---------------------|-------|
| 0 | `eclipse-temurin:21-jre` | no | Baseline: download on first use |
| 1 | `eclipse-temurin:21-jre` | yes (gemma weights) | Faster cold start, larger image |

## Metrics

- Image size (uncompressed)
- Cold-start time: container start to `200` from `/actuator/health/readiness`
- First-recall latency after ready
- Memory footprint at steady state

## Configuration

- Dockerfile: multi-stage, non-root user, pinned base
- docker-compose.yml: server + data volume
- CI: `container.yml` workflow builds on tag push, publishes to `ghcr.io`

## Reproduce

```bash
./gradlew :memory-server:bootJar
docker build -t memory-server:latest --build-arg VERSION=0.0.1-SNAPSHOT .
docker run -d -p 8080:8080 -e MEMORY_TOKEN=test memory-server:latest
# Wait for health probe, then:
curl -sf -H "Authorization: Bearer test" http://localhost:8080/api/v1/config
```

## Notes

- Model weights download on first use. The `start_period` in HEALTHCHECK is 60 s.
- Native libraries (JNI) are x86_64 Linux only; ARM needs emulation or separate build.
- The image is published to GitHub Container Registry alongside the Maven Central release.
