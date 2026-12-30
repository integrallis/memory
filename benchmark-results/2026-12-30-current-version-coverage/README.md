# Current-version delivery under bounded context

The component gate passes, with a material small-budget limitation. All native corrections are
returned by secured recall when the switch is on. At the larger budget every old/current pair fits;
at the smaller budget no pair fits. Most smaller-budget contexts are empty, and every historical-only
context explicitly names the missing correction. An empty context is refusal, not useful delivery.
See the generated [counts](table.md) and [full summary](summary.json).

The new renderer notice is `[current version not included: <ids>]`. It names only corrections
already authorized and attached by recall. Its cost participates in the exact token budget. A record
with the same ID in another partition does not suppress the notice. Historical and derived-source
cases share the behavior; an included current record suppresses its own missing notice. No default
or recall ranking changes.

## What was measured

Every native requested edit in CounterFact (21,919) and the pinned MQuAKE-T file (1,868), with no
sampling or generated cases. The MQuAKE README's different count is recorded in the protocol;
the actual complete pinned file is authoritative for this run. On/off arms use the same immutable
records and actual SecuredMemoryStore lexical recall, with touch disabled. Native cloze prompts,
subjects, old targets and new targets supply the texts and update relation. Ordinal old/new/read
phase times are explicit test scheduling, not claimed real-world correction dates.

The actual Qwen3 0.6B tokenizer counts the complete ContextAssembler output with its default
header. Budgets are fixed at 128 and 512 tokens. Across all three fresh JVMs:

- Recall with the switch on returns the exact current successor for every baseline historical hit.
- At 512 tokens all 23,787 cases carry both records; no budget is exceeded.
- At 128 tokens, 173 cases carry only the historical record with an explicit missing-correction
  warning, and 23,614 are empty. No pair fits, and no unflagged historical-only context is delivered.
- The off control retains the historical record without fetching its successor. It is an observable
  disabled feature, not a failure of the enabled contract.

This is correction-delivery and rendering conformance on native data, not extraction quality,
retrieval quality on a crowded corpus, model editing, reader accuracy, latency or a recommendation
for the smaller budget. CounterFact changes are deliberately counterfactual. Unused constructor
vectors do not participate in retrieval. The earlier owner requirement to measure LongMemEval
knowledge-update and MemoryAgentBench conflict resolution **before changing the default** remains;
these component results do not qualify that change. The switch remains off by default.

## Evidence and reproduction

[PROTOCOL.md](PROTOCOL.md) was frozen with tested source
`6e39b202c55a58a6f86475e744460dcb007fbb3b` before execution. The earlier draft demanded inseparable
pairs, but the issue explicitly permits failure or a flag when a correction cannot fit. That draft
was corrected before source freeze or any published-data run. No gate or budget changed after
observing outcomes.

[published-1/manifest.json](published-1/manifest.json) pins every raw and compressed file. The
receipt records source, runtime/instrument hashes, JVM/host details, population and all process
exits. The three full per-case outputs agree exactly. `report.py` independently reconstructs native
identities and text hashes, checks every arm and packing partition, rebuilds each rendered context
from the native text and fixed framing, and matches its full output hash. It also reconciles all
metrics and the decision. Repetition is deterministic conformance, not independent quality samples.

The native files remain external; [sources.json](sources.json) records their origins and hashes.
To regenerate without models, vector caches, inference or Java, set `MEMORY_DATASETS` and run:

```sh
python3 fetch_data.py
python3 test_report.py
python3 test_record.py
python3 regenerate.py
```

The fetcher refuses changed cached or downloaded bytes. The CI registry verifies that regeneration
produces byte-identical summaries. Functional controls cover corruption, wrong identities, missing
cases/attempts, changed source, wrong annotations and overflow; they are not benchmark observations.

Surface validation includes the existing secured on/off HTTP suites and booted-server scenario
252. The added bounded-context HTTP regression observes the missing-correction notice and exact
budget on the served response. Core regressions cover derived sources and equal IDs in another
partition. The published-data arm does not replace those security and surface tests.
