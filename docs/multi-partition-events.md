# Previewing events across partitions

A deploy hook can retire the same stale deployment claim in several channels with one reviewed
plan. Enable `memory.server.events.enabled` and give its credential `events:multi`, the required
partition grants and membership, an allowed ingestion source, and the event's write authority.
Multi-partition events require credential identity; the bootstrap token does not enable them.
The existing single-partition `POST /api/v1/events` route keeps its contract.

First, `POST /api/v1/events/preview`:

```json
{
  "namespace": "acme",
  "scopes": ["ch-atlas-eng", "ch-atlas"],
  "source": "ci",
  "subject": "payments service",
  "predicate": "deployed-from",
  "reason": "SUPERSEDED",
  "authority": "HOOK",
  "reference": "deploy-123"
}
```

The response's `data` contains an opaque `previewId`, `partitions` (each with `scope`, `ids` and
`total`), and the overall `total`. A successful preview changes no claims. Subject and predicate
keying match the single-partition event route; a predicate containing `*` is a pattern against
stored keyed predicates. Optional `occurredAt` supplies the event's valid time; otherwise the
preview time is used. Optional `agentId` is narrowed against the credential.

`scopes` may instead be `"*"`: enumerate existing partitions in this tenant and select those
where the credential has write membership. Inaccessible partitions are omitted without naming
them. Explicit lists refuse an inaccessible partition. Every selected partition still passes
record write permissions, attachment and agent-isolation checks; a refusal prevents the plan.
Lists must be nonempty and distinct. A preview allows at most 64 selected partitions and 1,000
matching source records; narrow the selection when it exceeds either bound.

After checking the affected set, `POST /api/v1/events/apply`:

```json
{"namespace": "acme", "previewId": "the-id-from-preview"}
```

The apply accepts no replacement scope list, event fields, ids or authority. It uses the plan
held by the server, bound to the credential's principal and tenant. Another principal or tenant
cannot use or consume it. Key rotation for the same principal can use it only if the replacement
credential still has the required capability, partition membership, agent, source and authority
grants. All record permissions and attachments are checked again.

Before closing any claim, the facade compares every partition's generation state and erasure
epoch and checks every matching record under one store write-lock hold. A changed partition
returns 409; a permission refusal returns 403; neither closes claims in any partition. Read-only
access touches do not invalidate the state comparison. The apply records its own transaction
time while preserving the event's valid time. It refreshes affected summaries and trunks after
releasing the lock. Claims are retired, never deleted; history remains available.

Plans are one-shot, expire after ten minutes, and disappear on server restart. The server retains
at most eight plans per principal and tenant, and 128 overall; a full registry returns 429 without
evicting another caller's plan. An apply attempt by the owner consumes its plan, including a
refused or stale attempt, so preview again before retrying. An unknown, expired, reused or
wrong-owner id returns the same 409 response.

The all-or-none guarantee covers permission and stale-state refusals. The underlying stores do
not provide a durable cross-partition transaction: an I/O failure during mutation can leave a
partial commit. Inspect the claims and journal and take a new preview after recovering storage.

Scenario `76-ent-17-one-deploy-event-reaches-every-segment.yaml` runs the credentialed preview,
capability refusal, non-mutating count, apply and replay behavior against the packaged server.
HTTP tests additionally cover revoked membership, stale state, ownership, wildcard selection,
asserted identity, disabled events and malformed requests. Registry tests cover capacity and
expiry without waiting on wall-clock time.
