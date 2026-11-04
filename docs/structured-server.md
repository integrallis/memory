# Structured CANTOR server interface

This optional interface accepts application-validated evidence and resolution envelopes. It does not extract facts from prose, choose agent actions, or change the existing `/api/v1/memories` routes and legacy `Memory.remember` / `recall` behavior.

## Enable

Set `memory.server.structured.enabled=true` and `memory.server.structured.config=/absolute/path/to/structured.json`. With the feature disabled, its routes and storage beans are absent. The deployment file contains an absolute `dataDirectory`, the fixed lifecycle `policies`, and a nonempty list of `credentials`. Each credential contains a lowercase SHA256 `tokenSha256`, `principalId`, `tenantId`, and a list of allowed `subjects`. Generate a high-entropy bearer token outside this file and give it only to the intended client; the server stores its digest. Credential changes require a restart.

```json
{
  "dataDirectory": "/srv/memory/structured",
  "policies": {
    "delivery_address": {
      "writers": ["crm"], "resolvers": ["reviewer"], "cardinality": "one"
    }
  },
  "credentials": [
    {
      "tokenSha256": "REPLACE_WITH_64_LOWERCASE_HEXADECIMAL_DIGITS",
      "principalId": "crm", "tenantId": "acme", "subjects": ["customer-17"]
    }
  ]
}
```

This example deliberately contains no usable credential. An authenticated principal may also act for its own ID, as specified by the existing `Principal` API. Only deployment configuration grants tenant/subject access. Payload `source` must exactly equal the authenticated principal ID; a source string or claimed user ID cannot grant authority. Writer and resolver permissions remain independent. Use TLS at the ingress for non-loopback clients. The rest of the server requires its own API token (#187, `memory.server.token` or the generated `<data-dir>/token`); these routes do not, because their clients send a deployment credential in the same `Authorization` header. While the interface is enabled the server's token filter checks that credential for `/api/v1/structured/**` before the request reaches the controller, so a request without a valid one is a 401 with an empty body; with the interface disabled the prefix needs the server's token like any other path. `/api/v1/config` lists such prefixes as `authDelegated`.

## HTTP and tools

All routes below require `Authorization: Bearer <token>` and are beneath `/api/v1/structured/{tenant}/{subject}`. Responses use the existing `ApiResponse` envelope.

| Route | Request | Response data |
| --- | --- | --- |
| `POST /events` | `{"events":[event,...]}` | Admission receipts |
| `POST /resolutions` | `{"resolutions":[resolution,...]}` | Resolution receipts |
| `POST /retrieve` | `{"question":"...","validAt":20,"knownAt":30,"k":3,"candidateLimit":6,"mode":"alias"}` | Support, review, audit and retrieval packet |
| `GET /snapshot` | None | Full authenticated-scope audit snapshot |
| `GET /tools` | None | Four principal-bound tool definitions |
| `POST /tools/{name}` | Named tool arguments | The same lifecycle result |

For example, the `crm` credential can post this first evidence batch to `/api/v1/structured/acme/customer-17/events`:

```json
{"events":[{"id":"crm-1","source":"crm","key":"delivery_address","value":"80 Oak Street","text":"Ship to 80 Oak Street.","recorded_at":20,"valid_from":10,"valid_to":null,"metadata_status":"verified","supersedes":[]}]}
```

Its receipt is under `data.receipts`. An accepted receipt confirms the admission contract, not that the address is true. The authenticated application remains responsible for the supplied metadata and extracted field meaning.

Batches contain 1–256 records. Query coordinates must be JSON integers in one consistent application-defined unit. The conformance fixtures use days since 2026-01-01. `validAt` is effective time, `knownAt` is the recording cutoff, and `k` counts records rather than tokens. No date is inferred from evidence text. Policies specify cardinality `one` or `many`, allowed `writers`, and optional `resolvers`; no resolvers means nobody may resolve review.

The `memory-mcp` module exposes `StructuredMemoryTools(session, authenticatedPrincipal, renderer)` through the existing framework-neutral `MemoryToolSpec` API. Its tools are `cantor_ingest(events)`, `cantor_resolve(resolutions)`, `cantor_retrieve(query)` and `cantor_snapshot()`. The server's `/tools` paths are an authenticated HTTP tool bridge. They are not a JSON-RPC MCP transport and do not implement MCP initialization, streaming, sessions or discovery metadata. An MCP host binds these definitions using its existing transport and supplies an authenticated principal and result renderer; the server uses its configured JSON serializer. No serialization library is added to the MCP module.

Malformed requests return 400, missing/invalid credentials 401, disallowed scope/source 403, unknown tools 404, and persisted-history or concurrent-write conflicts 409. Reusing an event ID with changed content is an invalid request (400). A policy-rejected resolution is a retained `rejected` receipt, not a successful change to the memory. Storage I/O failure returns 503 and prevents subsequent use until inspection/restart, because acknowledgment alone cannot settle an interrupted write. The service never silently retries a write. Exact event retries return replay receipts; changed content under an existing ID fails.

## Storage and recovery boundary

The feature uses its own `structured.log` and an exclusive process lock in the configured directory. It cannot share that directory between simultaneous server processes. The existing file backend runs in strict replay mode and syncs every write before acknowledgment. Malformed or unterminated records fail startup instead of silently dropping the tail. Global policy and per-scope operation receipts are checked during replay. Policy migration is explicit: changing a persisted policy fails rather than reinterpreting prior records.

The filesystem and journal must remain protected. There is no external integrity root, proof against a consistent malicious rewrite, distributed transaction, replicated failover, or guarantee against storage/hardware loss. An interrupted client can inspect the snapshot and explicitly retry the exact event identity. These operations do not restore the Python adapter's different external-root protocol.

For an offline backup, stop the server and copy the complete structured data directory and retain the deployment policy separately; protect credentials separately. Restore into a fresh directory and configure that path before starting a single owner. A copied lock file does not retain an operating-system lock. Copying a live journal is not a tested backup protocol. Retrieval currently scans/replays history and caches embeddings only in memory, so this interface establishes functional integration rather than production scale or latency.

## Optional legacy extractor transport

The separate freeform `/api/v1/memories` path can use `LlmFactExtractor` with an explicitly configured OpenAI-compatible transport. This does not connect prose extraction to the structured interface above. The hosted extractor runs only when `memory.server.facts.model` names it with its provider prefix, for example `openai:gpt-4o-mini-2024-07-18`; the default is a local ModelJars model (#201). The existing `OPENAI_API_KEY`, extraction prompt, predicate handling, temperature 0, and 180-second request timeout remain in effect.

| Setting | Meaning | Default |
| --- | --- | --- |
| JVM `memory.facts.base-url` | API base; the extractor appends `/chat/completions` | `OPENAI_BASE_URL`, otherwise `https://api.openai.com/v1` |
| JVM `memory.facts.max-output-tokens` | Positive integer sent as `max_tokens` | Omitted |
| JVM `memory.facts.fail-on-error` | `true` propagates HTTP, malformed-response and `finish_reason=length` failures | `false`: existing whole-text storage fallback |

For a recording proxy, pass `-Dmemory.facts.base-url=http://127.0.0.1:8872/v1 -Dmemory.facts.max-output-tokens=4096 -Dmemory.facts.fail-on-error=true` to the server JVM and set its `OPENAI_API_KEY` to the proxy's authorized local request scope. These are JVM properties, not newly added Spring configuration fields; when using `bootRun`, explicitly arrange for them to reach the application JVM. This cap applies only to extraction, not answer generation. HTTP redirects are not followed by the extractor's existing client. A successful empty extraction or malformed individual output line still follows the existing parser behavior; strict transport mode does not certify extracted claims or repair model output. Record the proxy's raw response and the memory API response when evaluating those cases.
