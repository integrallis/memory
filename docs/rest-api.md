# The memory-server REST API

`memory-server` serves the library over HTTP under `/api/v1`. This page maps the routes to what
they do and to the page that documents each one in depth. The controllers' Javadoc in
`memory-server/src/main/java/com/integrallis/memory/server/api/` is the reference for every
parameter and status code.

## Conventions

- **Authentication.** Every route except `/actuator/health` and its `readiness` and `liveness`
  groups needs `Authorization: Bearer <token>`. The server generates the token on its first start
  and writes it, owner-readable only, to `<data-dir>/token` (or `~/.memory/token` without a data
  directory). A missing or wrong token is 401 with an empty body. `memory.server.token`
  (`MEMORY_TOKEN`) supplies a token instead; `memory.server.auth=none` (`MEMORY_AUTH`) turns
  authentication off and logs a warning at every start. `memory.server.auth=principals` replaces
  the one token with a token per principal, and binds identity to it; see
  [Credential identity](#credential-identity) below.
- **Bind address.** The server listens on `127.0.0.1` unless `memory.server.bind` (`MEMORY_BIND`)
  names another address. The container image binds every interface, because a loopback bind inside
  a container cannot be published; see [container-image.md](container-image.md).
- **Origin and Host.** Every route, the MCP endpoint and the health probes included, refuses DNS
  rebinding before the credential is read, in every auth mode. Under DNS rebinding, a web page
  reaches a server on loopback under the page's own host name. A request is answered 403 with an
  empty body when:
  - its `Origin` header is present and is not a loopback origin (`http` or `https` on `localhost`,
    `127.0.0.1` or `[::1]`, any port) or one listed in `memory.server.allowed-origins`
    (`MEMORY_ALLOWED_ORIGINS`). An `Origin` of `null` is refused.
  - its `Host` header is not a loopback name, the bind address, or one listed in
    `memory.server.allowed-hosts` (`MEMORY_ALLOWED_HOSTS`).

  Both settings are comma-separated. An entry ending in `:*` matches its name on any port, and any
  other entry matches exactly, for example `https://app.example.com` or `memory.internal:*`.
  Matching ignores case. The CLI, the SDKs and `curl` send no `Origin` and a loopback `Host`, so
  they pass unchanged. A browser application served from another origin needs that origin listed.
  A proxy that forwards its own `Host` needs that name listed.

  On a wildcard bind (`0.0.0.0` or `::`, as the container image sets), the server cannot know the
  names it is reached by. There the `Host` is checked only when `allowed-hosts` lists them, and the
  server logs at start when it does not. With `memory.server.auth=none` on a wildcard bind and no
  `allowed-hosts`, nothing would stop a rebinding page, so the server refuses to start.
  `/api/v1/config` reports what is admitted:
  - `allowedOrigins`: the loopback origins followed by the listed ones.
  - `allowedHosts`: the loopback names, the bind address and the listed names, or `unchecked` on a
    wildcard bind with none listed.
- **The caller.** With the server token (`auth=token`, the default, or `none`) every request names
  the principal it acts as: `userId`, an optional `namespace` (the tenant, `default` when absent)
  and an optional `agentId` (an agent acting for that user). This is *asserted* identity:
  `/api/v1/config` reports `identity: asserted`. With `auth=principals` the principal is the
  credential's, and those fields only narrow what it grants (below). Access control, scope
  attachments, agent isolation and the write policy apply to every route in both.
- **Envelope.** Responses are `{success, data, message, error, timestamp}`, with null fields
  omitted.
- **Writes name their authority.** A write carries `authority` (`HUMAN`, `HOOK`, `VERIFIER`,
  `AGENT`, `AGENT_TOOL`, `FILE_EDIT`, `PIPELINE`, `IMPORT` or `CONSOLIDATION`); a write without one
  is a 400. The segment's write policy decides which authorities may admit and which may supersede.
- **Raised trust needs a trust credential.** The server token proves only that a caller may use
  the API. Trust above `REPORTED` is never taken from it or from the request body: a source that
  `memory.server.trust.authoritative` or `corroborated` names writes only with its own
  `X-Trust-Credential` (`memory.server.trust.credentials`), and a request naming it without one is
  403 with nothing written. Naming a source listed as `untrusted` is allowed, since it only lowers
  trust. An `X-Trust-Credential` that matches no configured credential, or one bound to another
  tenant, is 403 on any write that carries it, a plain one included, so a mistyped credential is
  never silently treated as none. Each record raised above `REPORTED` names what raised it in
  `metadata.trustRaisedBy` (the source credential, the verifier, or `okf-import`). `/api/v1/config`
  reports how many credentials are configured as `trustCredentials`, and how many current records
  the store holds above `REPORTED` with no `trustRaisedBy` (raised before this rule, when any token
  holder could raise trust; they keep their trust) as `trust.raisedWithoutCredentialAtStart`. That
  count is taken once per server run, on its own thread after the server is ready and already
  accepting writes, and is not refreshed: `pending` until it is done, `failed` if it could not be
  taken (the store closed, the count threw, or its thread did not start), never a number it did not
  count.
- **Two timelines.** Reads take `validAt` (what was true at that instant) and `knownAt` (what the
  store had recorded by that instant), as ISO-8601 instants.

### Credential identity

Slice S1 of #458 (design: [proposals/credential-identity.md](proposals/credential-identity.md)).
`memory.server.auth=principals` (`MEMORY_AUTH`) with `memory.server.principals.file`
(`MEMORY_PRINCIPALS_FILE`) gives each principal its own token, and a request acts as the principal
its token names. The server token is not a credential in this mode, and setting
`memory.server.token` beside it stops the server.

- **The token** is `mem_<keyId>_<secret>`: `keyId` is 12 base64url characters naming the entry;
  the secret is everything after the separator that follows it. Generate the secret with 256 bits
  of randomness (for example `openssl rand -base64 32 | tr '+/' '-_' | tr -d '='`) and store only
  its SHA-256 (`printf %s "$secret" | shasum -a 256`). No command issues tokens yet.
- **The principals file** is JSON, `{"principals": [ ... ]}`, readable by its owner only (mode
  `0600`; a wider file stops the server at start). Each entry:

  | field | meaning |
  |---|---|
  | `keyId`, `secretSha256` | required; the key id and the lowercase hex SHA-256 of the secret |
  | `id`, `type` | required; the principal and `user`, `agent` or `service` |
  | `tenants` | required; the namespaces it reaches (`*` for any) |
  | `partitions` | the partitions (`userId` values) it may reach besides its own id: exact, `*`, or a prefix such as `ch-*`. A ceiling, not a grant: membership decides within it (below) |
  | `agents` | the agents a request may name in `agentId` (a user's delegated assistants) |
  | `sources` | the trust sources a write may name in `source`; its own id is always allowed and is the default |
  | `authorities` | the write authorities a write may claim (`HUMAN`, `AGENT`, ...; `*` for any) |
  | `clearance` | the highest sensitivity it may read; `INTERNAL` when absent |
  | `actsFor` | the users a `service` credential may name in `actingFor` (exact, or `*`) |
  | `capabilities` | named capabilities: `membership:admin` administers partition ACLs, `ingest` lets a `service` write for any speaker (below); others are reported by `whoami` and enforced by later slices |
  | `groups` | the principal's groups, matched by `group:<name>` entries in partition ACLs |
  | `roles` | read and reported by `whoami`; enforced by a later slice |
  | `notBefore`, `notAfter`, `revoked` | ISO-8601 instants and a flag; outside its window or revoked, the token is 401 |

  An unknown field, a key given twice, and a loose type are refused: `revoked` is the JSON boolean
  `true` or `false` (not `"true"`, `"yes"` or `1`), and `notBefore`/`notAfter` are strings in
  ISO-8601 instant form such as `"2026-01-01T00:00:00Z"`. So a misspelt or doubled `revoked`
  cannot leave a token live.

  The server checks the file at most once a second, on a request, and reads it again when its
  inode, modification time, change time, size or permissions change. Issuing or revoking takes
  effect within that second without a restart, and a `chmod 600` that changes nothing else is seen
  too.

  Edit the file by writing a new one beside it, `chmod 600`, and renaming it over the old one: the
  rename gives the file a new inode, which is always seen. Two writes in place that keep its size,
  within one tick of the file system's timestamps, can go unseen until the next change. Deleting
  the file and creating it again leaves a window, up to about a second, in which it is gone and
  every token is refused (below).

  A change that does not load fails closed:
  - A file that parses but is refused can only take away. This is the usual case after an atomic
    swap under the default umask: permissions wider than `0600`. A token stays live only if it is
    live now and the refused file holds it unchanged and live. Whatever the refused file revokes,
    removes or changes is denied, and nothing it adds is admitted. Until a file loads, the entries
    in force only shrink: a later refused file cannot restore what an earlier one took away.
  - A file that does not parse, or is gone, may hide any revocation, so every token is refused
    until a file that loads is in place.

  Each refusal is logged at ERROR. `/api/v1/config` reports it as `identityReloadError` until a file
  loads, readable by any credential still live, and `none` when the last change loaded. While every
  token is refused nothing can read `/api/v1/config`, so the log is then the only signal.
- **`scope` and `actingFor`** (#457, slice S2). Every route that takes `userId`, in the body or the
  query string, also takes `scope` and `actingFor`:
  - `scope` names the partition, and `userId` is its alias. Send either; a request naming both with
    different values is 400, in every mode. Attachments are the exception: there `scope` is the
    partition and `userId` the attached principal, as before, and `GET /api/v1/attachments` takes
    no `scope`. The tool catalog (`POST /api/v1/memories/tools/{name}`) is the other exception: its
    tools keep their `userId` parameter, and `scope` or `actingFor` in its body is 400 (unknown
    fields).
  - `actingFor` names the user a connector speaks for. Under `principals` it is accepted only from a
    `service` credential, and only for a user its `actsFor` lists (403 otherwise). With the server
    token the request names it, as it names every identity; the principal is still the one `userId`
    and `agentId` name, and `actingFor` is carried beside it as the user it acts on behalf of.
    Recording that user on what is written (`author`) is not done yet (#460).
  - A route that takes no `userId` refuses both as unknown fields. Each of `userId`, `scope` and
    `actingFor` may appear once: a repeated query parameter, a repeated key at the top level of a
    JSON body, or a non-string body value beside `scope`, is 400, and the error names the field
    that was repeated. Form-encoded fields are checked the same way. MCP `tools/call` checks
    those keys in `params.arguments` before dispatch, including repeated identical values, and
    responds with HTTP 400 and JSON-RPC `-32602` naming the repeated field. Nested application
    metadata is not treated as caller identity.
  - Memory and session responses carry `scope` beside `userId`, with the same value.
- **What request fields may do.** They narrow and never widen; a field that would widen is 403,
  before anything is read or written, and says nothing about what exists:

  | field | under `principals` |
  |---|---|
  | `namespace` (`tenantId` on audit and erasure) | one of the credential's `tenants`; absent means its only tenant (400 when it has several) |
  | `userId` or `scope` (`subjectId` on audit and erasure) | names the partition, never the principal: the credential's own id or one its `partitions` allow |
  | `actingFor` | a `service` credential only, naming one of its `actsFor` |
  | `agentId` | an `agent` credential acts as itself, named or not, and may name no other; any other credential may name only one of its `agents` |
  | `source` | one of its `sources`, or its own id; absent means its own id (under asserted identity, `userId`) |
  | `authority` | one of its `authorities` |
  | `author`, `writer`, `authorRoles` | refused on every route in every mode (unknown body fields are a 400) |

  The tool catalog (`POST /api/v1/memories/tools/{name}`) is narrowed the same way. It acts in the
  credential's tenant: its only one, or `memory.server.tenant` when the credential holds several
  and that is among them (a 400 otherwise). It writes as `AGENT_TOOL`, so a credential whose `authorities` do not list `AGENT_TOOL` may not call it; an
  OKF import admits as `IMPORT`, so one that does not list `IMPORT` may not import; a projection
  sync (`POST /api/v1/projection/sync`) admits every edit as `FILE_EDIT`, so one that does not list
  `FILE_EDIT` may not sync; and a predicate consolidation revert writes as `HUMAN`, so one that does
  not list `HUMAN` may not revert.
- **Partition membership** (#459, slice S3). Under `principals` a partition the credential's
  `partitions` allow is reached only through membership; with the server token ACLs are not
  consulted. The effective principal is the user a `service` names in `actingFor`, otherwise the
  credential's own principal (a user naming one of its `agents` stays that user).
  - A partition with an ACL needs a role on it: by the principal's id, by `group:<name>` for one of
    its credential's `groups`, or as the implicit `OWNER` of a `PERSON` partition named after it.
    `OWNER` reads, writes and administers the ACL; `MEMBER` reads and writes; `READER` reads, and its
    writes are 403; `GUEST` reads and writes that partition.
  - A partition with no ACL is reachable only by the principal it is named after and by a `service`
    acting as itself (owner decision D2). A connector acting for a user reaches only what that user
    reaches, and a service writing as itself into a partition that has an ACL needs a role there.
  - **An `agent` credential needs membership even on its own user's partition.** Its `partitions`
    naming the user's id is not enough; the user, as that partition's owner, grants it once:
    `PUT /api/v1/partitions/<user-id>/members/<agent-id>` with `{"role": "MEMBER"}`, sent with the
    user's credential.
  - A `service` holding `ingest` may ingest into a partition for any speaker, member or not, on the
    two ingestion routes only: `POST /api/v1/memories` and `POST /api/v1/sessions/{id}/messages`. A
    request only `ingest` admitted is answered with an acknowledgement and no data: neither the
    stored record nor the session's transcript, and none of the route's headers (no
    `Memory-Decision`), so the answer is the same whatever the partition already held. A route is
    recognised by the handler that serves it, not by the request's path. Every other route, the tool catalog included, gives
    such a service nothing.
  - Reads are `GET`, `HEAD` and the `POST` routes that only read (search, search explain and replay,
    context, walk, forget and task-revert previews); every other request counts as a write. On the
    tool catalog (`POST /api/v1/memories/tools/{name}` and MCP alike) the tool decides:
    `memory_search`, `memory_source_search`, `memory_get`, `working_memory_get`, `task_status` and
    `memory_types_list` are reads, every other tool a write. Opening an MCP session on a partition
    counts as a read.
  - Invalid input to the membership routes (an unknown role or kind, a missing `entries`, an entry
    key that is blank, holds a control character or is a bare `group:`) is 400.
  - A refusal is the same 403 whether or not the partition exists or has an ACL. ACLs are kept in
    `attachments.log` (under `acl:` keys) beside the attachments and survive a restart; erasing a
    segment drops its ACL.
- **`memory.server.identity`** (`MEMORY_IDENTITY`) is `asserted` or `credential`, and must agree
  with the mode (`asserted` with `token` or `none`, `credential` with `principals`); empty means the
  mode's own. `memory.server.principals.file` set under another mode stops the server.
- **Off loopback.** With `auth=token` and a bind address that is not loopback, the server logs a
  warning at every start that identity is asserted.

## Routes

### Memories

| Route | What it does |
|---|---|
| `POST /api/v1/memories` | Remember. `text`, `memoryType`, `userId`, `authority`; optional `namespace`, `sessionId`, `agentId`, `topics`, `entities`, `pinned`, `occurredAt` or `validFrom`, and a stated claim (`subject`, `predicate`, `object`). The `Memory-Decision` header names the admission decision: `ADMITTED`, `EXACT_DUPLICATE`, `NEAR_DUPLICATE`, `CONTRADICTS`, `CONTRADICTS_UNTRUSTED` or `SUPERSESSION_DENIED`. The trust it is recorded at comes from the `X-Trust-Credential` presented, or else from `source` (default `userId`) only when that source is trusted at or below `REPORTED`; naming a source trusted above `REPORTED` without its credential is 403. |
| `POST /api/v1/memories/search` | Hybrid recall (meaning and keywords). Optional ordered `scopes` enables [secured multi-partition recall](multi-scope-recall.md). `query`, `userId`, `limit`, `offset`; optional `memoryType`, `topics`, `entities`, `validAt`, `knownAt`, `touch` (false suppresses access write-back), and `explain` (true adds each result's `explain`: `signals`, every ranking that placed it, `semantic`, `lexical`, `source-semantic`, `source-lexical`, `temporalWindow` (`memory.server.retrieval.temporal-window`, #68) and `entity` (`memory.server.retrieval.entity-boost`, #71), then `fusion`, each as `{rank, score}`, and `window` when the query named a time window; #71; the CLI's `recall --explain` and the MCP `memory_search` tool's `explain: true` report the same). Records of type `source` (the text facts were extracted from, #266) are returned only when `memoryType` is `source`. |
| `GET`, `PUT`, `DELETE /api/v1/memories/{type}/{id}` | Read one memory; supersede it (the old version is closed and the update admitted as a new record); retract it (closed, history kept). Never erasure. With consolidation on, both reach the consolidation tier, which re-derives the summaries that condensed the old version (#276, #267). A `DELETE` also re-derives every trunk that cited the retracted claim (#267, E128): the trunk is retired and written again under the same anchor from its remaining claims, so no current trunk cites or narrates the claim and the claims beside it stay covered. A `PUT` does not: the old version is history, which a trunk narrates. A `PUT` with new text carries neither the old version's trust nor its verifications: the text is recorded at the trust its own `X-Trust-Credential` earns, as a create is, and unverified; the same text re-stored keeps both (#515 review). |
| `GET /api/v1/memories/types` | The registered memory types. |
| `POST /api/v1/memories/walk` | Walk the claim graph of the caller's segment and answer with paths and the memories behind them. |
| `POST /api/v1/memories/maintenance` | Run the segment's lifecycle (expiry, forgetting), remove its expired working-memory sessions (#294), and curation (deduplication, consolidation when a summarizer is configured). `consolidateType` must be `episodic` (#277): consolidation folds episodes into an account of what happened and never folds the types a system reasons from; any other type is a 400, before any stage runs. A copy deduplication retires names its survivor under `supersededBy` and `mergedInto`; under a cascading `memory.server.derived.on-source-retired` the merge does not reach what was derived from the copy, which is reached instead when the survivor is retired or forgotten (#532). |
| `POST /api/v1/memories/consolidate` | Flush the segment's consolidation tier (on when `memory.server.consolidation.enabled`): the pending tail becomes a section, and the arc and global summaries refresh. The summaries are served by `search` with `memoryType` `summary.section`, `summary.arc` or `summary.global`. Every admission reaches the tier, whichever route made it (#561): a `POST` or `PUT`, the episodes a session promotion admits, and a compaction summary (`/memories/maintenance`), whose folded episodes leave the tier first so nothing is condensed twice; claim trunks never reach it. The tier's work runs after the request's engine writes and before its response, and a failure there never fails the write. A section holds at most `memory.server.consolidation.section-size` sources, except the one `/consolidate/rebuild-legacy` makes of the whole pending tail (#488). A correction, a near duplicate or an update reaches the tier when it is admitted, and a summary that condensed a superseded reading is re-derived without it (#276). A `DELETE`, a scoped forget or a forgotten session turn reaches it too (#267, #553): a summary that condensed a removed memory is re-derived without it, and a removed memory still pending is never condensed. Both happen under every `memory.server.derived.on-source-retired` value; the replaced versions close and stay readable. |
| `POST /api/v1/memories/trunks` | Rebuild the segment's trunks and answer with the ids written: every current trunk is retired (superseded), then the segment's claims are compacted into one trunk per anchor entity (`memory.server.trunk.strategy`, `max-hops`, `target-claims`, `max-claims`) and stored as memory type `trunk`, each naming its claims in `derivedFrom`. A claim closed by a `DELETE`, a forget or an erasure is left out (#267), so a rebuild never brings it back; superseded and contradicted claims stay, narrated as history. A trunk's text has a header line, then one line per subject and predicate with the values in time order, each tagged `[current]` or `[until t]`. A value whose replacement was later deleted or forgotten stays closed and is tagged `[not current]`: no end time, so the trunk does not show that a replacement existed. While agent memories are private, only claims no agent owns are compacted (#233). |
| `GET /api/v1/memories/tools`, `POST /api/v1/memories/tools/{name}` | The agent tool catalog of `memory-mcp`, over HTTP. |
| `GET /api/v1/memories/predicates/consolidation` | The predicate consolidation dry run (#54): the merges, the claims that would move key and the supersessions that would start or stop firing, under the installed equivalence; with `signal=domain-agreement&threshold=t`, under #53's object-domain signal instead (no default threshold: none is endorsed until #53's labelled sweep runs). Writes nothing. |
| `POST /api/v1/memories/predicates/consolidation/review` | Queues that dry-run plan (`userId`, optional `signal`, `threshold`) as a `PREDICATE_CONSOLIDATION` review item (201). Nothing is applied until the item is accepted on `POST /api/v1/review/{id}/resolve`; an empty plan is 400. An agent may queue a plan, but only the user, or a reviewer credential with the operator role, accepts or dismisses one (403 otherwise, owner decision 2026-12-06), and the authority recorded is the principal's, `HUMAN`; a body naming another is 400. |
| `POST /api/v1/memories/predicates/consolidation/{planId}/revert` | Undoes an applied plan (`userId`) by writing more history: the plan's versions are retired and the originals restored as new versions. A user's decision under the user's own authority (`HUMAN`): an agent is refused (403); a plan id no record in the segment carries is 404. |

### Forget preview retention

Forget previews expire after ten minutes and are lost on restart. Taking a preview does not
reserve its underlying records: apply still checks ownership, permission and the previewed
state. An expired preview returns 409; take a new preview before applying.

The facade retains at most 128 partition previews per principal and tenant, and 1,024 overall.
An author preview with `scopes: "*"` additionally has a limit of eight composite plans per
principal and tenant, 128 overall, and 64 matching partitions per plan. Narrow the selector or
preview individual partitions when it exceeds that last bound. A full registry returns 429
without evicting a live plan; applying one or waiting for expiry frees capacity. Credentials for
the same principal share its quota. Empty partitions and failed composite construction release
their component previews.

### Agent types (#40)

Registered by pointing `memory.server.types.verticals` at a TSV such as the shipped
`examples/agent-types.tsv`. A record of type `task`, `skill`, `decision` or `identity` is written
through `POST /api/v1/memories` with its fields under `metadata`, and only those: `task` takes
`taskId`, `progress` (`open`, `in-progress`, `done`), `blockedBy`, `blocks`; `skill` takes `skill`,
`trigger`; `decision` takes `rationale`, `derivedFrom`; `identity` takes `aspect`. Any other key, or
metadata on any other type, is 400. A task's progress was `metadata.status` before #614; for one
more release `metadata.status` is still accepted on a task and read as `metadata.progress` (in an
update it wins over the progress the old version carries; empty clears the progress). Sending both
with different values is 400. Tasks stored before then are not rewritten: their progress stays
under `status` and the task views read it as progress. A task's top-level `status` is its authored
lifecycle (`draft`, `stable`, `deprecated`), as on any record. `PUT /api/v1/memories/{type}/{id}` keeps the old version's
fields and replaces those named; an empty value removes one. Every view below takes `userId`,
optional `namespace`, `agentId` and `asOf` (an ISO-8601 instant), is assembled from the records the
caller may read, and lists what it could not read under `problems`.

| Route | What it does |
|---|---|
| `GET /api/v1/views/tasks`, `/tasks/ready`, `/tasks/{taskId}` | The task board with each task's open blockers; the readiness frontier alone (open tasks whose every blocker is done); one task. |
| `GET /api/v1/views/skills`, `/skills/{name}` | One index line per skill, procedures left out; one skill with its procedure. |
| `GET /api/v1/views/decisions`, `/decisions/{key}` | The decision log, each decision with its rationale and its evidence split into still believed, no longer believed and missing. |
| `GET /api/v1/views/identity`, `/identity/{aspect}` | Every identity statement with its standing (`VALIDATED`, `UNVERIFIED`, `REFUTED`, `UNRESOLVED`, `CONFLICTED`) and the validated ones; one aspect's statement, only when validated. |

### Records, history and the journal

| Route | What it does |
|---|---|
| `GET /api/v1/records/{id}` | One memory by id, any version, with its content hash as the ETag. |
| `GET /api/v1/records/{id}/versions` | Every version of the memory an id belongs to, oldest first. |
| `GET /api/v1/records` | The segment's memories, every version; `since`, or `validAt` and `knownAt` for the segment as of an instant. Unpaged by default. With `limit` (1 to 1000) it returns one page, ordered by transaction time and then id, and the `Memory-Next-Cursor` response header carries the `cursor` for the next page; the header is absent on the last page. An empty, non-numeric or out-of-range `limit`, a `cursor` without `limit`, or a malformed `cursor` is a 400. |
| `GET /api/v1/journal` | The segment's admission journal as the caller may read it ([journal-format.md](journal-format.md)): lines about memories the caller can read, and lines naming no stored memory (discards, settled tasks, forgets, proposals, erasures) under the rule in [agent-isolation.md](agent-isolation.md#the-journal) (#307); 409 when the server keeps no journal. |
| `GET /api/v1/audit/history`, `/audit/journal`, `/audit/verifications`, `/audit/since`; `POST /api/v1/audit/verify` | One claim's versions, one record's decisions, its verifications, everything changed since an instant; record a verification ([attested-computation.md](attested-computation.md)). Recording a verification needs an `X-Trust-Credential` with the `verifier` or `operator` role, and `conferred` may be at most the trust `memory.server.trust.*` gives that verifier's id; otherwise 403 with nothing recorded. The verification is recorded as that verifier; the body's `by` is optional and ignored, and a read-only attachment of the verifier refuses it. |

### Review, events, forgetting and erasure

| Route | What it does |
|---|---|
| `GET /api/v1/review`, `POST /api/v1/review/{id}/resolve` | The review queue: contradictions a write could not settle, and dreamed proposals. Resolve with `KEEP_INCUMBENT`, `ACCEPT_CANDIDATE`, `KEEP_BOTH` or `DISMISS`, journalled with the resolver. `ACCEPT_CANDIDATE` over an incumbent more trusted than the candidate needs an `X-Trust-Credential` with the verifier or operator role whose own trust reaches the incumbent's; the resolution then names that reviewer. Without one, or below the incumbent, it is 403 and the item stays open (#518). |
| `POST /api/v1/events` | An invalidation event (a deploy, a merge, "fixed") closes the matching open claims by subject and predicate pattern. Off unless `memory.server.events.enabled`. |
| `POST /api/v1/events/preview`, `POST /api/v1/events/apply` | Credential-only events across partitions, with `events:multi`, a bounded one-shot preview, and all-partition permission/state preflight. See [multi-partition events](multi-partition-events.md) for the request shape and storage-failure limits. |
| `POST /api/v1/memories/forget/preview`, `POST /api/v1/memories/forget/apply` | Scoped forgetting in two steps: a preview by type, predicate, time window or `query` (#85: what recall answers for the text, its first `limit` memories, 1 to 100, default 10, read without recording an access; a type narrows the recall, a predicate or window is applied after it to recall's first `limit` answers, so fewer may be listed), bound to the segment's state hash, then an apply that retires exactly the previewed memories and answers with a certificate. Retires; never deletes. A preview may also select by `author` (#460): the author the server stamped on each record (`metadata.author`: the user a write was made for, the agent, or the writing principal; no request can set it). With `scopes: "*"` and an `author`, and a credential holding the capability `forget:author`, one preview covers every partition of the tenant the credential reaches, listed per partition under `partitions`. Its apply (`scopes: "*"` and the `previewId`, without `userId` or `ids`) applies each partition's dry run under that partition's own state hash, so it is not atomic across partitions: it answers per partition, `applied` with its certificate or `refused` with the reason and nothing retired there, with 200 when every partition applied and 409 otherwise. Under a derived-source policy other than `off` (#267), the preview's `derived` lists the summaries and trunks the apply would flag or retire, and the certificate's `derived` names the ones it did. With consolidation on, the apply also reaches the consolidation tier under every policy (#267): the summaries that condensed a forgotten memory are re-derived without it after the apply. That re-derivation is not listed in the preview's or the certificate's `derived`. The apply also re-derives every trunk that cited a forgotten claim, as a `DELETE` does (#267); the trunks retired and written are not listed in `derived` either. |
| `POST /api/v1/memories/task-revert/preview`, `POST /api/v1/memories/task-revert/apply` | Undo one task's direct writes in two steps (#293). The task is named by its writer and window: `writerAgentId` when given, else the request's `agentId` (none for the user's own writes), `sessionId` when given, `since` (inclusive) and optionally `until` (exclusive), matched on each record's recordedAt; versions the engine authored are never the task's. The user may revert their own writes and any of their agents' tasks; an agent only its own (403 otherwise). Records the caller may not read and write are neither listed nor touched. The preview lists the records to retire, the earlier beliefs to reinstate (each superseded only by the task), what goes to review (a belief something other than the task superseded or closed since; a pinned task write, since a pin holds) and what is left alone (a belief retracted since), with a `fingerprint`, and changes nothing. The apply takes the same fields plus `fingerprint` and `authority`: it retires the task's current records (a RETRACTED claim at each one's own valid-from, so a read as of earlier knowledge still finds it, and an open review item on one is withdrawn), writes each reinstated belief as a new version and closes the original at its own valid-from (as known now exactly one holds), writes each held belief as a held version with a review item, and journals every line with the revert's id. 409 when the segment moved since the preview (an apply of a preview already applied answers with nothing done); 403 when the scope's policy does not let the authority admit and supersede, or a non-HUMAN authority would retire a HUMAN-authored record. Reverting twice reverts nothing. |
| `POST /api/v1/admin/erasure` | Irreversible erasure of one segment, with a certificate. Disabled by default, and while disabled the route does not exist: every method and path variant answers exactly as an unknown path does; denied unless an erasure authority allows it. The certificate's `issuedBy` and the response's `approvedBy` are the approver the authority established from `X-Erasure-Credential` (`shared-secret-holder` under the shared secret), and the erasure runs as that approver acting for the subject; the body's `issuedBy` is an unauthenticated claim handed to the authority and never certified (#474). Until credential identity (S1, #458) brings per-caller capabilities, holding `X-Erasure-Credential` is the erasure capability: a request without one is refused (403; 404 on the status route) before the authority is asked. `/api/v1/config` reports `erasure.pending`, `erasure.oldestPurgeDeadline`, `erasure.ledgerEntries` and `erasure.purgePasses`. The segment is hidden at once; its bytes leave the disk in a background pass by `purgeDeadline`, so the answer says `purgeStatus: PENDING` (#317, below). What it reaches is listed below. |
| `POST /api/v1/admin/erasure/records` | Physical erasure of a frozen author/type selection within one partition. Uses the same enable switch, tenant boundary, confirmation and `ErasureAuthority` as segment erasure. Requires `author`; optional `type` must name a registered type. Unknown fields and invalid selectors are 400. Coverage conflicts are 409 before mutation. See the selected-record contract below. |
| `GET /api/v1/admin/erasure/{requestId}?tenantId=&subjectId=` | Where that erasure stands: `purgeStatus` `PENDING` with its `purgeDeadline`, or `PURGED` with `purgedAt` (#317). The erasure authority is asked about the named segment before anything is looked up, and the lookup is scoped to the tenant; a refused caller, an unknown request and a request of another segment all answer 404, so the route reveals nothing about request ids. |

**What a segment erasure reaches** (`Memory.erase`, which the route calls; #300). Each covered row
has a test in `MemoryErasureCoverageTest` (memory-facade) unless another is named.

| per-segment store | covered | how |
|---|---|---|
| long-term records, both indexes, the claim, content-hash and derivation lookups | yes | deleted at once (`MemoryStore.erase`; `ExcisionResidueTest`); their bytes leave the files in the purge pass (below) |
| admission journal | yes | the segment's lines hidden from every read at once, then one `EXCISED` line with no subject or predicate (`ExcisionResidueTest`); a file journal loses the lines in the purge pass |
| review queue | yes | the segment's items deleted with it (also `ReviewQueueTest`) |
| working-memory sessions: turns, staged memories, task state, settled-task status records | yes | every session of the segment deleted, live or expired, and the status records settled tasks left; each staged memory counted (`sessionStagedErased` on `/api/v1/config`) and announced to the session listener as `ERASED`, with no journal line, since only the content-free `EXCISED` line may survive. An open task's handle then settles `NOT_LIVE`, promoting and journalling nothing |
| dreaming proposals kept in memory | yes | the segment's proposals discarded |
| predicate consolidation plans queued for review (#54), kept in memory | yes | the segment's plans discarded with its review items |
| forget previews | yes | an apply after the erasure is refused: the preview is bound to a state hash the erasure changed |
| construction records (`construction:` keys) | no | build provenance (extractor, prompt, recipe fingerprints), no memory content; the segment key itself is kept by the `EXCISED` line too |
| dreaming cadence counters | no | turn and admission counts keyed by segment and session, no content |
| attachments (`attachment:` keys) | no | access grants of principals to the segment; configuration, not the subject's memory |
| partition ACL (`acl:` key) | yes | dropped with the segment (#459): the erased partition returns to the closed default |
| consolidation summaries (sections, arcs, globals), every version | yes | long-term records of the segment, so physically deleted with it, current and closed alike (`RemovalReachesTierTest`, `RemovalReachesTierHttpTest`) |
| consolidation tiers' own state (in process: pending sources and sections, arc ids, the global id, counters) | yes | every tier built over the segment (`Memory.consolidation`, which memory-server's tiers are) runs the erasure with itself locked, so no summary is derived meanwhile, then empties itself; a summary written afterwards names only records written after the erasure (#309; `RemovalReachesTierTest.anErasedSegmentLeavesNoSummaryOfAnyVersionAndTheTierNamesNoErasedId`, `RemovalReachesTierHttpTest`) |
| guarded and structured sessions (`structured.log`) | yes, through the erasure route | the route erases them first, in the same exclusive section: the open session is fenced and dropped, the subject's scope header (or policy snapshot) and operations are deleted, and `structured.log` is rewritten without them in the purge pass (a step memory-server registers), so their bytes leave the disk by the deadline. Other subjects' operations are kept and the server reopens over the rewritten journal. Counted as `structuredEntriesErased` in the response (#309; `StructuredSessionsErasureTest`). A library caller of `Memory.erase` holding its own `GuardedJournal` or `StructuredMemorySession` erases it with `GuardedJournal.erase` or `StructuredMemorySession.erase` |
| CANTOR model receipts (`memory.server.cantor.receipts`, outside the data directory) | yes, through the erasure route | a receipt is the request sent to the model and its reply (document text and `docId`, questions, evidence values), kept under a directory per segment. After the guarded session is erased, in the same exclusive section, that directory is renamed to a tombstone, the parent is forced to the device, and the tombstone is deleted; a request still in flight over the erased session records nothing. Other segments' receipts are kept. Counted as `cantorReceiptsErased` (#331; `CantorReceiptsErasureTest`). Receipts written before #331 sat directly under the receipts directory, attributed to no segment; they are deleted on the first start after the upgrade (see below) |

The erasure runs with the segment's sessions excluded (#305), so a promotion from one of them
finishes before it or starts after it and finds no session (`EraseVersusPromoteTest`).

**Selected-record erasure** (`POST /api/v1/admin/erasure/records`, #460). For example:

```json
{"tenantId":"acme","subjectId":"ch-atlas-eng","confirmSegment":"acme/ch-atlas-eng","requestId":"dsar-dana-personal","issuedBy":"privacy-operator","author":"dana","type":"semantic","dryRun":true}
```

Send `X-Erasure-Credential` as for segment erasure. `issuedBy` remains an unauthenticated claim;
the certificate records the authority's approver. `dryRun:true` reports `wouldEraseRecords`,
`wouldEraseDerivedCopies` and `wouldEraseSourceTurns` without writing anything. Repeat with `dryRun:false` to select the records
present at execution time.
Selection includes history, not just currently valid records. The author/type filter selects the
original records; their transitive derived copies are also erased, even when those copies have a
different author or type. Other original records, other partitions and the partition ACL survive. Omit `type` to select all types by this author.
Each partition requires its own authorized request; this endpoint does not accept a wildcard.

Before deletion, the durable ledger freezes exact record IDs, derived-copy IDs and source-turn
identities (session, incarnation and turn ID), then records `BEGUN`. The original selection and
copy identities remain separate; `recordsErased` counts the selected originals. The response's `selection.sourceTurns`
reports their count. This is a
separate erasure kind (`selection` on the certificate, `segmentEpoch:0` internally); it does not
advance the partition's storage epoch. Selected records and their indexed data, known review
references and journal lines are removed through the existing purge machinery. New records by
the same author survive. Reusing a selected ID or deriving a record from it is refused. Repeating
the same request ID and selector resumes or returns the original selection, even after new records
arrive. Reusing the request ID for another segment or selector is 409.

Supported cases include direct records with attributable journal/review provenance and records
with exact source references into plain transcripts. The latter removes those raw turns, including
failed turns, and their author/trust entries; unrelated turns and later session incarnations stay.
The author's own session turns are selected as well: every turn stamped with the author, still in
the transcript or folded into a traced summary, in every stored session of the partition, whether
or not a record was extracted from it. A request with `type` keeps a turn whose only retained
citers are the author's own records (for example the author's decision), because that turn is
their evidence. A turn that another author's retained record cites, as a restatement merge cites
the second speaker's turn on the first speaker's record, refuses the request with or without
`type`: deleting it would remove that record's evidence, keeping it would leave the author's
words. While the partition holds a user turn with no author stamp, or a traced summary folding a
turn with no author stamp, the request refuses (409) rather than certify an erasure that may
leave the person's words. The answer to each erased user turn is erased with it, because a reply
restates or quotes what it answers: the assistant turn an adapter linked to that question when it
recorded the answer, or, with no link, the next assistant turn, but only when no other speaker's
user turn, no tool turn, no other question's linked answer and no second assistant turn makes it
doubtful. In a tool-using conversation the answer is the whole tool round trip: every tool-call
turn and tool result up to the final answer, with the data the adapter keeps about each. Each tool
result is bound to the call that opened it by its tool-call id, where the adapter keeps one (the
LangChain4j chat memory does): a round trip owns exactly the results its own calls opened, however
two invocations on one memory interleave. Ids need not be unique (a local model numbers each
response's calls from zero): a result binds to the most recent call with its id still waiting for
one, and a binding made while two calls with that id wait is doubtful. A round trip ends at its
final answer, the assistant turn that opens no call, and an answer after a question asked while an
earlier call still waits for its result is doubtful too. A round trip with no final answer held, a result in it
that answers another call, or a result of its calls outside it is doubtful; a result that names no
call id is doubtful anywhere past an earlier question's run, in that run or in a later one. With
linked answers, so is a tool result that does not sit between two of the question's own linked
answers or answers a call they did not make. An unlinked assistant turn after a question, before the next user turn that follows its last
linked answer, is doubtful too. Otherwise the request refuses. While a transcript holds a tool result
with no user turn before it (the rest of a round trip whose question a shorter saved window dropped),
every author-scoped request on the partition refuses, since whose request it answers is unknown. The answer is frozen in the certificate as a source turn,
and an answer another author's retained record cites refuses the request. `wouldEraseSourceTurns` counts all of
these turns. Turns written through the Spring AI capture advisor, or through the LangChain4j capture
listener, chat-memory store or chat-memory provider, are stamped only when the application
configures a speaker hook or declares each conversation one person's; otherwise their user turns
are unstamped and the request refuses. Erased words are not fingerprinted, so one trigger can
still misattribute them: application code that keeps its own copy of the history and re-saves it
after an erasure (`updateMessages` or `set` with its own list). Re-saved in a window that continues
what is stored, an erased turn is stamped as the speaker now configured (Tom saves [T1], Dana
saves [T1, D1], Dana is erased, the application re-saves [T1, D1, T2]: D1 is stamped as Tom's).
The same trigger reaches the two other cases left: an erased turn re-sent after the last turn a
non-continuing window shares with what is stored, and words of a turn compaction folded re-sent
after every stored turn of a continuing window; each is stamped as the current speaker. LangChain4j
and Spring AI window memories save from what they read back, so they do not re-send erased turns;
an application that holds its own history must drop erased turns from it. A window memory that
saves a shorter window over the store (a LangChain4j `MessageWindowChatMemory` on the chat-memory
store) deletes the turns it evicts; when it drops a question but keeps a plain assistant answer to
it, that answer no longer answers any held turn, cannot be told from a greeting, and stays after the
asker is erased. (A tool round trip left that way refuses the request, as above.) A later turn whose
identity (derived from its time) is an erased turn's is refused with 409.
Consolidation tiers discard their cached state and rebuild from surviving records. A summary
already in flight cannot write back erased content, and later summaries cannot reuse erased IDs.
Compaction records the exact session incarnation and every source turn supplied to a rolling
summary, including sources inherited from an earlier summary. A summary that includes a selected
turn is removed as a whole, including what it folded from other authors' turns (interim behaviour:
re-deriving or redacting such a summary is an open owner decision); its other original records and
unselected transcript turns remain.
The source proof is engine-owned and bound to the summary text. An arbitrary replacement summary
cannot reuse it. Backup restoration hides a covered summary immediately and queues its bytes for
purge, including repeated restores after a certificate previously reached `PURGED`.

Staged candidates produced by the session extractor are covered when every source reference resolves
uniquely to that session's transcript or its traced compaction summary. The existing engine-only
extraction-speaker marker binds the exact staged record: callers cannot introduce it, and saving an
edited candidate cannot keep it. A candidate that cites a selected source is deleted as a whole;
unrelated candidates and original records remain. Restored unproven staging is refused and keeps
purge pending. Manual notes, moved candidates and ambiguous sources are not covered by this path.

An unrelated original sharing a selected source turn still prevents erasure: deleting that raw
turn would remove its evidence. A request also refuses before mutation when source identity or
authorship is missing or ambiguous, the partition has summaries without complete source coverage, custom session
data, unproven staging or task/upload state, or a deployment restore guard has not implemented
selected-record coverage. Sessions holding only stamped turns, traced summaries and engine-owned
staging do not block a request. The data a framework adapter registers about one turn (the
LangChain4j chat memory's content parts and tool calls, keyed by the turn's id) is that turn's and
is erased with it; such data for a turn the session no longer holds refuses. Any session-store key
of a kind author erasure does not classify refuses, wherever it is. Each of these refusals names its
reason. Some are kept by design, because the data records no author and no link to a record or
turn that has one: a summary the caller wrote (only compaction's summaries name their source
turns), session data the engine does not classify, CANTOR model receipts (they keep the requests
sent for a segment, with no author or source-record link), guarded or structured deployment stores,
journals that cannot redact, and legacy journal or review entries that do not name their records.
These are coverage limits, not permission to erase the whole shared partition. After a selection
is installed, journal appends with unknown provenance in that partition are refused as well as
appends naming selected records.

`PENDING` means the selection is hidden; `PURGED` means the configured primary stores completed
their physical rewrite. A failed rewrite stays pending. Keep the latest erasure ledger when
restoring an older backup: it re-applies the same IDs, including cleanup of orphaned index entries.
A writer's resume also rechecks previously purged selections in one physical purge pass: old log
history can return from a backup even when no selected key is live. This rewrites the stores on
writer startup when selected-erasure certificates exist; a failed recheck leaves them pending.
An older binary cannot read selected-record ledger entries and must not be used to open that store.
Backups and independent external copies are not physically rewritten by this endpoint.
Session staging also refuses a permanently erased record ID or a record derived from one. If an
old session log is restored, reads hide those staged copies immediately and the restore guard and
purge pass remove them before certifying `PURGED`. Unrelated turns, candidates and other tenants'
identically named records survive. Frozen source-turn identities also prevent restored raw turns
and new records derived from those turns from returning. Observing restored turns invalidates an
older purge result even when no new record ID is discovered.

Opaque summaries/data restored into the erased session incarnation are refused on read and purge;
their provenance cannot establish which text is safe. That incarnation also refuses new opaque
summaries/data; create a new session incarnation to resume those features. An attachment put for
a turn (`putAttachment(session, turnId, content)`, as the LangChain4j chat memory puts a large
part) is linked to that turn, and to each further turn that puts the same content: the request
deletes it once no turn the session still holds links it, and keeps it while another turn does. A
restored copy linked to an erased turn is hidden on read, reopens the purge, and is deleted by it.
An attachment an earlier build wrote, linked to no
turn, names no author: the request refuses while one is held, and a restored one cannot be read or
certified purged. A failed purge remains pending. A writer startup rechecks restored
long-term records and their source references before serving them. Direct out-of-band mutation of
an open store is not a supported backup restoration procedure.
A task's state is covered too. Its structural session data (its kind, its unsettled rule, the ids
of its parent and children, and the engine-minted ids of its context records) names no one's words;
a context listing any other id refuses the request. A note is staged stamped with the principal
that wrote it, so the request erases the author's notes, staged or promoted (a promoted note is its
writer's, whoever settled the task), and keeps everyone else's; a typed request selects a note by
the type it is promoted as. A note may not take the id of a stored record or of another note of
its task, and the request refuses while an id it would erase is also another writer's note or
another author's record. A settled
task's status is stamped with the principal that settled it, since its failure reason is theirs:
the request deletes the statuses the author settled before it, and a status the author settles
afterwards is a new write and stays. A restored copy of an erased status is hidden on read, reopens
the purge, and is deleted by it. Task state an earlier build wrote names no author: an unstamped
note or status refuses the request while it is held. Restoring an unstamped status from before a
nonempty selected erasure blocks its text on reads and keeps affected certificates pending, as
before. These refusals do not constitute physical cleanup: the existing whole-partition erasure
can remove the uncovered state, and its purge must finish before the certificates say `PURGED`.
The HTTP disk-scan/restart/restore tests and scenario `265-author-record-erasure.yaml` cover direct
record erasure; scenario `268-author-source-turn-erasure.yaml` covers shared transcript sources
through HTTP. `SourceTurnErasureTest` covers physical session-log cleanup, repeated backup restores,
frozen retries and unsupported provenance; `SelectedErasurePurgeTest` also covers staging copies. The
existing whole-segment erasure coverage below is broader for auxiliary stores.

**Erasure is two steps: hidden at once, purged by a deadline** (#317). A deletion only makes a
key unreadable: a file log keeps the value behind a deletion record, and the vector collection keeps
a deleted record's text in a tombstoned slot and in earlier generation directories.

1. **Immediately**, inside the request. First, write-ahead: the segment moves to a new **erasure
   epoch** and the erasure is recorded as pending in the erasure ledger, both forced to the device,
   before anything is deleted. Then everything in the table above is deleted from the stores' live
   view. The segment is unreadable and unrecallable, its sessions, tier state, receipts and
   trunks go as listed, the journal hides its lines, and the erasure is recorded as pending in the
   erasure ledger. The answer is the certificate with `purgeStatus: PENDING`, `purgeDeadline` =
   `erasedAt` + the purge window, `purgedAt: null`, and the `segmentEpoch` it opened. The bytes
   are still in the files. A request id is unique within a tenant: reusing one for another segment
   of the same tenant is refused with 409.
2. **In one background pass**, every file-backed store is rewritten once without every pending
   segment, however many are pending, and each pending erasure is then recorded `PURGED` with
   `purgedAt`. The pass runs when the oldest pending deadline is `memory.server.erasure.purge-margin`
   away (default `PT1H`), or at once when `memory.server.erasure.purge-batch` erasures are pending
   (default 100). Every store is attempted even if another fails; if any cannot be rewritten,
   nothing is recorded purged and the pass is retried with backoff (1 minute, doubling, at most 30).
   A failed compaction leaves the store's previous file whole, so it never marks the store failed.

The purge window is `memory.server.erasure.purge-window`: ISO-8601, default `PT24H`, at most
`P30D`; a longer value stops the server. Library callers set it with `Memory.Builder.purgeWindow`
read an erasure's state with `Memory.erasureStatus(tenantId, requestId)`, run a pass now with
`Memory.purgePending()`, and erase a store of their own inside the same erasure with
`Memory.erase(who, scope, requestId, alsoErase)`.

**The erasure epoch.** Each segment has a durable, monotonic epoch, 0 until its first erasure,
assigned by the store and never by a client (`MemoryStore.erasureEpoch`). Every long-term record,
review item and session written to the segment is stamped with the epoch current at the write. An
erasure opens the next epoch, so anything stamped below an erasure's epoch was written before it,
whatever its own timestamps say. The restore guard decides by that, never by `recordedAt` (which a
client can set) or by a clock. `MemoryStore.requireEpoch(scope, expected)` refuses a write computed
under an earlier epoch; it is the check a derivation makes for #340 (capture the epoch before reading
the sources, require it under the write lock before writing). No derived-write path calls it yet:
#340 wires it in.

| file under the data directory | removed by the purge pass | how |
|---|---|---|
| `memories.log` (long-term records, review items) | yes | `FileDocumentStore.compact` |
| `sessions.log` (turns, staged memories, task status) | yes | `FileDocumentStore.compact` |
| `vectors/` (memory-mapped collection: vectors, ids and attributes, no record text since #330; and `memory-writes.log`, the writes not yet folded into a generation, #339) | yes | `VectorCollectionIndex.compact`: the write log is folded into a generation and deleted, then the collection is compacted into a new generation of the live documents, and as many more generations are committed as the retention keeps (`memory.server.vectors.retain-generations`, R, two unless set, at most 16, #329; never fewer than two), so every older generation leaves vectors' retention window; the pass waits, polling the generation directories, until vectors' own pruner (every second, the one #339 enables) has deleted every generation older than the compacted one. That is the erasure guarantee: if they are not gone within 30 seconds, extra commits included, the pass fails and the erasure stays pending. It then waits, within the same 30 seconds, for the retention bound itself: exactly the R newest generations, all written after the compacted one (#481); a lag there is logged, not failed, because the compacted generation holds no deleted document. This index deletes no directory itself; the pruner is the one that is safe against concurrent commits and readers. The crash walk-back of the retained generations is kept (`ErasureCompactionTest`: no generation directory, the retained predecessor included, holds the deleted text) |
| `structured.log` (guarded and structured sessions) | yes | `FileDocumentStore.compact`, a step memory-server registers |
| audit journal (`memory.server.audit.journal`, wherever it is) | yes | rewritten without the redacted segments' lines; `EXCISED` lines and anything written after them stay |
| `erasures.log` (the erasure ledger) | not applicable | segment keys, request ids, epochs and instants, never content; kept for good, as the restore guard |
| `structured-erasures.log`, `<receipts>/erasures.log` | not applicable | the epoch each segment is erased up to in `structured.log` and in the receipts, for the restore guard; no content |
| `attachments.log` | not erased, by design | grants of principals to a segment: no memory content, only principal ids and the segment key, which the `EXCISED` line and the ledger keep too. Erasing a read-only grant would let a later attach widen it to read-write, which #222 forbids. `PURGED` covers the stores that hold memory content, not this one |
| `token` | not applicable | the API token |
| `<log>.compact`, `<journal>.redacting` | yes | a rewrite's temporary files: deleted when a rewrite fails, and on the next open after a crash left one |

`ErasureLeavesNoBytesOnDiskTest` (memory-server) erases one subject beside another and scans every
file under the data directory as raw bytes (UTF-8, UTF-16 in both byte orders, Base64, and inside
any gzip or zip file): right after the erasure the content is hidden from every read and still in
`memories.log`, `sessions.log`, `vectors/gen-*/metadata.bin` and `structured.log`; after the
scheduler's pass it is in none of them, both erasures were purged by one pass, the other subject's
content is still there, and the server reopens with it. `AsyncErasurePurgeTest` (memory-facade)
covers the rest below.

**Crash safety.** Every rewrite writes a temporary file, forces it to the device, renames it over the
old file atomically, and forces the directory; vectors writes its generations the same way. A crash
leaves the old file or the new one, never a torn one. The ledger forces every write, so a crash
loses no pending purge: entries are recorded `PURGED` only after every store was rewritten.
`AsyncErasurePurgeTest` fails a rewrite between its complete temporary file and the rename: the old
log is byte for byte as before, the temporary file is left as a crash would leave it and deleted on
the next open, the other stores are still rewritten, and nothing is certified. A crash between the
write-ahead entry and the deletions leaves the obligation: on start the guard deletes everything
stamped below the new epoch and the next pass purges it (tested by beginning an erasure and closing
without deleting). A process killed mid-rename was not tested. `Memory.close()` waits up to 30
seconds for a running pass before it closes the stores.

**Retries.** A tenant's `requestId` identifies one erasure, regardless of the retry time or
approver. Reusing it for a different partition or a different selection is refused. Repeating a
completed whole-partition erasure returns its current certificate without rerunning deletion
callbacks or removing records, sessions, or membership created afterward. An interrupted erasure
resumes its original epoch and retains its original request time, approver and purge deadline.
Team membership is epoch-stamped too: the write-ahead step hides old grants, and retries and
restore cleanup retain membership created at the new epoch.

**Restart.** On start the server resumes the ledger before it accepts a request. A pending purge
whose deadline passed while the server was down is purged at once and logged as late
(`purgedAt` after `purgeDeadline`); the others keep their deadline, and the journal hides their
lines again.

**Restore guard.** On start, before a request is accepted, every ledger entry is checked against
every store, and whatever a store holds for the segment from before that erasure is erased again:

- records, review items, sessions and partition membership stamped below the erasure's epoch (a restored store also rolls
  the epoch back, so the store's epoch is raised to the ledger's);
- journal lines of the segment written under an epoch below the erasure's (every journal line is
  stamped with its segment's epoch as it is recorded; `EXCISED` lines carry the erasure's epoch and
  stay). Decided per line, never from where an `EXCISED` line stands, so a journal restored from
  between two erasures, or a crash between a second erasure's write-ahead entry and its deletions,
  comes out right;
- `structured.log` and the CANTOR receipts, whose per-store watermark (`structured-erasures.log`,
  `<receipts>/erasures.log`) is below the erasure's epoch, which means the store was restored from
  before it.

Such an entry is pending again (a purged one with a fresh deadline), so `PURGED` is not certified
over restored bytes until the next pass has removed them. Records and sessions written after the
erasure are kept, a record replayed with a backdated `recordedAt` included, and a clock stepped
backwards changes nothing (`AsyncErasurePurgeTest`; a full restore of the data directory, journal,
`structured.log` and receipts in `CantorReceiptsErasureTest`). The guard works only if the ledger is
not rolled back with the backup: `memory.server.erasure.ledger` puts it outside the data directory
(default `<data-dir>/erasures.log`). Restore a data directory as a whole, so each store and its
watermark roll back together.

**An erasure never waits for a pass.** A pass snapshots the erasures pending when it starts and
works only on those, holding the purge lock only for that snapshot. An erasure arriving while it
rewrites does its immediate step at once (epoch, write-ahead entry, deletions), stays `PENDING`
through that pass even if the rewrite happened to see its deletions, and is purged by the next
(`AsyncErasurePurgeTest.anErasureDuringARunningPassReturnsAtOnceAndIsPurgedOnlyByTheNextPass`,
with the pass held open by a hook: the erasure returns in under a second).

A pass never undoes an erasure or a forget that lands inside one of its rewrites: the vector
index's extra commit writes a placeholder carrying no record data, never a record's document read
back from the collection (`ErasureCompactionTest.anErasureAndAForgetInsideTheCompactionAreNotUndone`);
a journal redaction and its `EXCISED` line are written in one step under the journal's lock, and a
rewrite keeps a segment hidden for the next purge when that segment's `EXCISED` line was written
after the rewrite's snapshot; and the pass records purged only the entries it snapshotted that are
still unchanged, while the restore guard never runs alongside a pass
(`AsyncErasurePurgeTest.anErasureInsideEachRewriteStaysPendingAndIsPurgedByTheNextPass`,
`anEntryChangedDuringThePassIsNotRecordedPurged`).

**Journal migration.** Lines written before this change carry no epoch and read as epoch 0. They are
judged only against erasures recorded in the ledger, which is new with this change too, and any such
erasure's epoch is at least 1: every unstamped line of an erased segment predates it and is removed.
A journal with no ledger entries is untouched.

**An erasure that fails is never certified.** The write-ahead entry is `BEGUN`, a state no pass
snapshots as such; it becomes `PENDING` only after every stage succeeded: the deployment stores
(`alsoErase`), the sessions, the long-term store and, last, the consolidation tiers (the tiers run
inside the `BEGUN` window, so a tier that throws leaves the erasure `BEGUN` too). If a stage throws,
the caller gets the error and the entry stays `BEGUN`; `GET` shows it, with `overdue: true` once
its deadline has passed. A retry of the request, the next start, or the next scheduled pass (in the
background, with backoff when it cannot) rolls it forward by redoing the deletions by epoch in every
store; the certificate then says what that roll-forward removed (`recordsErased`,
`journalEntriesRedacted`, `complete`), and its lateness counts against the original deadline
(`AsyncErasurePurgeTest.anErasureThatFailsInAnyStageIsNeverCertifiedAndIsRolledForward`,
`aFailureInTheTierStageLeavesTheErasureBegun`,
`aBegunErasureIsRolledForwardByThePassWithATruthfulCertificate`,
`aRolledForwardCertificateSaysWhatWasRemovedOnRetryAndOnRestart`).

**One invariant decides every store.** The erasure's epoch is opened, durably, at the write-ahead
step, before any deletion. Everything of the segment stamped below it is erased, everything at or
above it survives, in every store: records and review items (deleted by stamp, never a blanket
delete of the segment), sessions, journal lines, kept dreaming proposals (stamped with the epoch
they were dreamed under), the consolidation tiers, the CANTOR receipts and the structured sessions.
A write racing the erasure is stamped either below (erased everywhere) or at or above (kept
everywhere), so no global lock is held across the erasure; a write after a failed erasure is at or
above its epoch and survives the roll-forward. A rewrite (a touch, a closing, a session append)
keeps the epoch each item was first written under: records and review items keep theirs, a session
keeps the epoch it was created under and each turn and staged memory its own. Every read, in every
store, leaves out what is stamped below its segment's current epoch: records and review items in the
long-term store, sessions created below it and turns or staged memories stamped below it, and journal
lines, one lookup per item. So from the write-ahead step on, nothing the erasure removes can be read,
and no consolidation, trunk, dream run, re-key, revert, supersession, decision or inferred record can
be computed from it, in the `alsoErase` window or while an erasure is `BEGUN`
(`ErasureWindowDerivationTest`). A derived record is also stamped with the lowest epoch of its
sources (`derivedFrom`, `rekeyedFrom`; a source that is not a stored record, such as a ticket id,
counts as the current epoch), and a journal line with the epoch of the record it names, written
under the write lock. A derivation that read its sources before an erasure and writes after it is
refused: every derived write captures the segment's erasure epoch before it reads and the store
refuses the write if the epoch moved (`StaleErasureEpochException`), and each purge pass re-runs
the stamp-filtered deletion for its pending erasures' segments before compacting. A CLI read (no
store lock) never resumes erasures or runs a pass, and opening a store deletes nothing. A request
that is itself a derivation (`POST /api/v1/memories/trunks`, `/memories/consolidate`,
`/dreaming/run`) and races an erasure answers **409 Conflict** with a retry message; a write whose
follow-on derivation (a consolidation section, a trunk re-derivation) is refused still succeeds.
An erasure never waits for a consolidation summarizer call in flight. An admission journal is
optional; one attached after an erasure was certified has every recorded erasure re-applied as it
is attached, so it never keeps an erased segment's lines.
`/config` reports `erasure.followOnDerivationsDropped` and `erasure.tierDerivationsDropped`, and
the maintenance response's consolidation block reports `droppedByErasure`.

**Client derivations (#340).** The store cannot see a client's reads, so a client that writes
something it worked out from what it read names the read:

- Every read carries the segment's erasure epoch in the `Memory-Erasure-Epoch` response header:
  `GET /api/v1/memories/{type}/{id}`, `POST /api/v1/memories/search` and
  `GET /api/v1/sessions/{id}`. Search explanation, replay and context responses also carry it.
  The epoch is captured before content retrieval (#749), so an erasure during the read leaves
  a stale token rather than relabelling already-read content with a fresh epoch.
  Explicit `scopes` searches additionally return `Memory-Erasure-Epochs`, a JSON map of the named
  partitions' epochs; the original header remains the primary partition's epoch. The write fence
  checks the destination partition only, not dependencies across partitions.
- A derived write hands it back in the `If-Erasure-Epoch` request header, on
  `POST /api/v1/memories` or `PUT /api/v1/memories/{type}/{id}`. MCP's `memory_store` takes the
  same value as `readEpoch`; the Java API is `Memory.remember(principal, record, readEpoch)`.
- If the segment was erased since that epoch, the write is refused with 409 (the
  `ErasureConflictAdvice` message) and nothing is written, so nothing restating the erased data is
  stored after the erasure certificate.
- The check is made again under the store's lock when each record is written, so an erasure that
  lands while the request runs is caught: on a single-record POST, a PUT, every fact of a POST that
  extraction splits (and its kept source), and `memory_store`.
- The protection is cooperative. It holds honest clients that opt in to the rule; it cannot catch a
  client that omits the header. A write without `If-Erasure-Epoch` is a plain write and is not
  checked: the store cannot know it was derived.
- It is conservative. An erasure advances the segment's epoch even when there was nothing to erase,
  so a write handing back an epoch read before an empty erasure is still refused. The store keeps no
  record of what an epoch covered, so it cannot tell a harmless erasure from one that removed what
  the client read (`ClientDerivationEpochHttpTest.anErasureOfAnEmptySegmentStillRefusesAWriteFromBeforeIt`).

The erasure itself never reads
or scans the journal however large it is; the purge pass removes the lines and counts them on the
certificate. A roll-forward runs per segment,
under that segment's exclusion and in the background, so erasures of other segments never wait for
it (`AsyncErasurePurgeTest`: `aWriteAfterAFailedErasureSurvivesItsRollForward`,
`aRolledForwardErasureLeavesNoDreamingProposal`,
`anErasureOfAnotherSegmentNeverWaitsForARollForward`,
`anErasureNeverReadsTheJournalHoweverLargeItIs`).

**What the certificate says about the journal.** At erasure the segment's journal lines are hidden,
not yet removed or counted: `journalEntriesRedacted` is null and the response's `journal` field is
`hidden`. Once the pass has removed them it is `removed` and the certificate carries the count. A
journal that cannot remove lines (`AdmissionJournal.canRedact`, which every journal must implement)
makes the field `cannot-redact` and `complete` false at every stage. The `EXCISED` line names the
request and the number of memories erased, never a journal count.

**The epoch is never handed out twice.** A segment's next erasure epoch is one above the highest of
every durable source: the document store's own key, the ledger's completed erasures of the segment,
and the highest epoch the journal stamped on a line of it, so a journal that outlived its store (a
store restored from an older backup, or persistence off with an audit journal) cannot see its epoch
reused. The epoch is opened at the write-ahead step, before any deletion (above).

**Lock order.** The purge lock, then the segment's session exclusion, then the store's write lock,
on every path. `Memory.erase` takes them in that order; calling it while holding the segment's
exclusion is refused, and memory-server's route erases its own stores through `alsoErase`, inside
that order.

**Cost.** One rewrite of each store per pass, not per erasure: 25 erasures cost one compaction of
`memories.log`, one of `sessions.log` and one journal rewrite (`AsyncErasurePurgeTest`, counted).
Writes keep flowing during a pass: `memories.log`, `sessions.log`, `structured.log` and the journal
compact copy-on-write, taking their lock only to snapshot the live entries and, at the end, to append
what was written meanwhile and swap the files (`FileDocumentStoreTest`,
`AsyncErasurePurgeTest.writesBetweenSnapshotAndSwapCompleteAndSurvive`, which writes between a
rewrite's snapshot and its swap in the memory log, the session log and the journal;
`ErasureLeavesNoBytesOnDiskTest`, with writers posting to the vectors-backed server throughout the
scheduler's pass; `StructuredPurgeTest`, a structured session lookup during the rewrite). The vector collection's compaction
holds the collection's own writer lock while it rebuilds, so vector writes wait for that part. The
pass's duration and the writer stall it causes are not measured; the #337 timing protocol measures
them, calling `Memory.purgePending()`.

**Not reached:** backups (per the operator's retention), copies outside the data directory other
than the journal and the CANTOR receipts, and blocks a file system or SSD keeps after a file is
replaced. Per-segment encryption keys destroyed on erasure (#328) would reach those.

**Upgrading over pre-#331 receipts.** The first start after the upgrade deletes every model receipt
left in the old flat layout, the call directories at the top of `memory.server.cantor.receipts`,
because no erasure can attribute them to a segment (owner decision 2026-11-09). `segments/` is not
touched. The count is logged once at INFO, and a marker file (`.receipts-layout-segments`) stops
later starts from repeating it. A pending resume of an old receipt is lost with it; archive the
directory before upgrading if one must be kept.

### Dreaming

| Route | What it does |
|---|---|
| `POST /api/v1/dreaming/run` | Run the dreaming job over the segment now and answer with its proposal ([dreaming.md](dreaming.md)). |
| `GET /api/v1/dreaming/proposals`, `/proposals/{id}`, `/proposals/{id}/diff` | Kept proposals, one proposal, and a proposal as a diff against the segment now. |
| `POST /api/v1/dreaming/proposals/{id}/accept`, `/reject` | Accept a proposal as the segment's next generation if the segment has not moved (409 otherwise), or discard it. |

### Sessions (working memory)

| Route | What it does |
|---|---|
| `POST /api/v1/sessions/{id}/messages` | Append a turn. |
| `GET /api/v1/sessions/{id}`, `DELETE /api/v1/sessions/{id}` | Read the session (summary, turns, budget); clear it. Each turn carries its `id`, `persisted` (extraction consumed it) and `failed` (its model call failed, #296; a failed turn is kept, marked, and left out of extraction and context). |
| `DELETE /api/v1/sessions/{id}/messages/{turnId}` | Forget one turn (#278): it leaves the transcript, a memory staged from it is dropped, and the long-term memories promoted from it go through the derived-source cascade under `memory.server.derived.on-source-retired`. Reached: what this incarnation of the session promoted from the turn (the engine's `wm.sourceTurns` and `wm.sourceSession`, never a caller's `derivedFrom`), by the agent that owns the session or by the caller's own agent (so an agent forgetting a turn of a session the user opened retires its own fact), never by another agent, and a summary consolidation folded any of it into. Under `retire-exclusive` one with no supporting turn left is retired (`SOURCE_RETIRED`), one with support left and every one under `flag` is marked `staleSource`, and under `off` (the default) nothing long-term changes and they are listed as `untouched`. A compaction summary reached through a folded episode is un-folded under `flag` and `retire-exclusive` (#530): it is retired (`SOURCE_RETIRED`, naming the turn), every episode it folded that carries no forgotten turn comes back as a new version (a fresh id, metadata `unfoldedFrom` naming the folded version), and a consolidation tier re-derives a section that condensed it or a folded episode; a summary the caller edited since is un-folded as the version it replaced (#554), and the un-fold writes nothing unless every write it makes is allowed (#554); no summariser runs, and the next compaction folds the reinstated episodes again. A turn not forgotten supports what names it, including one compaction folded out of the transcript. Answers `{turnId, policy, stagedDropped, retired, flagged, untouched, downstreamRetired, downstreamFlagged, reinstated}`, `downstreamRetired` and `downstreamFlagged` being what the usual cascade then did to memories derived from a retired one and `reinstated` the un-folded episodes' new versions; every list names only memories the caller may read. A turn compaction folded away is found through what was promoted from it; 404 when the session holds no such turn, including a turn of a session that was cleared, expired or erased (forget its facts by id). Forgetting the same turn again runs the cascade again (a retry after a failure, or after the policy changed). This is retirement, not erasure: retired facts stay in history and the journal. Facts promoted before session incarnations were stamped are not reached. A memory promoted through `POST /sessions/{id}/promote` names the turn it was extracted from, and when several turns state the same claim (or the same words), in one promotion or a later one, in this session or another session of the same user and agent, the one memory names all of them (#72; a turn of another session or incarnation is recorded in engine-only metadata that no caller is shown, never in `wm.sourceTurns` or `derivedFrom`, and a restatement from another session never replaces the memory; a turn whose session has since been deleted or replaced by a new incarnation no longer supports it), provided the later turn is at least as trusted as the memory (a less trusted restatement adds no support, is journalled as `EXACT_DUPLICATE` and counted under the repetition counter, and the memory's trust is never changed; session turns are at most `REPORTED`, so once a claim has been verified to `CORROBORATED` or `AUTHORITATIVE` no later turn adds support, and forgetting the turn it came from retires the verified claim): forgetting one leaves it supported by the others (marked `staleSource` under `retire-exclusive`), and forgetting the last retires it; `GroundedExtractor` names no source turns, so its facts name every turn of their pass. `/api/v1/config` counts `sessionStagedForgottenTurn`. |
| `POST /api/v1/sessions/{id}/promote` | Extract the unconsumed turns and promote them into long-term memory through admission. With fact extraction on (`memory.server.facts.enabled`), each user or assistant turn goes to the same fact extractor a stored memory's text goes to, with the relations the caller's memory already uses, one model call per turn with no cap on how many a promotion makes (#72). Each claim it finds is promoted under the same claim key (`subject`, `predicate`) and metadata a stored memory's facts carry, under the turn's type (`episodic`) and dated by the turn, as a stored memory's facts are stored under its type and dated by its `occurredAt`; admission then supersedes an earlier claim on the same key, or queues the later one for review, by the same rules. Because session claims are `episodic`, a deployment that limits supersession with `memory.server.admission.supersede-types` (for example to `semantic`) leaves them stored beside the claim they contradict, as it does an `episodic` stored memory's facts. A turn with no claim, every turn with extraction off, and every turn when the `episodic` type's policy sets `extractClaims=false` (the document path's per-type switch, read off the type of the text being atomised) is promoted as it was said. With `memory.facts.fail-on-error`, a call that fails fails the promotion, and the turns before it stay consumed with their claims staged, so a retry asks only about the turn that failed and those after it. |
| `POST /api/v1/sessions/{id}/compact` | Fold consumed turns into the summary; 409 without a summarizer. |

### Task scopes

A coding agent's task (#292): notes staged during it are promoted through admission only if it
succeeds, and discarded, journalled, if it fails ([task-scopes.md](task-scopes.md)). Bodies are
strict. `memory.server.tasks.outcome-gate` (`MEMORY_TASKS_OUTCOME_GATE`, off by default) promotes
only a success reported by `VERIFIER` or `HOOK`; `/api/v1/config` reports it as `taskOutcomeGate`,
and the notes each kind of end discarded as `sessionStagedFailed`, `sessionStagedAbandoned` and
`sessionStagedUnverified`.

| Route | What it does |
|---|---|
| `POST /api/v1/tasks` | Open a task, or a child of `parentTaskId`; answers the task id and the `context` recalled for `contextQuery`. |
| `POST /api/v1/tasks/{taskId}/notes` | Stage a note in an open task; 404 when it is not open. |
| `POST /api/v1/tasks/{taskId}/end` | Report `outcome` (`succeeded` with an `authority`, `failed`, or none) and settle; answers the task's result. 404 when it is not open, including after an earlier end. |
| `GET /api/v1/tasks/{taskId}?userId=...` | The task's status, read without changing it: `state` (`OPEN` or `SETTLED`), `staged`, `children` (each `taskId`, `state`, `outcome`), and once settled `outcome`, `settlement` and `reason`. A settled task is reported for 24 hours after it settles. Optional `namespace` and `agentId`; 404 when there is no status, 403 for another agent's task. |

### Projection, attachments and configuration

| Route | What it does |
|---|---|
| `GET /api/v1/projection`, `GET /api/v1/projection/{path}` | The caller's scope as Markdown files (`MEMORY.md`, one file per record, the journal log, closed readings): the list, and one file ([projection-format.md](projection-format.md)). |
| `POST /api/v1/projection/sync` | The projection's write path (#15). Body: `userId`, optional `namespace` and `agentId`, and `files` (the caller's projection directory, relative path to text; empty when not yet rendered). Each edit becomes an admission with the authority `FILE_EDIT` and the file's path as writer, held to the secured store's checks; the answer is `changes` (each changed file's `path`, `recordId`, `kind`, `detail`) and `files`, the directory as it now stands. A record file listed in the sent `index.md` (or `history/index.md`) and absent from `files` is read as deleted and retracted (`retracted: listed in index.md, file missing`): the server has no render state of the caller's, so the caller vouches for the index it sends; a remote `memory sync` sends only the lines naming a file its own last sync wrote (#623). A body whose index lists more than 10 record files missing from `files` is refused with 409 before anything is written unless it carries `"allowMassRetract": true` (#623; `memory sync --allow-mass-retract` sends it). Off unless `memory.server.projection.write-back` (409 otherwise); a path other than `name.md` or `history/name.md` is 400; files that are not a projection (no projection `index.md`) are 409; more than `memory.server.projection.max-files` files (default 20000) is 413, before anything is written. `/api/v1/config` reports `projection.writeBack` and `projection.maxFiles`. |
| `GET /api/v1/okf/export` | The caller's scope as an OKF v0.2 bundle (#20), as the caller may read it: `format`, `fileCount` and `files` (relative `.md` path to text). Imported concepts go back to their own paths and keys, so importing the export into an empty segment of the same scope gives the same records ([okf-import.md](okf-import.md)). |
| `POST /api/v1/okf/import` | Import a bundle sent as `files` (relative `.md` path to text) into the caller's scope (#19), with `userId`, `namespace` and an optional `agentId`. Each concept is admitted with authority `IMPORT` (dedup, contradiction, the write policy) after the secured store's checks; the answer is the import report (`declaredVersion`, `counts`, `items`, `homeless`, `timestampWarnings`). 403 with nothing read when the scope's write policy does not admit `IMPORT`; 422, with the validator's findings as `data` (`errors`, `warnings`, `gateFindings`, `brokenLinks`, `orphans`), when the OKF validator finds errors in the bundle, and nothing of it is imported; 400 for a path that is not a relative `.md` file inside the bundle, or for paths that collide (a file that is also a directory, names differing only in case); 413 for a bundle over `memory.server.okf.max-files` files or `max-bytes` bytes, before anything is written. The records and every verification the bundle carries take the trust the server's TrustPolicy gives the source `okf-import`; when that is above `REPORTED`, only the `okf-import` `X-Trust-Credential` may import, and any other request is 403 before anything is read. `/api/v1/config` reports `okf`. |
| `POST /api/v1/attachments` | Attach a principal to another scope, `READ_ONLY` or `READ_WRITE`. A read-only attachment cannot be widened. With a data directory, attachments are kept in `attachments.log` there and survive a restart; without one they last as long as the process. `/api/v1/config` reports which (`attachmentsPersisted`) and how many attachments exist (`attachments`, a count; it names nobody). |
| `GET /api/v1/attachments?userId=&namespace=` | **Breaking change in the #489 release:** `userId` is required (400 without it), where the route used to take nothing and list every tenant's attachments. The attachments that concern the caller: its own, and those onto its own segment. The answer to `POST` lists the same; neither names another principal's attachment to another segment. |
| `GET /api/v1/partitions/{id}/members`, `GET .../members/{principal}` | The partition's ACL (`acl`, `kind`, `entries`; `acl: false` when it has none), or one entry's `role` (404 when it has none). Query: optional `namespace`. |
| `PUT /api/v1/partitions/{id}/members/{principal}` | Give an entry (a principal id or `group:<name>`) a role, `{"role": "MEMBER"}` with optional `kind` (`PERSON`, `SHARED`) and `namespace`, creating the ACL when there is none. A new ACL's kind defaults to `PERSON` for the partition named after the caller and `SHARED` otherwise; an existing ACL keeps its kind. |
| `PUT /api/v1/partitions/{id}/members` | Replace the whole ACL: `{"kind": "SHARED", "entries": {"u-mei": "OWNER", ...}}`, optional `namespace`, as a connector mirroring a channel's membership does. |
| `DELETE /api/v1/partitions/{id}/members/{principal}`, `DELETE .../members` | Remove an entry (the ACL stays, even empty, and keeps the partition closed), or drop the ACL, returning the partition to the closed default. Query: optional `namespace`. The membership routes (#459) are open to a credential that reaches the partition (its own id or its `partitions`) and holds `membership:admin` or is the partition's `OWNER`; with the server token, to every request. |
| `GET /api/v1/whoami` | What the presented credential resolved to: `identity` (`asserted` or `credential`), and under a credential `principal`, `type`, `keyId`, `tenants`, `partitions`, `agents`, `actsFor`, `capabilities`, `sources`, `authorities`, `roles`, `groups` and `clearance`. Never the secret or its digest. Under the server token there is no `principal`, since each request names its own; `tenants`, `partitions`, `agents`, `actsFor`, `capabilities`, `sources` and `authorities` are `["*"]`, `roles` and `groups` are `[]`, and `clearance` is `INTERNAL`. |
| `GET /api/v1/config` | Every setting that changes what a result means (including `maxRequestBytes`: every API request body over `memory.server.max-request-bytes` is answered 413 before it is parsed): index, embedder, stage models and their routes, profile, bind address, the origins and hosts admitted (`allowedOrigins`, `allowedHosts`; see Conventions), authentication mode, counters. Identity: `identity` (`asserted` or `credential`), `identityPrincipalsFile` (the file, or `none`), `identityReloadError` (why the last change to that file did not load, or `none`), and the caller's own `callerPrincipal` (`asserted` under the server token), `callerKeyId` and `callerTenants`. The write policy is reported as `admissionPolicy`, the default policy only (`default: admit=... supersede=...`), and `admissionPolicyOverrides`, how many segments have their own policy; `profile.admission.scopes` is the same count for the profile. No segment is named. `profileHash` covers each override's policy but not the segment it names, so it cannot confirm a guessed segment: renaming an override's segment, or moving policies between segments, leaves the hash unchanged; changing the default policy, any other profile field, or the set of override policies changes it. Two profiles that restrict different tenants the same way therefore share a hash. The boot log likewise prints the default policy and the override count. |

### MCP over HTTP

Off by default. With `memory.server.mcp.enabled=true` (`MEMORY_MCP_ENABLED`), `/api/v1/mcp` is an
MCP [Streamable HTTP](https://modelcontextprotocol.io/specification/2025-06-18/basic/transports)
endpoint serving the same tools and projection resources as the stdio server (`memory-mcp-server`,
see the README's MCP server section): one implementation registers both, so the two list the same
tool names. With the setting off the path answers 404. `/api/v1/config` reports `mcp` (`true` or
`false`), `mcpEndpoint` (`/api/v1/mcp`, or `none`) and `mcpSessions` (how many MCP sessions are open,
server-wide). The server refuses to start with the setting on and `memory.server.auth=none`, or while
`memory.server.surfaces.tools` or `memory.server.surfaces.projection` is off, since the endpoint
serves both.

It is behind the same listen address and authentication as every other route: a request without
a valid credential is 401 before the MCP transport sees it. Then:

- **Origin and Host** (DNS rebinding): the endpoint has the same check as every route,
  configured by the same `memory.server.allowed-origins` and `memory.server.allowed-hosts` (see
  [Conventions](#conventions)). A foreign `Origin` or `Host` gets 403 before the MCP transport
  sees the request.
- **Who the connection acts for**: under `auth=principals` the optional query parameters
  `namespace` and `userId` name the tenant and partition, default to the credential's one tenant
  and its own id, and are refused with 403 when the credential does not reach them. Under the
  server token (asserted identity) `userId` is required (400 without it), as on the REST routes. A
  connection URL is therefore, for example, `http://127.0.0.1:8080/api/v1/mcp` with
  `Authorization: Bearer mem_<keyId>_<secret>`.
- **Sessions**: nothing is opened until an `initialize` request; any other request without a
  session is 404. A session belongs to the credential, tenant and user that opened it: another
  credential presenting its `Mcp-Session-Id` gets 404, even one reaching the same tenant and
  partition. One credential holds at most `memory.server.mcp.max-sessions-per-credential` sessions
  (default 16); at that cap its own least recently used session is closed, never another
  credential's. `memory.server.mcp.max-sessions` (default 256) bounds the server and is shared
  fairly: when it is full, a newcomer's initialize closes the least recently used idle session of
  the credential holding the most sessions among those holding more than an equal share (the bound
  divided by the credentials holding sessions, the newcomer included) that have an idle session,
  and otherwise one of the newcomer's own; only when neither exists is it refused with 503. A
  session counts as busy only once a request's body has been read, so a slow upload does not keep
  it from being closed. An `initialize` naming a session is
  refused with 400 (it would open a second session on that session's transport). A
  session without a request for `memory.server.mcp.session-idle-timeout` (default `30m`) is closed,
  and a reload of the principals file closes every credential-bound session. A client whose
  session was closed gets 404 and initializes again, as the transport specification says.

Every tool call passes the same checks as `POST /api/v1/memories/tools/{name}` (one shared gate):
an argument the tool does not declare is refused naming it, a credential that may not write with
the `AGENT_TOOL` authority may not call the catalog, and the `userId` and `agentId` a call names
must be within the credential. Over MCP a refused call answers in the tool's channel (`isError`,
with `Not permitted: ...` or `Cannot do that: ...`) where REST answers 403 or 400. Rejected writes,
including a stale erasure epoch, also set `isError: true` and retain their `Not stored: ...`
explanation. A call naming a
`userId` other than the connection's is refused the same way, and an agent credential always acts
as its own agent. Resources are the connection's projection (`memory://<tenant>/<user>/<path>`),
and the listing follows writes.

### Optional structured interfaces

Off by default; each authenticates with its own deployment credentials when switched on.

- `/api/v1/structured/{tenant}/{subject}`: application-validated evidence and resolution envelopes
  ([structured-server.md](structured-server.md)).
- `/api/v1/guarded-structured/{tenant}/{subject}`: the same with explicit date provenance and
  resource binding ([structured-temporal-guards.md](structured-temporal-guards.md)).
- `/api/v1/cantor/{tenant}/{subject}`: document ingestion, answering and impact preview over the
  structured core.

Optional [context-budget slices](context-slices.md) select intent-dependent allocations from a
versioned local data file. The context response includes allocation diagnostics when enabled;
`/config` reports the active version, mappings, reservations and overflow order.
Tiered recall and caller-bound expansion are described in [tiered context](tiered-context.md).

### Local generation capacity

The server shares one bounded executor across local chat completions opened through `LocalModels`,
including fact extraction and the summarizer used by session compaction, consolidation and dreaming.
By default `memory.server.inference.local-generation.enabled=true`, `workers=2` and
`queue-capacity=32`. The environment aliases are `MEMORY_LOCAL_GENERATION_BUDGET`,
`MEMORY_LOCAL_GENERATION_WORKERS` and `MEMORY_LOCAL_GENERATION_QUEUE_CAPACITY`. Workers must be
between 1 and 64; queue capacity between 0 and 10000. Zero permits no waiting queue. Disabling the
budget executes completions on the calling thread, for a controlled comparison.

A full queue refuses the completion. A synchronous API that propagates the refusal returns HTTP
503. Local extraction propagates it even
when ordinary model failures are configured to fall back to storing the original text. This is an
operation boundary, not a transaction around a whole maintenance or ingestion request: work already
committed by an earlier operation is not rolled back. Optional post-admission consolidation retains
its existing failure handling and counters. Interrupted waiting callers cancel their queued
operation; an already-running kernel may finish if it does not support interruption. Model closure
waits for that model's running operation before releasing native resources.

`GET /api/v1/config` reports `localGenerationBudget`, `localGenerationWorkers`,
`localGenerationQueueCapacity`, `localGenerationActive`, `localGenerationQueued`,
`localGenerationRejected` and `localGenerationCompleted`. Completed counts include failed operations;
a batch is one operation. Active and queued counts are instantaneous observations. The test-only
record/replay route goes through this boundary too.

This bounds simultaneous chat completion operations, not the inference runtime's internal threads,
tokens, memory or CPU consumption. Worker threads request a lower Java priority; operating systems
may ignore it. Embedding, reranking, typed decisions, explicitly hosted clients and custom summarizer
beans that bypass `LocalModels` are outside this budget. No improvement to a host application's chat
latency has yet been measured, and #182 remains open for that qualification and its other criteria.
