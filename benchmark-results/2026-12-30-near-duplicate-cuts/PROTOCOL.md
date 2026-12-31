# Near-duplicate rejection: one cut per measure (#389)

Frozen before any embedding is computed or any admission outcome is observed. Baseline production
code: origin/main `dfc9aff660f4166beca03f76507017db7e4abca3` plus this branch's split of the gate's
single threshold into a cosine cut and a Jaccard cut (owner decision on #389: two thresholds, each
with its own default measured on the admission set, both reported on `/api/v1/config`).

## Questions

1. **Defaults.** On the published admission set's dev split, which (cosine, Jaccard) pair of cuts
   best separates pairs labelled duplicate from pairs labelled not duplicate, when the actual
   `MemoryStore.admit` gate decides? Those cuts become the library and server defaults. The gate
   itself stays **off** by default whatever this finds; switching it on is an owner decision.
2. **Admission rate (#389 acceptance 4).** On the held-out split, how often does the gate at those
   cuts admit labelled contradictions (SNLI test, MQuake counterfactual rewrites), compared with
   exact-hash deduplication alone, and how often does it refuse duplicates and non-duplicates?

## Data

The cached `admission-v2.json`, SHA-256
`dd1392392e1dba6420c59fd738f8c24b27ba6e87b523d1d934ecd1b9a85e6dee`, built from published sources
(provenance, licences and label rules in its header; copied as `provenance.json` beside the 12-27
record). No new download. No source sentence is committed; rows are named by id and text SHA-256.

- **Dev (selects the cuts):** every `split = dev` row with nonempty `incumbent` and `claim` and a
  boolean `labels.duplicate`: `paws-wiki-validation` (PAWS paraphrase labels) and the dev rows of
  `mquake-cf-3k-v2` (alias = duplicate; distinct hops and counterfactual rewrites = not
  duplicate). All of them, no sampling.
- **Held out (reports only):** every `split = heldout` row with nonempty `incumbent` and `claim`
  and a boolean `labels.duplicate` or `labels.contradiction`: `paws-wiki-test`,
  `mquake-cf-3k-v2` held-out rows, `snli-test`. All of them, no sampling.
- `select_pairs.py` writes `pairs.json` (ids, source, split, labels, text hashes) from the cache
  and refuses a changed digest. It is committed with this protocol, before inference.

The 12-27 record observed outcomes on 128 held-out SNLI/MQuake rows at one shared 0.85 cut with
MiniLM. Held-out rows are not used to choose anything here.

## Embedders

- **Primary (decides the defaults):** the server's default tier, `gemma`,
  `org.modeljars.huggingface:ggml-org.embeddinggemma-300m-gguf.q8_0:3.0.0-q8_0.1`, opened with
  `ModelJarsEmbedder.open`, the call the server's embedder bean makes (no prefix; the server
  applies none).
- **Secondary (reported, decides nothing):** the server's other tier, `minilm`,
  `org.modeljars.huggingface:second-state.all-minilm-l6-v2-embedding-gguf.q4_k_m:2.0.0-q4_k_m.2`,
  the same way. Its own best dev cuts and its held-out rates at gemma's cuts are reported, to show
  whether the defaults transfer across tiers.

Local models only, offline. A model that cannot open, or a row that fails, fails the run; nothing
is skipped and no denominator shrinks.

## Gate under test

The actual `MemoryStore.admit`, fresh in-memory document / BM25 / brute-force-vector stores per
pair and configuration, both records `semantic`. `AdmissionSettings.defaults()` with contradiction
detection and the separate semantic-dedup reporting path switched off (as in the 12-27 record), so
an admitted candidate is written and a refusal can only come from the gate. Exact deduplication
stays on in every arm. Outcomes: `admitted`, `exact-duplicate`, `semantic-refusal`; anything else,
or a first record not admitted, or a stored-candidate check that disagrees with the outcome, fails
the run.

## Selection rule (dev, primary embedder)

- Grid: cosine cuts 0.50, 0.51, ..., 1.00 (51); Jaccard cuts 0.00, 0.05, ..., 1.00 (21). Every
  pair is admitted through the gate at every grid point.
- For each source s in {PAWS, MQuake}: TPR_s = refused share of duplicate pairs, FPR_s = refused
  share of non-duplicate pairs. Score = mean over the two sources of (TPR_s - FPR_s), so neither
  source's size dominates.
- Defaults = the grid point with the highest score; ties go to the higher cosine cut, then the
  higher Jaccard cut (the configuration that refuses less).
- If the best score is at most 0.05, the record reports that no cut separates the labels; the
  argmax is still the default (it is the measured best), and the gate stays off.

## Held-out arms (both embedders)

1. exact hash only (gate off);
2. gate at the selected (cosine, Jaccard) defaults;
3. gate at one shared cut of 0.85 for both (the shape before the split);
4. gate at cosine 0.85 with the selected Jaccard cut (the acceptance example's cosine).

For each arm and each source/label stratum: denominator, admitted, exact duplicates, semantic
refusals. Contradiction strata (SNLI `contradiction = true`, MQuake rewrites) give the admission
rate acceptance 4 asks for, against arm 1.

## Synthetic diagnostic (excluded from every rate)

`Jordan prefers email` then `Jordan prefers phone` (acceptance 2) and `Jordan prefers email` then
`Staging db restored Sunday` (acceptance 3): each embedder's cosine, and the outcome under arms 2
and 4. Reported as observed; it chooses nothing.

## Output and validity

`raw/observations-<tier>.jsonl` per embedder: start line (source head, corpus and pairs digests,
model coordinate and weight digest, JVM/OS, runtime JAR hashes), one line per dev pair holding its
refusal bitmap over the grid, one line per held-out pair and arm, the synthetic lines, and a
completion line with counts. `summarize.py` refuses an incomplete or inconsistent run and derives
`results.json` and `table.md`; `test_summary.py` checks those refusals. Every attempt, failed ones
included, is retained. No latency or throughput figure is reported from this shared laptop.

Report what the data says, including a null. Do not rerun, change the grid, the score, the data or
the model after observing outcomes.
