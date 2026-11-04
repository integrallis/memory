# The memory-server image (#86): the Spring Boot jar on a pinned Temurin 25 JRE, local models only
# by default. Built by memory-server/docker/build-image.sh, which builds the jar against released
# artifacts only and passes it in as the whole build context; see docs/container-image.md.
#
# Base: Eclipse Temurin 25.0.5+8 JRE on Ubuntu 24.04, pinned by the multi-arch index digest read
# from Docker Hub on 2026-11-03 (linux/amd64 and linux/arm64). The tag alone moves on every rebuild
# upstream; the digest does not.
ARG BASE_IMAGE=eclipse-temurin:25.0.5_8-jre-noble@sha256:a98128a57de944a72bd31fbc79b898edd5a5864d3652071d5bbd2160ab7d7dce

# Stage 1: split the fat jar into Boot's layers with the jar's own extractor, so the dependency
# layer (which changes rarely) is cached apart from the application layer (which changes per commit).
FROM ${BASE_IMAGE} AS extract
WORKDIR /build
COPY memory-server.jar memory-server.jar
RUN java -Djarmode=tools -jar memory-server.jar extract --layers --destination extracted

# Stage 2: the runtime.
FROM ${BASE_IMAGE}

# Non-root. The model cache and the optional data directory are the only writable paths.
RUN groupadd --system --gid 10001 memory \
 && useradd --system --uid 10001 --gid memory --home-dir /home/memory --create-home \
      --shell /usr/sbin/nologin memory \
 && mkdir -p /var/cache/modeljars /var/lib/memory \
 && chown memory:memory /var/cache/modeljars /var/lib/memory

WORKDIR /app
COPY --from=extract /build/extracted/dependencies/ ./
COPY --from=extract /build/extracted/spring-boot-loader/ ./
COPY --from=extract /build/extracted/snapshot-dependencies/ ./
COPY --from=extract /build/extracted/application/ ./

# Model weights are not in the image. ModelJars resolves them on first use into MODELJARS_CACHE
# (read by org.modeljars.ModelJarCache.defaultDirectory), verified by size and SHA-256 against the
# marker on the classpath. Mount a volume here so a restart does not download them again.
ENV MODELJARS_CACHE=/var/cache/modeljars
VOLUME ["/var/cache/modeljars"]

# The local-only profile, stated rather than inherited. These restate the application.yml
# defaults so that `docker inspect` shows them: the in-process embeddinggemma-300m embedder, and
# the other model-backed stages off. Each defaults to a local ModelJars model when switched on
# (#201); no API key is read unless a stage's model is named with a hosted prefix (openai:<id>).
ENV MEMORY_EMBEDDER=gemma \
    MEMORY_FACTS=false \
    MEMORY_RERANK=false \
    MEMORY_SUMMARIZER=false

# Every interface, inside the container (#187). The server binds 127.0.0.1 by default, and a
# loopback bind inside a container cannot be reached through a published port. The API token is
# still required on every request but the health probes: without a data directory the server
# generates it at /home/memory/.memory/token, with MEMORY_DATA_DIR at <data-dir>/token, or takes
# MEMORY_TOKEN. docs/container-image.md says how to read it.
ENV MEMORY_BIND=0.0.0.0

# Heap as a share of the container's memory limit; override JAVA_OPTS to change it.
ENV JAVA_OPTS="-XX:MaxRAMPercentage=75"

USER 10001:10001
EXPOSE 8080

# The two flags the server needs, on every launch: the Panama Vector API module the embedder's
# kernels use, and native access for the Rust kernels loaded through FFM. Nothing here pins the JIT
# at C1, which is what Boot's optimized launch does in bootRun and why memory-server/build.gradle.kts
# turns it off there: C1 never intrinsifies the Vector API.
ENTRYPOINT ["/bin/sh", "-c", "exec java --add-modules=jdk.incubator.vector --enable-native-access=ALL-UNNAMED $JAVA_OPTS -jar /app/memory-server.jar \"$@\"", "memory-server"]
