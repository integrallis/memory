# Copyright 2026 Integrallis Software, LLC
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     https://www.apache.org/licenses/LICENSE-2.0
#
# Multi-stage image for the memory server (#86).
#
# Build context: repository root.
#   docker build -t memory-server:latest --build-arg VERSION=0.0.1-SNAPSHOT .
#
# Base: Eclipse Temurin JRE 21 (pinned digest updated manually).
# Non-root user. /actuator/health is the readiness probe.

# syntax=docker/dockerfile:1

ARG VERSION=0.0.1-SNAPSHOT
ARG JRE_IMAGE=eclipse-temurin:25-jre

# ---------------------------------------------------------------------------
# Runtime stage
# ---------------------------------------------------------------------------
FROM ${JRE_IMAGE}

ARG VERSION
ARG USER=memory
ARG GROUP=memory
ARG UID=10000
ARG GID=10000

# Install curl for the HEALTHCHECK. Micro images omit it; install explicitly.
RUN apt-get update && apt-get install -y --no-install-recommends curl && rm -rf /var/lib/apt/lists/*

# Create a non-root user and group.
RUN groupadd --gid ${GID} ${GROUP} && \
    useradd --uid ${UID} --gid ${GID} --home /var/lib/memory --shell /bin/false ${USER}

# Working directory for the server.
RUN mkdir -p /var/lib/memory /opt/memory && \
    chown -R ${USER}:${GROUP} /var/lib/memory /opt/memory

# The boot jar, built by :memory-server:bootJar.
COPY --chown=${USER}:${GROUP} memory-server/build/libs/memory-server-${VERSION}.jar /opt/memory/server.jar

USER ${USER}
WORKDIR /var/lib/memory

# JVM tuning for container-aware resource limits.
ENV JAVA_OPTS="-XX:+UseContainerSupport -XX:MaxRAMPercentage=75.0 -XX:InitialRAMPercentage=50.0"

# Server listens on 0.0.0.0 inside the container; bind externally via Docker.
ENV MEMORY_BIND=0.0.0.0
ENV MEMORY_SERVER_DATA_DIR=/var/lib/memory/data

# Default: zero-hosted-call path (in-JVM embedder, facts off).
ENV MEMORY_SERVER_EMBEDDER=gemma
ENV MEMORY_SERVER_FACTS_ENABLED=false

EXPOSE 8080

# Readiness by HTTP status, never by body.
HEALTHCHECK --interval=30s --timeout=5s --start-period=60s --retries=3 \
  CMD curl -sf -o /dev/null http://localhost:8080/actuator/health/readiness || exit 1

ENTRYPOINT ["sh", "-c", "exec java ${JAVA_OPTS} -jar /opt/memory/server.jar"]
