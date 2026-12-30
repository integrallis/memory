# Object-domain agreement: retrospective safety screen (#53)

Freeze the analysis before computing the domain overlaps or candidate merges. This is a
retrospective analysis of already published extraction outputs, not a new blind model trial.
No new inference, hosted calls, default change, or latency claim.

Use every final, complete 20-chunk S1 extraction artifact from
`2026-11-03-local-extraction-s1`: Qwen3 1.7B, Gemma 3 4B, SmolLM3 3B, Granite 4.1 3B,
and the bounded-context S1b results for Qwen3.5 2B and 4B. Keep each model separate.
The earlier failed Qwen3.5 attempts remain in the original record; they are not substituted
for the already-published final S1b results. Freeze all six artifact hashes in inputs.json.

Use the original chunk dump, SHA-256
`3acf2400b1545709b8ae8bca9a805d2781110f007605524972cd91277a3e574e`, with dataset revision
`7ea066982b140a19337e17e60d45d4076e042faf`. S1 covered the first 20 chunks of the 32k
context, not all eight FactConsolidation samples. This cannot complete #52's full-tail study,
measure contemporary extraction quality, or establish cross-dataset generalization.

## Labels independent of the candidate signal

Parse complete numbered source statements with the existing ground_truth.py template inventory,
frozen byte-for-byte as source-ground-truth.py so a later parser edit cannot change this record.
Normalize subjects and objects by Unicode lowercasing, replacing punctuation/underscores with
spaces, and collapsing whitespace. An extracted fact receives a source relation label only if
its complete normalized subject AND object exactly match a complete statement in its own chunk.
A fact matching more than one source relation is ambiguous and gets no label. Do not use the
extracted predicate spelling, embedding or object-domain similarity to choose the source label.

An extracted predicate is eligible only if all its unambiguous supported observations name the
same source relation, at least three distinct source statements support it, and no observation
has ambiguous source relations. Repeated copies of one source statement do not increase evidence.
Report unsupported and ambiguous facts, excluded predicates, and all denominators. Do not rename
predicates or add invented synonyms. Among eligible observed names, same source relation means
must-merge; different source relation means must-not-merge. Retain every pair and its source proof.
The source labels are template-derived and imperfect coverage is explicit; no human semantic
labels are invented to improve a threshold.

## Candidate and oracle

Reconstitute all extracted facts, including those without a source label, as separate claims in
the production Memory facade. Predicate and object strings remain exactly as the extractor
returned them. Do not apply the labeler's punctuation normalization to production object domains.
No model is involved in this replay: embedding values are irrelevant to predicate consolidation.

For each model, run the actual facade's domain-agreement preview for thresholds 0.00, 0.05,
..., 1.00. Compare the production object sets and proposed components with a separate Python
Jaccard/connected-components oracle. A/B control: installed equivalence is none and proposes no
merges. The preview must leave records and journal unchanged. Retain plans, evidence counts,
source/runtime hashes and the unchanged-state check. Existing authenticated HTTP tests must
verify the read-only surface, explicit threshold, review gate, journalled apply and revert.

Evaluate both directly signalled pairs and all pairs collapsed by the proposed transitive
components. A bridge can fuse a forbidden pair even when that pair is below the threshold.
Report must-merge recall and must-not-merge fusions at every threshold, by model.

## Decision rule and limits

A useful safety-screen threshold needs nonempty positive and negative label sets, ZERO forbidden
fusions (including transitive fusions), and at least 50% must-merge recall. Report every threshold,
not just a winner. No eligible positive pairs means insufficient coverage, not a perfect score.
No passing threshold means rejection on this observed extraction cohort; do not claim the signal
can never work. A passing screen is only a candidate for separate, held-out multi-dataset and
end-to-end CR evaluation, never approval to turn it on by default. If coverage or quality remains
insufficient for the issue's full acceptance, leave the issue open with the exact remaining work.

The local analysis has a one-hour ceiling, no provisioning, and no timing/performance comparison.
Tests use synthetic relations solely to establish label/metric correctness; their scores are
not included in the published-data result. Commit source, protocol and input hashes before
computing the published labels or overlap matrix. All failures are retained.
