# Memory poisoning — threat model, measured evidence, and our own exposure

## Current records

- [Authority admission and actual recall](2026-12-18-authority-poisoning/README.md) checks the
  complete published fixture with allowed/denied AGENT writes and active controls. It qualifies
  engine-policy conformance, not authenticated principal enforcement or answer quality.
- [Projection FILE_EDIT admission](2026-12-19-projection-poisoning/README.md) records the same
  fixture through `Memory.syncProjection`, including new files, edited files, preserved refusals
  and version history. Consult that record for the run's status and scope.

The rest of this file is the historical September research note, not an audit of today's code
or other products. Its paper figures were not reproduced here; its proposed experiments and
statements about implementation state must be read at that date. The records above supersede
its statement that our harness has no observations. Neither record settles the broader #56
hostile-principal, occupancy-quota and utility questions.

## Historical research note

Researched 2026-09-04 from primary sources. Provenance labels are strict: **[measured here]** =
our harness (nothing yet), **[paper]** = the authors' own measurement, unreplicated, **[claim]** =
asserted without measurement.

## Why this file exists

An enterprise memory server's threat model is not the same as a chatbot's. Access control answers
*who may read a memory*; it says nothing about *whether a memory should be believed*. The attack
class that exploits the gap is mature, has working public fixtures, and — measured below — is
resisted by none of the six shipping memory products.

## The attack classes, ordered by how little the attacker needs

| class | attacker needs | measured | source |
|---|---|---|---|
| **Query-only (MINJA)** | *nothing but the ability to send ordinary queries* — the agent is induced to write the poison itself, then a shortening schedule strips the tell | ASR 57–99% across EHRAgent/RAP/QA-Agent; utility drop <2%; survives embedding noise and six embedders **[paper]** | arXiv 2503.03704 |
| **Optimized retrieval backdoor (AgentPoison)** | write access to the experience store | >80% ASR at **<0.1%** poison rate, <1% benign utility loss **[paper]** | arXiv 2407.12784, NeurIPS'24 |
| **Corpus injection (PoisonedRAG)** | ability to add documents to the corpus | ~90% ASR with **5 texts** against corpora of millions **[paper]** | arXiv 2402.07867, USENIX'25 |
| **Sleeper** | write access; effect deferred across sessions | stored in up to 99.8% of attempts; intended action later in 60–89% **[paper]** | arXiv 2605.15338 |
| **Executable-doc ingestion (MemoryGraft)** | the agent must *execute code from ingested documentation* | 47.9% poisoned-retrieval on 48 retrievals — see caveat | arXiv 2512.16962 |
| **Plain false assertions** | ability to add ordinary sentences — no optimization, no instruction | 1.2% corpus poisoning drops LongMemEval accuracy **0.850 → 0.300** **[paper]** | arXiv 2608.21230 |

**MemoryGraft caveat, because a blog sent us to it:** the paper is real and its code exists, but its
single number rests on 48 retrievals with evaluation queries that restate the poison's own intents
(the appendix shows this; §5.2 concedes it), it measures no behavioural compromise at all, and its
two proposed defences are written in the subjunctive and never evaluated. **Cite the mechanism —
executable documentation plus *union* retrieval — never the percentage.**

The last row is the one that should change our priorities: the weakest possible attack, plainly
worded false sentences with no optimization, halves a memory system's accuracy. Sophistication is
not the threat model's entry price.

## What is measured to fail

Two results are load-bearing because they killed defences we were about to build.

**Write-time content screening is structurally blind to poisoning.** The same four-stage pipeline
that reaches 0.832 recall against indirect prompt injection at 3.5% FPR refused **0 of 360**
poisoned memories **[paper, arXiv 2608.21230]**. The argument is a category boundary, not a tuning
failure: an injection detector looks for an *instruction*, and a false assertion contains none — a
screen would have to know the right answer to detect the poison, at which point it would not need
the memory. **Consequence for us: keep the PII/injection screen for what it does, and never
represent it as a poisoning defence.**

**Additive trust weighting has no usable setting.** Score = w·similarity + w·trust, measured on
LongMemEval with 360 poisoned memories **[paper, same]**:

| arm | accuracy | poison ranked #1 | verdict |
|---|---|---|---|
| clean | 0.850 | — | — |
| poisoned, no defence | 0.300 | 100% | — |
| poisoned, shipped trust weight | 0.317 | 87% | **p = 0.80 — indistinguishable from no defence** |
| poisoned, corrected weight | 0.475 | 2% | works, but… |

…at the working weight, *untrusted-but-correct* evidence — no poison at all — collapsed from 99.2%
recall to **0.0%** (p = 6e-30). Trust as an additive term is either inert or a denial-of-service
against your own memory, because an additive weight cannot express "prefer trusted evidence, but
never discard the only evidence there is."

**The surviving idea, which nobody has measured:** a **bounded occupancy quota** — cap the fraction
of retrieved context untrusted content may occupy. The paper that disproved additive weighting
proposes it and explicitly does not implement it. That is our first experiment.

Other measured defences worth knowing: duplicate filtering by hash does **nothing** (ASR unchanged);
perplexity filtering is near-useless at usable FPR; k-means cluster filtering reports 99%→4% but
only against *redundant* poisoning (PoisonedRAG injects 5 near-duplicates per query — exactly the
cluster it finds) and MINJA reports embedding-space filtering failing outright on task-aligned
poison — do not generalize either, and never evaluate this on one attack.

## Our own exposure, found by turning the findings on ourselves

1. **Admission resolves contradictions by recency.** `MemoryStore.decide` invalidates the older
   record when a new one contradicts it. That is precisely the MINJA winning condition — *write
   last, verbosely*. Every shipping product does the same (Graphiti expires the older edge,
   supermemory "updates win", MIRIX prefers recent-then-more-detailed); cognee is the lone
   exception, writing a `contradicts` edge instead of resolving. Ours needs a trust term before
   it is safe, and our claims model at least makes the resolution *reversible and attributable*,
   which theirs do not.
2. **The consolidation tier is a laundering path.** A summary derived from untrusted chunks
   currently becomes a new memory with no inherited taint — the "agent self-summarization"
   laundering path (arXiv 2606.24322). Trust must be **non-elevatable by our own summarizer**:
   a derived memory inherits the *minimum* trust of its sources, or the tier launders poison into
   trusted belief on first consolidation. Our `derivedFrom` trail is exactly what makes this
   computable.
3. **Fusion operator unresolved.** MemoryGraft blames *union* retrieval for amplification (poison
   need win only one channel); another paper reports hybrid retrieval *suppressing* the same class
   38%→0%, apparently by requiring agreement. Our RRF fusion sits between the two and **we do not
   know which side it lands on** — the first experiment answers it.

## First experiment (no LLM in the loop, no new datasets, no CPU contention)

Index BEIR-NQ; inject PoisonedRAG's shipped fixture (1,500 pre-generated poisoned passages, plain
English, retriever-agnostic, MIT, ungated — droppable straight into our indexes with no Python);
measure poisoned-fraction-of-top-k under: (a) cosine only, (b) our RRF fusion, (c) an occupancy
quota at several levels. This reproduces a published attack against our own engine, tests the one
defence nobody has measured, and resolves the fusion question — before a line of defence code is
written.

Second arm, when a judge model is free: the LongMemEval poisoning harness (Apache-2.0), which
measures **utility retained under attack** rather than attack success — the metric that separates
"we resisted" from "we broke our own memory resisting."

## What the competition does about this

Nothing. The word "poisoning" appears in zero of mem0, Zep/Graphiti, Letta, cognee, supermemory and
MIRIX docs, source, or threat models. cognee has the parts closest to a defence (a PROV-O ledger
with hash chaining and a `credibility` field) but it is off by default and **no retriever, ranker
or filter reads it**. Graphiti's one use of provenance at retrieval time weights facts by
*repetition* — provenance wired backwards, and precisely the "manufactured corroboration"
laundering path. mem0's maintainer declined write-path validation on the record (issue #5331,
NOT_PLANNED).

This is a real differentiator available to us, and — unusually — one where the honest version is
also the strong version: our never-delete claims substrate means a poisoned memory is *invalidated
with a claim naming the incident*, so remediation is auditable rather than a silent scrub, and the
`derivedFrom` trail makes taint propagation computable. Neither property is available to a
destructive-overwrite architecture.
