# Defect hunt 2026-11-04, class 5: a default that contradicts a stated rule

## The rules

- **Local models by default; hosted models are opt-in (#201).** No hosted call happens unless the model is named with its provider prefix.
- **Secure by default (#187).** The server binds `127.0.0.1` and requires a generated API token.
- **Nothing writes outside the data directory by default.**

## The question for each site

With no environment variables and no flags, does this path:

- call a hosted API,
- open a network listener off loopback or without the token, or
- write outside the data directory?

Branch: `hunt/class5-insecure-defaults`, from `main` at 9818f34.

## Findings

| # | Site | Verdict | Evidence |
|---|---|---|---|
| 1 | The workbench demo sets no `server.address` (demos/workbench/src/main/resources/application.yml:41-42), so it binds every interface. It also has no authentication. | **Fixed, #250** | Red: `WorkbenchBindTest` fails on main because `server.address` is null. Green: the default is `${WORKBENCH_BIND:127.0.0.1}`. Still open: an Origin/CSRF check on state-changing routes, noted in the issue. |
| 2 | memory-server with an empty `MEMORY_BIND`. `server.address` is empty, Boot leaves it unset, and the server binds every interface. `ApiAccessConfiguration.apiBind` (:51-54 on main) mapped blank to "all interfaces". | **Fixed, #251** | Red: `BlankBindTest` reached the server on 192.168.7.25. Green: blank resolves to `127.0.0.1` with a warning, and a customizer applied last makes the server listen on the address that `/config` reports. |
| 3 | The hosted summarizer and reranker hardcode `https://api.openai.com/v1/chat/completions` (OpenAiSummarizer.java:114, OpenAiReranker.java:106). Fact extraction honours `OPENAI_BASE_URL`. | **Fixed, #252** | Red: in `HostedBaseUrlTest`, the summarizer and reranker sent nothing to the configured stub; facts passed as the control. Green: all three resolve the endpoint through `HostedModels.chatCompletions`. This only applies under an `openai:` opt-in, never by default. |
| 4 | The CLI sends `$MEMORY_HOME/token` or `~/.memory/token` to any `--server`, including `http://` on another host (ServerToken.java:70-96; RemoteBackend.java:76, :287). | **Awaiting decision, #253** | `RemoteTokenScopeTest` was run enabled and failed on main: the stand-in server on a non-loopback address received `Bearer <local token>`. It is committed `@Disabled("#253: …")`. The issue lists three options; the recommendation is to send implicit token files to loopback servers only. |
| 5 | The benchmark runners default their reader, and some their judge or embedder, to unprefixed hosted model ids (15 options; list in #255). | **Awaiting decision, #255** | `check_hosted_defaults.py` with `CHECK_PENDING=1` fails with 15 hosted defaults. As committed, it reports the defaults and passes until the decision lands. |

## Clean, with the guard that makes each one clean

**Server hosted stages: facts, summarizer, rerank, consolidation.**

- Each defaults to a `modeljars:` coordinate (application.yml; StageModels.java:47-62), and each is off by default.
- A hosted client is built only when `ModelRef.local()` is false (MemoryServerConfig.java:128-131, :170-172, :244-248). That happens only with the `openai:` prefix (ModelRef.java:75-100), and a bare id is refused.
- Each hosted constructor counts itself (`HostedModels.constructing`), and `/config` reports `hostedClientsConstructed`.
- No path selects a route because `OPENAI_API_KEY` is present.

**Workbench chat model.** It is local unless `WORKBENCH_CHAT_MODEL=openai:<id>`. A key on its own does not select hosted, and the retired `OPENAI_CHAT_MODEL` is refused (WorkbenchConfig.java:77-105; `WorkbenchConfigTest`).

**CANTOR model.** It is opt-in (`memory.server.cantor.enabled`), requires a loopback `http` endpoint, and never follows redirects (RecordedCantorModel.java:48-71).

**Server bind and token.**

- The defaults are `127.0.0.1` and `auth=token` (application.yml).
- The filter lets only the three health paths through without a token, checked on both the raw and the normalized path (ApiTokenFilter.java:43-63).
- The token is compared by SHA-256 digest with `MessageDigest.isEqual`.
- `auth=none` together with a token is refused.
- e2e `12-token-required` and `13-loopback-only` cover these.

**Server actuator.** Only `health` is exposed, with no details. There is no management port, devtools, h2 or swagger.

**Token file.**

- The directory is created 0700. The file is written 0600 through a temp file and an atomic move.
- A file that group or others can read is refused.
- The token is 256 bits from `SecureRandom` and is never logged. `/config` reports only its source.

**memory-mcp-server.** It uses the stdio transport only (McpMemoryServerMain.java:149), so it opens no network listener.

**Container image.** `MEMORY_BIND=0.0.0.0` (Dockerfile:53) is the documented explicit choice. The docs publish the port on `127.0.0.1`, and the token is still required.

**Library modules** (memory-inference, facade, core, stores, spring-ai, langchain4j, mcp, cli, security). They contain no hosted endpoints. Spring AI autoconfiguration persists only under `integrallis.memory.data-dir`.

**Writes outside the data directory, each by stated decision:**

- `~/.memory/token` when the server runs without a data directory is #187's documented choice. A server without a data directory keeps nothing else on disk.
- Model weights download to the shared ModelJars cache, `~/.modeljars/cache` (`MODELJARS_CACHE` overrides it, and the container image sets it). That cache holds no memory data, and the download is not an inference call.
- The workbench store, `~/.integrallis/workbench` (`WORKBENCH_DATA_DIR` overrides it), is a demo that keeps its memories across restarts on purpose (MemoryRig.java:94-101).

**Bench and VPS scripts.**

- mem0 `serve.py` binds 127.0.0.1.
- `replicates.sh` passes `MEMORY_AUTH=none` only when an arm declares it.
- Arm JSON model settings carry the `openai:` or `modeljars:` prefix.
- The runners' own defaults are #255.

## Handed to class 3

The workbench yml declares actuator `beans`, `mappings` and `conditions` exposure, and an SSE MCP server (`spring.ai.mcp.server`). Neither starter is on the classpath, so both are inert today. Whether those keys are dead is reported in the class-3 findings.
