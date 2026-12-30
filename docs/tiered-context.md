# Tiered context and scoped expansion

`POST /api/v1/memories/context/tiered` and MCP `memory_context` fit each recalled candidate at the
highest enabled tier that fits: full text, a current stored summary, then a pointer. Required IDs
must belong to the readable candidate set and fit at full size; otherwise the request fails.
They are placed first. The remaining candidates retain their recall order. This is an explicit,
off-by-default route; ordinary `/context` and framework recall injection keep their configured
packing policy. Intent budget slices, when enabled for ordinary context, do not partition this
separate tiered route.

Enable a positive context budget and choose each switch explicitly:

```sh
MEMORY_CONTEXT_BUDGET_TOKENS=512
MEMORY_CONTEXT_TIERS=true
MEMORY_CONTEXT_TIER_SUMMARIES=true
MEMORY_CONTEXT_TIER_POINTERS=true
MEMORY_CONTEXT_TIER_EXPAND=true
```

The server's budget uses its existing four-characters-per-token estimator. It includes all rendered
headers, IDs, provenance, correction notices and the expansion handle. It does not reserve space for
the caller's question, chat template or other messages. A tokenizer-specific application can use
`TieredContextAssembler` with its own estimator. Expansion is a separate tool response: its full
content is additional cost, not part of the initial-context ceiling. The client must budget that
response before adding it to a model's conversation.

`/api/v1/config` reports `contextTiers`, `contextTierSummaries`, `contextTierPointers`,
`contextTierExpand`, `contextBudgetTokens`, `contextWindowMaximum` and `contextWindowLifetime`.
No summary generator or model is selected by these switches.

## Store a derivative

An authorized REST create or update may include these four metadata fields on any memory type:

```json
{
  "contextSummary.text": "A shorter representation of the source",
  "contextSummary.sourceHash": "<full lowercase SHA-256 of the exact UTF-8 source text>",
  "contextSummary.model": "<producer model identifier>",
  "contextSummary.promptVersion": "<producer prompt version>"
}
```

These are asserted producer provenance, not trust or authority. All four fields are required and
the supplied hash must match the request's full `text`. An explicit summary keeps its source whole
instead of running fact extraction. Unrelated metadata keys remain restricted to the declared
agent-type fields. Applications using the Java facade can merge `StoredContextSummary.metadata()`
into an authorized source write.

Changing source text without regenerating its summary makes the old summary unavailable. Packing
falls back to full text or a pointer. Updates preserve omitted metadata fields; clear all four
summary fields together to remove a derivative. A partial derivative is refused. The source's
computation attestation marks full text only; it does not attest a supplied summary's fidelity.

## Recall and expand

A tiered REST request takes `userId`, `namespace`, `agentId`, `query`, `limit`, `requiredIds` and
`touch`. It is a current-state recall route; historical-query and unknown fields are refused.
The result contains `context.text`, exact estimator cost, entry IDs with their selected tiers,
dropped readable IDs, and an optional `windowId`/`expiresAt`. MCP returns that same packed text,
including its window handle. Both clients use the same backend and can open an issued window
when their authenticated principal and requested scope are identical.

REST expansion is `POST /api/v1/memories/context/expand` with `userId`, optional `namespace` and
`agentId`, `windowId` and `memoryId`. MCP `memory_expand` takes `userId`, optional `agentId`,
`windowId` and `memoryId`. It returns full content only if that ID was issued in the caller's
current window, its content and lifecycle state are unchanged and it remains readable. Unknown, unissued,
expired, revoked, erased or unreadable records share REST 404 / MCP `No such memory.` behavior.
A changed credential/principal cannot reuse the previous principal's window.

A new context replaces the caller's previous window in the same scope, including an empty context.
Windows are bounded, expire, contain only IDs, content hashes and lifecycle state, and are lost on restart. Configure
`MEMORY_CONTEXT_MAX_WINDOWS` (default 1000, maximum 10000) and `MEMORY_CONTEXT_WINDOW_LIFETIME`
(default PT5M, maximum PT1H). They are process-local: a deployment with multiple server processes
must route a window's later calls to the issuing process. A window grants no new access rights;
every expansion checks current authorization again.

When current-version coupling is enabled, the facade recomputes its marks from readable stored
records. If a correction is reduced to a pointer or summary, the historical record still says its
full correction was not included. All such notices participate in the initial budget.

The PII policy also inspects the stored summary text and its displayed producer labels. Rejection
refuses the write before embedding; annotation raises the entire source record's sensitivity.
Redaction removes all summary fields when PII is found in the source or derivative, rather than
silently claiming an edited derivative still matches an edited source. Existing secret redaction
also applies to these metadata values. Producer provenance remains an assertion, not verification.

The shipping switches have functional REST, MCP, isolation, stale-summary, expiry and budget
coverage. Published-data qualification is separate; this mechanism does not establish that a
summary is faithful, that pointers help an agent choose expansions, or that reader answers improve.

The [native-session qualification](../benchmark-results/2026-12-30-tiered-context/README.md) reports all six arms on LongMemEval and LoCoMo. Actual-token overruns and additional expansion costs are substantial; the default character estimate is not a hard model-token ceiling.

`/config` explicitly reports `contextTierEstimator` and `contextTierBudgetScope`, so clients can distinguish the initial character-estimated ceiling from additional full-source expansion cost.
