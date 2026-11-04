# Explicit date provenance and resource binding

`GuardedTemporalMemory` is an opt-in synchronous core with an accompanying persistent facade,
authenticated REST routes and host-bound tool definitions. It checks supplied effective-date
evidence and a fixed resource catalog. Existing lifecycle constructors, structured routes and the
legacy freeform remember/recall pipeline retain their contracts. No LLM reader or agent action runs
here; the persistent facade uses the application-provided embedder for retrieval.

The application creates one instance inside its authenticated tenant/subject boundary. It supplies
the per-key writers/resolvers/cardinality policy and an immutable `StructuredGuardContract`:

```java
var database = new ResourceDescriptor("north", "database", "production", "owner");
var contract = new StructuredGuardContract(
    "cantor-guard-contract-v1", "catalog-1", LocalDate.of(2026, 1, 1),
    Set.of("owner", "reviewer"), Map.of("db-owner", database));
var memory = new GuardedTemporalMemory(
    Map.of("db-owner", Map.of("writers", List.of("owner"),
        "resolvers", List.of("reviewer"), "cardinality", "one")), contract);
```

Every policy key has exactly one declared tuple `(entity_id, resource_id, environment, relation_id)`;
two keys cannot share a tuple. Identifiers are exact, case-sensitive application IDs. The catalog
version and contract digest appear in validation receipts and scoped query results. The application
must authenticate event sources and bind query tuples itself; merely constructing these types does
not establish principal authority or the meaning of a natural-language question.

## Effective dates

Events and review resolutions retain the lifecycle's integer day coordinates, relative to the
contract epoch, and half-open `[valid_from, valid_to)` intervals. They additionally require
`temporal_basis` with exactly `valid_from` and `valid_to` entries. Each finite bound is either:

- `{"kind":"writer_attested"}`: the event's already authenticated source must also be explicitly
  named in the contract's `dateAttestors`. Ordinary writer/resolver permission is still required.
- `{"kind":"source_span","parser":"iso-date-v1","role":"effective_from","span":
  {"start":10,"end":20,"text":"2026-01-06"}}`: offsets are Unicode code points in `text`, not
  UTF-16 code units or bytes. The exact selected substring must be a whole lexical span, a valid
  ISO calendar date, and must convert to the supplied day. Use role `effective_to` for the end bound.

The example offsets select the date in `"Effective 2026-01-06, owner Birch."`. A null `valid_to`
requires `{"kind":"open_end"}`. Open ends are permitted only for that explicit null end field.
No date is silently inferred or rewritten, and unknown parsers, roles, malformed spans, or mismatches
are retained as validation reasons. `metadata_status: "verified"` does not waive these checks.

An authorized evidence event with unresolved temporal provenance stays pending and blocks definitive
support for its bound key whenever it is visible at `known_at`; its unsupported date cannot be used to
hide that uncertainty outside an asserted interval. Unauthorized events have no review authority.
A resolution with unresolved temporal provenance is rejected and closes no review. Accepted
resolutions retain the existing bounded historical and replacement-survival rules.

These checks validate the supplied field's structure and provenance. They cannot establish that a
date mention semantically expresses an effective date rather than an announcement, quotation, or
hypothetical example. A writer attestation is an explicit trust decision. Upstream interpretation
still needs independent evaluation.

## Resource-bound retrieval

```java
var request = new ScopedTemporalQuery(
    new TemporalQuery("Who owns it?", 8, 11, 1, 4, "alias"), "catalog-1", database);
var packet = memory.retrieveScoped(request, vectors);
```

`vectors` supplies the existing ranker's vectors for the query and admitted text; the core performs
no embedding call. The exact catalog tuple selects the eligible key **before** lexical/dense ranking
and its corpus statistics. Freeform text is only a ranking hint within that scope. A recognized
key is projected even if it has only pending evidence. A tuple absent from the catalog returns empty
support with an `unrecognized` binding; a mismatched catalog version throws. The raw
`admitted_hybrid` research-control mode is unavailable through this API.

An accepted successor inherits the key's immutable descriptor even if its text is elliptical. An
optional event `descriptor_ref` must exactly equal that descriptor; a mismatch stays pending. A
missing key is never repaired from freeform text or the supplied descriptor. Only the existing
authorized, explicit, same-key accepted predecessor rule can route it for review; its content is
not admitted. The tuple is not an access-control substitute for the caller's tenant/subject boundary.

Scoped retrieval returns a reader packet: current support, review status/reasons, binding and numeric
diagnostics. It excludes historical/pending event text, raw key projections and resolution audit
records. Full canonical history remains available through explicit snapshot access; retention for
audit does not grant eligibility as answer support.

## Compatibility and evidence

Existing lifecycle inputs and snapshots continue through the original constructor unchanged. Guarded
inputs must use the new entry point and metadata contract. Exact duplicate IDs remain idempotent;
changing any retained field under an existing ID fails. A malformed batch cannot partially append.
Guarded snapshots use `cantor-guarded-lifecycle-v1`, contain the full contract, its SHA-256, ordered
canonical event data, and validation receipts. They do not preserve raw HTTP request bytes.
The persistent facade replays versioned operations and verifies the resulting receipts; no implicit
migration from legacy journals is provided. See the deployment boundary below.

Paired deterministic tests exercise valid versus unsupported dates, code-point offsets, finite end
bounds, review-resolution guards, recognized competing resources at a one-record limit, missing-key
review, and unauthorized reports. Existing lifecycle fixture tests still compare every pinned receipt,
snapshot and query, including the 234 historical configurations. These are implementation checks,
not evidence of improved reader accuracy, end-to-end agent success, or state of the art.


## Persistent facade and server deployment

Create one `GuardedJournal(documents, policies, contract)` for a dedicated document store and share
it across `GuardedMemorySession(scope, journal, embedder)` instances. Facade methods require a
`Principal`; each submitted source must equal that authenticated principal's ID. The caller owns
authentication, the tenant/subject partition, the document store, and a stable embedder. Recording
time is still caller-supplied, not an authenticated external timestamp.

The server enables this contract with `memory.server.guarded.enabled=true` and an absolute
`memory.server.guarded.config` JSON file. Legacy `memory.server.structured.enabled` must be false.
The configuration has `dataDirectory`, `policies`, `contract`, and `credentials`. Contract record
fields use Java camelCase (`catalogVersion`, `dateAttestors`, descriptor `entityId`, `resourceId`,
`environment`, `relationId`); snapshot data uses the snake_case names shown above. `epoch` is an ISO
date string. Credentials use the existing deployment-owned SHA-256 bearer accounts, never plaintext
keys in the configuration. Use a fresh data directory for this contract. These credentials, not the
server's API token (#187), authenticate the guarded and CANTOR routes; the server's token filter
checks them for `/api/v1/guarded-structured/**` and `/api/v1/cantor/**` before a request reaches
the controller, and a request without a valid one is a 401 with an empty body.

Routes beneath `/api/v1/guarded-structured/{tenant}/{subject}`:

| Method and path | Body / result |
| --- | --- |
| POST `events` | `{ "events": [...] }`, 1–256 canonical evidence records |
| POST `resolutions` | `{ "resolutions": [...] }`, 1–256 explicit review decisions |
| POST `retrieve` | `{ "query": {"question":"...","validAt":8,"knownAt":11,"k":1,"candidateLimit":4,"mode":"alias"}, "catalogVersion":"catalog-1", "resource":{"entityId":"north","resourceId":"database","environment":"production","relationId":"owner"} }` |
| GET `snapshot` | The authenticated partition's complete audit snapshot |
| GET `bindings/{declaredKey}/tools` | Tool definitions with a fixed retrieval resource |
| POST `bindings/{declaredKey}/tools/{name}` | Invoke one definition against the same authenticated state |

Direct REST resource tuples are caller-declared intent, not inferred or semantically verified from
question text. A host selects the binding endpoint before presenting tools to a model. The
`cantor_guarded_retrieve` arguments contain only `query` and its six temporal/ranking fields;
resource, catalog, principal and tenant fields cannot be added by a tool caller. The ingest and resolve tools still operate under the authenticated partition's policy; the retrieval
binding is not a second authorization boundary. Default `specs()` excludes snapshot. A host can
explicitly register the separate `auditSpecs()` tool for audit work; REST `GET snapshot` is also
explicit audit access and is not part of the reader packet. `MemoryToolSpec` is framework-neutral; this patch
does not add an MCP JSON-RPC, streaming or session transport.

Each server process locks `structured.lock`, opens `structured.log` in strict mode and enables
fsync on every write. The versioned global envelope at `structured-server-policy` makes the old
structured server refuse the journal. The guard also claims each legacy per-scope policy slot,
which makes the old direct facade refuse that bound scope; it cannot prevent old facade code from
creating a previously unbound scope in the same store. Guarded openers reject legacy/mixed journals,
changed contracts and malformed tails. This is a format boundary, not a migration.

A storage write exception fences every session sharing the guarded journal. Service does not reset
that fence or retry the append automatically. The operator must stop service, inspect the durable
outcome, close the failed backing store and reopen it; wrapping the same failed in-memory store in
a new journal is not recovery. An acknowledged append survives the tested forced-process exit and
strict reopen. These checks do not establish protection against hostile rollback, filesystem loss,
or changes to an external embedding model. The deployment should protect its data directory and
pin its embedding configuration independently.
