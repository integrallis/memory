# Partitioning heterogeneous paragraph streams (#288, family B)

**The oracle gate passes; routing remains unqualified.** Under the frozen hybrid recall@5 rule,
the true-source partition improves HotpotQA by 0.027500 (paired interval 0.010000–0.047500) and
MuSiQue by 0.014167 (0.002500–0.027500). The 2Wiki difference is 0.003750
(-0.006250–0.013750), so it is inconclusive. All three global arms return enough foreign-source
paragraphs to exercise mixing. See [all channels and metrics](table.md), the
[machine-readable results](results.json), and [the frozen protocol](PROTOCOL.md).

This establishes headroom with a perfect source label, not the quality or cost of an embedding
or language-model router. Those router arms and the issue's recovery threshold remain open.
No feature or default changes on the strength of an oracle. There is no answer-generation,
conversational-memory, coding-agent or performance claim.

## Inputs and execution

The first 200 usable questions from each pinned HotpotQA, MuSiQue and 2Wiki loader supply their
complete candidate paragraph sets. Exact indexed-text hashes, including titles, identify 6,704
unique paragraphs. The source memberships contain 1,985, 3,254 and 1,466 paragraphs respectively;
identical cross-source text is shared rather than falsely counted as foreign intrusion. Gold
IDs use the same identity mapping. The raw header records dataset hashes and source provenance;
the raw stream contains identities and rankings, not paragraph or question text.

Measured source `9412c930503e30c514be7812d33909dc5ff92fa0` is preserved at
`refs/records/2026-12-30-mixed-retrieval`. Actual MemoryStore, Bm25TextIndex and
BruteForceVectorIndex serve global and oracle-partition arms at k=5, for hybrid, semantic and
lexical channels and three insertion-order seeds. All 10,800 observations are retained. Seeds
are averaged within each question before paired bootstrapping; they are not independent samples.
Every store uses the same representations and frozen settings. No access write-back, reranker,
reader or judge runs. Equal synthetic timestamps make this unsuitable for recency conclusions.

Two retained preflights failed before retrieval because prior caches lacked inputs. Their logs,
hardware captures, cache-union manifest and the protocol's pre-outcome amendments remain in this
record. The final preparation computed 7,304 fresh EmbedGemma 300M Q8_0 vectors with two model
workers, no prefixes and no truncated inputs. The exact weight digest, dataset digests, source
and runtime artifact hashes are in `raw/input-preparation.json`. Its resulting cache digest
matches the retrieval start and completion digests; retrieval did not generate or repair vectors.

The single complete retrieval run used JDK 25.0.3 on the existing x86 Mac (i7-9750H, 32 GiB),
with an actual 8 GiB JVM. Hardware was captured during the earlier preflights; Java/OS/heap and
runtime hashes are recorded again in the actual run header. The host was busy. Elapsed runtime
is not a dedicated-host latency or throughput measurement. No paid resources or hosted calls
were used. Published console logs redact local account paths; original and published hashes are
in `raw/publication.json`. Preparation metadata and observations retain their original bytes.

## Validation and reproduction

The benchmark suite passed 216 tests with two optional skips, including text-identity, complete
corpus, cache-integrity and actual recall controls. Seven report tests cover missing/duplicate
cells, invalid arm membership, changed settings, scoring and decision rules. Spotless and
SpotBugs passed. The summarizer independently derives scores from gold and returned IDs and
refuses an incomplete matrix or mutated cache. The publication verifier pins the retained bytes
and reconciles preparation with retrieval. All derived outputs regenerate byte-for-byte.

Use the measured source ref and the protocol's pinned dataset files to prepare a fresh cache
with `:memory-bench:mixedRetrievalInputs`, then run `:memory-bench:mixedRetrievalSweep` with
`partitionCommit`, `partitionCache` and a new `partitionOutput`. The retained logs show the
actual task execution. Runtime/model artifacts must match the recorded digests. For the
committed observations, no model or external dataset is needed:

```bash
python3 benchmark-results/2026-12-30-mixed-retrieval/verify_record.py
python3 benchmark-results/2026-12-30-mixed-retrieval/test_summary.py
python3 benchmark-results/2026-12-30-mixed-retrieval/summarize.py
python3 benchmark-results/regenerate_records.py --check --record 2026-12-30-mixed-retrieval
```
