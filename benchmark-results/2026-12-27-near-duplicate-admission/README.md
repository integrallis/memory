# Near-duplicate admission at the issue's 0.85 threshold

The optional gate rejected none of the 32 labelled contradictions in either published-source
sample. Both arms admitted all of them. It refused six MQuake alias pairs; those pairs are labelled
non-contradictory duplicates by that dataset's alias rule. The exact-hash arm admitted every pair.
See the generated [counts and rates](table.md) and [machine-readable results](results.json).

This is one frozen diagnostic, not a general contradiction-detection score. The datasets represent
different constructs: SNLI premise/hypothesis contradictions and MQuake counterfactual rewrites.
The sample is small, and no paid reader, downstream answer scoring or latency measurement ran.
The result supports no change to the disabled default and does not establish that the gate can
never reject a contradiction. No threshold, wording, sample or model was tuned after observation.

The issue's synthetic `Jordan prefers email` / `Jordan prefers phone` example was admitted by
both arms as well. It is excluded from the labelled rates. Its word-set overlap is 0.5, below
the configured 0.85 overlap requirement, regardless of embedding similarity. **#389 remains open:**
the measured comparison addresses its missing labelled experiment, but does not satisfy or waive
the exact example or required API acceptance.

## Frozen setup and evidence

- [Protocol](PROTOCOL.md) and [selected ids](sample.json) committed before inference in
  `2f2f00b41`; instrument and production tree `3990cfbc5b0c2c221f538ce28c88bc387ab3634d`,
  based on main `01229111d41f468688114fa1703772a4ddfada0a`.
- Cached admission-v2 SHA-256 `dd1392392e1dba6420c59fd738f8c24b27ba6e87b523d1d934ecd1b9a85e6dee`;
  source revisions, licenses and label derivations in [provenance.json](provenance.json).
  Exactly 32 held-out rows per source/boolean label, selected by the frozen seeded hash rule.
- Actual `MemoryStore.admit`, fresh in-memory document/BM25/brute-force-vector stores per pair
  and arm. Both arms keep exact deduplication and disable contradiction adjudication and the
  separate semantic-dedup reporting path. Only the rejection threshold differs (0 / 0.85).
  Thus an admitted result means the candidate was actually written, not merely passed for review.
- Offline MiniLM Q4_K_M marker
  `org.modeljars.huggingface:second-state.all-minilm-l6-v2-embedding-gguf.q4_k_m:2.0.0-q4_k_m.2`;
  verified weight SHA-256 `2ec4cee28a27a9c973d5f5230930d6ef6e52694bd2bc71be26a9bef5b1d755e6`.
  Models 0.5.27 / ModelJars 0.1.85 / Vectors 0.1.50, Java 25 on local macOS x86-64.
- [Raw JSONL](raw/observations.jsonl) retains all 256 observations, text hashes, labels,
  separate synthetic results, model identity, JVM/OS and hashes of 107 runtime JARs. The completion
  marker is required. [Gradle log](raw/gradle.log) records offline weight verification and SIMD
  configuration. Local home-directory prefixes in that log are scrubbed with the
  repository's `home_paths.py`; observations, hashes and numeric output are unchanged.
  No source sentences or credentials are copied into this record.

## Reproduce and verify

`python3 summarize.py` validates all ids, hashes, labels, arms, denominators and completion before
regenerating `results.json` and `table.md`. `python3 test_summary.py` verifies that incomplete runs,
duplicate/missing cases, changed labels/text/arms and absent native artifacts are refused.
Both are registered in `benchmark-results/regeneration.json`.

To rerun the instrument for reproduction (not tuning), use its recorded source head, the cached
corpus and weights, and a **new** output path. From the repository root:

```sh
./gradlew :memory-bench:nearDuplicateAdmissionSweep -PreleasedArtifactsOnly=true \
  -PadmissionCommit=3990cfbc5b0c2c221f538ce28c88bc387ab3634d \
  -PadmissionCorpus="$PWD/../memory-datasets/cache/admission-v2.json" \
  -PadmissionSample="$PWD/benchmark-results/2026-12-27-near-duplicate-admission/sample.json" \
  -PadmissionOutput="$PWD/build/near-duplicate-reproduction.jsonl"
```

The instrument refuses to overwrite observations and fails rather than skipping an unavailable
model or a failed row. The shared local machine is suitable for these functional counts; its
elapsed build time is not a performance result.
