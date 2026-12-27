# Near-duplicate admission: frozen labelled comparison (#389)

Frozen before running the model or observing admission outcomes. Baseline production code:
`01229111d41f468688114fa1703772a4ddfada0a`. This is a bounded diagnostic of the shipped gate,
not a threshold search, model comparison, latency benchmark or qualification of a new default.

## Question and arms

How many labelled contradictions does the optional near-duplicate gate refuse before any
contradiction adjudication? Compare exact-hash deduplication alone with exact-hash plus the
shipped semantic gate at 0.85. Both arms use fresh stores for each incumbent/candidate pair,
the same real embeddings and the same semantic record type. Disable the separate semantic-dedup
reporting path and contradiction detection in both arms so an admitted candidate is actually
written; this measures the prefilter alone, not supersession accuracy. No labelled subject/predicate
is fabricated. Keep the normal governor disabled, as in the existing gate integration tests.

The gate currently requires both vector similarity and word-set Jaccard >= 0.85. Do not change
that implementation, lower a threshold, lengthen examples, or select another model after results.
Keep the optional gate disabled by default regardless of this diagnostic's result.

## Data and fixed sample

Use the existing cached `admission-v2.json`, SHA-256
`dd1392392e1dba6420c59fd738f8c24b27ba6e87b523d1d934ecd1b9a85e6dee`.
Retain its provenance header. Use only `heldout` rows with nonempty incumbent/claim and boolean
contradiction labels from `snli-test` and `mquake-cf-3k-v2`. Within each source/label stratum,
sort by SHA-256 of UTF-8 `memory-389-v1\n` followed by row id; take the first 32 (128 pairs total).
Refuse missing strata or fewer than 32 rows. Commit selected ids before inference.

SNLI's label is the published contradiction annotation. MQuake's positive label identifies a
counterfactual rewrite; its negative pool includes aliases and distinct hops. These are different
constructs and must be reported separately. Do not pool them into a general contradiction accuracy.
No new data downloads, external model services, paid readers, or VPS allocation.

## Model, runtime and validity

Use cached `org.modeljars.huggingface:second-state.all-minilm-l6-v2-embedding-gguf.q4_k_m:2.0.0-q4_k_m.2`,
offline, with its actual native backend, Models 0.5.27 / ModelJars 0.1.85 / Vectors 0.1.50.
Record marker/model identity, weight digest, source head, JVM/OS and resolved artifact hashes.
A missing model/backend or failed row is a failed run, never a skip or smaller denominator.
No latency/throughput claim from the shared local host.

## Output and decision rule

For each arm and each source/label stratum, report the denominator, admitted count, exact-duplicate
count, semantic-refusal count and any unexpected outcome. Retain per-row ids, input text hashes,
label, arm and actual admission outcome; do not commit the source sentences. Unexpected outcomes
or a changed first-record admission invalidate the comparison. Retain all failed attempts.

Report the exact issue example separately as a synthetic functional diagnostic, excluded from
labelled rates: `Jordan prefers email` / `Jordan prefers phone`. Its word-set Jaccard is 0.5,
so the current 0.85 gate cannot satisfy AC2 even with embedding similarity 1.0. This experiment
does not waive that criterion or close #389. Report unchanged or negative results as observed;
do not rerun or tune to manufacture a rejection rate.
