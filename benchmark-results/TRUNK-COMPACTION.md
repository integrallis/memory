# Trunk compaction

**Status: spike built and unit-proven end to end. Not yet measured on any benchmark.** Everything
below that is a number is *measured here* and cited; everything that is a claim about what trunks
will do is a *prediction*, written down in advance so it can be wrong.

## The idea

Two pieces already existed here and had never been connected.

`Consolidation` **compacts** — every N chunks become a section, every M sections an arc — but it
groups by *position in the ingestion stream*. It is entirely blind to what its sources are about. It
compacts neighbours, not relatives.

`ClaimGraph` **relates** — it walks from an entity across claim edges — but it *expands*. It hands
back every claim it crossed, as evidence, for the model to assemble.

So compaction did not know about relatedness, and relatedness did not compact. A **trunk** is the
join: one entity's bounded neighbourhood, rendered as a single retrieval unit.

## Why this shape, and not another

The motivating measurement is E15, taken 2026-09-04 on FactConsolidation `mh_6k`, n=15 per arm,
identical conditions:

| storage | chaining | SubEM |
|---|---|---|
| 1000-token chunks | none | 0.067 |
| extracted claims | none | **0.000** |
| extracted claims | two-hop walk | **0.400** |

Atomising text into claims and retrieving them flat is *worse than not atomising at all*. The reason
is mechanical: a chunk carries roughly fifty facts, so a top-10 retrieval hands the model ~500 facts
and occasionally catches both ends of a chain by luck; ten atomic claims almost never do.
**Atomisation narrows retrieval.** Only traversal pays it back.

But traversal pays it back expensively. On the same arm, SubEM 0.400 came with **F1 0.024** — the
right answer present, buried in a dump of walked evidence.

That frames the design target precisely:

- A **chunk** is dense but not contradiction-decidable. No single sentence inside it can be retired.
- An **atom** is decidable but narrow.
- A **trunk** should be both — dense because it carries a neighbourhood, decidable because the atoms
  remain underneath it and the trunk is only ever *derived*.

## History is the compaction

The property that makes this more than a caching trick: a trunk narrates superseded claims **beside**
current ones, with their intervals.

```
igor of kiev
  spouse: Olga of Kiev [until 2026-03-02T00:00:00Z], then Nadia of Kiev [current]
  occupation: prince [current]
  olga of kiev death-place: Rodez [current]
  nadia of kiev death-place: Pskov [current]
```

That is five claims across three entities, including one supersession, in one retrieval unit. It is
strictly denser than two claims plus an invalidation record, and it answers both the current question
and the as-of question from the same text. Flattening to the current value would throw away the
property the derived graph gives for free.

It also changes what the model is asked to do. Handing a reader two claims that disagree gives them a
puzzle; one line saying which held when gives them an answer.

## Deliberate choices

**No model in the loop.** The rendering is structural and deterministic. For a first arm that is the
point: it cannot hallucinate a relation the claims do not assert, and it separates "does one dense
record per neighbourhood help" from "is the summariser any good". Passing the narrative through a
summariser is the obvious second arm and a separate measurement.

**Bounded, not discovered.** Connected components of a claim graph are typically one blob, because
everything eventually links through some shared entity. So neighbourhoods are bounded rather than
found: anchors are taken busiest-first, each takes the still-unclaimed claims within `maxHops` of
itself up to `maxClaims`, and **every claim lands in exactly one trunk**. Overlapping trunks would be
duplication dressed as compaction — the same fact retrieved twice and counted twice.

**Rebuilt in a pass, not per write.** Compaction means nothing until the claims that belong together
have arrived, and re-deriving on each incoming claim would spend a rebuild per write to produce
something the next write discards. Same shape as the consolidation flush.

**Derived, never a replacement.** Raw claims stay exactly where they were. Trunks carry
`derivedFrom`, retire by supersession rather than deletion, and never delete anything.

## The prediction, written before the measurement

Trunk compaction should:

1. **Raise conflict-resolution F1 sharply while holding SubEM**, because the answer stops arriving
   buried in walked evidence. Current: SubEM 0.400 / F1 0.024 on the single-sample arm; 0.187 across
   three samples.
2. **Raise long-range judged precision** — the half that *dropped* when the tier beat flat retrieval
   (recall 0.106 → 0.231, precision **0.449 → 0.300**, f1 0.159 → 0.246).

**If precision does not move, the idea is wrong** and should be dropped rather than tuned.

### Correction, 2026-09-05: this prediction was aimed at the wrong lever

Measured after writing the above (E37). F1 on this benchmark is bounded by *generation verbosity*,
not by what retrieval returns: gold answers average 1.7 words against 20.6-word predictions, capping
per-answer precision near 0.08, and the ported metric additionally scores `"France."` as zero
against gold `"France"` for want of punctuation normalisation. With SubEM at 0.550 the terse-answer
F1 ceiling is 0.550 against 0.177 achieved — 0.373 of that gap is how the model writes, and trunk
compaction cannot touch it.

So the honest restatement is: **trunks should raise SubEM, or raise the fraction of retrieved
context that is on-topic, at equal or lower retrieved-token count.** F1 stays reported but is not
the discriminator it was picked to be. The answer prompt is the F1 lever, and it is a separate
experiment that should be run against *both* arms so it cannot flatter either.

## Known open tension, to be measured rather than argued

A trunk includes a hop claim that is *independently* valid even when the edge that reached it has
been retired. Olga's death-place survives Igor's remarriage, so it appears in his trunk while a walk
would exclude it by construction.

The trunk is therefore **more complete** and the walk **more precise**. Which is better is a
measurement, not a preference. If the trunk's extra context costs precision, marking hop claims whose
path is no longer current ("formerly related") is the obvious next refinement — but it is a guess
until the numbers say the problem is real.

## Caveats on everything above

- n=15 per arm on E15, one dataset, one context length. Enough to decide what to build next; not
  enough to be a claim about the axis.
- The three-sample widening scored 0.187, well under the single sample's 0.400. Single samples
  mislead, which is exactly what the working agreement says.
- No trunk number exists yet at all.
