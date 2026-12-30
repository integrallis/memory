# Capped index selector qualification

Neither tested selector passes the frozen retrieval-parity gate. The cap is an opt-in navigation
constraint; retain the unlimited default and use query-driven recall to reach relevant records.
No production selector or default changes in this record. This completes #135's selector experiment
with a negative decision, alongside the exact token enforcement in #800 and compatibility in #758.

[Generated comparison](table.md) · [machine-readable summary](summary.json) · [frozen protocol](PROTOCOL.md)

The primary score is the fraction of questions for which opening the listed record links exposes
at least one native answer-bearing turn. “All” requires every labelled turn; mean recall averages
the fraction of labelled turns over questions. These are evidence-availability metrics, not answer
accuracy, index-preview sufficiency, or the official LongMemEval QA metric. Overflow pages and
search remain available, but do not earn a primary selected-index hit.

The complete labelled population in the first 125 native LongMemEval-S questions is 119 questions,
58,885 dated turn occurrences and 253 gold occurrences. All user and assistant turns are retained.
Opaque, label-independent record identities preserve repeated turns at different session dates.
Each question has its own actual MemoryStore and actual rendered projection. The two entry/token
budgets are fixed from the earlier reader-budget experiment. Line and byte ceilings also apply,
so actual link counts differ by query and selector. Both controls use each arm's actual link count:
hybrid recall uses that k; the unlimited-ID control takes its first k record links. The full
unlimited index is a coverage control, not a matched-budget retrieval competitor.

All three fresh JVM replicates agree exactly on every query, selected/recalled ID and score.
`report.py` independently reconstructs native labels, opaque IDs, dated ordering, overflow counts,
control prefixes, score arithmetic and the decision. It refuses incomplete or disagreeing runs.
The gate requires staying within two percentage points of both controls at both budgets; no
candidate passes. Repeated deterministic runs are not independent quality samples or a confidence
interval. No reader, judge, latency or deployment-performance claim is made.

## Provenance and retained failures

The accepted measured source is `63a09c3eddc7f4f62316ce6c9a1b4649175d93e7`.
[published-3/manifest.json](published-3/manifest.json) pins every compressed and uncompressed raw
file. Its receipt includes timestamps, JVM/host details, runtime classpath hashes, frozen instrument
hashes and all process exit statuses. The historical EmbeddingGemma 300m Q8_0 cache is read-only;
this is not a fresh qualification of the current inference runtime. Dataset and cache hashes,
marker identity, complete input coverage and bounded execution are in the protocol and receipts.
The Qwen3 0.6B tokenizer is the released marker pinned in the exact-index-budget record.

Two earlier attempts are preserved and excluded from scoring:

- [rejected-native-identifiers](rejected-native-identifiers/manifest.json): native `answer_` IDs
  leaked label information into stable ordering. The source audit identified this before aggregate
  scoring. Two forks finished; the third was terminated. The [opaque-ID amendment](AMENDMENT-opaque-identifiers.md)
  fixes the identity rule without changing the budgets, controls or gate.
- [rejected-collapsed-occurrences](rejected-collapsed-occurrences/manifest.json): all forks finished,
  but independent native reconciliation refused the run before scoring because the shared loader
  collapsed repeated turns at different dates. The [dated-occurrence amendment](AMENDMENT-dated-occurrences.md)
  and a failing-then-passing regression restore every native occurrence in this instrument.

No result from a rejected attempt was used to select a threshold or selector. The rejected
transports remain verified by regeneration. Their outputs must not be pooled with the accepted run.

## Regeneration

Set `MEMORY_DATASETS` to the dataset root with `cache/longmemeval-s.json`. The existing pinned fetcher
is `benchmark-results/2026-11-04-index-scale-impact/fetch-data.sh`. From this directory:

```sh
python3 test_report.py
python3 test_record.py
python3 regenerate.py
```

This verifies all retained transport hashes, the accepted measured source and frozen instruments,
then reconciles native data and writes `summary.json` and `table.md` byte for byte. It needs no model
weights, vector cache, inference or Java build. The registry makes this part of CI's external-data
regeneration check. Functional controls are not themselves benchmark evidence.
