# Erasing what was derived from what was erased

Written 2026-09-07, after the excision work closed the direct paths (records, claim-index keys,
admission journal). This is the remaining one: a summary built from a subject's memories can restate
them, so erasing the sources and leaving the summary erases nothing that matters.

**The headline is that the problem is smaller than the code claimed, and differently shaped.**

---

## 1. What is actually true today — read from the code, not assumed

`MemoryStore.erase` carried a note saying there was "nothing derived to walk today". That was wrong.
Distillation exists and persists:

| producer | what it stores | derivation edge |
|---|---|---|
| `Consolidation` | sections, arcs, globals | `derivedFrom` = source ids |
| `Compaction` | restatement summaries | `derivedFrom` = source ids |
| `Memory.rebuildTrunks` (`POST /trunks`), `ClaimTrunk.rederiveCiting` (after a removal) | trunks | `derivedFrom` = source ids |

So there are persistent derived records, and they already carry the edge a closure walk would need.

**But they are already erased.** Each is written to *the same scope as its sources* —
`Consolidation` holds a single `MemoryScope` for its lifetime and writes every summary into it — and
`erase` sweeps `documents.keysWithPrefix(segment)`. A derived record in the segment goes with
everything else in the segment. Nothing knows it was derived; it simply shares the prefix.

**Two things follow, and they point in opposite directions.**

1. There is no live leak. A closure walk built today would find nothing that segment erasure has not
   already taken. Building one now would be measuring our own assumptions back to us.
2. The coverage is *incidental*. It rests on an invariant — **a derived record lives in the same
   segment as every one of its sources** — that no code enforces and no test asserts. The first
   cross-segment derivation added (a tenant rollup, an org-level insight, a cohort summary — all
   plausible product features) silently defeats erasure, and the certificate keeps saying
   `complete: true`.

That is the real gap: not a missing walker, but an unenforced invariant that a walker would exist to
compensate for.

---

## 2. Recommended approach, in stages

### Stage A — enforce the invariant that makes the walk unnecessary — **done 2026-09-07**

On write, a derived record must be in the same segment as every id in its `derivedFrom`. Violation
is fatal at the write, not a warning: a cross-segment derivation admitted with a log line is exactly
the "policy that silently changes behaviour" failure that B3 exists to prevent.

While the invariant holds, **segment erasure is complete by construction** and the certificate can
say so honestly. That is a much stronger position than a walker, because it removes the failure mode
rather than cleaning up after it.

Two pieces of tidying come with it, both cheap:

- `DERIVED_FROM_KEY` is declared **twice** — `Compaction:64` and `Consolidation:68`, same literal
  `"derivedFrom"`. Two constants for one contract is how they drift.
- There is no test anywhere asserting that a summary lands in its sources' segment. Add one that
  fails if it does not.

**Precedent that this is the right shape:** the codebase already accepts that derivation edges carry
obligations. `Consolidation` propagates a *trust ceiling* along `derivedFrom` — "a summary is only as
trustworthy as its weakest source" — precisely so a summariser cannot launder untrusted content.
Erasure-reachability is the same argument with a different property: a summary must be no harder to
erase than its most-erasable source.

**As shipped.** `MemoryStore.requireDerivationWithinSegment` runs on the admission write path and
throws. The check turned out to need three states rather than two, which is the part worth
remembering:

| source resolves… | verdict | why |
|---|---|---|
| in this segment | allowed | the normal case |
| **in another segment** | **refused** for the system's own writes; for a caller's write, answered as "nowhere at all" (#469 review) | the leak: erasing there leaves this restating it. A caller cannot read another segment, so it cannot restate one, and refusing its write would tell it that someone else holds the id |
| nowhere at all | allowed | legitimately forgotten or erased; refusing would break compaction over retired memories |

The middle question is answered by `VectorIndex.contains`, which is keyed by id globally, so the
check costs one lookup per source rather than a scan. Applied on admission only — not on the rewrite
paths that bound validity or touch access times, where re-checking would just add a way for an
unrelated erasure to break an unrelated write.

**What the derived record becomes (#267, 2026-11-07).** The third row allows a derived record to
be admitted when a source resolves nowhere. It did not say what an already-stored derived record
becomes when a source is retired or deleted. Two answers shipped:

- A record deleted outright (`MemoryStore.forget(scope, id)`) took every record derived from it
  with it, transitively and in every state, whatever the policy. That single-record hard delete was
  removed by #470 (owner decision 2026-12-02); deletion is now segment erasure only, which takes
  derived records with their sources because both live in the segment.
- A source *retired* by a claim (forgotten, retracted, superseded, contradicted, corrected) leaves
  its derived records to the derived-source policy: `off` (default), `flag` or `retire-exclusive`
  (`DerivedSourcePolicy`). The leak this leaves under each policy is measured in
  `benchmark-results/2026-11-07-derived-leak`. The policy decides only what the store does to the
  derived record: with consolidation on, the consolidation tier re-derives its own summaries under
  every policy, `off` included, on a correction or a `PUT` (#276) and on a `DELETE` or a forget
  (#267, `benchmark-results/2026-11-08-removal-reaches-tier`, E127).

`Derivation` in `memory-api` now holds the one `derivedFrom` literal; `Compaction.DERIVED_FROM_KEY`
and `Consolidation.DERIVED_FROM_KEY` are aliases of it, and a test asserts all three agree.

### Stage B — classify derived memory when cross-segment derivation is genuinely wanted

A tenant-level rollup is a real feature and Stage A forbids it. When it is wanted, the question to
answer first is **what kind of thing a derived record is**, because the answer decides the mechanism:

- **Derived-as-cache.** The record is a materialisation of live sources and can be recomputed. Then
  erasure is *cache invalidation*, which is free and needs no walk. This is the same framing
  `datomic-concepts.md` §2.1 already argues for indexes: the log is authoritative, everything
  derived is a rebuildable cache. A summary fits that description better than it fits "a memory".
- **Derived-as-record.** The record is an authored artefact someone relies on by id, with its own
  trust and lifecycle. Then it needs the closure walk, and erasure must decide per record between
  deleting it (correct, but destroys other subjects' legitimate content) and regenerating it without
  the erased sources (expensive, and only possible while the other sources survive).

**Recommendation: make as much as possible the first kind.** Persisting a summary as an independent
record is a materialised view stored as if it were a fact, and it inherits every problem materialised
views have — staleness, invalidation, and exactly this erasure obligation. If a derived record
carries its source ids and a regeneration recipe, erasure of a source invalidates it automatically,
and the "walk the closure" problem becomes "evict from a cache".

The honest limit: this only works where the derivation is reproducible. A summariser's output is not
deterministic, and re-running it costs model calls, so an invalidated global summary is unavailable
until something pays to rebuild it. That is a real cost and it is the reason to decide the
classification deliberately rather than by default.

### Stage C — a quarantine outcome, and a certificate that stays honest

Whatever Stage B decides, erasure needs a third answer besides "deleted" and "left alone":
**quarantined** — the derived record is unreadable pending repair. Then:

- `ErasureCertificate` grows `derivedQuarantined`, under the same rule as `journalEntriesRedacted`:
  reported, never inferred, and `complete()` is false while anything is outstanding.
- The journal gets the quarantine as an entry, so "why did this summary disappear" is answerable.

---

## 3. What this cannot reach, and must be said rather than discovered

- **Model weights.** If memories are ever used to fine-tune or adapt a model, that content is not
  erasable by any mechanism here. The only defence is a policy that it does not happen; if it ever
  does, the erasure guarantee has to be narrowed in writing before it is sold.
- **Exported bundles.** OKF export (D2) puts memory outside the system on purpose. An erasure cannot
  chase it. Export needs to record that it happened, so an erasure can at least *report* what left.
- **Embeddings** are fine: same segment, deleted with the record. Worth stating because a vector is
  derived content and the question will be asked.

---

## 4. Recommendation in one line

Stage A is **done**: the same-segment invariant is enforced and tested, the duplicated constant is
unified, and segment erasure is now complete by construction rather than by accident. **B and C stay
deferred** until a cross-segment derivation is actually wanted — and the enforcement is what makes
that deferral safe, because the first attempt at one now fails loudly instead of silently voiding
the erasure guarantee.

When that day comes, the decision to make first is the cache-versus-record classification in Stage
B, deliberately, rather than inheriting it from whatever the first rollup feature happens to do.
The refusal message is the prompt: someone will hit it, and it tells them what the trade is.
