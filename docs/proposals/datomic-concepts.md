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

### 2.2 `as-of`, `since`, `history` as first-class query modes

We have the predicate (`believedAt`) and no API. Datomic's three modes map onto three real
enterprise questions:

- **`as-of t`** — *"what did the agent believe when it made that decision?"* Incident review.
- **`since t`** — *"what changed after the migration?"* Regression triage, and the thing that would
  have made our own cross-build confusion legible.
- **`history`** — *"every assertion and retraction this fact ever had."* The auditor's question,
  half-answered by A1 already.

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

We have retraction and no excision. B1/B2 in the readiness plan commit us to retained raw history
with a deletion schedule, and **an immutable store with no legal-erasure path is a compliance
defect, not a design purity win**. Conflating the two would be worse: a GDPR erasure that is
implemented as a retraction leaves the data present and merely marked untrue.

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

It also sharpens the write-path thesis: the +0.335 that atomisation and supersession earn is a
*transactional* result, and the field's temporal-database literature is directly applicable to it in
a way that the vector-database literature is not.

## 5. What this changes in the plan

1. **Reframe A1 from audit artefact to authoritative log** — before E2 designs a sharded index, since
   it changes what E2 is sharding.
2. **Add `as-of` / `since` / `history` query modes** (`memory`, Apache) — C-series, and the natural
   surface for the admission log.
3. **Move cardinality from record metadata onto the predicate** (`memory`, Apache) — folds into A3/A4
   and makes the vocabulary a schema.
4. **Add excision as distinct from retraction** (`memory` for the semantics, `dartvault` for the
   distributed execution) — B-series; without it the retention commitment in B1/B2 is unfulfillable.
5. **Database-as-value for benchmark arms** (`memory-bench`) — removes a defect class we have
   already been bitten by.

None of these is speculative: each closes a gap this campaign either measured or paid for.
