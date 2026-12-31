# Near-duplicate rejection: a cosine cut and a Jaccard cut (#389)

The gate's single threshold is split into an embedding-cosine cut and a word-set Jaccard cut. Their
defaults come from the [frozen protocol](PROTOCOL.md): every published dev pair through the actual
`MemoryStore.admit` gate at all 1,071 grid points, with the server's default embedder.

**Defaults: cosine 0.97 (measured), Jaccard 0.50 (a tie-break, not a measurement).**

- **Cosine 0.97 is measured.** It is the best cosine cut on dev for gemma: score 0.4223, the mean
  over PAWS and MQuake of the refused share of duplicates minus the refused share of
  non-duplicates. The next best cut, 0.96, scores 0.4075. MiniLM's best is also 0.97 (0.3272,
  against 0.3073 at 0.96).
- **Jaccard 0.50 is not measured.** At cosine 0.97, every Jaccard cut from 0.00 to 0.50 (11 grid
  points) scores exactly the same on dev, for gemma and for MiniLM alike, so dev cannot
  distinguish any cut in [0, 0.5]. The value 0.5 comes from the protocol's pre-registered
  tie-break, "the higher Jaccard cut" ([PROTOCOL.md](PROTOCOL.md)). MiniLM landing on 0.5 is the
  same tie resolved the same way, not independent agreement.

`results.json` lists the tied cuts as `jaccardCutsTiedAtThisCosine` and the next-best cosine as
`runnerUpCosine`. The gate itself stays **off** by default. Generated tables: [table.md](table.md);
machine-readable: [results.json](results.json).

## What the held-out split says (gemma, 2,800 pairs, all of them)

At the selected cuts, against exact-hash deduplication alone (which admits everything except one
PAWS pair that is an exact duplicate):

- **Contradictions (acceptance 4).** SNLI contradictions: 400/400 admitted. MQuake counterfactual
  rewrites: 399/400 admitted (1 refused). The gate at the selected cuts almost never keeps a
  contradiction from the adjudicator.
- **Duplicates.** MQuake alias duplicates: 156/400 refused (39.0%). PAWS paraphrases: 261/400
  refused (65.3%), but PAWS non-paraphrases are refused at 192/400 (48.0%). The gate separates
  PAWS's adversarial word-swap pairs only weakly; this is a property of the data, which holds high
  lexical overlap constant.
- **The old shape, one cut of 0.85 for both:** 27.0% of aliases refused, 68.3% of PAWS
  non-paraphrases refused, 1.25% of rewrites refused.
- **Cosine 0.85 with the selected Jaccard cut** (the acceptance example's cosine): 46.25% of MQuake
  rewrites refused (185/400), 97.5% of PAWS non-paraphrases refused. That is the MemClaw failure
  the issue cites: at that cut the gate swallows contradictions before adjudication.

## #389's acceptance items, as measured (owner decision: close on this record)

- **AC1, `NearDuplicateAdmissionDecision.fromThreshold(t)`:** not added. The three-argument
  `AdmissionSettings.withSemanticNearDuplicateRejection(enabled, cosine, jaccard)` replaces it,
  because one `t` cannot serve two measures on different scales.
- **AC2, `Jordan prefers email` refuses `Jordan prefers phone` at t = 0.85: not met with real
  embeddings.** The pair embeds at cosine **0.8477** with gemma and **0.7504** with MiniLM, both
  below 0.85, so it is admitted at that cut whatever the Jaccard cut is (their overlap is 0.5). It
  is met only with controlled vectors at cosine 1.0 (`theIssueExampleIsRefusedAtCosine085`).
  Lowering the cosine cut to where the example would be refused is harmful: at cosine 0.85 the
  gate already refuses 185/400 (46.25%) of MQuake's held-out counterfactual contradictions before
  adjudication, the MemClaw failure the issue cites.
- **AC3:** `Staging db restored Sunday` is admitted in every arm, with either embedder.
- **AC4:** the held-out admission rates above, against exact-hash.
- **AC5:** the gate runs in `MemoryStore` after exact deduplication and before contradiction
  detection.

The two examples are synthetic diagnostics and are in no rate.

## Limits

One dev split, two published duplicate sources, one seed-free deterministic run per embedder. The
selection is a grid argmax of a balanced score, not a cost-weighted operating point; a deployment
that values refusing duplicates over admitting non-duplicates would choose differently. MiniLM's
held-out rows use gemma's cuts. Nothing here measures downstream recall or reader accuracy, or
latency: the laptop was shared (load averages 50 to 450), which affects only elapsed time.

## Provenance and reproduction

- Protocol, selector and `pairs.json` were committed before inference, as "docs: freeze the
  near-duplicate cut selection protocol and pairs before inference (#389)" (`77c589b37` when
  made). Gemma ran from source `32efd626` ("feat: separate cosine and Jaccard cuts..."), MiniLM
  from `fe79d5d7` ("fix: read the admission settings once in /config", which changes only that);
  the start lines record those heads. The branch was later rebased onto newer main, which changes
  the hashes but, per `git range-diff`, not those patches.
- `admission-v2.json` SHA-256 `dd1392392e1dba6420c59fd738f8c24b27ba6e87b523d1d934ecd1b9a85e6dee`
  (its provenance header is retained beside the 12-27 record).
- Gemma `org.modeljars.huggingface:ggml-org.embeddinggemma-300m-gguf.q8_0:3.0.0-q8_0.1`, weights
  `b5ce9d77…0d63`; MiniLM `…all-minilm-l6-v2-embedding-gguf.q4_k_m:2.0.0-q4_k_m.2`, weights
  `2ec4cee2…55e6`. Offline, through `ModelJarsEmbedder` as the server's bean uses it. Java 25,
  macOS x86-64; runtime JAR hashes in each start block.
- [raw/](raw/) holds every observation (dev refusal bitmaps, held-out outcomes per arm, synthetic
  rows) and the Gradle logs, home paths scrubbed with `home_paths.py`. No source sentence is
  committed.
- `python3 summarize.py` re-derives the selection from the bitmaps independently of the
  instrument's own selection line, validates every row, and fails if `AdmissionSettings`,
  `MemoryServerConfig` or `application.yml` carry other defaults. `python3 test_summary.py` checks
  its refusals. Both are registered in `benchmark-results/regeneration.json`.

To rerun (new output paths; gemma first, MiniLM reads its completed selection):

```sh
./gradlew :memory-bench:nearDuplicateCutsSweep -PreleasedArtifactsOnly=true \
  -PadmissionCommit=<head> -PadmissionCorpus=<datasets>/cache/admission-v2.json \
  -PadmissionTier=gemma -PadmissionOutput=$PWD/build/cuts-gemma.jsonl
./gradlew :memory-bench:nearDuplicateCutsSweep -PreleasedArtifactsOnly=true \
  -PadmissionCommit=<head> -PadmissionCorpus=<datasets>/cache/admission-v2.json \
  -PadmissionTier=minilm -PadmissionOutput=$PWD/build/cuts-minilm.jsonl \
  -PadmissionPrimary=$PWD/build/cuts-gemma.jsonl
```
