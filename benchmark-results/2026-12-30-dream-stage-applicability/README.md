# Dream stage proposal applicability

The four heuristic stages now have separate, reproducible proposal counts on native published
dialogue. This qualifies proposal structure and applicability, not applied-memory or reader quality.
The stages remain off by default. The generated [table](table.md) separates every stage and the
combined pipeline; [summary.json](summary.json) retains complete counts and replicate receipts.

## Observations and limits

Three fresh JVMs produced identical observations on every native turn in the first 125
LongMemEval-S cases (61,975 turns, 6,001 sessions) and all 10 LoCoMo conversations (5,882 turns,
272 sessions). The six arms share each immutable snapshot: off, each of four stages alone, and
all four in production order. These are raw turn records, not extracted facts or an admitted store.

- LongMemEval: duplicate merge proposes 216 supersessions; stale invalidation proposes one change;
  verification backfill proposes none; standalone pattern notes proposes 286 additions.
- The combined LongMemEval pipeline proposes 216 supersessions, one invalidation and 210 pattern
  notes. Its conflict checks filter proposals, so standalone counts must not be added to predict it.
- LoCoMo: only pattern notes proposes changes, with 29 additions in both standalone and combined
  arms. Every off control proposes nothing.

The zero verification count supplies no evidence of verification quality or ineffectiveness.
The heuristic requires a later exact-text confirmation marker. Native session timestamps give
all turns within a session the same time, so this experiment cannot exercise within-session temporal
confirmation or retraction. Text-match counts do not establish semantic correctness. Pattern notes
can also repeat conversational boilerplate; their usefulness is not judged here. No proposal is
accepted or applied. Issue #31 still owns the dreamed-store versus raw-store reader experiment.

Preflight found five blank LongMemEval turns, which remain in the input. A functional regression
reproduced empty text matching unrelated transcripts and generating vacuous pattern notes. The
candidate excludes blank sources from pattern notes before measurement; no sample, threshold or
stage was changed after observing proposal counts.

## Evidence and reproduction

[PROTOCOL.md](PROTOCOL.md) was frozen at source
`92d64ca839ce8679b871fd8e6886df30409abdfa` before execution. All three process exits, exact source,
JVM/platform, instrument and runtime hashes are retained in [published-1/](published-1/).
The manifest checks both raw and compressed bytes. The native dialogue and prepared input remain
external; only occurrence IDs, content hashes, counts and proposal structure are published.
LoCoMo's source is pinned in `fetch_data.py`; licenses and source URLs are recorded in
`memory-bench/harness/locomo_protocol.json` and `lme_protocol.json` (CC BY-NC 4.0 and MIT respectively).

`report.py` independently reconstructs native occurrence IDs, input hashes and full population;
checks every selected stage, operation, target, survivor, record citation and transcript span;
reconstructs pattern-note content hashes from native dialogue; and requires exact replica agreement.
This is structural reconciliation, not an independent semantic judge. Functional corruption tests
are controls, not published-data observations.

From this directory, with `MEMORY_DATASETS` pointing to the external dataset repository:

```sh
python3 fetch_data.py
# LongMemEval is fetched by benchmark-results/2026-11-04-index-scale-impact/fetch-data.sh.
python3 test_report.py
python3 test_record.py
python3 regenerate.py
```

CI verifies regenerated summaries byte-for-byte. The server reports the four named switches and
`dreaming.stagesEvidence = proposal applicability measured; reader quality unmeasured` on `/config`.
Existing core ablation, secured HTTP and booted-server on/off scenarios exercise the switches;
those behavioral fixtures complement this native-data record.
