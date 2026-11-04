# OKF, git-as-a-database, and what DartVault should take from it

**Read at source 2026-09-07**: `github.com/okf-memory/okf-agent-memory` @ `d4c523e`, MIT, Go, zero
dependencies. Implements **Open Knowledge Format v0.2**, a spec published under
`GoogleCloudPlatform/knowledge-catalog`. Memory is plain Markdown with YAML frontmatter under
`knowledge/`, versioned in the project's own git repository.

---

## 1. What OKF actually is

A **format and a convention**, not a database. The unit is a *concept* — one Markdown file. Its
frontmatter (`pkg/okf/types.go:18-46`) carries:

| field | meaning | our equivalent |
|---|---|---|
| `generated: {by, at}` | who authored it and when | `recordedAt` + writer identity |
| `verified: [{by, at}]` | verification **events**, a list | `Trust` — but ours is a scalar |
| `status` | `draft \| stable \| deprecated` | no direct equivalent |
| `stale_after` | authored expiry date | `TemporalValidity.expiredAt` |
| `sources[]` | provenance, with `usage_count` | provenance |
| `attestation` | verifiable-computation metadata: runtime, executor, attester, parameters | **nothing** |

Retrieval is in-memory BM25 over concepts plus an inbound/outbound link graph
(`pkg/okf/search.go`), with hierarchical `index.md` files for progressive disclosure. Writes are
`os.WriteFile` (`pkg/okf/mutate.go`) — no locking, no transaction; git is the concurrency story.

**The granularity is the file.** Grepping `pkg/okf` for subject/predicate/triple/claim returns one
comment. There is no fact-level structure, and therefore **no fact-level supersession**.

---

## 2. Four things worth taking

**2.1 Trust as an event list, not a scalar.** `Verified []Verified` records *every* verification with
actor and timestamp. Ours collapses to one `Trust` level, which cannot answer "when did a human last
confirm this, and who". For an enterprise audit that question is the whole point. Their newest commit
(`d4c523e`) adds the consistency rule too: a verification older than the generation it verifies is
**superseded** and gated under `--strict`. That is a temporal ordering rule on trust, and we have no
equivalent.

**2.2 `status` and `stale_after` as *authored* lifecycle.** We derive validity from contradiction: a
claim lives until something displaces it. OKF lets an author say "this expires on 2026-12-31"
regardless of whether anything contradicts it. Both are needed — a quarterly figure goes stale with
no correction ever arriving — and we have the field (`expiredAt`) without the ergonomics.

**2.3 Human-auditable diffs are a governance feature, not an implementation detail.** `git diff` over
memory is review; `git log` is provenance; a pull request is an approval workflow. Our store changes
records opaquely. **This is the single biggest thing git-as-a-database gets right**, and it is what
an enterprise buyer will ask about first.

**2.4 Attested computation.** `AttestedComputation{runtime, computation, executor, attester,
parameters}` records that a value came from a verifiable computation rather than from a model's
opinion. We have nothing like it, and for memory that drives decisions it is a real gap.

---

## 3. Where git-as-a-database stops, which is where DartVault begins

These are limits of the *substrate*, not criticisms of OKF — it is doing something else.

| limit | consequence | DartVault answer |
|---|---|---|
| **File granularity** | a correction rewrites a document; no `(subject, predicate)` supersession | claim-level admission — the measured multi-hop gain of E71 in `benchmark-results/EVIDENCE.md` |
| **No secondary index** | search is a full in-memory scan of the bundle | sharded `(scope, subject, predicate)` index |
| **No transactions** | `os.WriteFile` with no lock; concurrent writers conflict in git and need a human | distributed admission as read-modify-write |
| **No temporal query** | `git log` shows history; "what did we believe on 2026-06-01" needs a checkout | bi-temporal validity evaluated in the scan |
| **Repo scale** | a knowledge bundle, ~10³ concepts | ~10⁸ claims |

**The honest framing: OKF and DartVault are complementary, and saying so is the stronger position.**
OKF is right for a project's curated knowledge — small, authored, reviewed, and living beside the
code. It is not built for a memory that accumulates 10⁸ machine-extracted claims and must resolve
contradictions between them. Competing with it on its own ground would be a mistake; being the
place its bundles graduate to is not.

---

## 4. Proposal: OKF as an interchange format

**Import and export an OKF bundle.** This is an adoption on-ramp and an anti-lock-in guarantee in
one, and it is cheap because the format is plain text with a published spec.

- **Import** — an OKF bundle becomes memory records. `generated` maps to `recordedAt`, `verified[]`
  to trust events, `stale_after` to `expiredAt`, `sources[]` to provenance, the link graph to claim
  edges. A team already using OKF in git points us at `knowledge/` and gets scale, temporal query
  and claim-level correction without re-authoring anything.
- **Export** — a scope renders back to a conformant bundle. **This is the part that sells it**: the
  customer can always leave, and can review their agent's memory as a pull request. "Vendor-neutral
  format in, database guarantees out, plain files back out again" is a much stronger story than any
  proprietary format.
- **Round-trip test as the correctness gate** — import a bundle, export it, and require the result
  validate against `okf validate`. That is a real conformance test and it is cheap to run.

### The harder, more valuable half: bring the audit trail with it

Adopting the format without the reviewability misses the point of 2.3. Two concrete pieces:

1. **An append-only admission log** — every admit, supersede and expiry as a durable, diffable
   record. Not a debug log: the artifact an auditor reads. We already produce the information
   (`AdmissionDecision`, `InvalidationClaim`); it is not durable or exportable.
2. **Trust as events** (2.1) so "who last verified this and when" is answerable.

Both belong in **`memory`, Apache** — they are correctness and governance semantics, and per the
allocation rule in `dartvault/docs-internal/agentic-memory-plan.md`, a customer must be able to read
how their memory decides what to forget. DartVault makes it fast and distributed; it must not be
where it is defined.

---

## 5. Risks and what would change my mind

- **Spec churn.** OKF is v0.2 and the repo is weeks old; the newest commit changes validation rules.
  An importer pinned to v0.2 with a conformance test is fine; building semantics *on* the spec is not.
- **The mapping is lossy in one direction.** OKF concepts are documents; our claims are triples.
  Import is a decomposition (document → claims) that cannot be perfectly reversed. Export should
  therefore render *narrated* concepts — which is what `ClaimTrunk` already does — and the
  round-trip test must assert conformance, not byte-identity.
- **If the industry standardises on OKF as a storage format rather than an interchange one**, the
  interop story is weaker than being OKF-native. Nothing measured here says which way that goes; the
  importer is the cheap hedge either way.
- **Do not adopt the file-granularity model.** It is the one thing in OKF that would cost us the
  measured result: fact-level supersession earns the multi-hop gain of E71, and a
  document-granular store cannot express it.
