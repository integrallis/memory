# Optional context-budget slices

The default remains single-budget context packing. Set `MEMORY_CONTEXT_SLICES` (or
`--memory.server.context.slices`) to a local UTF-8 properties file to enable explicit allocations.
`classpath:` and `file:` resources are supported; remote configuration URLs are refused. The
file is limited to 64 KiB. A positive `memory.server.context.budget-tokens` is required.

A policy has these fields:

- `version`: an operator-selected identifier, reported by `/api/v1/config` and each context response.
- `fallback`: one of `facts`, `evidence`, `history`, `recent-turns` for unmapped record types.
- `types.TYPE`: assigns a stored record type to a slice. Record metadata cannot override it.
- `shares.GENERAL`: comma-separated `slice:integer` reservations totalling 1000. Unspecified slices
  get zero. Other `shares.INTENT` entries override GENERAL for that intent.
- `overflow`: all four slice names, exactly once, in the order unused space is offered.

No production shares are supplied. Choose them as application configuration and qualify them for
the application's data. Zero disables a slice even during overflow. The heuristic intent classifier
reports TEMPORAL, ENTITY, PREFERENCE, SESSION, CONTRADICTION or GENERAL; an unspecified intent uses
GENERAL's shares. This packing policy is independent of retrieval's reranker intent gate.

The library facade accepts `Memory.builder().contextSlices(policy)` and
`packContext(principal, records, question)`. The Spring AI recall advisor accepts `.slices(policy)`.
Both delegate to `ContextAssembler`. `BudgetSlices.read(reader)` uses the same strict parser as the
server. Missing, duplicate and unknown fields are errors, as are invalid totals and overflow orders.

Slices allocate the already-recalled candidate list. They do not run extra searches, change recall's
result limit, automatically fetch recent dialogue, or synthesize facts. For example, `recent-turns`
is occupied only when the application supplies a record type mapped there. Access checks happen
before packing, so candidates and diagnostics cannot reveal unreadable records.

With slices enabled, the REST query or the advisor's existing message texts are charged first and
never truncated. Context header/profile costs precede reservations. Each slice selects a relevance
prefix, skipping entries that cannot fit even in the entire available space. Remaining space flows
in the configured order among enabled slices. Selected records retain their original global rank.
The final rendered text, including annotations, separators and footer, is measured again; trailing
records are dropped until the combined text fits. An over-budget fixed prompt is refused.

This is a text-estimator allowance, not a guarantee about a model's full chat-template, media or tool
schema token cost. Callers must reserve those additional costs separately. Spring AI preserves the
original message objects and checks the final ordered message text after injection; if it does not
fit, it sends the original prompt without recalled context.

The response's `allocation` records intent/version, total allowance, fixed-text estimate, and each
slice's enabled state, initial reservation, candidate count, binding flag and final selected count
and content-token estimate. Binding means a candidate exceeded its initial reservation; overflow
can recover it later. Disabled slices with candidates bind too. Content-token totals exclude
rendering overhead. `tokensUsed` counts the rendered recalled context only; `fixedTokens` excludes
the separating newlines. Their sum is not an exact whole-prompt count because tokenization is not
additive. The footer reports the remaining context allowance; `budgetTokens` reports the total.

The booted-server scenario `273-context-intent-slices` exercises intent selection and disabling the
policy after restart. Functional controls exercise each named slice, overflow, fixed-text refusal,
non-additive tokenization, authorization filtering and original-packer prefix parity. These controls
establish behavior, not answer-quality benefits.
