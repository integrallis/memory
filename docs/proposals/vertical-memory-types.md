# Memory-type coverage audit, and vertical types as an enterprise capability

## 1. Audit: what we cover

Seven built-ins in `TypeRegistry.builtIns()`, plus working memory as a separate mechanism:

| type | present | notes |
|---|---|---|
| `semantic` | ✅ | facts and claims; the atomised path whose multi-hop gain is E71 |
| `episodic` | ✅ | events, with a TTL policy |
| `procedural` | ✅ | how-to |
| `entity` | ✅ | per-entity |
| `persona` | ✅ | the "core memory" of MemGPT-style systems |
| `toolbox` | ✅ | tool knowledge |
| `workflow` | ✅ | multi-step process state |
| **working / short-term** | ⚠️ | exists as `WorkingMemorySessions`, a session store with its own codec and TTL — **not a registered type**, so it inherits none of the type machinery |
| **resource / document** | ❌ | raw chunks land as `semantic`; a document is not a fact and does not want claim semantics |
| **reflective / derived** | ⚠️ | `Consolidation` writes with a caller-supplied `typeId`; nothing pins what derived memory *is* |
| **provenance / audit** | ❌ | admission and supersession decisions are not durable records (see `okf-interop.md` §4) |

**Against the field this is good coverage** — Letta has core/archival/recall, Mem0 four classes,
MIRIX six. Taxonomy is not where we are weak.

## 2. The real gap: a type controls almost nothing

`MemoryTypeSpec` is `(typeId, displayName, ttl, forgetting)`, and grepping its consumers shows the
whole surface: **only `LifecycleMaintenance` reads it**, for TTL and forgetting.

Everything that actually determines behaviour is **global**, set once per server:

| technique | measured worth (row in `benchmark-results/EVIDENCE.md`) | today |
|---|---|---|
| claim extraction | multi-hop gain (E71) | global on/off |
| supersession / contradiction detection | less reader-dependence than HippoRAG (E83) | global |
| record size | accuracy at fixed budget (E51–E61) | client-side, per request |
| `retrieve-num` | multi-hop gain, peaking at k=40 (E75) | global |
| graph hops | small multi-hop gain, saturating at 1–2 hops (E71) | global |
| trunk narration | fewer tokens for identical content (E50) | global |
| trust floor | — | global |
| consolidation | judged f1 on long-range (E11) | global |

So a deployment that wants contracts stored as superseding claims **and** support tickets stored as
episodic chunks with a 90-day TTL cannot have both. It picks one server configuration and lives
with it. **That is the enterprise gap**, and it is a composition problem rather than a research one:
every parameter above already exists, is already switchable, and already has a measurement behind it.

## 3. Proposal: a vertical memory type is a named policy bundle

Extend `MemoryTypeSpec` from a lifecycle record to a full policy record:

```
MemoryTypeSpec(
  typeId, displayName,
  ttl, forgetting,                    // today
  ExtractionPolicy,                   // none | claims(vocabulary) | summarise
  AdmissionPolicy,                    // dedup, contradiction detection, claim key, trust floor
  RetrievalPolicy,                    // mode, k, graph hops, narration, rerank, record size hint
  ConsolidationPolicy                 // off | tiered(shape)
)
```

Each policy is a record of settings that already exist; none is new machinery. What is new is that
they become **per-type** rather than per-server, and that a type is therefore a *configuration of
the techniques* rather than a label on a row.

**Three verticals, to show the shape:**

| vertical | extraction | admission | retrieval | lifecycle |
|---|---|---|---|---|
| **Contract clause** | claims, customer's CLM vocabulary | supersede on `(party, clause)`, trust floor `AUTHORITATIVE` | hops 2, narrated | never forget |
| **Support ticket** | none — store the text | dedup only, no contradiction detection | hops 0, k 10, large records | TTL 90 days |
| **Policy document** | claims | supersede, require a human `verified` event before `AUTHORITATIVE` | hops 1 | never forget, pinned |

The support-ticket row is the important one: it says **"do not atomise this"**, and the ability to
say that is as valuable as the ability to atomise. A ticket body is not a set of claims and
supersession on it would be wrong.

### How a vertical is declared

Two paths, matching how `PredicateVocabulary` is already supplied:

1. **`MemoryTypeProvider` SPI** — a jar on the classpath. Exists today.
2. **A declarative file** — YAML or TSV, no Java. This is the one enterprises will actually use,
   and it is the same choice `PredicateVocabulary.fromTsv` already made.

A vertical also carries its **`PredicateVocabulary`** and **`PredicateEquivalence`**, which is what
makes the two proposals one feature: a *Contract* type ships with the CLM schema that makes
`party`/`counterparty` one relation, and that schema is scoped to the type rather than the server.

## 4. What this must not break

**4.1 Observability, or the ablation discipline collapses.** A per-type policy that silently changes
extraction is the same failure as a toggle that silently does nothing — the thing `AblationTest` and
`/api/v1/config` exist to prevent. Requirements: `/config` reports the full per-type policy table,
and any benchmark result records which types it exercised. A number produced under mixed types
without saying so is not a measurement.

**4.2 A vertical must not shadow a built-in.** `TypeRegistry.register` already throws on a duplicate
id, with the comment that shadowing "would silently change core lifecycle semantics, which is
sabotage, not extension". That rule extends unchanged.

**4.3 Correctness stays open.** Per the allocation rule in the DartVault plan, the policy *model* and
its evaluation are Apache; multi-tenant administration of vertical definitions is the commercial
surface. A customer must be able to read what their Contract type does to their data.

**4.4 It does not fix the taxonomy gaps.** Registering working memory as a type, adding a
resource/document type, and making derived memory a first-class type are separate pieces of work.
Vertical types make those *expressible*; they do not make them exist.

## 5. Order

1. **`RetrievalPolicy` and `ExtractionPolicy` per type** — the two with the largest measured effects
   (E71, and the record-size and k results), and the two a vertical most needs.
2. **Declarative file loading**, because the SPI already covers the Java path and the file is what
   gets used.
3. **`AdmissionPolicy`** — trust floor and claim key. Needs care: contradiction detection is where
   correctness lives.
4. **`ConsolidationPolicy`**, once the long-range tier is re-measured under a current build.
5. **Register working memory as a type** and add `resource` — the taxonomy gaps, which are cheap
   once the policy bundle exists.

**Gate before any of it ships:** a per-type configuration must be *visible* in `/config` and
*recorded* in every result file, or the first mixed-type benchmark produces a number nobody can
attribute — which is the failure mode this project has now hit three times from three directions.
