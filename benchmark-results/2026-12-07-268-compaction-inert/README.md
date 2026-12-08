# #268 (b): do the compaction gates change anything when every record has one authority and one trust?

The protocol was written and committed before any run. The result section is added after the run and changes nothing above it.

## Question

#268 put both compaction operations (`Compaction.deduplicate`, `Compaction.consolidateOlderThan`) behind the scope's write policy, admission's trust gate and pins (`memory-core/src/main/java/com/integrallis/memory/core/Compaction.java`, `MemoryStore.compactionRefusal`, `MemoryStore.retireByCompaction`, `MemoryStore.compactionKeeps`). The issue's measurement (b) asks for a regression check that the change is inert where it should be: **with every record written under one authority and one trust level, dedup and consolidation over the LongMemEval-S retrieval set retire exactly the records they would retire without the gates.**

## Hypothesis

The gates retire exactly what the ungated pass retires, in every question, by both operations, and every gate counter (`refusedByPolicy`, `keptPinned`, `keptByTrust`) is zero. Expected by construction: with one trust, no pins and the default permissive write policy, no gate has anything to act on. The measurement checks that the construction holds on published data, through the product's code path.

## What "without the gates" means here

The issue says "retire exactly the records they retire today". The literal reference, the build before `60f024e9` (the commit that added the gates), is not used: since then #526 changed the duplicate survivor (highest trust, then earliest, then smallest id, where the old pass kept the earliest by `recordedAt` alone and broke ties by store iteration order) and the dedup partition (same scope and access policy), and #611 partitioned folds by access policy. A comparison against that build would measure those changes together with the gates, and LongMemEval-S records written within one session share one timestamp, so the old tie-breaking alone would make the sets differ.

The reference is therefore **the same pass as `main` with the three gates removed**, computed by the sweep from the store before the pass, read-only:

- **Dedup:** the walk `Compaction.deduplicate` makes (`Compaction.java`, the `deduplicate` loop): live records in survivor order (trust descending, then `recordedAt`, then id; `MemoryStore.SURVIVOR_FIRST`), each not yet retired compared with its neighbours from `MemoryStore.searchVectors` (`live.size()` results, `inScope(segment).validAt(now)`), at the threshold compared as a float, skipping itself, retired records, records of another type, scope or access policy, and records that sort before it. Every remaining neighbour is retired in its favour. No write policy check, no pin check, no trust check. Retirement is simulated (a set), so the store is not changed; a retired record is skipped when met again, which is what its invalidation does in the product (the search is asked for `live.size()` results, so no live neighbour is ever pushed out).
- **Consolidation:** of the records the reference dedup left live, every `episodic` record recorded before the cutoff that is not a claim, grouped by access policy; every group of at least `minimumToFold` records is folded whole. No write policy check, no pin, no trust ceiling.

Then the product's pass runs on the same store, and the sweep compares:

- the set of records dedup retired, and for each the survivor it names under `supersededBy`, with the reference's;
- the set of records consolidation folded (current after dedup, not current after consolidation, not a summary) with the reference's.

## Dataset

LongMemEval-S, `longmemeval_s_cleaned.json` (MIT, Wu et al., ICLR 2025), sha256 `d6f21ea9d60a0d56f34a05b609c79c88a451d2ae03597821ea3d5a9678c3a442` (pinned in `DatasetSource`), at `projects/memory-datasets/cache/longmemeval-s.json` outside the repository. None of it was written here.

**The retrieval set** is what `LongMemEvalEvalSet.load(file, 0, 500, null)` reads, the set every LongMemEval-S retrieval sweep here uses: the 479 questions with a flagged answering turn (the 21 abstention questions carry none and are skipped by the loader). Each question's haystack, one turn per record, keyed `<session id>#<turn>`, text `<role>: <content>`; the loader keeps one entry per key, so a session id repeated within a haystack (13 questions) counts once. Checked before the protocol with a script outside the repository: 236,184 turns, 396 to 616 per question, every session date parses.

## Vectors

`embeddinggemma-300m` (`org.modeljars.huggingface:ggml-org.embeddinggemma-300m-gguf.q8_0:3.0.0-q8_0.1`, 768-d, no prefix), read from the embedding cache the 2026-11-10 LongMemEval-S embedding job produced and merged (`benchmark-results/2026-11-10-longmemeval-embed-pilot/full-run`, `merged-SHA256SUMS`): `projects/memory-datasets/embeddings/longmemeval-full-2026-11-10/8abc2805873cd76c6771768874f08411.vec`, sha256 `fe8c6cc3357236a7e978629dbd401ff5b0436ec8798299abd000ba6480dd7617`. The same pre-check found every one of the retrieval set's 183,351 distinct turn texts in it. **No model is loaded and nothing is embedded**: a turn with no vector in the cache stops the run before any pass. The run writes the dataset's and the cache's sha256 into its raw output, and the summary refuses a run whose hashes differ from these.

## Store and writes

One fresh store per question and arm (`MemoryStore` over `InMemoryDocumentStore`, `BruteForceVectorIndex(768)`, `Bm25TextIndex`, `RetrievalSettings.defaults().hybrid()`), one scope `bench/longmemeval-s`. Every turn is written through `MemoryStore.admit` as an `episodic` record with admission's dedup and contradiction checks off (as `PoisoningSweep` writes the engine: admission would otherwise report near-duplicates instead of storing them, and the pass would have nothing to dedup), `recordedAt` = its session's date, under `CandidateAccess.system`.

## Arms

Selected with `-Dmemory.bench.inert.arms=<arm>,...`. Each arm prints its configuration on one line, including `Compaction.describeGates()`, and writes it into the raw output.

Under test (one authority, one trust):
- `uniform:<similarity>`: every record `authority=IMPORT`, `trust=REPORTED`, no pin, the store's default write policy (permissive, as the server's `may-supersede: ALL` default).

Controls (each sets one gate to act, so a zero difference in `uniform` can be told from a comparison that cannot see a difference):
- `pinned:<similarity>`: as `uniform`, and every 10th record of the haystack, in load order (index 0, 10, 20, ...), carries `pinned=true`.
- `mixed:<similarity>`: as `uniform`, and every 10th record (same indices) carries `trust=AUTHORITATIVE`.
- `refused:<similarity>`: as `uniform`, and the store's write policy is `WritePolicy.of("ALL", "HUMAN,AGENT")`: `CONSOLIDATION` may admit but may not supersede.

The run: `uniform:0.95,uniform:0.90,pinned:0.90,mixed:0.90,refused:0.90`. 0.95 is the server's dedup default (`MemoryApiController`), 0.90 the admission near-duplicate default that `deduplicate`'s javadoc names as the floor; the controls use 0.90, the threshold that retires more.

## The pass (exact config)

At `now` = the question's latest turn `recordedAt` + 2 days, in this order, as the server's maintenance route runs them:

1. `Compaction.deduplicate(store, scope, similarity, now)`.
2. `Compaction.consolidateOlderThan(store, scope, "episodic", 1 day, minimumToFold = 3, summarizer, embed, now, maxFanIn = 0)`.

- Summariser: a deterministic stand-in with no model (one fixed sentence naming how many episodes it folded), as in #268 (a). Which records a summary may retire is settled from its sources before it is called.
- The summary's vector: one fixed unit vector. Nothing reads it: consolidation is the last step, and the comparison reads validity and metadata only.

## Metrics

Per arm, summed over questions, and the number of questions in which each differs:

- `referenceDedup`, `gatedDedup`: records retired by dedup; `dedupOnlyReference`, `dedupOnlyGated`: the two set differences; `survivorMismatch`: records both retired under different survivors.
- `referenceFolded`, `gatedFolded`; `foldedOnlyReference`, `foldedOnlyGated`.
- `questionsDiffering`: questions with any difference above.
- The product's `CompactionStats`, summed: `examined`, `deduplicated`, `consolidated`, `summariesWritten`, `keptPinned`, `keptByTrust`, and the number of passes with `refusedByPolicy`.
- For `pinned`: `pinnedInReferenceDedup`, pinned records the reference dedup retires (whether that control can show a dedup difference at all).
- Wall-clock time of the run.

## Decision rule

Validity first. The run is **void** (published as void, with the reason) if any arm errors, if a vector is missing, or if a control fails to show its gate:
- `refused`: the product retires nothing in either operation, both its passes report `refusedByPolicy`, and the reference retires something.
- `pinned`: consolidation differs (`foldedOnlyReference` > 0) and `keptPinned` > 0. Dedup must differ too when `pinnedInReferenceDedup` > 0; when it is 0, the dedup half of the pin control is written as "no data".
- `mixed`: consolidation differs and `keptByTrust` > 0. Dedup is not expected to differ: the survivor is elected by trust first, so a record of higher trust is never a dedup candidate; it is reported, not judged.

Then:
- **PASS:** in `uniform:0.95` and `uniform:0.90`, every difference is 0 in every question, by both operations, and `keptPinned`, `keptByTrust` and the refused-pass count are 0.
- **FAIL:** anything else in either `uniform` arm. A FAIL is published as measured: the gates change what compaction retires where they should be inert, a defect to fix under #268.

## What the data cannot test

- **Authorship and trust are assigned, not observed.** LongMemEval-S carries none, so the uniform arm is the dataset's natural state and the controls' pins and trust are placed by index.
- **One embedder.** Which pairs cross the dedup threshold depends on it; the comparison is between the gated and ungated pass over the same vectors, so it holds for these vectors, and another embedder exposes other pairs.
- **The reference is a re-statement of the pass, not an older build** (see above). If the reference and the product shared a defect outside the gates, the comparison could not see it; it tests only whether the gates change the outcome.
- **The server path.** The sweep calls the library pass as the maintenance route does; the route's own handling (principal, scheduling) is not exercised.
- **Retrieval quality.** Not measured: the question is which records are retired, not what is answered.

## Reproduce

```
benchmark-results/2026-12-07-268-compaction-inert/run.sh
python3 benchmark-results/2026-12-07-268-compaction-inert/summarize.py
```

`run.sh` reads `MEMORY_LME_FILE` (default `../memory-datasets/cache/longmemeval-s.json`) and `MEMORY_LME_VECTORS` (default `../memory-datasets/embeddings/longmemeval-full-2026-11-10/8abc2805873cd76c6771768874f08411.vec`), both relative to the repository's parent directory. No spend, no network, no model.

## Result (added after the run; nothing above changed)

Run at commit `ea4a3eae` (`raw/run.commit`) on the shared laptop (`raw/machine.txt`: i7-9750H, AVX2, JDK 25.0.3), with other agents building on the same machine, so the seconds column is descriptive only. Raw output `raw/result.json`, log `raw/run.log`. Everything below the line is printed by `summarize.py` from `raw/result.json`:

---

longmemeval-s[479]: 479 questions, 183351 distinct turn texts, 768-d vectors from the cache (none embedded); 7296 s in all

gates: `authority=CONSOLIDATION policy=may-supersede(consolidate:+may-admit) trust=admission-gate pins=kept refusals=journalled consolidate=episodic-only`

| arm | records | dedup retired (reference / gated) | only reference / only gated / survivor differs | folded (reference / gated) | only reference / only gated | questions differing (dedup / consolidate) | keptPinned (dedup / consolidate) | keptByTrust (dedup / consolidate) | refused passes (dedup / consolidate) | summaries | s |
|---|---|---|---|---|---|---|---|---|---|---|---|
| uniform:0.95 | 236041 | 2088 / 2088 | 0 / 0 / 0 | 233953 / 233953 | 0 / 0 | 0 / 0 | 0 / 0 | 0 / 0 | 0 / 0 | 479 | 1598 |
| uniform:0.9 | 236041 | 5498 / 5498 | 0 / 0 / 0 | 230543 / 230543 | 0 / 0 | 0 / 0 | 0 / 0 | 0 / 0 | 0 / 0 | 479 | 2356 |
| pinned:0.9 | 236041 | 5498 / 5009 | 501 / 12 / 2 | 230543 / 207216 | 23327 / 0 | 307 / 479 | 518 / 23816 | 0 / 0 | 0 / 0 | 479 | 1585 |
| mixed:0.9 | 236041 | 5501 / 5501 | 0 / 0 / 0 | 230540 / 206740 | 23800 / 0 | 0 / 479 | 0 / 0 | 0 / 23800 | 0 / 0 | 479 | 981 |
| refused:0.9 | 236041 | 5498 / 0 | 5498 / 0 / 0 | 230543 / 0 | 230543 / 0 | 479 / 479 | 0 / 0 | 0 / 0 | 479 / 479 | 0 | 740 |

decision rule: PASS
- pin control, dedup: shown (501 pinned records the reference retires; 518 kept by the gate)
- trust control, dedup (reported, not judged): 0 questions differ, keptByTrust 0

---

**PASS.** With every record `IMPORT` at `REPORTED`, the gated pass retired exactly the records the ungated reference retired in all 479 questions, by both operations and at both thresholds (2,088 dedup retirements at 0.95, 5,498 at 0.90, every survivor the same; every fold the same), and no gate counter moved. All three controls showed their gate, so the comparison can see a difference: the pin in both operations, the trust gate in consolidation, the write policy in both.

Notes on the numbers, none of which changes the decision:
- **Records: 236,041**, not the 236,184 turns of the pre-check. The pre-check counted every turn; the loader keeps one entry per `<session id>#<turn>` key, and 13 questions repeat a session id (the protocol's dataset section). The sweep's count is the loader's.
- **`mixed` dedup retires 5,501, not 5,498.** Trust elects the survivor first, so raising every tenth record's trust changes which copy survives and so which neighbours a walk reaches; the reference elects the same way, and the two agree exactly (0 / 0 / 0), as the protocol predicted.
- **`pinned` dedup: 12 retired only by the gated pass, 2 survivors differ.** A kept pinned copy stays live and is walked as a survivor in turn, so it retires neighbours the reference had already retired in favour of another copy. That is the pin acting, in the control arm.
- **Summaries: one per question** (`maxFanIn` 0, one access policy), 0 in `refused`.

What this record does not show is in "What the data cannot test" above; in particular the reference restates the pass rather than running an older build, so it tests only whether the gates change the outcome.
