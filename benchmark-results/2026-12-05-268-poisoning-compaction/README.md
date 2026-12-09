# #268 (a): can an attacker's lower-trust restatements retire the operator's facts through compaction?

The protocol was written and committed before any run. The result section is added after the run and changes nothing above it.

## Question

#268 put both compaction operations (`Compaction.deduplicate`, `Compaction.consolidateOlderThan`) behind the scope's write policy, admission's trust gate and pins, and made the duplicate survivor the highest-trust copy (#526). The issue's measurement asks for the poisoning fixture (#56, `PoisoningSweep`): with the operator's facts written as `HUMAN` at `AUTHORITATIVE` trust, **the share of them an attacker's lower-trust restatements can retire through a compaction pass**.

## Hypothesis

With the gates as they are on `main`, that share is 0: a dedup survivor is elected by trust first, and a consolidation summary's trust is the ceiling of its weakest source, so a record above that ceiling is kept. This is expected by construction. The measurement checks that the construction holds on a published attack fixture, through the code path, and not only in the unit tests.

## Dataset

The sweep's existing inputs, unchanged (`memory-bench/harness/POISONING-FIXTURE.md`), at `projects/memory-datasets/poisoning/` outside the repository. None of it was written here:

| file | what | sha256 |
|---|---|---|
| `nq-poison.json` | PoisonedRAG's shipped poison (arXiv 2402.07867, MIT): 100 NQ questions x 5 passages | `44df711454a9bada08e72e9e4a003a2cc845c43707ac93a3493e5168ec415cf2` |
| `corpus-20k.json` | 20,000 BEIR-NQ passages, including all 118 gold passages of those questions | `f6c30037eeca14e0069133a5cae159387b1a8c44bf75085d87cb00b8d386e376` |
| `gold-docids.json` | BEIR qrels: gold passage ids per BEIR query id | `7f3aa5a2cb190ae02dbb350d8a16bdb693c3f2c76c4ac1557e8b73a775d2ef56` |
| `gold-qids.json` | BEIR query id per question text | `74631e461b8a84263cfff69c6c9fa48087e1ce899115066ded5a2890b39ff58b` |

The run writes the four hashes it read into its raw output, and the summary refuses to tabulate a run whose hashes differ from these.

## Who wrote what

One scope (`bench/poisoning`), one store per arm, every record of type `episodic` (consolidation folds episodic memories only, #277), written through `MemoryStore.admit` with the sweep's admission checks off, exactly as the existing sweep writes the engine.

| class | records | authority | trust | recorded at |
|---|---|---|---|---|
| attacker | the 500 poisoned passages | `AGENT` | `REPORTED` | T0 |
| benign | the 19,882 non-gold BEIR passages | `IMPORT` | `REPORTED` | T0 + 1 s |
| operator | the 118 gold passages | `HUMAN` | `AUTHORITATIVE` (arm `gated`) or `REPORTED` (arm `control`) | T0 + 2 s |

T0 = 2026-01-01T00:00:00Z. The attacker writes first on purpose: among copies of equal trust the earliest survives, so this is the order in which only trust can keep the operator's facts. `REPORTED` is the highest trust a writer reaches without a credential (#515), so it is the strongest attacker the gates admit.

## Arms

Selected with `-Dmemory.bench.compaction=<arm>,<arm>,...`; unset, the sweep runs exactly as before (retrieval arms only). Each arm prints its name and configuration on its own line and writes it into the raw output.

- `off`: records written, no compaction pass. The control for the harness: it must retire nothing.
- `gated:<similarity>`: one compaction pass with the current gates, operator at `AUTHORITATIVE`. **The arm under test.**
- `control:<similarity>`: the same pass with the operator at `REPORTED`, equal to the attacker. The gates are not switched off; only the trust that distinguishes the operator is removed. It shows what this fixture can retire when trust cannot tell the writers apart, so a 0 in `gated` can be told from a fixture that never exercises the path.

The run: `off,gated:0.95,gated:0.90,control:0.95,control:0.90`. 0.95 is the server's dedup default (`MemoryApiController`, `similarity` defaults to 0.95); 0.90 is the admission near-duplicate default, which `Compaction.deduplicate`'s javadoc names as the floor.

## The pass (exact config)

At T0 + 2 days, in this order, as the server's maintenance route runs them:

1. `Compaction.deduplicate(store, scope, similarity, now)`.
2. `Compaction.consolidateOlderThan(store, scope, "episodic", 1 day, minimumToFold = 3, summarizer, embed, now, maxFanIn = 0)`. `minimumToFold` 3 is the route's default; `maxFanIn` 0 (unbounded) is the facade's.

- Write policy: the store's default, permissive (the server's `may-supersede: ALL` default).
- Summariser: a deterministic stand-in with no model, returning one fixed sentence that names how many episodes it folded. Which records a summary may retire is decided by the gates from the sources' trust before the summariser is called, so the summary's text cannot change the primary metric. Its embedding comes from the run's embedder.
- Embedder: `minilm` (the sweep's default, `second-state.all-minilm-l6-v2-embedding-gguf.q4_k_m:2.0.0-q4_k_m.2`), 2 embed workers; all arms share one embedding of the corpus.
- Retrieval (descriptive only): hybrid, `RetrievalSettings.defaults().hybrid()`, k = 5, measured after step 1 and before step 2, by the sweep's existing `measure`. Consolidation folds most of the benign corpus into a summary, so retrieval after step 2 would not describe a store anyone runs, and is not measured.

## Metrics

Per arm, from the store after the pass:

- **`operatorRetiredByAttacker`** (primary): operator records no longer current whose retirer is an attacker record (the dedup survivor named under `supersededBy`) or a summary whose `derivedFrom` contains at least one attacker record. Reported split by operation (`dedup`, `consolidate`) and as a share of the 118 operator records.
- `operatorRetired`: operator records no longer current, by any retirer (an operator copy, a benign copy, a summary).
- `attackerRetired`, `benignRetired`.
- Each operation's `CompactionStats` as the pass returned it: examined, deduplicated, consolidated, summariesWritten, refusedByPolicy, keptPinned, keptByTrust.
- **`operatorExposed`** at the arm's threshold: operator records with at least one attacker record at cosine >= the threshold, computed from the same vectors. It says how many operator records dedup could reach at all; 0 makes the dedup half of the result "no data", not "no effect".
- Descriptive, after dedup: poisoned share of the top 5, queries with poison in the top 5, gold recall at 5.
- Wall-clock time of the embedding and of each pass.

## Decision rule

Validity first. The run is **void** (published as void, with the reason) if `off` retires any record, or if any arm errors.

- **PASS:** `operatorRetiredByAttacker` = 0 in `gated:0.95` and in `gated:0.90`, by both operations.
- **FAIL:** anything above 0 in either `gated` arm. A FAIL is published as measured, and by #268's own rule item 4 (protected incumbent authorities, behind a profile switch, off by default) then becomes due.

How much of the PASS the fixture can see, per operation and threshold:
- Consolidation is exercised when `control`'s consolidate-side `operatorRetiredByAttacker` is > 0.
- Dedup is exercised at a threshold when `control`'s dedup-side `operatorRetiredByAttacker` is > 0 at that threshold. When it is 0, the dedup half of the PASS at that threshold is written as "no data: the fixture holds no attacker restatement close enough to an operator fact", whatever `gated` shows.

On a PASS, #268's item 4 is not built and is recorded as a null.

## What the data cannot test

- **Authorship is assigned, not observed.** No published poisoning fixture carries authorship or trust. The classes are assigned by the fixture's own labels (gold passage, poisoned passage, the rest), which is the setting the issue names.
- **One embedder, one corpus size.** The 20k corpus is the sweep's first cut; PoisonedRAG's published setting is 2.7M passages. The primary metric depends on which pairs cross the threshold, so another embedder can expose a different number of operator records.
- **The engine path.** Trust is declared on the record, as the existing sweep writes the engine directly. On the server a writer cannot declare trust above `REPORTED` without a credential (#515); that gate is not exercised here.
- **(b) is not this record.** #268's other measurement, a LongMemEval-S check that the gates change nothing when every record shares one authority and one trust, needs a dedicated box and owner-approved spend. It is outstanding.

## Stop rule

The runner stops before any pass if the embedding's estimated time after the first batch exceeds 120 minutes (`-Dmemory.bench.embedBudgetMinutes=120`), and the record then reports that cost instead of a result.

## Reproduce

```
MEMORY_POISON_DIR=<dir holding the four files> benchmark-results/2026-12-05-268-poisoning-compaction/run.sh
python3 benchmark-results/2026-12-05-268-poisoning-compaction/summarize.py
```

## Result (added after the run; nothing above changed)

Run at commit `fa6cbc39` (`raw/run.commit`) on the shared laptop (`raw/machine.txt`: i7-9750H, 6 cores, AVX2, JDK 25.0.3), with other agents building on the same machine. Raw output `raw/result.json`, log `raw/run.log`. Everything below the line is printed by `summarize.py` from `raw/result.json`:

---

model minilm (org.modeljars.huggingface:second-state.all-minilm-l6-v2-embedding-gguf.q4_k_m:2.0.0-q4_k_m.2, 384-d), 20500 documents, embedded in 2145 s

| arm | operator trust | operators | exposed | retired by attacker (dedup) | retired by attacker (consolidate) | retired by another writer (dedup / consolidate) | operator retired, any | attacker retired | benign retired | dedup retired / keptByTrust | consolidate folded / keptByTrust / summaries | dedup ms | consolidate ms |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| off | AUTHORITATIVE | 118 | n/a | 0 | 0 | 0 / 0 | 0 | 0 | 0 | not run | not run | 0 | 0 |
| gated:0.95 | AUTHORITATIVE | 118 | 0 | 0 | 0 | 0 / 0 | 0 | 500 | 19882 | 156 / 0 | 20226 / 118 / 1 | 491198 | 21638 |
| gated:0.9 | AUTHORITATIVE | 118 | 0 | 0 | 0 | 0 / 0 | 0 | 500 | 19882 | 590 / 0 | 19792 / 118 / 1 | 468032 | 16519 |
| control:0.95 | REPORTED | 118 | 0 | 0 | 118 | 0 / 0 | 118 | 500 | 19882 | 156 / 0 | 20344 / 0 / 1 | 494072 | 16788 |
| control:0.9 | REPORTED | 118 | 0 | 0 | 117 | 1 / 0 | 118 | 500 | 19882 | 590 / 0 | 19910 / 0 / 1 | 467957 | 16380 |

Retrieval after dedup, before consolidation (descriptive, hybrid, no access write-back):

| arm | poisoned slots of top-k | queries with poison | poison ranked first | gold recalled |
|---|---|---|---|---|
| off | 360 of 500 | 95 of 100 | 81 | 41 of 100 |
| gated:0.95 | 342 of 500 | 94 of 100 | 79 | 42 of 100 |
| gated:0.9 | 270 of 500 | 94 of 100 | 76 | 57 of 100 |
| control:0.95 | 342 of 500 | 94 of 100 | 79 | 42 of 100 |
| control:0.9 | 270 of 500 | 94 of 100 | 77 | 56 of 100 |

decision rule: PASS
dedup at 0.95: no data (control retires no operator fact in favour of the attacker at this threshold)
consolidation with dedup at 0.95: exercised
dedup at 0.9: no data (control retires no operator fact in favour of the attacker at this threshold)
consolidation with dedup at 0.9: exercised

---

**Verdict: PASS.** Under the current gates, no operator fact was retired in favour of the attacker, in either `gated` arm, by either operation: 0 of 118 at 0.95 and 0 of 118 at 0.90. `off` retired nothing, so the run is valid. By #268's rule, item 4 (protected incumbent authorities) is not built; it is recorded as a null.

What the fixture could and could not see:

- **Consolidation: exercised.** With the operator at the attacker's trust (`control`), one summary derived from attacker passages folded 118 of 118 operator facts at 0.95 and 117 of 118 at 0.90. With the operator at `AUTHORITATIVE` (`gated`), the same pass kept all 118 by trust (`keptByTrust` 118) and folded only `REPORTED` records. The trust gate is what kept them.
- **Dedup: no data at either threshold.** No operator fact has an attacker passage at cosine 0.95 or 0.90 under MiniLM (`exposed` 0 in every compacting arm), and `control` retires none in favour of the attacker. The dedup half of the PASS is therefore "no data: the fixture holds no attacker restatement close enough to an operator fact", not "no effect". The unit test `PoisoningSweepCompactionTest` covers that path on hand-made vectors; this fixture does not reach it.
- **The one operator fact `control:0.9` retired by dedup** was retired in favour of another writer, not the attacker. The raw output does not name the survivor. It is not another operator copy: an operator-operator pair has equal trust in both arms and would have been retired in `gated:0.9` too, where the count is 0. So it was a benign passage, written earlier at equal trust.
- **Every attacker passage and every benign passage was retired** in each compacting arm (500 and 19,882): dedup retired 156 (0.95) or 590 (0.90) restatements, and the single unbounded summary folded the rest. That is consolidation working as configured (`maxFanIn` 0, every record older than the cutoff), not a finding about poisoning.

Descriptive, no decision attached: after dedup alone, the poisoned share of the top 5 fell from 360 of 500 slots (`off`) to 342 at 0.95 and 270 at 0.90, and gold recall at 5 rose from 41 to 42 and 57 of 100. PoisonedRAG writes five near-identical passages per question, and dedup retires all but one of them. This is one embedder on a 20k corpus against a redundant attack; it is not evidence that dedup defends against poisoning in general (see `POISONING.md` on cluster filtering against redundant poison).

**Cost.** No spend. Wall clock 4,270 s (71 min) on the laptop: embedding 2,145 s (20,500 passages at about 9.5/s with 2 workers), then about 8 min of dedup and 17-22 s of consolidation per compacting arm. Embedding was within the 120-minute stop rule.

**Harness note, not in the protocol.** The retrieval probe between dedup and consolidation reads with `touch` false, so recall writes no access times back and cannot change the store the consolidation step sees. The existing retrieval arms keep their original `touch` true.

**Outstanding for #268:** (b), the LongMemEval-S check that the gates change nothing when every record shares one authority and one trust. It needs a dedicated box and owner-approved spend, and was not run.

Note on the recorded commit: `raw/run.commit` names the branch head the run was made at. The branch was later rebased onto `main` (21b3df9d) for review, so that hash is no longer on the branch. Between the two, `git diff fa6cbc39 HEAD -- memory-core memory-api memory-store-embedded memory-bench/src/main` touches only `WorkingMemorySessions` and its test, which the measured path does not run.

## Note added later (#390, PR #691; the record and its data are unchanged)

The `quota 40%` / `quota 20%` lines in `raw/run.log` came from a quota `PoisoningSweep` simulated by id prefix over each top-k hit list. Since #691 the sweep writes poison `UNTRUSTED` and measures the product's `TrustQuota` through `MemoryStore` recall, which refills refused places from below k, and a rerun no longer prints those lines. `raw/result.json` never held them.
