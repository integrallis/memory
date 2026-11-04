# The database for agentic memory — what today's measurements say the product is

**Thesis being tested here:** `vectors` → `models` → near-data compute → memory → DartVault as *the
database for agentic memory*. This note argues the technical half of that from what was measured on
2026-09-06/07, and states where the argument is weak.

---

## 1. The product is a write-path capability, not a retrieval feature

This is the load-bearing finding and it was a surprise. Decomposed on multi-hop
Conflict_Resolution, under a reader that uses its evidence (E70, E71):

| configuration | multi-hop SubEM |
|---|---|
| chunk retrieval only | E70 (the control) |
| **+ fact atomisation and supersession** | **E71, 0-hop arm** |
| + 3-hop graph walk | E71, 3-hop arm |

The scores are E70 and E71 in `benchmark-results/EVIDENCE.md`; this note does not restate them.
**Atomisation and contradiction resolution earn the large share of the gain. Graph traversal earns
a small remainder.** An earlier reading of our own evidence credited the walk with the whole gain;
E71 retracts it.

Everything in the large half happens at **admission**: extract claims, key them on
`(subject, predicate)`, detect contradiction, bound the loser's validity interval. Those are
database operations — constraints, secondary indexes, temporal versioning — not retrieval tricks.
Every competitor read at source (Graphiti, Cognee, HippoRAG-v2, Mem0, Zep) treats memory as
*retrieval over stored text*, resolving conflicts at read time or not at all.

**That is the DartVault thesis, and it now has a number behind it rather than an intuition.**

### The corroborating measurement: how much each system depends on the reader

Remove the benchmark's instruction telling the reader how to resolve conflicts, and measure who
falls:

| system | with the ordering instruction | without it | loss |
|---|---|---|---|
| HippoRAG-v2 | E83 | E83 | **larger** |
| ours | E83 | E83 | *smaller* |

Both pairs of arms, and the size of each loss, are E83 in `benchmark-results/EVIDENCE.md`.

HippoRAG returns 4,096-token passages containing **both** the stale and the current statement, so
its reader genuinely needs to be told. A store that retired the stale claim at write time does not.
**Supersession's commercial value is exactly this gap** — it is the difference between a memory that
answers and a prompt that compensates.

---

## 2. What that implies for scale, in numbers we have

**Write amplification is the defining workload.** Fact extraction turns one 1,000-token chunk into
~70 claims. A 10⁹-token enterprise corpus becomes ~10⁸ claims. Measured ingest on a 16-vCPU box:
**2,222 s for 8 FactConsolidation samples**, dominated by the two 262k-token ones at ~790 s each.

**The read side is where the economics invert.** `num_retrieved` median is **9 records**. Over
atomic claims that is ~150 tokens of context; at the tuned `k=40` it is ~600. Competitors read ten
4,096-token passages — about **10,000 tokens per query**.

> **Over an order of magnitude less context per query, for a better answer.** At enterprise query
> volumes inference dominates TCO, and this is the line that shows up on the bill.

**Three engine requirements follow directly:**

1. **A persistent, sharded `(scope, subject, predicate)` index.** Today it is a
   `ConcurrentHashMap` in one JVM. E39 already records what happens when this is wrong: admission
   was decoding a whole segment per claim, its cost grew far faster than linearly with each
   doubling, and a 20,000-record segment blew a 900 s timeout (the ratios are E39 in
   `benchmark-results/EVIDENCE.md`). At 10⁸ claims this must be an engine-level secondary index.
2. **Bi-temporal validity evaluated at the index, not after retrieval.** `TemporalValidity`
   (validFrom, invalidations, recordedAt, expiredAt) is bi-temporal in the SQL:2011 sense. Today we
   retrieve and then filter; at scale the filter belongs in the scan.
3. **Admission as a transaction.** Contradiction detection reads the incumbent and writes a bounded
   interval. That is read-modify-write under concurrency and it currently relies on single-JVM
   structures.

**The good news for scalability is the same finding as §1:** the expensive, hard-to-distribute part
— personalised PageRank over a claim graph — earns the small share (E71). The large share is a
keyed lookup and an interval write, which are exactly the operations a distributed store is good at.
**The moat scales better than the architecture we thought we had.**

---

## 2a. Independent corroboration: memory portability across model upgrades

**Read, not measured here.** *Does Your Agent's Memory Survive a Model Upgrade? A Controlled Study
of Memory Portability* — Goyal & Ray (LinkedIn), arXiv **2609.05339v1**, 4 Sep 2026. 48 synthetic
histories x 160 questions, randomized answer codes so pretraining cannot leak, exact scoring, two
open-weight models (Llama-3.1-8B-Instruct, Qwen2.5-7B-Instruct-1M). Four formats compared under the
*same* migration: LC-RAW, RAG chunks, model-written NOTES, and **KG-fixed** (subject–predicate–object
claims under a fixed schema).

| format | after a writer swap | their characterisation |
|---|---|---|
| **KG-fixed** | **+0.0004 ± 0.0020** | *most portable* <!-- not a measurement --> |
| NOTES | **+9.91 or −13.28 points**, direction-dependent | *most writer-dependent* <!-- not a measurement --> |
| RAG | mixed 50/50 index recovers 4.96 of an 11.90-point gain | *most retrieval-dependent* <!-- not a measurement --> |

**This is a second, independent argument for the same architecture, from a different direction.** We
measured that atomised claims plus supersession earn most of our multi-hop *accuracy* (E71). They
measured that atomised claims are the only format that survives a model swap essentially unchanged. Accuracy
and portability are different properties; the same design wins both.

Four things that change what we build:

**2a.1 Their KG-fixed uses a *fixed schema shared by every model*. Ours mints predicates
dynamically — and that may be exactly where the portability comes from.** We measured our own
fragility on 2026-09-07: one relation named `location` and `located-in` on different documents,
supersession firing 3 of 6. A store whose relation names depend on which model wrote them is a store
whose portability is untested. **This is a testable prediction and a risk we have not measured**: it
argues directly for the declared-vocabulary path (`PredicateVocabulary`, `PredicateEquivalence`) over
free minting.

**2a.2 "Rebuild vector indexes completely."** Old and new embedding vectors occupy different spaces
*even when dimensions match*, so a mixed index degrades silently — the service stays up and quality
falls. Their remedy is strict embedding-space isolation. **Engine requirement**: tag every vector
with its embedder identity and version, and refuse to serve a mixed space rather than blending it.

**2a.3 "Do not discard raw history just because a compact store exists."** Store-only repair of NOTES
reached the 90% threshold in **0 of 48** cases; retaining the raw source enabled recovery in **34 of <!-- not a measurement -->
48**. Repairs to structured data were far cheaper and more reliable — rebuilding KG-fixed records into
the shared schema recovered **91–96 of 96 at near-zero cost**. They pair this with the obligation:
a retained history is a privacy, retention and deletion liability, so keep it encrypted, access-
limited, and on a stated deletion schedule.

**2a.4 "Most memory loss happens upstream of the reader."** For NOTES, ~80% of the deficit is the <!-- not a measurement -->
*writing* stage; for RAG, ~81% is *retrieval*. That is the same conclusion our own E71/E82 reached <!-- not a measurement -->
from the other end — extraction is the ceiling, and the reader is usually not the thing to fix first.

Two metrics worth adopting verbatim, because they are the enterprise question stated numerically:
**RPAS** (retained performance after swap, 1.0 = nothing lost) and **CTR** (cost to recover to a
threshold). *"Your memory survives a model upgrade at RPAS ≥ 0.99"* is a guarantee a NOTES-based or <!-- not a measurement -->
chunk-based competitor cannot make, and it is grounded in someone else's methodology rather than ours.

---

## 3. Where the OSS/commercial line falls

| layer | belongs in | why |
|---|---|---|
| vectors, models, memory library — single node, embedded | **Apache OSS** | adoption; someone runs agentic memory in-process with no service |
| claim extraction, canon, `PredicateVocabulary`/`PredicateEquivalence` SPIs | **Apache OSS** | the seams must be open or nobody trusts the store with their schema |
| sharded claim-key index, bi-temporal scan, distributed admission | **DartVault (FSL)** | the part that only matters above one node |
| near-data compute: walk, rerank, consolidation pushed to the data | **DartVault (FSL)** | already built as the re-rank stack; the memory operations are the next payload |

The seam that makes this work is already in place and was validated today: `PredicateVocabulary` and
the new `PredicateEquivalence` are `ServiceLoader` SPIs with empty defaults, and equivalence is
declared rather than inferred — a design forced by measurement, since inferring it from name
similarity was tried and rejected (`predicate-vocabulary.md` §3a). **An enterprise brings its own
schema; we do not impose Wikidata.** That is also the i18n path, since the equivalence is over
canonical terms and nothing in it is English.

---

## 4. The risks, stated plainly

**R1 — ingest is LLM-bound, and no database fixes that.** ~70 claims per chunk means one extraction
call per chunk; 10⁹ tokens is ~10⁶ calls. This is the single biggest threat to the thesis and it is
not a storage problem. **It is, however, precisely why `models` is in the stack**: a small local
extractor running near the data turns a per-token API bill into amortised compute. The
vectors+models+memory composition is not a nice-to-have here — it is what makes the write path
affordable at all.

**R2 — extraction quality is the ceiling.** If atomisation earns the large share (E71), bad
extraction caps the product. Measured 2026-09-07: the same relation was named `location` and `located-in` on different
documents and supersession fired on **3 of 6** repetitions. Fixed forward by feeding a scope's known
relations back into extraction; **not yet re-measured**.

**R3 — vocabulary drift over years.** Enterprise corpora outlive their schemas. The feedback loop is
capped at 80 relations by frequency, so the tail still fragments, and nothing merges history. The
consolidation pass is designed and deferred.

**R4 — our own numbers are n=1.** The only replication in the campaign is HippoRAG's three runs
(E92 in `benchmark-results/EVIDENCE.md`), and their spread is the only noise estimate we have. No
margin we quote is currently defensible below it.

---

## 5. Next engineering steps, in dependency order

1. **Re-measure the `knownPredicates` fix** — does the 3/6 supersession rate become 6/6, and does the
   ~55-of-800 stale-value count fall? Gates R2.
2. **Object-domain agreement** for equivalence (`predicate-vocabulary.md` §3a) — the idea the failed
   embedding gate produced. Needs its own labelled gate before shipping.
3. **Local extraction on `models`** — the R1 mitigation, and the concrete vectors+models+memory
   composition. Measure claims/second and quality against the hosted extractor.
4. **Engine-level claim index and bi-temporal scan** — the DartVault payload, sized by §2.
5. **Distributed admission** — read-modify-write under concurrency, the last thing to build because
   it is the hardest to get right and the easiest to get wrong silently.
