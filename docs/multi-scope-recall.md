# Recall across named partitions

`POST /api/v1/memories/search` accepts an ordered `scopes` list (#476). For example:

```json
{
  "namespace": "acme",
  "scope": "ch-atlas",
  "scopes": ["ch-atlas", "ch-atlas-eng"],
  "query": "What did engineering decide about the ledger cutover?",
  "limit": 5,
  "touch": false
}
```

The first partition must match `scope` (or its legacy alias `userId`). Lists contain 1 to 64
distinct, nonblank names; `*` is refused. All partitions belong to the request's namespace.
The server resolves the authenticated reader's permission for **every** named partition before
retrieving anything, even when the first partition alone would fill the page. An unauthorized
partition refuses the whole request with 403. Membership is checked on every request. Unnamed
partitions are not queried.

Retrieval uses primary-first backfill: the first partition supplies ranked hits, then later
partitions fill the remaining slots in encounter order. Scores from separate partitions are not
blended. This preserves the existing library policy; it is not a claim that this policy improves
ranking quality. Each queried partition applies ordinary secured recall, including record
visibility, clearance, validation and agent isolation. Only the primary partition writes access
times back; `touch: false` suppresses that write-back too, while validation and isolation journals
remain active.

`offset` and the effective retrieval limit together must be at most 1000. The effective limit can
come from the selected memory type's retrieval policy. Existing type and time filters apply;
topics and entities still filter after retrieval and can therefore yield a short page. Record
identity includes the partition: two partitions may return the same `id`. With current-version
appending enabled, a historical result's current version follows it without consuming a ranked
slot, and pagination keeps that relationship within its own partition. Overflow graph-walk
narration is retained for the REST page's last slot, within the requested limit, as in
single-partition search.

With `graph-hops` enabled, one claim walk spans the explicitly selected partitions after ranked
backfill. A full primary result set does not prevent following a connected claim in a team
partition. Every candidate edge passes that partition's bound caller, clearance and agent-isolation
checks before it can seed or bridge a walk. Grant caps include ranked and walked records together.
The graph has one degree/path budget across the selected partitions; it does not multiply that
budget by the number of partitions. Unselected partitions contribute no vertices or edges.

Walk evidence retains its original partition. A narration combines newly walked claims only when
they all belong to one partition, so its `derivedFrom` IDs resolve in that partition. Evidence from
several partitions remains separate records with their original scopes; ordinary pagination then
applies, as for non-narrated expansion. No synthetic primary-partition record relabels another
partition's claims. Graph expansion adds a separate evidence budget to the library result; the
REST page still obeys its requested limit.

Omitting `scopes` retains single-partition behavior. Supplying it with `explain: true`,
`/search/explain`, `/search/replay`, or `/context` returns 400: manifests, replay and packed context
currently describe one partition.

## Erasure epochs

The response retains `Memory-Erasure-Epoch` for the primary partition and adds
`Memory-Erasure-Epochs`, a JSON object mapping each selected partition name to its epoch.
Epochs are captured before retrieval (#749). An erasure during retrieval therefore leaves a stale
token, so a subsequent derived write to that partition carrying `If-Erasure-Epoch` is refused.
The existing write header fences the **destination partition only**; it does not validate
dependencies on other partitions. Clients must not treat it as a cross-partition derivation fence.
The read and the epoch map are not an atomic snapshot across partitions.

## Embedded use and validation

`Memory.recall(SequencedMap<MemoryScope, Principal>, query, k, filter, touch)` embeds the query
once and preserves the supplied partition order. The host must authorize and bind every principal
to its partition first; the secured layer checks that all pairs belong to one tenant before any
read. Repeated bindings for the same storage partition are refused even if their agent/session
attributes differ. This API does not discover memberships or authorize an arbitrary caller-supplied map.

`MultiScopeRecallHttpTest` exercises real credential membership, revocation, refusal before access
write-back, bounds, scoped pagination and erasure races. `MultiScopeRecallTest` covers the secured
library path, including clearance and same-ID records. Enterprise scenario `61-ent-02` exercises
the packaged server's one-request project recall. These are functional fixtures, not quality or
performance benchmarks. `272-team-claim-walk-crosses-selected-partitions` covers the packaged
server's cross-partition evidence and membership revocation. No ranking-quality improvement is
claimed by these functional checks.

## Team lifecycle

A team uses an ordinary `SHARED` partition and the credential-authenticated membership and memory
routes; there is no second team store. Give each agent membership in the team partition and only
its own private partition. Use `scopes` when a request needs both. Private partitions must have
separate membership: an `agentId` filter alone is not a private storage boundary.

Whole-partition erasure opens one epoch for the team. Old records, sessions and membership are
hidden at that boundary; other teams and private partitions keep their state. Recreating a team
requires new membership. A retry with the same erasure request ID returns the existing completed
certificate and preserves that new membership and new records. Interrupted erasures resume the
original epoch, including after restart; copied old ACLs cannot revive access.

`TeamLifecycleHttpTest` exercises two authenticated agents, private and other-team isolation,
authorized and refused erasure, concurrent reads during the write-ahead window, and recreation
followed by a retry. Packaged-server scenario `269-team-erasure-retry` covers the retry regression.
These checks establish lifecycle and access behavior; they do not qualify cross-partition ranking.
