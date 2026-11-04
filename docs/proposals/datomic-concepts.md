# Datomic concepts applied to agentic memory

Written 2026-09-07 after auditing what we already do. The short answer is **yes, substantially** —
and we have arrived at several of its ideas independently without naming them, which is worth
knowing because the ones we have *not* arrived at are the valuable half.

---

## 1. What we already do, in Datomic's terms

| Datomic | ours | where |
|---|---|---|
| **datom** `[E A V T]` | a claim: `(subject, predicate, object)` + validity | `MemoryRecord` metadata + `TemporalValidity` |
| **assert / retract**, never update in place | supersession *bounds* the incumbent's validity rather than deleting it | `MemoryStore` line ~446: `incumbent.validity().invalidate(claim)` then `write(...)` |
| **tx-time vs domain time** | genuinely bi-temporal: `isValidAt(eventTime) && wasKnownAt(transactionTime)` | `TemporalValidity:119–130` |
| **`as-of`** | partial — `believedAt` is threaded through recall and the claim graph | `MemoryStore:647`, `ClaimGraph:138` |

So the accumulate-only, bi-temporal core is already there. What is missing is everything Datomic
builds *on top* of that core, and that is where the value is.

---

## 2. What applies and we have not done

### 2.1 The log is the database; indexes are derived — *the big one*

Datomic's transaction log is authoritative and every index is a derived cache that can be rebuilt,
resharded, or thrown away. Ours is the reverse: `idsByClaimKey` and `idsByContentHash` are the
authority for admission, live in one JVM's `ConcurrentHashMap`, and are reconstructed by
`reindex()` from decoded records.

**This reframes A1.** The admission journal built today as an *audit* feature is one step away from
being the authoritative write-ahead log — it already records every decision, in order, durably, with
subject, predicate and the superseded id. Treating it as the log rather than a side-channel gives:

- **a rebuild path** — indexes become derived state, so a corrupt or resharded index is recoverable
  rather than fatal;
- **the right shard boundary for DartVault E2** — shard the *derived* index freely, keep the log
  linear, which is exactly how Datomic separates reads from writes;
- **replication for free-ish** — shipping a log is a solved problem; shipping a mutable index is not.

That is a genuine architectural improvement to the plan and it costs a reframing rather than a
rewrite.

### 2.2 `as-of`, `since`, `history` as first-class query modes — **shipped 2026-09-07**

We had the predicate (`believedAt`) and no API. Datomic's three modes map onto three real
enterprise questions:

- **`as-of t`** — *"what did the agent believe when it made that decision?"* Incident review.
  Already threaded through recall, plus `MemoryFilter.withValidAt` / `withKnownAt`.
- **`since t`** — *"what changed after the migration?"* Regression triage, and the thing that would
  have made our own cross-build confusion legible. Now `MemoryStore.since(scope, t)`.
- **`history`** — *"every assertion and retraction this fact ever had."* The auditor's question.
  Now `MemoryStore.history(scope, subject, predicate)`.

**Both read off state that was already stored** — every fact needed was on `TemporalValidity` and in
the claim index — so this was an API gap, not a modelling one. `history` is an index lookup;
`since` is a segment scan, because there is no index on transaction time and adding one would tax
every write to serve an audit query.

**Building `since` found a real defect.** `MemoryStore.invalidate(scope, id, Instant)` went through
`TemporalValidity.invalidate(Instant)`, whose convenience constructor stamps the claim's
`recordedAt` from *the record being invalidated* — right for a synthesised bound with no transaction
of its own, wrong for a store retracting now. So the retraction's transaction time was lost, and
`since` could not see a retraction at all: **a mass retirement after a bad migration was invisible
to the exact query asked to find it.** The same path wrote the record directly and so never
journalled, leaving a hole in the trail exactly where "why did this vanish?" is asked. It now
delegates to the claim overload, which fixes both.

That is the second time this campaign that adding a read surface exposed a write path that was
quietly losing information. The pattern is worth naming: *a field nothing reads is a field nothing
maintains.*

### 2.3 The database as a *value* — and this one has already cost us

Datomic queries take an immutable database value, so a query is a pure function and repeating it
gives the same answer.

the working agreement records what its absence cost: *"`recall` writes back access times, so within one store
earlier queries changed the ranking later ones saw, and the sweep was partly measuring its own
arbitrary query order."* A database-as-value makes a benchmark arm hold a fixed snapshot and removes
that whole class of defect. **This is not a theoretical benefit — we paid for it once already.**

### 2.4 Schema as data, with cardinality on the attribute

Datomic puts `:db/cardinality :db.cardinality/one|many` **on the attribute, in the database**, where
it is queryable and administrable.

E14 records us learning the same lesson the hard way — *"cardinality belongs to the predicate's
description, not the instance"* — and we then implemented it as **per-record metadata**
(`cardinality=one|many`) written by the extractor on every claim. That means the same predicate can
disagree with itself across records, which is precisely the fragmentation class E84 is about.

**Datomic's answer is better than ours**: cardinality belongs on the predicate, stored once. That
argues for `PredicateVocabulary` becoming a *stored schema* rather than a config file — which also
answers where a vertical type's vocabulary should live.

### 2.5 Excision — the escape hatch an immutable store must have

Datomic distinguishes **retract** ("no longer true") from **excise** ("remove permanently"), and
keeps excision rare, expensive and deliberately awkward.

**Shipped 2026-09-07, and the audit found more than the gap we predicted.** The prediction was that
we had retraction and no excision. That was wrong in an interesting direction: `MemoryStore.erase`
already existed, with an `ErasureCertificate`, and `MemoryStoreTest` already pinned that an erased
record cannot be recovered by an as-of query. The distinction Datomic draws was **already
implemented**. What was missing was that erasure did not reach far enough:

1. **The claim index retains the subject in its key.** It is keyed `segment ∥ subject ∥ predicate`,
   and `erase` deleted documents and both indexes and stopped. So the erased person's name stayed
   resident in a live map, and their relation stayed readable through `knownPredicates`, which is
   public and walks exactly those keys. No existing test caught this because every erasure fixture
   stored records with no `subject` or `predicate`, leaving the structure under test empty.
2. **The journal is the second place the subject is written down.** A1 records `subject` and
   `predicate` per decision — that is what makes it worth reading — so shipping it the day before
   *created* this exposure. An append-only audit log and a right to erasure are in genuine tension.
   Datomic resolves it the same way: excision rewrites.

Both are now closed: erasure purges the lookup keys and the per-scope sequence, redacts the journal,
and then writes an `EXCISED` entry carrying no subject, so *that an erasure happened* survives while
its content does not. `AdmissionJournal.redact` returns `OptionalInt` — **empty means "cannot", not
"removed nothing"** — and `ErasureCertificate.complete()` is false when the trail could not be
reached. An unredactable journal never blocks the erasure and never gets silently attested over.

The general lesson is worth more than the fix: **adding an audit trail to a system with an erasure
obligation adds a place the erased data lives.** Any future field on `Entry` inherits that.

*Verified by disabling the purge and confirming the two residue tests go red, then restoring —
the tests catch the defect rather than merely accompanying the fix.*

**Still open:** erasure has no HTTP surface (deliberate — a destructive whole-segment operation
should not be reachable by accident), and derived memories are unhandled once distillation exists.

---

## 3. Where it does not transfer

- **Single-transactor writes.** Datomic serialises all writes through one transactor. Our ingest is
  ~70 claims per chunk and ~10⁸ claims at enterprise scale, machine-generated. That tension is
  exactly why E4 (distributed admission) is the hardest item in the plan, and Datomic's design is a
  warning about it rather than a solution to it.
- **No similarity search.** Datomic has no ANN and no lexical scoring. Our read path is
  hybrid retrieval, and half our measured results (record size, k, narration) live there.
- **Data profile.** Datomic assumes high-value, human-scale, strongly-consistent facts. Memory
  ingest is high-volume, machine-extracted, and tolerant of eventual consistency on reads.

---

## 4. The synthesis worth keeping

**We are Datomic-shaped on the write path and vector-shaped on the read path.**

The write path wants what Datomic has: EAVT-ish claims, assert/retract, an authoritative log,
derived indexes, `as-of`, schema-as-data. The read path wants what Datomic has never had: ANN,
BM25, fusion, reranking. Neither existing category serves both, and that is a reasonable statement
of what "the database for agentic memory" means.

It also sharpens the write-path thesis: the multi-hop gain that atomisation and supersession earn
(E71 in `benchmark-results/EVIDENCE.md`) is a *transactional* result, and the field's
temporal-database literature is directly applicable to it in a way that the vector-database
literature is not.

## 5. What this changes in the plan

1. **Reframe A1 from audit artefact to authoritative log** — before E2 designs a sharded index, since
   it changes what E2 is sharding.
2. ~~**Add `as-of` / `since` / `history` query modes**~~ — **done 2026-09-07** in the engine
   (§2.2). Still owed: the facade and HTTP surfaces, so an operator can ask these without writing
   Java, and A2 (trust as an event list) which `history` is the natural reader for.
3. **Move cardinality from record metadata onto the predicate** (`memory`, Apache) — folds into A3/A4
   and makes the vocabulary a schema.
4. ~~**Add excision as distinct from retraction**~~ — **done 2026-09-07** for the embedded tier; the
   semantics were already there, the reach was not (§2.5). `dartvault` still owes the distributed
   execution: on a sharded index derived from the log, an erasure has to reach every shard and every
   replica of the log, and the certificate has to stay honest across all of them. That is the harder
   half and it is now a defined E-series obligation rather than an open question.
5. **Database-as-value for benchmark arms** (`memory-bench`) — removes a defect class we have
   already been bitten by.

None of these is speculative: each closes a gap this campaign either measured or paid for.
