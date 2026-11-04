# Predicate vocabulary: how the field does it, and what we should do

**Problem, measured.** A claim can only correct one it shares a `(subject, predicate)` key with.
Extraction is stateless per document, so the same relation gets named differently on different
documents and the correction is lost. Measured 2026-09-07 against the live server, 6 repetitions
per pair, fresh scope each time:

| correction pair | superseded | predicates produced |
|---|---|---|
| Thomas Kyd → Leeds | 6/6 | `birthplace` ×6 |
| Soviet Union capital → Russellville | 6/6 | `capital` ×6 |
| Germany continent → Africa | 6/6 | `location` ×6 |
| **Bengaluru continent → Oceania** | **3/6** | `location` ×6, **`located-in` ×3** |

Not cardinality (metadata read `cardinality: one`), not sampling temperature (already set to zero).
It is vocabulary instability. In the full Conflict_Resolution run this shows up as ~55 of 800 answers
returning a value the corpus had already corrected.

---

## 1. What the field does — read from source, 2026-09-07

| system | vocabulary | how an extracted relation is resolved | retroactive merge |
|---|---|---|---|
| **Graphiti (Zep)** | *Optional declared* edge types as Pydantic models, constrained per `(source_type, target_type)` signature by `edge_type_map` — `graphiti_core/utils/maintenance/edge_operations.py:122-163` | **One LLM call per extracted edge.** `resolve_extracted_edge(...)` takes `related_edges` (same endpoints) and `existing_edges` (broader) and returns `(resolved, duplicates, invalidated)` — dedup and contradiction-invalidation in the same step, lines 623-660 | **Yes**, at write time |
| **Cognee** | *Optional* RDF/OWL ontology file, `rdflib` resolver; **fuzzy string matching**, `difflib` at cutoff **0.8** — `modules/ontology/matching_strategies.py`, `ontology_env_config.py:23` | `find_closest_match(name, category)` maps an extracted name onto an ontology term | Maps onto the ontology; no term-to-term merge <!-- not a measurement --> |
| **HippoRAG-v2** | **None** — free OpenIE triples | **Synonymy edges**: cosine-KNN over *entity* embeddings with `synonymy_edge_topk` and `synonymy_edge_sim_threshold`, algorithm `cosine_knn_v1` — `HippoRAG.py:321-323, 1265-1277` | **No merge** — it *adds an edge* so the graph connects anyway |
| **Knowl** | `subject + relation` key, write-time supersession — the same design as ours, with a `KNOWL_SUPERSEDE=0` ablation | not evident from the bridge | not evident |
| **ours, today** | free minting → `PredicateCanon` morphology → optional `PredicateVocabulary` SPI (empty by default) → *new* known-predicate feedback | exact `(subject, predicate)` match | **No** |

**Three things worth taking from that reading.**

1. **Nobody in this set merges predicates retroactively except Graphiti, and Graphiti pays an LLM
   call per extracted edge.** At our extraction density — ~70 claims per 1,000-token chunk — that
   is not affordable: the 800-question Conflict_Resolution run would add ~57,000 LLM calls.
2. **HippoRAG's trick is the interesting one, and it is cheap.** It does not merge at all. It adds
   *synonymy edges* from embedding KNN, so two names for one thing stay distinct but become
   connected. Non-destructive, no LLM, and it degrades gracefully when the threshold is wrong.
   It is applied to **entities**; nobody in this set applies it to **relations**.
3. **Both mature commercial systems make the ontology optional and user-supplied** (Graphiti's
   edge types, Cognee's OWL file). That is what our `PredicateVocabulary` SPI already is, and it
   validates leaving it empty by default rather than shipping Wikidata.

---

## 2. Proposal

Four layers, cheapest first. Only **B** is new work.

### A. Known-predicate feedback — *done 2026-09-07*
`MemoryStore.knownPredicates(scope, limit)` reads the relations a scope already holds off the
claim-key index; the extractor is offered them as a preference, never a closed set. Forward-only
convergence, no extra call.
**Gap it leaves:** capped at 80 by frequency, so the tail keeps fragmenting — and rare relations
are exactly the ones with fewest claims to correct against.

### B. Predicate equivalence classes — *proposed, then REJECTED by its own gate; see 3a*
At admission, look up the incumbent not only by the exact key but by **any predicate in the same
equivalence class for that subject**. Classes are built by cosine-KNN over predicate embeddings,
computed per scope and cached.

Cheap for a structural reason: a corpus has **tens** of predicates (E18: 109 raw → 63 after
canonicalisation) where it has thousands of entities. Embedding 63 short strings once per scope is
nothing, and the class map is a small in-memory structure beside the existing claim-key index.

Non-destructive like HippoRAG's version: nothing is rewritten, the stored predicate stays as
extracted, and the equivalence is consulted only when looking for something to supersede. If the
threshold is wrong we lose or gain a correction — we never corrupt a record.

**The risk that decides the threshold, and it is real:** `founded-by` and `founded-in` are
lexically and semantically close and are *different relations* — E18 already records this as the
reason `PredicateCanon` refuses to strip `-by`/`-in`/`-at`/`-with`/`-for`. A threshold that merges
`location`/`located-in` may also merge those. **This must be measured before it ships, not tuned
afterwards.**

### C. Declared vocabulary — *already exists*
`PredicateVocabulary` SPI. Right answer wherever the customer has a real schema: CRM fields, an
issue taxonomy, an org chart. Graphiti and Cognee both land here. No work needed; it needs
documenting as the recommended enterprise path.

### D. Periodic predicate consolidation — *deferred*
A background pass that clusters predicates and **rewrites claim keys**, fixing history rather than
only new writes. Same shape as the existing consolidation tier, so it has a natural home. Deferred
because B fixes the same symptom non-destructively and a rewrite pass that is wrong is expensive to
undo.

*Built as a dry run, 2026-11-03 (#54); unmeasured on a benchmark scope.* B was rejected (3a), so D
is now the only path that reaches history. It is split so that being wrong is cheap:
`MemoryStore.proposePredicateConsolidation` writes nothing and returns a plan — merges with
evidence counts, the claims that would move key, and the supersessions that would newly fire or
stop firing (a valid-time replay of each touched key, merged against separate). Applying is a
separate compare-and-set call on the plan's fingerprint; it writes new versions and retires the
originals without deleting them, journals every write, and `revertPredicateConsolidation` undoes
it. The signal is a `PredicateEquivalence`: a declared vocabulary (C) today, the object-domain
agreement of 3a once it passes its own gate (#53). Nothing infers merges from name similarity.

---

## 3. How B gets measured before it ships

1. **Offline threshold sweep, on our own predicates.** Take the predicate list from a real
   Conflict_Resolution run, embed, cluster at cosine thresholds from 0.70 to 0.95, and hand-label <!-- not a measurement -->
   every merge the sweep proposes. Report **bad merges** (`founded-by` with `founded-in`) against
   **caught synonyms** (`location` with `located-in`). Publish the whole table, including the
   thresholds that fail — this is exactly the case where one number would hide the trade.
2. **Unit, at the size the data has.** The Bengaluru pair must supersede 6/6, and a `founded-by` /
   `founded-in` pair must **not** merge, pinned as tests.
3. **System.** Re-run Conflict_Resolution and report two numbers: the stale-win count (currently
   ~55 of 800) and the SF average, under the **production** prompt — because the whole point is
   that the store should not need the reader to be told how to resolve a conflict.

**Kill criteria, stated in advance.** If no threshold separates the two classes cleanly on step 1,
B does not ship: an equivalence map that merges `founded-by` with `founded-in` corrupts multi-hop
chains in a way that is far worse than a missed correction. In that case the answer is C for
customers with a schema, and D as the deferred fix, and we say so.

---

## 3a. RESULT: the gate failed, and layer B does not ship as designed

Measured 2026-09-07, `:memory-bench:predicateSweep`, gemma-300m over 44 relations taken from a real
extraction run, against 20 hand-labelled must-merge pairs and 15 must-not-merge pairs.

**Its figures are not traceable to an artifact:** the sweep printed its table to the
console and the output was never committed. No file under `benchmark-results/` holds it and
`benchmark-results/EVIDENCE.md` has no row for it, so the pair similarities and the per-threshold
catch and bad-merge counts are not reproduced on this page. Re-derive them with
`./gradlew :memory-bench:predicateSweep`. What the run showed, without its figures:

**`founded-by` / `founded-in` embeds higher than most of the 20 pairs that must merge.**

| threshold | verdict |
|---|---|
| 0.80 | corrupts: catches synonyms and bad merges together <!-- not a measurement --> |
| 0.88 | corrupts <!-- not a measurement --> |
| **0.90** | clean but useless: no bad merge, and only a few of the 20 caught <!-- not a measurement --> |
| 0.92 | clean but useless <!-- not a measurement --> |

Templating the predicate into a sentence (`the founded-by of something`) does not fix it: the same
pair still scores almost as high, and the first clean threshold still catches only a minority of the
20. The overlap is not an artifact of embedding a bare token.

**The kill criterion stated in section 3 fires.** An equivalence that merges `founded-by` with
`founded-in` corrupts multi-hop chains, which is a worse failure than the missed correction it
would fix. **Embedding similarity over predicate names is rejected.**

Worth keeping the two rows that make the point: `located-in`/`located` is the highest-scoring
must-merge pair, and `employer`/`employee` — an inverse, not a synonym — scores above several pairs
that must merge. Embedding a relation *name* measures how alike the words are, and the thing
we need to know is what the relation *does*.

### What the failure suggests instead — object-domain agreement

The signal that separates `founded-by` from `founded-in` is not in the names. It is in the
**values**: `founded-by` takes people, `founded-in` takes places. `location` and `located-in` both
take continents. Two relations on the same subject are plausibly one relation when the objects
already stored under them are drawn from the same domain.

This is strictly better on three counts. It is a **data** signal rather than a language one, so it
is i18n-neutral where a name-similarity rule is not. It needs no threshold on a name embedding. And
it can only fire where the store already holds evidence, so it stays silent at cold start rather
than guessing.

**Not implemented and not yet measured.** It needs the same gate this one failed: a labelled sweep
before any of it ships. Recorded here because it is what the negative result produced, and because
the next person to have the name-similarity idea should find the measurement that rules it out.

## 4. The query-driven variant, recorded rather than proposed

Raised 2026-09-07: mint or rank predicates from **query** language rather than write frequency.
The relations worth stabilising are the ones people ask about; a predicate nobody queries can
fragment harmlessly. Two forms:

- **Ranking** — use query frequency instead of write frequency to choose which relations are fed
  back in A and which get consolidated first in D. Strictly better signal than the write counts
  used today, and cheap.
- **Minting** — when questions repeatedly ask about a relation the store has no key for, introduce
  one and backfill. Inverts the usual direction: schema from reads, not writes. **Speculative,
  no evidence, and untried in any system read above.**

Both need a query log, which does not exist at cold start — the same prerequisite already recorded
in `TrunkStrategy` for learned trunk depth. Worth building once, since it unblocks both.
