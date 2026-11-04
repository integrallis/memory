# Memory rides vectors and models

**Mandate, stated 2026-09-07.** Memory uses `vectors` and `models` wherever it can rather than
reimplementing them. Memory's artifacts are stored in DartVault. Whether that storage *is* vectors'
storage, or memory's own storage sitting in DartVault the way vectors' does, is open — but the
principles are the same either way, and in this order:

> **embedded first → VM-bound → persistent, MMAP-style like vectors → then distribution and
> near-data compute on DartVault.**

This document records what memory currently reimplements, what `vectors` already provides, and
whether the two actually fit. The fit was checked by reading both APIs, not assumed.

---

## 1. What memory reimplements today

Found by audit on 2026-09-07, after deleting `memory-store-vectors` — which named a binding to the
vectors library and contained nothing but a `package-info`.

| memory has | lines | vectors has | verdict |
|---|---|---|---|
| `BruteForceVectorIndex` | 179 | `HnswIndex`, `vectors-vamana`, `vectors-ivf`, `vectors-gpu` | **exact-scan versus a real ANN family** |
| `Bm25TextIndex` | 203 | `TextIndexSpi`, `vectors-text-h2` | duplicate |
| `ReciprocalRankFusion` | 102 | `vectors-hybrid` | duplicate |
| `InMemoryDocumentStore` / `FileDocumentStore` | 565 | `vectors-storage`, `StorageManifest`, `StorageLayouts` | duplicate, and ours has no MMAP |
| — | | `vectors-quantization` | **absent from memory entirely** |
| — | | `vectors-distributed`, `vectors-cluster` | **absent from memory entirely** |

So the memory server today runs its retrieval on a **brute-force scan over an in-memory array**,
while the flagship library in the same tree ships HNSW over memory-mapped storage with Panama SIMD
distance kernels. That is the gap the mandate closes, and it is not a small one: it is the
difference between a demo tier and the product.

## 2. Does it actually fit? — yes, and the awkward part fits too

Checked against `vectors-db`'s `VectorCollection` and `vectors-core`'s `Filter` and `Document`.

**The SPI shapes are nearly one-to-one.** `memory-api`'s `VectorIndex` needs `upsert`, `delete`,
`contains`, `size`, `vectorOf`, `clear`, `close`, and a filtered `search`. `VectorCollection`
offers `upsert(Document)`, `delete`, `contains`, `size`, `documents`, `close`, and
`search(SearchRequest)`, plus `commit`/`flush`/`compact`/`generationNumber` — which is *more* than
memory's `commitIndexes()` expresses, not less.

**`Document` carries what memory needs.** `Document(id, vector, text, Map<String, MetadataValue>)`:
the `text` field is what feeds lexical and hybrid retrieval, so adopting it also retires
`Bm25TextIndex` rather than keeping two parallel indexes in sync — which is what memory does today
and the reason `commitIndexes()` has to publish both at once.

**The bi-temporal filter pushes down.** This was the part expected not to fit. `Filter` is a sealed
algebra — `All`, `Eq`, `NumericRange`, `In`, `And`, `Or`, `Not` — and every `MemoryFilter`
predicate maps onto it:

| MemoryFilter | vectors Filter |
|---|---|
| scope | `Eq("segment", segmentKey)` |
| typeIds | `In("typeId", ids)` |
| minImportance | `NumericRange("importance", min, null)` |
| metadataEquals | `Eq(key, value)` |
| **validAt t** | `And(NumericRange("validFrom", null, t), NumericRange("validTo", t, null))` |
| **knownAt t** | `And(NumericRange("recordedAt", null, t), NumericRange("expiredAt", t, null))` |

Both temporal axes become numeric ranges over epoch-millis denormalised onto the document. That
matters more than it looks: memory's whole reason for copying the record into the index is so a
point-in-time query prunes *at the storage layer* instead of over-fetching and filtering in Java.
Riding vectors preserves that property rather than surrendering it.

**The mandate's own progression is already the builder's vocabulary:**

```
embedded / VM-bound   VectorCollection.builder()...build()      (default)
persistent MMAP       .storagePath(Path)                         vectors-storage
distribution          .objectStore(StorageBackend, keyPrefix)    → DartVault
                      .replicateTo(...)  .retainGenerations(n)
near-data compute     DartVault routines over the same segments
```

So DartVault is reached *through vectors' own object-store seam*, not through a second storage stack
memory invents. That answers the open question in the mandate in the direction of "vectors'
storage is it" — but only for vectors and text. See §4 for what it does not answer.

## 3. What this changes about repos and licences

Consistent with `agentic-memory-plan.md`'s rule — *the seam is Apache, the scale implementation is
FSL*:

- **`memory-api`** (Apache) keeps `VectorIndex` as the seam. It does not learn about vectors.
- **`memory-store-vectors`** (Apache) is the binding: `VectorCollection` behind `VectorIndex`, plus
  the `MemoryFilter → Filter` translation. Apache, because an adoption story that requires a
  commercial licence to get off brute force is not an adoption story.
- **`memory-store-embedded`** (Apache) stays, reduced to what a zero-dependency default needs. It
  is the thing that makes `memory` runnable in a test without a storage root, and it should stop
  being what the server runs.
- **DartVault** (FSL) supplies the `StorageBackend` and the near-data routines. Memory never
  imports it; it hands vectors an object store and vectors does the rest.

The licence boundary lands in the same place it already does for `vectors` itself, which is the
point — memory does not get its own answer to a question the stack has already answered.

## 4. What is genuinely undecided

**Records are not vectors.** `VectorCollection` stores `Document`; memory's system of record is a
`DocumentStore` holding the encoded `MemoryRecord` — validity, invalidation claims, verification
events, trust, provenance. Some of that denormalises onto `Document.metadata` for filtering, but
`MetadataValue` is a typed scalar and an `InvalidationClaim` set is not.

Two options, and this is the open half of the mandate:

1. **Records ride vectors' storage too** — encode the record into `Document`, one store. Simplest
   operationally; needs a blob-ish metadata value or a side encoding, and makes every record
   rewrite a vector-collection write.
2. **Memory keeps its own record store, built the same way** — MMAP-style, generation-based,
   object-store-backed, sitting in DartVault beside vectors' segments. More code, but records and
   vectors have genuinely different write patterns: a verification event rewrites a record and
   touches no vector.

**Recommendation: defer, and let the binding decide it.** Option 1 is cheaper to try and the
binding has to exist either way. If record rewrites turn out to dominate vector writes — which
`verify`, `invalidate` and the access-time write-back all suggest they will — option 2 earns
itself on a measurement rather than on an argument.

**Also unresolved:** `models` is already ridden for embedding (via modeljars) but nothing else. E1
(local extraction) is the item that would make memory ride `models` for the ingest path too, and it
remains the highest-value scale item in the readiness plan.

## 5. Order of work

1. **Promote `VectorIndexContract` to a shared conformance suite.** It is currently package-private
   inside `memory-store-embedded` and extended by exactly one implementation. A second
   implementation of an SPI is the moment the contract stops being one implementation's test.
2. **Build `memory-store-vectors` for real**: `VectorCollectionIndex implements VectorIndex`, with
   the filter translation of §2, passing the same conformance suite as brute force.
3. **Measure it against brute force** on the existing harness before making it the default. The
   mandate says ride vectors; it does not say skip the measurement, and an ANN index trades recall
   for speed — that trade has to be seen on our data, at our k, not assumed from HNSW's reputation.
4. ~~**Then** `storagePath` for MMAP persistence~~ — **done 2026-09-07**. `persistentIn` plus a
   restart suite, and `memory.server.index=vectors` selects it. Retiring `FileDocumentStore`
   still waits on §4.
5. **Then** `objectStore` against DartVault, which is E2–E5.

Steps 1–4 are **done**. Step 3 ran twice and the default has moved.

| | E88 (2026-09-07) | E89 (2026-09-08) |
|---|---|---|
| embedder | MiniLM, 384-d | **embeddinggemma-300m, 768-d** |
| corpus | 12,570 vectors | **20,009 vectors** |
| recall@10 vs exact | E88 | **E89** |
| perfect queries | E88 | **E89** |
| latency, brute → vectors | E88: vectors faster | **E89: vectors faster, by more** |
| truncated texts | E88 | E89 |

The recall, perfect-query, latency and truncation figures are E88 and E89 in
`benchmark-results/EVIDENCE.md`, each with its reproduce command. Both runs were first written up as E85 and E86; those ids belong
to other rows, and EVIDENCE.md records the renumbering.

The caveat that mattered — that ANN recall is a property of the embedding geometry, so a 384-d
number does not transfer to the 768-d production space — did not bite. It improved.
`memory.server.index` now defaults to `vectors`.

**Why flipping the default cannot invalidate earlier measurements:** E89 measured perfect recall@10
against the exact scan, which means the two indexes returned *the same ten records*. Nothing
measured on brute force is affected.

**What a perfect score does not license.** 40/40 perfect means the index was never stressed. At
20k vectors these parameters are close enough to exact that the gate could not have failed — and
*a gate that cannot fail has not been passed*. This licenses the swap at the scales measured and
says nothing about 10⁶ vectors, where the recall loss and the speed advantage grow in opposite
directions. `brute` stays available as the instrument to compare against when the corpus grows an
order of magnitude.

## 6. What building the binding actually taught us

**Tombstones, and they matter more here than in a normal vector database.** A collection keeps
superseded versions until it is compacted, and the engine returns them among the top-k before
dropping them. So one rewritten record made a `k=1` search return **nothing**, while `k=10` on the
same data was fine. The conformance suite caught it; in production it would have been close to
invisible — results quietly short, and worst at exactly the small `k` that matters most.

This is not an incidental detail. **Memory rewrites records constantly** — `invalidate`, `verify`,
supersession, and the access-time write-back on *every recall* — so it generates tombstones at a
rate a vector database does not usually see. Two mitigations, both in `VectorCollectionIndex`:
over-fetch by exactly `physicalSize - size` so results are correct however many tombstones exist,
and compact at twice the live size so their number stays bounded. The first is correctness, the
second is amortisation.

It also sharpens §4. If records move into vectors' storage (option 1), every verification and every
access-time touch becomes a vector-collection rewrite, and the tombstone rate roughly doubles.
That is now a concrete argument for option 2 rather than a hunch, and it is measurable before the
choice is made.

**Two contracts had to be honoured rather than approximated.** `vectorOf` must return a unit vector
because `MaximalMarginalRelevance` takes dot products between stored vectors and would otherwise
weight by magnitude, so the binding normalises on write exactly as brute force does. And
`CommitResult` promises a generation "increasing by one per commit" — the collection's own
generation advances on its own schedule, so passing it through would satisfy the type and break the
contract for any reader using it to tell whether it is behind.

**A restart test caught the binding keeping a private copy of the library's state.** The first
version held a `ConcurrentHashMap` of vectors by id and answered `size`, `contains` and search's
empty-check from it. That is invisible in memory: the map is always warm. Reopen a *persistent*
collection and the map is empty, every search short-circuits to no results, and a store with its
data on disk reports itself empty. It is precisely the mistake the mandate exists to prevent —
keeping a private copy of what the library already holds — committed by the binding written to
honour the mandate. The collection is now authoritative for every question it can answer; the map
survives only as a cache for `vectorOf`, which the library has no point lookup for, and is hydrated
from `documents()` when cold.

**The metric is not a default to leave to the builder.** Every threshold in `RetrievalSettings` —
the similarity floor, the near-duplicate bound — is calibrated against cosine. A collection built
with another metric returns plausible numbers that mean something else.
