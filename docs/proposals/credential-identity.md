# Credential-bound identity, membership and authorship

Status: **proposal, with the owner's decisions of 2026-12-02 recorded in section 12.** No product
code is changed by this document. It designs the owner decisions
of 2026-12-02 on #458 (credential-bound identity) and #464 (role precedence by review), together
with the issues they unblock: #457 (one `userId` is both the asker and the partition), #459
(membership), #460 (author and author-scoped forget), #461 (event blast radius) and #388 (team
recall over several segments).

Every statement about the current code cites `path:line` as of `origin/main` at `bdc82dfa`.
Everything else is a proposal and is written as one. Where a standard is relied on (OIDC discovery,
JWKS, the RFC 8693 actor claim), it was read in the specification and has not been exercised in this
repository.

The acceptance tests are the enterprise scenarios of PR #465
(`memory-e2e/ENTERPRISE-SCENARIOS.md` on branch `test/enterprise-scenarios`): ent-02, ent-03,
ent-08, ent-15 and ent-17, each of which today carries `expectedToFail` naming its issue.

## 1. What the code does today

### 1.1 The model already separates the asker from the partition

- **The segment.** `MemoryScope(tenantId, scopeId, agentId, sessionId)`
  (`memory-api/.../model/MemoryScope.java:42-43`). `(tenantId, scopeId)` is the segment: storage
  prefix, commit unit, routing key, residency and erasure boundary (`:25-30`). `scopeId` "is
  normally the end user; for a team of agents working together it may be a project or fleet"
  (`:32-33`). `agentId` and `sessionId` are filters within a segment, not partitions (`:33-35`).
  `segmentKey()` joins tenant and scope with U+001F (`:78-80`).
- **The asker.** `Principal(id, type, tenantId, actsFor, clearance)`
  (`memory-api/.../security/Principal.java:38-39`). Its javadoc expects "Spring Security's
  `Authentication`, a JWT, or an MCP session identity" to be mapped onto it at the adapter layer
  (`:24-26`). `PrincipalType` is `USER`, `AGENT`, `SERVICE` (`PrincipalType.java`). The factories
  `Principal.user(id, tenant)` (`Principal.java:50-52`) and `Principal.agent(id, tenant, subject)`
  (`:55-58`) both give clearance `INTERNAL`. `canActFor(subjectId)` is "own id, or in `actsFor`"
  (`:65-67`). Note that `actsFor` holds *scope ids*, so the model's one asker-to-partition relation
  is "may act for this subject scope".
- **Record policy.** `AccessPolicy(visibility, sensitivity, ownerId, grants)` on every record
  (`AccessPolicy.java:35-39`), default `SEGMENT` / `INTERNAL` / no owner / no grants (`:41-42`).
  `Visibility` is `PRIVATE`, `SEGMENT`, `TENANT`, `SHARED`, all inside the tenant
  (`Visibility.java:20-32`).
- **The evaluator.** `PolicyAccessEvaluator.permits` (`memory-security/.../PolicyAccessEvaluator.java:48-66`):
  tenant mismatch denies (`:49-51`); clearance gates content except for a USER principal who is the
  segment's subject (`:53-57`); then `PRIVATE` admits the owner, `SEGMENT` admits
  `canActFor(scopeId)`, `TENANT` admits all, `SHARED` admits none, and a grant may widen any of them
  (`:58-65`).
- **Agent isolation.** `IsolationPolicy(requireAgent, requireSession, agentPrivate, grants)`
  (`IsolationPolicy.java:34-35`), open by default (`:42-44`); `AgentGrant(reader, owner, cap)`
  (`AgentGrant.java:26`). `SecuredMemoryStore.isolate` keeps another agent's memories only through
  a grant and up to its cap, journalling `GRANT_USED` and `ACCESS_DENIED`
  (`SecuredMemoryStore.java:242-298`); `ownsOrShared` / `requireOwnsOrShared` refuse an agent
  reaching another agent's memory or session (`:306-325`); `requireNotIsolatedAgent` refuses
  segment-wide operations to agents (`:332-337`).
- **Attachments.** Per principal and segment, `READ_ONLY` or `READ_WRITE`; "an attachment only ever
  narrows" (`Attachments.java:30-33`). Persisted write-through to a `DocumentStore` under the
  `attachment:` prefix and replayed on open (`:35-37`, `:58-77`, `:98-102`), keyed by
  `tenantId + U+001F + principal.id()` (`:128-130`). Enforced only on writes
  (`SecuredMemoryStore.java:389-394`).
- **The enforcement point.** `SecuredMemoryStore` is "the single enforcement point in front of
  `MemoryStore`" (`SecuredMemoryStore.java:39-44`). Every method takes a `Principal`, runs
  `requireTenant` (`:832-836`), and reads filter while targeted operations deny (`:46-48`).
  `applyEvent` requires `canActFor(scope.scopeId())` on the one segment named (`:745-753`), and
  `erase` likewise (`:793-800`).

### 1.2 The front door authenticates a token, not a principal

- `ApiAccess` holds the SHA-256 of **one** bearer token and compares in constant time
  (`memory-server/.../access/ApiAccess.java:23-30`, `:90-101`). Modes are `token` (default) and
  `none` (`:33-49`).
- `ApiTokenFilter` admits only the three health probes without a credential (`ApiTokenFilter.java:43-44`),
  answers anything else without the token with 401 and no body (`:64-84`), and lets route families
  with their own credentials (`RouteCredentials`) check those instead (`:65-71`). Its result is a
  boolean: nothing about *who* presented the token reaches a controller.
- `ApiTokens` resolves the token from `memory.server.token` (at least 32 visible ASCII characters,
  `ApiTokens.java:54`, `:99-109`) or from `<data-dir>/token` / `~/.memory/token`, generated with 256
  bits from `SecureRandom`, created `0600`, refused when group or others can read it (`:32-41`,
  `:120-178`).
- `ApiAccessConfiguration` makes this secure by default: auth `token` unless `none` is chosen, and
  `none` together with a token is refused (`ApiAccessConfiguration.java:98-122`); the bind address
  is `127.0.0.1` unless set, and also when set but blank (`:57-70`). It chose a servlet filter over
  Spring Security on purpose (`:44-47`).
- **A per-principal precedent exists.** The structured, guarded and CANTOR route families
  authenticate with deployment accounts: `Account(tokenSha256, principalId, tenantId, subjects)`
  (`structured/StructuredServerSettings.java:46-55`), "never populated from a request" (`:28`).
  `StructuredAccess.authenticate` hashes the bearer value and returns that account's `Principal`
  (`StructuredAccess.java:35-53`), and a session is opened only if
  `principal.tenantId().equals(tenant) && principal.canActFor(subject)`
  (`StructuredSessions.java:88-91`; `GuardedSessions.java:88`). Credential changes there need a
  restart (`docs/structured-server.md:7`).
- **Erasure** takes a second, opaque credential in `X-Erasure-Credential`
  (`ErasureController.java:159-162`), decided by the `ErasureAuthority` SPI, deny-all by default
  (`memory-api/.../erasure/ErasureAuthority.java:32-41`, `:117`). The `issuedBy` it certifies comes
  from the request body (`ErasureController.java:151-157`), and the erasure runs as
  `Principal.user(subjectId, tenantId)` (`:235-237`).

### 1.3 How every surface builds the principal

| surface | identity source | principal | segment |
|---|---|---|---|
| REST memories | body/query `userId`, `namespace` (default `"default"`, `MemoryApiController.java:94`, `:1292-1294`), `agentId` | `principalFor` = `Principal.user(userId)` or `Principal.agent(agentId, tenant, userId)` (`:1272-1276`) | `scopeFor` = `MemoryScope.of(tenant, userId)` narrowed by agent and session (`:1283-1290`); search `:731-733` |
| REST `/consolidate` | body `userId`, `namespace` | **none for the caller**: `consolidation.flush(scope, …)` (`:420-429`), which acts as `Principal.agent("consolidation", …)` (`consolidation/ConsolidationService.java:143`) | `MemoryScope.of(tenant, userId)` |
| REST records, journal | query `userId`, `namespace`, `agentId` | `Request.of` (`RecordController.java:187-197`) | same |
| REST sessions, tasks | `userId`, `namespace`, `agentId` | `callerOf` (`SessionController.java:257-271`; `TaskController.java:287-298`) | segment with agent and session |
| REST review, events, dreaming, OKF, predicates, projection | same three fields | user-or-agent, copied per controller (`ReviewController.java:112-116`, `EventController.java:118-123`, `DreamingController.java:248-249`, `OkfController.java:159-160`, `PredicateConsolidationController.java:71-72`) | `MemoryScope.of(tenant, userId)` (`EventController.java:123`) |
| REST forget | body `userId`, `namespace`; fields fixed (`ForgetController.java:66-70`) | `Principal.user(userId)` (`:94`, `:122`) | `MemoryScope.of(tenant, userId)` |
| REST attachments | body `userId`, `scope`, `mode`, `namespace` | `Principal.user(userId)` (`AttachmentController.java:55-62`) | `MemoryScope.of(tenant, scope)` |
| REST audit | query `tenantId`, `subjectId` | `Principal.user(subjectId, tenantId)` (`AuditController.java:74-81`, `:96`, `:151`, `:190`) | `MemoryScope.of(tenantId, subjectId)` |
| REST erasure | body `tenantId`, `subjectId`, `issuedBy` + `X-Erasure-Credential` | `Principal.user(subjectId, tenantId)` (`ErasureController.java:235-237`) | the named segment |
| REST `/tools/{name}` (the MCP catalog over HTTP) | tool arguments `userId`, `agentId`; tenant fixed by `memory.server.tenant` (`MemoryServerConfig.java:163-166`) | `MemoryTools.principal` (`memory-mcp/.../MemoryTools.java:747-752`) | `MemoryTools.scopeOf` (`:756-760`) |
| structured / guarded / CANTOR | per-account bearer digest | the account's `Principal` (`StructuredServerSettings.java:57-60`) | path `{tenant}/{subject}`, checked by `canActFor` |
| MCP stdio | process options `--tenant`, `--user` (`memory-mcp-server/.../McpMemoryServerMain.java:42`, `:221-233`); per call `userId` must equal the user (`McpMemoryServer.java:186-188`); `agentId` taken from the call (`MemoryTools.java:747-752`) | `Principal.user(user, tenant)` or an agent for it | `MemoryScope.of(tenant, userId)` |
| CLI embedded | profile/flags `tenant`, `user`, `agent`; `user` defaults to the OS user (`memory-cli/.../CliEnvironment.java:77`) | `Settings.principal()` (`Settings.java:115-119`) | the user's segment |
| CLI remote | the same settings sent as `userId`, `namespace`, `agentId` (`RemoteBackend.java:414-415`, `:547-558`) with the server token (`ServerToken.java:30-52`) | built by the server from those fields | built by the server |
| Spring AI | in-process `Memory`; `principals` function (`memory-spring-ai/.../MemoryRecallAdvisor.java:78`, `:279-293`); the auto-configured advisor binds the configured tenant and subject (`MemoryAutoConfiguration.java:97-115`) | whatever the application maps | the application's mapping |
| LangChain4j | in-process; separate `principals` and `scopes` functions (`memory-langchain4j/.../MemoryContentRetriever.java:61-62`, `:146-159`); chat memory resolves a scope from `memoryId` with no principal (`MemoryChatMemoryStore.java:80`, `:110-121`) | the application's mapping | the application's mapping |

So in the library and the adapters the asker and the partition are two values. **Only the REST
surface collapses them into one `userId`, and only the REST surface takes identity from the
request.**

### 1.4 What follows, measured by the enterprise suite

PR #465 ran each scenario against the bootJar of `65139a03`. Measured there, not here:

| scenario | issue | failure at the named step |
|---|---|---|
| ent-03 server-enforces-who-may-read-a-segment | #459, #458 | step 4: `status 200, expected 403; body contains 'hiring freeze'` |
| ent-15 offboarding-reaches-what-the-person-said-in-channels | #460 | step 3: `status 400, expected 200` (forget preview does not take `author`) |
| ent-08 role-precedence-under-a-plain-connector | #464 | step 2: `data.metadata.supersedes = '<id>', expected '<absent>'` |
| ent-02 one-recall-across-segments | #388 | step 4: `'ledger cutover happens on a weekend' is not in the top 2` |
| ent-17 one-deploy-event-reaches-every-segment | #461 | step 5: `body contains 'release-seven'` |

ent-03's third case, a Globex credential refused on Acme's namespace, "cannot be written as a step:
the server has one token for every tenant" (its YAML header comment). That step becomes writable in
slice S1 below.

## 2. Threat model

### Who calls the server

| caller | example | holds |
|---|---|---|
| **User** | a person through a UI or the CLI | their own credential, or an OIDC token issued to them |
| **Agent** | `dana-copilot`, a coding agent | an agent credential, or an OIDC token whose actor is the agent and whose subject is the user it acts for |
| **Connector** | a Slack ingestion service | a service credential that may act for an allowlist of users, in an allowlist of partitions |
| **Service** | the CI deploy hook, a privacy queue, the server's own consolidation job | a service credential with a fixed set of capabilities |
| **Operator** | whoever runs the process | the host: the data directory, the principals file, the bootstrap token |

### What each must not be able to do

1. **No caller reaches another tenant.** Today the partition holds (ent-18 passes) but one token
   reaches both tenants (#458). After: the tenant comes from the credential, and a request naming
   another is 403.
2. **No caller chooses who it is.** Today `userId`, `agentId`, `source`, `authority` and `issuedBy`
   are all request fields. After: the principal, its type, roles, groups and clearance come from the
   credential only. Request fields may narrow what the credential grants and never widen it.
3. **A user reads only partitions they belong to**: their own, those they are a member, reader or
   guest of, and records of `TENANT` visibility (guests excepted, section 6).
4. **An agent reaches no more than the user it acts for**, and within that, agent isolation and
   grants apply unchanged (`SecuredMemoryStore.java:242-337`). An agent cannot name another agent
   to inherit that agent's grants.
5. **A connector acts only for the users and in the partitions its credential lists**, and every
   write it makes records both the connector (writer) and the user it acted for (author). A
   connector is still trusted to say *which* of its allowed users spoke: the server cannot verify
   a Slack message's author. The allowlist bounds the damage; the record makes it attributable.
6. **No caller claims a trust level or authority it was not given.** Today trust is keyed on the
   request's `source`, defaulting to `userId` (`MemoryApiController.java:180-186`), so any client
   can name an authoritative source (#458). After: the sources and write authorities a credential
   may use are part of its binding.
7. **No caller writes an author.** Author fields in a request are refused, the way the trust level
   a payload claims is dropped today (`MemoryApiController.java:174-176`).
8. **A lower role cannot silently retire a higher role's decision** (#464, section 7.3).
9. **Destructive or wide operations need a capability**: erasure keeps `ErasureAuthority`
   (deny-all by default); author-scoped forget across partitions, membership administration and
   multi-segment events each need a named capability on the credential.
10. **Credentials do not leak through the server**: only digests are stored; tokens are never
    logged (as `ApiTokens.Resolved.toString` withholds today, `ApiTokens.java:69-74`); refusals
    keep the 401-with-no-body behaviour (`ApiTokenFilter.java:79-84`) and do not say whether a
    partition exists.

Out of scope: a compromised operator host, a compromised identity provider, and a connector that
lies within its allowlist (bounded and recorded, not prevented).

Admission quotas (#725) count the authenticated principal's type and id within each partition.
Multiple credential entries for that principal share a counter, so rotating keys or changing
`actingFor`, `agentId`, source or authority does not reset it. One ingest service cannot consume
another writer's allowance. Asserted identity and host work outside a request retain the
segment-owner key. The existing quota switch remains off by default; counters reset on restart.
Ingest-only exact duplicates consume quota like new text to avoid disclosing stored content.

## 3. Credential types

All three resolve to one **binding**, defined in section 4.1. They differ only in where the binding
comes from.

### 3.1 Static per-principal tokens

- **Format.** `mem_<keyId>_<secret>`: `keyId` is 12 base64url characters naming the entry, `secret`
  is 256 bits from `SecureRandom`, base64url without padding (the generator `ApiTokens` already
  uses, `ApiTokens.java:156-158`). The `keyId` selects the entry, so verification is one lookup and
  one `MessageDigest.isEqual`, rather than the loop over every account `StructuredAccess` does
  today (`StructuredAccess.java:47-50`).
- **Storage.** A principals file, `memory.server.principals.file`, operator-owned and never written
  from a request, in the same spirit as the structured accounts file
  (`StructuredServerSettings.java:28`). Each entry holds `keyId`, `secretSha256` (lowercase hex),
  and the binding fields of section 4.1, plus `notBefore`, `notAfter`, `revoked`. The file must be
  `0600`, refused otherwise, exactly as the token file is (`ApiTokens.java:120-136`).
- **Hashing.** SHA-256 of the secret. The secret is 256 bits of randomness, not a password, so a
  slow password hash buys nothing and would cost every request; this is the reasoning `ApiAccess`
  already rests on (`ApiAccess.java:26-28`).
- **Issuance.** `memory token issue --principal <id> --type user|agent|service --tenant <t> …`
  writes the entry and prints the token once. Nothing else ever prints it.
- **Rotation.** A principal may hold several live entries. Rotation is issue-new, deploy, revoke-old;
  `notAfter` bounds a forgotten one.
- **Revocation.** `memory token revoke <keyId>` sets `revoked` (the entry is kept, so the journal's
  references to it still resolve). The server reloads the file on change by atomic swap, so a
  revocation takes effect without a restart, unlike the structured accounts today
  (`docs/structured-server.md:7`). A reload that fails to parse keeps the previous table and logs the
  error; it never falls back to admitting.
- **The structured, guarded and CANTOR accounts** become entries of the same table, with their
  `subjects` read as the binding's partition allowlist. Their existing file keeps loading.

### 3.2 OIDC / JWT

- **Mode.** `memory.server.auth=oidc`, alone or together with `principals` (a deployment may run
  users on OIDC and connectors on static tokens).
- **Issuer configuration.** One or more issuers, each with `issuer` (exact match on `iss`),
  `audience` (required `aud` value), and either a fixed `tenant` or a tenant claim. The JWKS URI
  comes from the issuer's `/.well-known/openid-configuration` or is configured directly.
- **JWKS.** Cached; refetched on an unknown `kid`, rate-limited, so a stream of forged `kid`s cannot
  make the server hammer the issuer. A JWKS fetch failure keeps the last good key set until it
  expires and never admits a token it cannot verify.
- **Validation.** Signature with an algorithm allowlist (`RS256`, `ES256`, `EdDSA` by default;
  never `none`; HMAC only with an explicitly configured secret); `iss`, `aud`, `exp`, `nbf`, with a
  configured clock skew of at most 60 seconds.
- **Claims mapping**, configurable per issuer, with these defaults:

  | binding field | default claim | notes |
  |---|---|---|
  | tenant | issuer's fixed tenant, else `tenant` | a token naming no tenant is refused |
  | principal id | `sub` | stable; `email` is selectable but changes when people do |
  | type | `USER` when the token has a user subject; `SERVICE` for a client-credentials token (`sub` equals `client_id`/`azp`); `AGENT` when an `act` claim is present | |
  | acts for (agent) | `act.sub` is the agent, `sub` is the user it acts for | RFC 8693 token-exchange actor claim; read in the RFC, not exercised here |
  | roles | `roles` | mapped through a per-issuer table into the tenant's role ladder (section 7.2) |
  | groups | `groups` | used in partition ACLs (section 6) |
  | clearance | `memory_clearance` | absent means `INTERNAL`, today's value (`Principal.java:50-52`) |
  | capabilities, allowlists | a per-issuer table keyed by principal id or group | a token cannot grant itself capabilities |

- **Library.** No JWT library is on the server's classpath today (`memory-server/build.gradle.kts:14-24`).
  The proposal is Nimbus JOSE+JWT, whose Apache-2.0 license is to be confirmed at intake under the
  runtime licensing rule, used without Spring Security, for the same reasons `ApiAccessConfiguration` gives (`:44-47`).
- **The claims-to-`Principal` mapping lives in memory-security**, framework-neutral, so the server
  and an application using the Spring AI or LangChain4j adapter map claims through the same code
  (section 10).

### 3.3 A service credential that acts for users (connector)

A connector's binding carries:

- `actsFor`: the users it may act for, as ids, groups, or `*`;
- `partitions`: the partitions it may touch, as ids, prefixes (`ch-*`) or `*`;
- `capabilities`: for example `ingest`, `read`, `review`, `events`;
- `sources` and `authorities`: the trust sources and write authorities it may write under.

A request from it names `actingFor` (section 4.3). The effective reach is the **intersection** of
the connector's allowlists and the acted-for user's own reach: a connector acting for Tom cannot
read `#leadership` even if its allowlist says `ch-*`, because Tom is not a member. The single
exception is the `ingest` capability on a write: ingestion attributes a message to its speaker
whether or not the speaker is still a member (history import, a departed author), but it never
reads.

Every write stamps `writer` (the connector's id) and `author` (the acted-for user) on the record
(section 7.1), and every journal line names both.

### 3.4 The bootstrap token (today's mode)

`memory.server.auth=token` keeps working and is still the default for a fresh install
(§10.5). Under this design its one token resolves to a binding with tenants `*`, `actsFor *`,
partitions `*`, every capability, and **asserted identity**: the request's `userId`, `agentId` and
`namespace` name the principal, as today. This is today's behaviour expressed as a binding, so there
is one resolution pipeline and the legacy mode is a configuration of it, not a second code path.
`/api/v1/config` reports `identity: asserted` beside `auth: token` (`ConfigController.java:232-234`
reports `auth` and `authTokenSource` today).

## 4. The resolution pipeline

### 4.1 What a credential resolves to

Proposed, in memory-api:

```java
// Proposed; not in the code.
record Principal(
    String id, PrincipalType type, String tenantId,
    Set<String> actsFor,          // unchanged meaning: subject scopes it may act for
    Sensitivity clearance,
    Optional<String> onBehalfOf,  // the user an agent or connector acts for, if any
    Set<String> roles, Set<String> groups)
```

The five existing components keep their meaning and the existing factories keep their signatures,
so every current caller compiles unchanged. `onBehalfOf` separates "the user this agent works for"
from `actsFor`, which today does double duty as that user's segment.

The binding (proposed, memory-server) is the principal plus what the credential permits: `tenants`,
`partitions` allowlist, `actsFor` users allowlist, `agents` allowlist, `capabilities`, `sources`,
`authorities`, and `assertedIdentity` (true only for the bootstrap token).

### 4.2 Steps

1. **Authenticate.** `ApiTokenFilter` asks an `IdentityResolver` instead of `ApiAccess.admits`
   (`ApiTokenFilter.java:64-71`). Bootstrap token, principals file and OIDC are three resolvers
   behind it. Failure is 401 with no body, as today. Success puts the binding on the request as an
   attribute; the filter stays the only place a credential is read.
2. **Narrow.** A single argument resolver, `@Caller RequestIdentity`, reads the request's identity
   fields and applies the rules of 4.3. It replaces the per-controller copies of `principalFor`,
   `namespaceOf` and `DEFAULT_NAMESPACE` (13 controllers each declare `DEFAULT_NAMESPACE = "default"`,
   e.g. `MemoryApiController.java:94`, `ForgetController.java:60`, `EventController.java:52`). A
   field that would widen is 403; a malformed one is 400.
3. **Gate the partition.** For each partition the request names, membership (section 6) decides
   whether the effective principal may reach it, before any store call. A refusal is 403 and says
   nothing about whether the partition exists.
4. **Decide per record.** `SecuredMemoryStore` and `PolicyAccessEvaluator` as today, with the
   `SEGMENT` rule extended to membership (section 6.4). Agent isolation, attachments, clearance and
   write authority are unchanged.
5. **Stamp.** Writes carry `author`, `authorType`, `authorRoles` and `writer` from the principal
   (section 7.1).

### 4.3 What request fields may do

| field | in `principals` / `oidc` mode | in `token` mode |
|---|---|---|
| `namespace` (tenant) | must be one of the binding's tenants; omitted means the binding's only tenant (400 if it has several) | as today |
| `scope` (new), `scopes` (new) | names the partition(s); each passes membership | as today, `scope` aliases `userId` |
| `userId` (existing) | read as an alias of `scope`; **never** read as the principal | as today: principal and partition |
| `actingFor` (new) | only on a SERVICE binding; must be in its `actsFor` allowlist; sets `onBehalfOf` | names the asserted user: carried as `onBehalfOf`, the principal unchanged (still built from `userId` and `agentId`, as section 5 says nothing changes in `token` mode; recorded 2026-12-08) |
| `agentId` | AGENT binding: absent or its own id. USER binding: an agent in its `agents` allowlist (an agent it has delegated to). SERVICE: in its `agents` allowlist. Anything else 403, because naming an agent inherits that agent's grants | as today |
| `sessionId` | free: a filter, not a partition (`MemoryScope.java:33-35`) | as today |
| `source` | must be in the binding's `sources`; absent means the principal's id, no longer the partition id (`MemoryApiController.java:180-183` defaults it to `userId` today) | as today |
| `authority` | must be in the binding's `authorities` | as today |
| `author`, `writer`, `authorRoles`, and the same as `metadata` keys | refused, 400 | refused, 400 |
| clearance | not a request field anywhere | not a request field |
| `issuedBy` (erasure) | replaced by the principal id; a differing value is 400 | as today |
| `tenantId`, `subjectId` (audit, erasure) | `tenantId` as `namespace`; `subjectId` as `scope` | as today |

### 4.4 Every route, and what changes on it

Routes are listed by controller. "Gate" is step 3; "principal" is what the controller passes to
`Memory`/`SecuredMemoryStore` in place of today's `Principal.user(userId…)`.

| route | today | change |
|---|---|---|
| `POST /api/v1/memories` | principal and segment from body `userId` (`MemoryApiController.java:169-170`, `:258`) | principal from credential; segment from `scope`/`userId`; gate write; `source`, `authority` checked against binding; author stamped |
| `GET/PUT/DELETE /api/v1/memories/{type}/{id}` | `userId` query/body, `findOwn` in that segment (`:570-720`) | gate; principal from credential |
| `POST /api/v1/memories/search` | `MemoryScope.of(tenant, request.userId())` (`:731-733`) | gate each of `scopes` (section 9); principal from credential |
| `POST /api/v1/memories/consolidate` | no caller principal (`:420-429`) | gate as a write; capability `maintain` or partition owner |
| `POST /api/v1/memories/trunks`, `/maintenance` | `principalOf(userId)` (`:440-449`, `:831-842`) | gate; capability `maintain` or partition owner |
| `POST /api/v1/memories/walk` | `principalFor` (`:917-936`) | gate read; principal from credential |
| `GET /api/v1/memories/types`, `GET /tools` | no segment | authenticated only |
| `POST /api/v1/memories/tools/{name}` | tool args `userId`/`agentId`, tenant from `memory.server.tenant` (`MemoryServerConfig.java:163-166`) | args narrowed by the same resolver as REST fields; tenant from the binding |
| `/api/v1/memories/forget/preview`, `/apply` | `Principal.user(userId)` (`ForgetController.java:94`, `:122`) | gate; principal from credential; `author` selector (section 7.4) |
| `/api/v1/memories/predicates/consolidation` | `principalFor` (`PredicateConsolidationController.java:71-72`) | gate read |
| `/api/v1/records`, `/records/{id}`, `/records/{id}/versions`, `/journal` | `Request.of` (`RecordController.java:187-197`) | gate read |
| `/api/v1/sessions/**` | `callerOf` (`SessionController.java:259-271`) | gate; principal from credential; each turn stamped with an author (section 7.1) |
| `/api/v1/tasks/**` | `callerOf` (`TaskController.java:287-298`) | gate; principal from credential |
| `/api/v1/review`, `/review/{id}/resolve` | `principalFor` (`ReviewController.java:94-116`) | gate; resolve also checks role rank on role-precedence items (section 7.3) |
| `/api/v1/events` | `MemoryScope.of(tenant, userId)` (`EventController.java:118-123`) | gate; capability `events`; `scopes` with `events:multi` (section 8) |
| `/api/v1/dreaming/**` | `principalFor` (`DreamingController.java:248-249`) | gate; partition owner or capability `maintain` |
| `/api/v1/okf/export`, `/import` | `principalFor` (`OkfController.java:159-160`) | gate read / write |
| `/api/v1/projection/**` | `userId`, `agentId` query (`ProjectionController.java:72-100`) | gate read |
| `/api/v1/attachments` | `Principal.user(userId)` attaches anyone (`AttachmentController.java:53-62`) | capability `membership:admin` or partition owner; the attached principal is named, the caller is the credential |
| `/api/v1/audit/**` | `Principal.user(subjectId, tenantId)` from the query (`AuditController.java:74-190`) | gate read with capability `audit`; principal from credential |
| `/api/v1/admin/erasure` | runs as the subject; `issuedBy` from body (`ErasureController.java:151-157`, `:235-237`) | principal from credential with capability `erasure`; `issuedBy` stamped from it; `ErasureAuthority` still decides |
| `/api/v1/config` | `namespace`, `userId` query (`ConfigController.java:221-224`) | authenticated; reports the identity mode and, new, the caller's resolved binding without secrets |
| `/api/v1/whoami` (new) | — | the resolved binding: principal, tenant(s), allowlists, capabilities |
| `/api/v1/partitions/{id}/members` (new) | — | membership administration (section 6.2) |
| structured / guarded / CANTOR | own accounts via `RouteCredentials` (`RouteCredentials.java:21-35`) | the same accounts, resolved by the unified resolver; path `{tenant}/{subject}` checked by membership instead of `canActFor` alone |
| `/actuator/health/**` | open (`ApiTokenFilter.java:43-44`) | unchanged |

## 5. Separating the asker from the partition (#457)

**API.** Every route that takes `userId` also takes `scope`, the partition id; routes that can read
several take `scopes` (section 9). The principal never comes from either. A request naming both
`userId` and `scope` with different values is 400.

**Migration for clients that send `userId`.**

1. In `token` mode nothing changes: `userId` is still both, as today.
2. In `principals`/`oidc` mode `userId` is read as `scope`. A user's own client that sends its own id
   as `userId` keeps working unchanged: the partition is the same, and the principal is now the
   credential's, which is the same person. A connector that sent a channel id as `userId` keeps
   working too, and gains membership checks once it sends `actingFor`.
3. Responses that echo the request's `userId` keep the field and add `scope`.
4. Once every first-party client sends `scope` (CLI remote, the e2e harness, the MCP tools over
   HTTP), the docs mark `userId` deprecated. It is not removed while any shipped client sends it.

**Library.** `Memory` and `SecuredMemoryStore` already take a `Principal` and a `MemoryScope`
separately. No library signature changes for this section.

**MCP tools** keep their `userId` parameter, documented as the partition; under the HTTP route it is
narrowed like any other field.

## 6. Membership (#459)

### 6.1 The model

A **partition ACL** per segment (proposed, memory-security, no Spring):

```java
// Proposed; not in the code.
record PartitionAcl(String segmentKey, Kind kind, Map<String, Role> entries)
enum Kind { PERSON, SHARED }
enum Role { OWNER, MEMBER, READER, GUEST }
```

`entries` keys are a principal id or `group:<name>`.

| role | read | write | administer the ACL |
|---|---|---|---|
| `OWNER` | yes | yes | yes |
| `MEMBER` | yes | yes | no |
| `READER` | yes | refused, as a read-only attachment refuses today (`SecuredMemoryStore.java:389-394`) | no |
| `GUEST` | `SEGMENT` records of this partition only, never `TENANT` records elsewhere | yes, with the trust source forced to the deployment's guest source | no |

A `PERSON` partition whose `scopeId` equals a principal's id has that principal as implicit `OWNER`,
which keeps today's "a user reads their own segment" without an ACL entry per user.

### 6.2 Who administers it, and how it is stored

- **Administration**: a principal with capability `membership:admin` for the tenant (typically the
  connector, which mirrors Slack's channel membership), or the partition's `OWNER`. Routes: `GET`,
  `PUT`, `DELETE /api/v1/partitions/{id}/members[/{principal}]`. Every change is a journal line in
  that segment naming who made it.
- **Storage**: write-through to the server's `DocumentStore` under an `acl:` prefix and replayed on
  open, exactly as `Attachments` persists (`Attachments.java:35-37`, `:58-77`, `:98-102`), so a
  restart cannot widen or drop an ACL. ent-19's restart pattern gets an ACL case.
- **Erasure** of a segment removes its ACL with it.

### 6.3 Partitions with no ACL

In `principals`/`oidc` mode a segment with no ACL is reachable by its implicit `PERSON` owner and by
bindings whose `partitions` allowlist names it (a service with `*` included). Everyone else is 403.
This is closed by default (owner decision D2, section 12). In
`token` mode ACLs are not consulted, as today.

### 6.4 How membership composes with what exists

In order, every one of them must pass:

1. **Tenant wall**: unchanged (`SecuredMemoryStore.java:832-836`, `PolicyAccessEvaluator.java:49-51`).
2. **Binding allowlist**: the credential's `partitions`.
3. **Membership**: the effective principal (the user, for an agent or a connector acting for one)
   has a role on the partition, or the record is `TENANT`-visible and the principal is not a guest.
4. **Visibility** (`PolicyAccessEvaluator.java:58-65`), with one change: the `SEGMENT` case asks
   membership instead of `canActFor(scopeId)`. For a `PERSON` partition with no ACL the answer is
   the same as today. `PRIVATE`, `TENANT` and `SHARED` are unchanged, and grants still widen.
5. **Clearance**: unchanged, including the data-subject exemption (`:53-57`).
6. **Agent isolation and grants**: unchanged and applied after membership. An agent's reach is its
   user's membership, then minus other agents' private memories unless a grant covers them. A grant
   never opens a partition the agent's user cannot reach.
7. **Attachments**: unchanged; they still only narrow.

## 7. Author and role on records (#460, #464)

### 7.1 Stamping

Proposed metadata keys, written by the route from the resolved principal after the request's own
metadata is cleared of them:

| key | value |
|---|---|
| `author` | the human or agent the content is attributed to: the user for a USER, the agent for an AGENT, `onBehalfOf` for a connector |
| `authorType` | `USER`, `AGENT`, `SERVICE` |
| `authorRoles` | the author's roles at write time, from the binding (section 7.2) |
| `writer` | the credential principal that made the request, when it differs from the author |

Stamped at write time and never recomputed, so a later role change does not rewrite history. Session
turns (`SessionMessageRequest` has `role` and `content` only, `dto/SessionMessageRequest.java:31-37`)
carry the same keys, and promotion copies them onto the memories it admits, so a thread's speaker
survives into long-term memory. Consolidation and dreaming write as themselves, with `author` the
job's id; derived records keep their sources' authors in their provenance.

In `token` mode the asserted principal is stamped, labelled `authorAsserted: true`, so a record
written under asserted identity can never be mistaken for one written under a credential.

### 7.2 Where roles come from

- OIDC: the `roles` claim (section 3.2) through a per-issuer mapping table.
- Static tokens: the `roles` field of the principal's entry.
- **The ladder** is per tenant, operator configuration: `memory.server.roles.<tenant>.ladder`,
  ordered from highest, e.g. `vp > lead > engineer`. A principal's rank is its highest ladder role.
  A role not on the ladder gives no rank. No API-editable role store is built unless a deployment
  needs one (owner decision D5).

### 7.3 Precedence to review (#464, owner decision)

Supersession rules stay as they are. One gate is added beside the two that exist:

- Today, a contradicting candidate that does not out-trust the incumbent is written and returns
  `ContradictsUntrusted` (`memory-core/.../MemoryStore.java:2417-2420`); one whose authority the
  scope does not let supersede is written beside the incumbent and returns `SupersessionDenied`
  (`:2427-2433`). With the review queue on, both become `CONFLICT` items
  (`enqueueIfConflict`, `:4059-4094`). The explicit supersede path has the same two gates
  (`:5311-5317`).
- **Proposed**: after those gates, if both candidate and incumbent carry a rank and the candidate's
  is lower than the incumbent's, the candidate is written beside the incumbent, the incumbent keeps
  its validity, and the decision is a new `AdmissionDecision.RoleOutranked(candidate, incumbentId,
  candidateRank, incumbentRank)`. Same shape as `SupersessionDenied`.
- It is **always** queued as a `CONFLICT` item, whether or not the conflict queue switch is on, the
  way `queueInferred` "works whether or not the conflict queue is switched on, because the caller
  asked for review explicitly" (`:4097-4100`). The owner's decision says the contradiction goes to
  the review queue; a switch that silently turned that into "stored and ignored" would make the
  role setting mean two things.
- **Resolution**: `ACCEPT_CANDIDATE` on such an item needs a resolver whose rank is at least the
  incumbent's; `KEEP_INCUMBENT` and `DISMISS` are open to any member who may resolve. Refusals are
  403 and journalled.
- A higher or equal rank goes through the existing gates unchanged. An unranked side means no role
  gate, which is today's behaviour.
- Invalidation events are not subject to role precedence: they are authorised by the `events`
  capability, and an event is not a contradicting claim.

ent-08 today passes the speaker only in `entities`. Under this design it sends Priya's and Raj's
writes through a connector with `actingFor`, and their roles come from their bindings.

### 7.4 Author-scoped forget and erasure for offboarding

- **Forget by author** (S4) is implemented. It retires records while retaining history and bytes.
  The author selector also works across authorized partitions under `forget:author`.
- **Erasure by author** (S9, direct-record case) is available through
  `POST /api/v1/admin/erasure/records`, under `ErasureAuthority`, selecting an author and optional
  type in one named partition. Exact IDs are frozen durably before deletion; the existing purge
  pass, certificates and restore guard apply without advancing the whole partition's epoch.
  Other authors, unselected types and membership survive. The departing person's own `PERSON`
  partition can still be erased whole.
- Transitive derived copies and live consolidation tiers are covered, with copy identities frozen
  separately from the selected originals. Exact transcript source turns and engine-compacted
  summaries with complete source coverage are also covered. Affected summaries are removed as a
  whole while unselected originals remain. Engine-extracted staging with complete, unambiguous
  in-session source references is covered too, as are the author's own stamped session turns
  whether or not a record was extracted from them, with the assistant reply to each. Unstamped
  user turns, and turns another author's retained record cites, refuse. Opaque session summaries, attachments/task state,
  unproven or moved staging and unsupported deployment receipts still refuse before mutation, as do journals/reviews whose provenance is unknown. See [the REST contract](../rest-api.md) for the precise supported
  scope and refusal behavior. S9 is not a claim that every auxiliary store supports record erasure.

## 8. Events across segments (#461)

Decided (owner decision D4): it is built, as slice S8. Credential identity is what authorises it: `POST /api/v1/events` with `scopes` (a list, or `"*"` meaning every
partition the credential may write), needing capability `events:multi`, and a preview/apply pair
like forget's, so the hook sees how many claims in how many partitions it will close before it
closes any. Each partition is checked as `applyEvent` checks one today (`SecuredMemoryStore.java:745-786`),
and a refusal in any partition closes nothing anywhere.

## 9. Team recall over several segments (#388)

`MemoryStore.recall(List<MemoryScope>, …)` exists (`MemoryStore.java:4904-4941`) with no access
check and no caller in `SecuredMemoryStore` or `Memory`. Its semantics are primary-first backfill:
supplementary scopes contribute only when the primary returned fewer than `k`, and scores are not
blended across segments (`:4894-4902`). Proposed: a `SecuredMemoryStore.recall(principal, scopes,
…)` that gates every scope on membership (403 for the request if any named scope is refused, since
a named partition is a targeted operation, `SecuredMemoryStore.java:46-48`), then applies the
evaluator and isolation per record as the single-scope recalls do (`:412-467`); and `scopes` on
`SearchRequest`. Whether primary-first backfill is the right ranking for team recall is a retrieval
question to measure, not decided here. PR #465 also observed that search accepts an unknown `scopes`
field silently (ENTERPRISE-SCENARIOS.md section 3); this slice makes it a known field and refuses
unknown ones.

## 10. Compatibility

### §10.1 Embedded and library use

No server, no credential. The host application is the trust boundary, and it already passes a
`Principal` and a `MemoryScope` separately on every call. Nothing changes except that `Principal`
gains optional components with defaults. Membership and role precedence are off unless the
application installs an ACL store or a ladder.

### §10.2 MCP stdio

Identity source: the process. One server acts for one principal, `Principal.user(user, tenant)`
from `--tenant` and `--user`, and a call naming another `userId` is refused
(`McpMemoryServer.java:47-52`, `:186-188`). Unchanged. Added: an optional `--agent <id>` that binds
the agent identity, after which a call naming another `agentId` is refused; today the call's
`agentId` is taken as given (`MemoryTools.java:747-752`). Without `--agent`, behaviour is as today.
A stdio server is the user's own process over their own data, so it does not consult partition
ACLs unless one is configured on its store.

### §10.3 CLI

- Embedded backend: identity source is the profile and flags (`Settings.java:115-119`), unchanged.
- Remote backend: identity source is the token it sends (`ServerToken.java:30-52`). In
  `principals`/`oidc` mode `--user` is sent as `scope`; `--agent` is sent as `agentId` and must be
  in the token's allowlist; `MEMORY_TOKEN` may hold a JWT obtained elsewhere. A new `memory whoami`
  prints `/api/v1/whoami`. The rule that no token goes over plain `http://` to a non-loopback host
  (`ServerToken.java:47-52`) applies to JWTs too.

### §10.4 Spring AI and LangChain4j

Identity source: the host application's principal mapping, which both adapters already require or
default (`MemoryRecallAdvisor.java:279-293`; `MemoryContentRetriever.java:146-159`). The
auto-configured advisor's fixed tenant and subject (`MemoryAutoConfiguration.java:97-115`) stays the
default, documented as a single-user default. The claims mapping of section 3.2 is offered as a
framework-neutral helper in memory-security, so an application whose users arrive with a JWT maps
them exactly as the server does. `MemoryChatMemoryStore` resolves a scope from `memoryId` with no
principal (`MemoryChatMemoryStore.java:110-121`); that path is recorded here and not changed by this
proposal.

### §10.5 A fresh install stays secure by default

The default stays what #187 and #251 made it: bind `127.0.0.1`, `auth=token`, a generated `0600`
token (`ApiAccessConfiguration.java:57-70`, `:98-122`; `ApiTokens.java:32-41`). On loopback a single
person is the only caller, so asserted identity costs nothing there. New: when the bind address is
not loopback and the mode is `token`, the server warns at every start that identity is asserted
(the treatment `auth=none` gets today, `ApiAccessConfiguration.java:111-114`). A later release
refuses to start in that configuration unless `memory.server.identity=asserted` is set (owner
decision D1).

## 11. Rollout in test-first slices

Each slice starts with its failing tests. A scenario that flips has its `expectedToFail` removed;
the harness fails the build until that happens ("passing fails the build with 'remove
expectedToFail, #N is fixed'", ENTERPRISE-SCENARIOS.md lines 34-39). Where a scenario has to change
to present credentials, the assertion it makes stays the same or gets stronger, never weaker.

| slice | delivers | scenarios that flip | e2e scenarios to add |
|---|---|---|---|
| **S0** harness | a per-step `as:` actor that sends that actor's token; `RunningServer` writes a principals file from the scenario; the ent YAMLs gain actors | none (every ent scenario still passes or fails as today in `token` mode) | none; unit tests for the harness step, as `ParallelStepTest` does for `parallel` |
| **S1** resolver + principals file (#458) | `IdentityResolver`, bootstrap/principals resolvers, `@Caller` narrowing for `namespace`, `agentId`, `source`, `authority`, author keys; hot reload; `whoami`; `/config` identity block | ent-03's new tenant step (Globex credential on `namespace: acme`, 403), written in this slice now that it is expressible | ent-22 credential-binds-tenant; ent-23 request-fields-cannot-widen (`namespace`, `agentId`, `source`, `authority`, `author` each refused); ent-24 revoked-token-refused-without-restart; ent-25 token-mode-unchanged (a legacy client's full flow) |
| **S2** scope and actingFor (#457) | `scope`, `actingFor`, `userId` alias, `onBehalfOf`; the route table of 4.4 | none on its own (prerequisite) | ent-26's first half, connector-acts-for-listed-users (who a connector may name in `actingFor`); ent-27 legacy-userId-client-in-principals-mode. ent-26's "recorded as `writer` and `author`" half moved to S4 (2026-12-08) |
| **S3** membership (#459) | `PartitionAcl`, persistence, admin routes, the `SEGMENT` change, the composition of 6.4 | **ent-03** steps 4 and 5 | ent-28 guest-sees-no-tenant-visible-records; ent-29 acl-survives-restart; ent-30 membership-admin-refused-to-a-member; ent-31 agent-grant-does-not-open-a-partition |
| **S4** author stamping + forget by author (#460) | metadata keys of 7.1 on every write path including session turns and promotion; `author` in `ForgetSelector` and the preview/apply routes | **ent-15** (its step 3 is the preview with `author`; the scenario separates the personal message from the decision by `type`, and the slice confirms that selector discriminates as written; if it does not, the scenario changes as #460 itself allows, without weakening what it asserts) | ent-26's second half, connector-acting-for-a-user-is-recorded (`writer` and `author`, moved from S2 2026-12-08); ent-32 author-cannot-be-claimed-by-a-request; ent-33 forget-by-author-across-partitions (apply, then recall and `records validAt now` exclude the personal message and keep the decision, the stronger expectation the catalogue states); ent-34 thread-speaker-survives-promotion |
| **S5** role precedence to review (#464) | ladder config, `authorRoles`, `RoleOutranked`, always-queued item, rank check on resolve | **ent-08**, rewritten to send Priya and Raj through a connector with `actingFor` | ent-35 higher-role-contradiction-supersedes; ent-36 lower-role-resolver-cannot-accept; ent-37 role-from-oidc-claim (after S7) |
| **S6** team recall (#388) | `SecuredMemoryStore.recall(principal, scopes, …)`, `scopes` on search, unknown search fields refused | **ent-02** | ent-38 non-member-scope-in-team-recall-is-refused; ent-39 team-recall-applies-agent-isolation |
| **S7** OIDC | issuer config, JWKS cache, validation, claims mapping | none new (the S1-S6 scenarios rerun with JWT actors) | ent-40 jwt-expired, wrong `aud`, wrong `iss`, `alg: none`, unknown `kid` each 401; ent-41 claims-map-tenant-roles-groups. The JWKS is a static key set the harness serves on loopback; no external identity provider |
| **S8** multi-segment events (#461) | `scopes` on events, preview/apply, `events:multi` | **ent-17** | ent-42 multi-segment-event-refused-without-capability; ent-43 event-preview-counts-before-closing |
| **S9** record-level erasure by author (#460) | new erasure kind under `ErasureAuthority` | none of the five (ent-15 flips at S4) | ent-44 author-erasure-removes-bytes-and-keeps-decisions, with the purge-pass checks scenario 32 makes for segment erasure |

Order: S0 → S1 → S2 → S3 → S4 → S5, with S6 after S3, S7 after S1, S8 after S3 and S9 after S4.

Two current gaps found while writing this are filed separately and fixed in S1: `POST
/memories/consolidate` builds no principal for the caller (#473; S3 adds the partition gate), and
erasure acts as `Principal.user(subjectId)` and certifies an `issuedBy` from the request body
(#474).

Interim, before S1: `/memories/consolidate` checks the caller's principal through
`Memory.requireMayConsolidate` (2181fcf1), and erasure runs as the approver the `ErasureAuthority`
established, a service principal acting for the subject, which the certificate names as its issuer;
the body's `issuedBy` is an unauthenticated claim the authority receives (#474). The capability check
before the authority is asked still needs S1.

## 12. Owner decisions 2026-12-02

The owner answered the five questions this proposal raised, each with the recommendation it made.
They are decisions now, and the sections above are written to them.

1. **D1. Non-loopback with the bootstrap token.** From S1 the server warns at every start when the
   bind address is not loopback and the mode is `token`. A later release refuses to start in that
   configuration unless `memory.server.identity=asserted` is set explicitly, so running a shared
   server with asserted identity is a recorded decision rather than a default (§10.5).
2. **D2. A partition with no ACL in credential modes** is reachable only by its implicit owner and
   by services whose binding allowlists it (section 6.3). A connector that fails to sync a channel's
   membership fails loudly instead of exposing a private channel.
3. **D3. Offboarding.** Forget by author ships first (S4, which flips ent-15). Record-level erasure
   by author follows as S9, under `ErasureAuthority` (section 7.4).
4. **D4. Multi-segment events (#461)** are built (S8), with preview and apply and a dedicated
   `events:multi` capability, off unless a credential carries it (section 8).
5. **D5. Roles** come from identity-provider claims and the principals file first. An API-editable
   role store is built only if a deployment needs roles its identity provider cannot carry
   (section 7.2).

## 13. What this document does not decide or claim

- No measurement was taken for this document. The scenario results in 1.4 are PR #465's.
- The cost of the per-request membership lookup and of JWT verification is unmeasured; S1 and S7
  each record it against the token-mode baseline before merging.
- Ranking for team recall (section 9) is a retrieval question and is not settled here.
- Nothing here changes `GuardedMemorySession` / `StructuredMemorySession` semantics beyond resolving
  their accounts through the shared resolver.
