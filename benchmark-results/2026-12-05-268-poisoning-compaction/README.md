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
