# Attested computation

A memory's value either was stated by a writer (a person, an agent, a model's extraction) or was
produced by a computation. #59 makes the difference part of the record and visible on every surface
that hands a memory out, and lets a validator re-run a computation to check it.

## The record

The normative OKF v0.2 text defines a different thing under similar names: a `type: Attested
Computation` concept whose top-level `executor` and `attester` are run instructions and checking
code, not who ran or attested a value. That is carried as a `ComputationContract`, not as an
`Attestation`, and does not make a memory attested; [OKF import](okf-import.md#the-attested-computation-contract-is-not-an-attestation-367)
gives the field-by-field comparison (#367).

`Attestation` (memory-api, `com.integrallis.memory.api.provenance`) is okf-agent-memory's reading of
OKF v0.2's `AttestedComputation`, read at source in `okf-agent-memory` (`pkg/okf/types.go`, lines 84-98:
`Runtime`, `Computation`, `Executor`, `Attester`, `Parameters []Parameter{Name, Type, Required}`,
every field `omitempty`). Those five fields describe a routine. They do not say what it was run on
or what it produced, so they cannot be checked against a stored value. Two fields are added:

| field | source | meaning |
|---|---|---|
| `runtime` | OKF | what the computation runs on |
| `computation` | OKF | which computation |
| `executor` | OKF | who or what ran it |
| `attester` | OKF | who attests that it was run |
| `parameters` | OKF | the declared parameters: `name`, `type`, `required` |
| `inputs` | this library | the argument values, by parameter name, in order |
| `output` | this library | the value produced, as text |

It is stored as flat record metadata under `attestation.` (`attestation.runtime`, ...,
`attestation.output`), like `Trust` and `Verification`, so the record shape and codec are
unchanged. `parameters` and `inputs` are encoded lists: entries split by `;`, fields by `|`, both
and `\` escaped, so a name or value holding a separator cannot add an entry
(`AttestationTest.separatorsInNamesAndValuesCannotForgeAnExtraInputOrParameter`). The typed
accessors are `Attestation.of(metadata)`, `putInto(metadata)` and `Attestation.strip(metadata)`.

`ProvenanceKind.of(metadata)` is `ATTESTED` exactly when the record carries an attestation, and
`ASSERTED` otherwise. That is the declaration. Whether a re-run reproduced the value is a different
fact (below).

**Content identity.** Every `attestation.*` key is part of `MemoryRecord.contentHash()`. The
attestation is said together with the value, so the same text attested and asserted are two
memories, and neither is deduplicated into the other: merging them would lose one provenance or
invent the other. A tampered attestation is a different version, not a duplicate of the honest
one (`AttestationTest.theAttestationIsPartOfTheContentHash`).

**Declared, not proven.** Any writer can attach an attestation. It does not change trust. Only a
validator that re-runs the computation and gets the attested output confirms it, and only that
confirmation confers anything (`CORROBORATED`, as for any confirmation, #25).

**A changed value does not keep the attestation.** The REST update drops the old attestation when
the text changes and the request declares none. The projection write-back drops it when the body is
edited and the `attestation.*` entries were left as they were. An attested value sent through REST
is stored whole and never split into extracted facts, because the attestation is about that text.

## Re-running: `AttestedComputationValidator`

`AttestedComputationValidator` (memory-core, `com.integrallis.memory.core.validation`) is a
`Validator` (#25) with id `attested-computation`. It re-runs exactly three computations, on the
runtime `memory-builtin/1`:

| computation | inputs | output |
|---|---|---|
| `sum` | 1 to 64 plain decimals | their sum, compared as a number (`5` equals `5.0`) |
| `product` | 1 to 64 plain decimals | their product, compared as a number |
| `sha256` | exactly one, `data`, at most 2^20 characters | lower-case hex SHA-256 of its UTF-8 bytes, compared ignoring case |

A plain decimal is an optional `-`, 1 to 40 digits, and optionally a point and 1 to 40 digits. No
exponent, no hex, no `NaN`, no surrounding space, so an input cannot make a re-run expensive
(`1e999999999` is refused, not parsed).

The three are a closed enum in the class, selected by comparing the attested name with fixed
strings. **Nothing a record says is ever resolved as a class, a command, a script, a file or a
URL.** Any other runtime (OKF's `python3.12`, `sh`, a URL) or computation (`median`, a class name) is
`UNRESOLVABLE` with the reason, and nothing runs. `AttestedComputationValidatorTest` checks this two
ways: hostile attestations (a shell command, a command substitution in an input, `java.lang.Runtime`
as the computation, a URL as the runtime) are unresolvable and the canary file they name is never
created, and the validator's source is read and must not mention a process, reflection,
class-loading, scripting, file or network API.

| outcome | when |
|---|---|
| `CONFIRMED` | the re-run gives the attested output, and the record's content contains that output |
| `REFUTED` | the re-run gives another value (a tampered output or input), or the content no longer contains the attested output (a value edited under an old attestation) |
| `UNRESOLVABLE` | the memory is asserted, or its runtime or computation is not one of the above, or it has no output, a required parameter has no input, or an input is not one the computation accepts |

On recall (`SecuredMemoryStore`), a refuted memory is withheld and journalled, an unresolvable one
is handed out marked `UNRESOLVABLE`, and every outcome is a verification event, as for every
validator. An attestation that cannot be re-run here is therefore handed out visibly unresolvable,
never as confirmed.

`AttestedComputationValidator.attest(computation, inputs, executor, attester)` runs a built-in
computation and returns the attestation for its result, for a writer storing a computed value.

## Surfaces

| surface | attested | asserted | test |
|---|---|---|---|
| record / retrieval | `ProvenanceKind.ATTESTED`, `Attestation.of(metadata)` on every recalled copy; `validation` when a validator ran | `ASSERTED`, no attestation | `AttestedRecallTest` (memory-security) |
| REST | `provenance: "attested"` and `attestation: {...}` on store, get, search and update responses; `attestation` taken on store and update (one naming nothing is a 400) | `provenance: "asserted"`, no `attestation` | `AttestedComputationHttpTest`, `AttestedComputationValidatorHttpTest` |
| `/api/v1/config` | `attestedComputation` states the policy; `validator` names `attested-computation` when it is on | | `AttestedComputationHttpTest.configStatesThePolicy` |
| projection | OKF `attestation` key, a flat mapping (`docs/projection-format.md`) | no `attestation` key | `ProjectionFormatTest`, `ProjectionWriteBackTest` |
| OKF import and export | `attestation` block, nested in OKF's shape; the round trip preserves it field for field | no block | `OkfImportTest`, `OkfExportTest.theOkfRoundTripPreservesTheAttestation` |
| MCP tools | `memory_search` and `memory_get` lines end `[attested: <computation> on <runtime>, not re-run]`, or `re-run <outcome>` when a validator ran | unchanged | `MemoryToolsTest.anAttestedValueIsMarkedAndAnAssertedOneIsNot` |
| Spring AI recall advisor | the memory line ends `[attested: <computation>]` | unchanged | `SpringAiAdaptersTest` |
| LangChain4j retriever | segment metadata `provenance: attested`, `computation` | `provenance: asserted` | `LangChain4jAdaptersTest` |

The server turns the validator on with `memory.server.validation.validator=attested-computation`
(or `validation.validator: attested-computation` in a profile). It is off by default, like every
validator: a check on read is a write on read.

## What this does not do

- It re-runs no OKF computation outside the three built-ins. An OKF concept with
  `runtime: python3.12` imports as attested and stays `UNRESOLVABLE` under the validator. Running a
  routine described by a record would mean executing code a record supplied, which this library
  does not do.
- There is no signature check. `attester` is a name, not a key, and nothing verifies who wrote the
  attestation; a re-run checks the arithmetic, not the author.
- The three computations were chosen as safe examples, not from any measured demand.
