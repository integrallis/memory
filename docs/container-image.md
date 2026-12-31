# The memory-server container image

`memory-server/docker/` builds the REST server (`memory-server`) as a container image (#86). The
image runs local models only: the in-process embeddinggemma-300m embedder, with the other
model-backed stages (fact extraction, rerank, the summarizer) switched off. Each of those stages
defaults to a local ModelJars model when it is switched on (#201), so the image starts, serves and
runs every stage with no API key in its environment. A hosted model is used only when a stage's
model setting names one with its provider prefix (`openai:<id>`).

Both PR CI and `container.yml` use the same builder and runtime tests. The container workflow
pushes the already tested image to `ghcr.io/integrallis/memory/memory-server` on main, release
tags and manual dispatch; PRs never log in or push. A tagged Memory release and release demo
remain tracked in #49 and #86. The image is currently built for the runner's host platform only.

## Build

```bash
memory-server/docker/build-image.sh            # tag memory-server:local
memory-server/docker/build-image.sh my/tag:dev
```

The script runs `./gradlew :memory-server:bootJar -PreleasedArtifactsOnly=true`, so the jar is
built against Maven Central artifacts only and never against a same-version build in `~/.m2`. It
copies the jar into `memory-server/build/docker-context/`, which is the whole Docker build context,
and builds `memory-server/docker/Dockerfile` for the host's platform.

The Dockerfile has two stages, both on the same pinned base:

1. `java -Djarmode=tools -jar memory-server.jar extract --layers` splits the Boot jar into its
   layers (`dependencies`, `spring-boot-loader`, `snapshot-dependencies`, `application`).
2. The runtime stage copies each layer in that order, so a commit that changes only application
   code rebuilds only the last layer.

The jar is built on the host, not inside Docker, because the commit it records
(`META-INF/memory-server-build.properties`, reported by `/api/v1/config` as `buildCommit`) is read
with git when Gradle runs. The script copies that commit into the image's
`org.opencontainers.image.revision` label, and the smoke test checks that the label and the
running server report the same commit.

### Why a Dockerfile and not buildpacks or Jib

- **Buildpacks** (`bootBuildImage`) choose the JVM vendor, the base image and the launch flags
  through the builder and its buildpacks. Pinning them takes buildpack-specific environment
  variables, and the builder image itself has to be pinned as well. The server needs two exact JVM
  flags and a JIT that is not held at C1, and a Dockerfile shows that in one `ENTRYPOINT`.
- **Jib** would add a Gradle plugin to the build for one module, and Jib builds the image itself
  rather than through Docker. A Dockerfile needs no new build dependency, and a reviewer can read
  everything the image contains in one file.

### Compose

After building the local image, run `docker compose up`. The root Compose profile selects
`memory-server:local`, binds only `127.0.0.1:8080`, and sets `MEMORY_DATA_DIR=/var/lib/memory`
with a named data volume, plus a separate model-cache volume. It uses the same built image and
does not rebuild another Dockerfile. Set `MEMORY_IMAGE=ghcr.io/integrallis/memory/memory-server:<version>`
to select a published tag. The token then lives at `/var/lib/memory/token`.

`python3 memory-server/docker/compose-smoke.py` verifies this exact profile in an isolated
Compose project: authenticated store, container replacement, unchanged token, and recall of
the stored text. It removes only its project containers/data and keeps the external model cache.
The test requires Docker Compose with [`!override` support](https://docs.docker.com/reference/compose-file/merge/#replace-value).

## Base image and licences

| Part | What | Licence |
|---|---|---|
| Base | `eclipse-temurin:25.0.5_8-jre-noble`, pinned by its multi-arch index digest in the Dockerfile (the Eclipse Temurin JRE on `ubuntu:24.04`) | OpenJDK: GPLv2 with the Classpath Exception; Ubuntu packages under their own licences |
| Server and libraries | the Boot jar's contents | Apache-2.0 for this repository; dependencies as declared in their POMs |
| Build tools | Docker, Spring Boot's `jarmode=tools` extractor | Docker Engine (Moby) and BuildKit: Apache-2.0; Spring Boot: Apache-2.0 |
| Model weights | not in the image | downloaded on first use under the model's own licence (embeddinggemma: Gemma terms) |

OpenJDK is not under a permissive licence. Every OpenJDK build (Temurin, Corretto, Zulu and the
rest) is GPLv2 with the Classpath Exception. The exception allows code under any licence to run on
the JVM, and Adoptium publishes Temurin for redistribution. The base image keeps the JRE's licence
texts in `/opt/java/openjdk/legal/`.

## Run

```bash
docker run --rm -p 127.0.0.1:8080:8080 --name memory \
  -v memory-modeljars:/var/cache/modeljars \
  memory-server:local
```

### The API token and the bind address

The server is secure by default (#187). Every request except the health probes needs
`Authorization: Bearer <token>`; without it, or with any other value, the answer is 401 with an
empty body. On its first start the server generates the token (256 random bits) and writes it,
mode `0600`, to `<data-dir>/token`, or to `/home/memory/.memory/token` when no data directory is
set. Later starts reuse the file. The token is never logged, and `/api/v1/config` reports only
where it came from (`authTokenSource`). To read it:

```bash
docker exec memory cat /home/memory/.memory/token             # no data directory
docker exec memory cat /var/lib/memory/token                  # with MEMORY_DATA_DIR=/var/lib/memory
curl -H "Authorization: Bearer $(docker exec memory cat /home/memory/.memory/token)" \
  http://127.0.0.1:8080/api/v1/config
```

To supply a token instead, pass `MEMORY_TOKEN` (at least 32 characters), for example from a
secret. `MEMORY_AUTH=none` turns authentication off: the server then logs a warning at every start
and `/api/v1/config` reports `auth=none`. Do not use it on a port anyone else can reach. Because the
image binds every interface, a server with `MEMORY_AUTH=none` also needs `MEMORY_ALLOWED_HOSTS`:
the names clients reach it by, such as `localhost:*`. Without them it refuses to start, since
nothing would stop a web page reaching it by DNS rebinding
([rest-api.md](rest-api.md#conventions), Origin and Host).

Because the image binds every interface, a server on the one token logs at every start that
identity is asserted: whoever holds the token may name any user, agent and namespace (#458). For a
server more than one person or agent reaches, mount a principals file and set
`MEMORY_AUTH=principals` with `MEMORY_PRINCIPALS_FILE`, so that each caller acts only as its own
credential allows ([rest-api.md](rest-api.md#credential-identity)).

**Why the image binds 0.0.0.0.** Outside a container the server listens on `127.0.0.1` only
(`memory.server.bind`, `MEMORY_BIND`). Inside a container, `127.0.0.1` is the container's own
loopback interface: a port published with `-p` forwards to the container's network interface, and
a server bound to loopback inside never sees those connections. The image therefore sets
`MEMORY_BIND=0.0.0.0`, and the token is what protects it. Which host interfaces can reach the port
is decided by `-p`: `-p 127.0.0.1:8080:8080`, as above, publishes it on the host's loopback only;
`-p 8080:8080` publishes it on every host interface, where the token is then the only protection.
`/api/v1/config` reports the address as `bind`.

### The model cache volume

Model weights are not in the image. On first use, ModelJars downloads them into `MODELJARS_CACHE`,
which the image sets to `/var/cache/modeljars` (read by `org.modeljars.ModelJarCache`). It verifies
each download by byte size and SHA-256 against the marker on the classpath. The default embedder's
weights download when the server starts, because the embedder bean opens at startup. Mount a named
volume on `/var/cache/modeljars` so that a restart or upgrade does not download them again. Without
a volume, Docker creates an anonymous one per container.

To run with no network access, fill the volume once with network access and then start with
`--network none`. A cached file is verified again before it is used.

### Persistence

As in the jar, memories are kept in memory only by default (`/config` reports `persistence=off`).
To keep them across restarts, set a data directory and mount a volume on it:

```bash
docker run --rm -p 127.0.0.1:8080:8080 --name memory \
  -v memory-modeljars:/var/cache/modeljars \
  -v memory-data:/var/lib/memory -e MEMORY_DATA_DIR=/var/lib/memory \
  memory-server:local
```

The token then lives in the data volume (`/var/lib/memory/token`) and survives a new container.

`/var/cache/modeljars` and `/var/lib/memory` are the only paths the server's user can write to.

### Configuration

Every key in `memory-server/src/main/resources/application.yml` reads an environment variable
(`MEMORY_EMBEDDER`, `MEMORY_RETRIEVAL`, `MEMORY_DATA_DIR` and so on), so the container is configured
with `-e`. The image sets these values explicitly, so that `docker inspect` shows them:

| Variable | Image value | Meaning |
|---|---|---|
| `MEMORY_BIND` | `0.0.0.0` | listen on every container interface, so a published port reaches the server; the API token is still required (see above) |
| `MEMORY_EMBEDDER` | `gemma` | in-process embeddinggemma-300m (`minilm` is the other qualified tier) |
| `MEMORY_FACTS` | `false` | fact extraction off |
| `MEMORY_RERANK` | `false` | reranker off |
| `MEMORY_SUMMARIZER` | `false` | summarizer off (consolidation needs it) |
| `MODELJARS_CACHE` | `/var/cache/modeljars` | where model weights are downloaded |
| `JAVA_OPTS` | `-XX:MaxRAMPercentage=75` | extra JVM options, appended after the required flags |

### Stage models (#201)

The image leaves the model settings at their `application.yml` defaults, which are local
ModelJars models. Their marker jars are in the image; their weights download into
`MODELJARS_CACHE` the first time the stage is switched on.

| Variable | Default | Evidence (`/config` key) |
|---|---|---|
| `MEMORY_FACTS_MODEL` | `modeljars:org.modeljars.huggingface:unsloth.qwen3.5-4b-gguf.q4_k_m:3.5.0-q4_k_m.2` | measured, `benchmark-results/2026-11-03-local-extraction-s1` (`factsEvidence`) |
| `MEMORY_RERANK_MODEL` | `modeljars:org.modeljars.huggingface:cstr.ms-marco-minilm-l-6-v2-gguf.q4_k_imatrix_g7c_f7:2.0.0-q4_k_imatrix_g7c_f7.2` | measured, `benchmark-results/2026-11-04-local-rerank-s3` (`rerankEvidence`) |
| `MEMORY_SUMMARIZER_MODEL` | the same Qwen3.5 4B coordinate as facts | unmeasured (`summarizerEvidence`) |

Every model setting names its provider. `modeljars:<marker coordinate>` runs in-process, and
`openai:<dated snapshot>` (for example `openai:gpt-4o-mini-2024-07-18`) opts that stage into the
hosted endpoint. A bare id such as `gpt-4o-mini-2024-07-18` stops the server at startup with a
message naming the setting and the prefix, whether or not its stage is on. A hosted stage reads
`OPENAI_API_KEY` (and, for extraction, `OPENAI_BASE_URL`) only when it is switched on, and a hosted
stage switched on without the key stops the server at startup. `/config` reports each stage's
model, its route (`factsRoute` and so on: `modeljars/<backend> template=<t>` or `hosted` when on,
`modeljars (off)` or `hosted (off)` when off) and `hostedClientsConstructed`, the number of hosted
clients the process has built.

Each local chat stage opens its model with its own context bound, because Qwen3.5 otherwise sizes
each session for its 262,144-token native context (models#357). Fact extraction reads
`memory.server.local-models.facts.max-context-length` (`MEMORY_SERVER_LOCAL_MODELS_FACTS_MAX_CONTEXT_LENGTH`)
and the summarizer, which consolidation also uses, reads
`memory.server.local-models.summarizer.max-context-length`
(`MEMORY_SERVER_LOCAL_MODELS_SUMMARIZER_MAX_CONTEXT_LENGTH`). Each defaults to 8192 tokens, and a
value that is not a positive integer stops the server at startup. A bound is passed with its own
stage's load (ModelJars `ModelLoadOptions.maxContextLength`, models#392), so it reaches no other
model in the JVM, and the server sets no JVM-global property. A per-load bound outranks
`-Dmodels.purejava.maxContextLength`, so setting that property in `JAVA_OPTS` does not change these
bounds. `/config` reports each bound (`factsMaxContextLength`, `summarizerMaxContextLength`) and who
chose it (`factsMaxContextLengthSource`, `summarizerMaxContextLengthSource`: `default` or
`operator`).

The admission decision gate (`memory.server.admission.decision-gate.*`) is not one of these stages.
It opens through ModelJars' decision runtime, which sizes its session to 8192 tokens as a
recommendation. On the pure-Java backend a `-Dmodels.purejava.maxContextLength` in `JAVA_OPTS`
still takes precedence over that recommendation for the gate.

### JVM flags

The entrypoint always runs `java --add-modules=jdk.incubator.vector
--enable-native-access=ALL-UNNAMED $JAVA_OPTS -jar /app/memory-server.jar`. The first flag loads
the Panama Vector API used by the embedding kernels. The second permits the restricted FFM calls that load
the native kernels, which the JDK otherwise warns about and will block in a future release. The image does not use Boot's optimized launch, which `bootRun` turns
off in `memory-server/build.gradle.kts`: optimized launch holds the JIT at C1, which never
intrinsifies the Vector API.

The server runs as the unprivileged user `memory` (uid 10001) and listens on port 8080.

## Readiness

Use `GET /actuator/health/readiness` as the readiness probe (and `/actuator/health/liveness` for
liveness), and judge it by HTTP status 200, never by the response body. These are the only paths
the server answers without the API token, and they report a status and nothing else; every other
actuator endpoint is unexposed. Readiness turns 200 once the application has started, which
includes opening the embedder. The image has no `HEALTHCHECK` because the JRE base has no HTTP
client; probe from outside, as an orchestrator or `memory-server/docker/smoke-test.sh` does.

Behind Kubernetes the health probes are Host-checked too: an `httpGet` probe sends
`Host: <pod IP>:8080`, so with `MEMORY_ALLOWED_HOSTS` set the probes get 403 and the pod restarts
in a loop. Give each probe `httpHeaders: [{name: Host, value: localhost}]`, or list a pattern
matching the pod address in `MEMORY_ALLOWED_HOSTS`.

## Smoke test

```bash
memory-server/docker/smoke-test.sh             # image memory-server:local
```

The test starts the image with no API key in its environment and waits for
`/actuator/health/readiness` to answer 200. It then checks the following against the running
container:

- Through the published port, `/config` answers 401 without a token and with a wrong one.
- The generated token is at `/home/memory/.memory/token`, mode `600`, owned by `memory`, and does
  not appear in the server's log. Every request below sends it, read from a header file rather than
  a command line.
- `/config` reports `bind=0.0.0.0` and `auth=token`.
- `/config` reports `embedder=gemma`, and `facts`, `rerank`, `summarizer` and `consolidation` are
  all `false`.
- `/config`'s `buildCommit` equals the image's revision label.
- A memory that is stored comes back from a search.
- Process 1 is `java` with both required flags and no `-XX:TieredStopAtLevel`.
- The JVM logged `Using incubator modules: jdk.incubator.vector`.
- The server is not running as root.

The weights are cached in the named volume `memory-server-smoke-modeljars`, so only the first run
downloads them. CI's `container-image` job runs the build script and the smoke test on every pull
request.

The publishing workflow runs both smoke tests before registry access, then tags and pushes the
same local image without rebuilding. Its retained image identity records the image ID, build
revision and pushed registry digests.
