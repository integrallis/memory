# The database for agentic memory — what today's measurements say the product is

**Thesis being tested here:** `vectors` → `models` → near-data compute → memory → DartVault as *the
database for agentic memory*. This note argues the technical half of that from what was measured on
2026-09-06/07, and states where the argument is weak.

---

## 1. The product is a write-path capability, not a retrieval feature

This is the load-bearing finding and it was a surprise. Decomposed on multi-hop
Conflict_Resolution, under a reader that uses its evidence (E70, E71):

| configuration | multi-hop |
|---|---|
| chunk retrieval only | 0.025 |
| **+ fact atomisation and supersession** | **0.360** |
| + 3-hop graph walk | 0.425 |

**Atomisation and contradiction resolution earn +0.335. Graph traversal earns +0.065.** An earlier
reading of our own evidence credited the walk with the whole gain; E71 retracts it.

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
| HippoRAG-v2 | 32.3 | 19.3 | **−13.0** |
| ours | 60.8 | *(arm completing)* | *smaller* |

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

> **~16× less context per query, for a better answer.** At enterprise query volumes inference
> dominates TCO, and this is the line that shows up on the bill.

**Three engine requirements follow directly:**

1. **A persistent, sharded `(scope, subject, predicate)` index.** Today it is a
   `ConcurrentHashMap` in one JVM. E39 already records what happens when this is wrong: admission
   was decoding a whole segment per claim, 4.1× cost per doubling, and a 20,000-record segment blew
   a 900 s timeout. At 10⁸ claims this must be an engine-level secondary index.
2. **Bi-temporal validity evaluated at the index, not after retrieval.** `TemporalValidity`
   (validFrom, invalidations, recordedAt, expiredAt) is bi-temporal in the SQL:2011 sense. Today we
   retrieve and then filter; at scale the filter belongs in the scan.
3. **Admission as a transaction.** Contradiction detection reads the incumbent and writes a bounded
   interval. That is read-modify-write under concurrency and it currently relies on single-JVM
   structures.

**The good news for scalability is the same finding as §1:** the expensive, hard-to-distribute part
— personalised PageRank over a claim graph — earns 0.065. The part worth 0.335 is a keyed lookup
and an interval write, which are exactly the operations a distributed store is good at. **The moat
scales better than the architecture we thought we had.**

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

**R2 — extraction quality is the ceiling.** If atomisation earns +0.335, bad extraction caps the
product. Measured 2026-09-07: the same relation was named `location` and `located-in` on different
documents and supersession fired on **3 of 6** repetitions. Fixed forward by feeding a scope's known
relations back into extraction; **not yet re-measured**.

**R3 — vocabulary drift over years.** Enterprise corpora outlive their schemas. The feedback loop is
capped at 80 relations by frequency, so the tail still fragments, and nothing merges history. The
consolidation pass is designed and deferred.

**R4 — our own numbers are n=1.** The only replication in the campaign is HippoRAG's three runs at
0.7 spread. No margin we quote is currently defensible below ~1 point.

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
