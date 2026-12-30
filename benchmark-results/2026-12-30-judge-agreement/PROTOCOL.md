# Retrospective agreement audit of E112 / E116

This is an audit of already published verdicts, not a new model experiment. The outcomes and
original aggregate tables are already visible. No sample, threshold or winning model is selected.
Retain all three 500-question E112 replicates and both complete E116 vendor-judge files per
replicate (3,000 paired verdicts). Pin their original byte hashes before deriving this supplement.

Join every vendor verdict to the exact original E112 question id, question type, abstention flag
and official label. Refuse duplicates, missing/extra rows, non-boolean labels, changed types,
changed official labels, a different pinned input or a verdict inconsistent with the retained
raw judge output under the harness's existing parser. Require the original official judge pin.
The source receipt's requested model is not a substitute for a missing per-response resolved id.

Report the complete 2x2 agreement counts, agreement fraction, both yes-rates and delta in percentage
points for each model/replicate/type and pooled counts. The six original types are disjoint;
abstention is a separate overlapping slice, reported explicitly. No independent-sample intervals:
replicates reuse the same 500 questions. Neither judge is human ground truth. No new inference.

The gpt-4o comparison changes the prompt while holding the judge model fixed. The gpt-5 comparison
changes prompt AND model versus E112's gpt-4o labels, and cannot isolate a prompt effect. All deltas
are conditional on these retained Memory-generated answers; they cannot correct an arbitrary
vendor's table or establish leniency on that vendor's answers. No LoCoMo re-judging is supplied.
#75 remains open for the LoCoMo requirement and model-call qualification it still owes.
