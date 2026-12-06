# Deployment profiles (#41)

Four profiles ship with the server under `memory-server/src/main/resources/profiles/`:
`swe`, `harness`, `enterprise` and `assistant`, one for each segment in
`segment-directions-2026-10-31.md` §6.1. `memory.server.profile=<name>` selects one;
`memory.server.profile=<path>` still loads a file. A profile supplies every policy setting, so
when one is named it wins over the individual `memory.server.admission.*`, `isolation.*`,
`validation.*`, `events.*` and `review.*` properties. Each of those set to a value the profile
discards is named in a WARN at start and in `profile.overridden` on `/api/v1/config`, a comma list
of property names, empty when there are none (#245). Profiles are opt-in: with none named the
server runs the library defaults, as before, and reports the profile `adhoc`.

Each file explains every setting in a comment above it, and the comment's first word says what kind
of reason it is:

- **measured**: a result in `benchmark-results/` compared this value against an alternative;
- **design**: a decision recorded in an issue or the segment analysis, with no measurement of it;
- **judgement**: a choice made for this profile, with no recorded evidence;
- **default**: the library default, left unchanged.

`ShippedProfilesTest` enforces the tags, requires measured and design reasons to cite their source,
and does not accept the tag default on a setting that a profile changes from the default.

## What each profile sets

Only the settings a profile changes from the library default are listed. Everything else is the
default. The YAML files give the full reasoning.

| profile | setting | value | kind | evidence |
|---|---|---|---|---|
| swe | `admission.may-supersede` | every authority but `AGENT`, `AGENT_TOOL` | design | #22; §6.1 swe row (human-authored files, hooks, verifiers) |
| swe | `validation.validator` | `file-citation` | design | #25; Copilot's cited memories (read, not measured); hit rate unmeasured |
| swe | `validation.file-root` | `.` (the server's working directory) | judgement | none |
| swe | `events.enabled` | `true` | design | #26; §6.1 swe row (merge, deploy, "fixed") |
| swe | `review.enabled` | `true` | design | #84 |
| harness | `isolation.require-agent` | `true` | judgement | §6.1 harness row (many agents per store); TencentDB practice read in #83 |
| enterprise | `admission.may-supersede` | `HUMAN,VERIFIER,PIPELINE,IMPORT,CONSOLIDATION` | design | #22; §6.1 enterprise row (pipeline under schema) |
| enterprise | `isolation.agent-private` | `true` | judgement | #83; TencentDB practice read in #83; #56 (poisoning run) not made |
| enterprise | `validation.validator` | `attested-computation` | judgement | #59; hit rate and read overhead unmeasured |
| enterprise | `events.enabled` | `true` | design | #26; §6.1 enterprise row (bi-temporal validity) |
| enterprise | `review.enabled` | `true` | design | #84 |
| assistant | none | the library defaults | default | none |

`admission.supersede` is `true` in all four, which is the library default. It is the one setting
here with a measured comparison behind it, and that comparison is for the enterprise row. It lifts
MemoryAgentBench conflict resolution (E91; E110 holds the cell on the current build) and costs a
little on Accurate_Retrieval, where conflicts are absent (E107). The numbers, with their intervals,
are in `benchmark-results/EVIDENCE.md` and the generated `docs/evidence.md`; they are not repeated
here by hand. Per-type scoping (#39) is the optional key `admission.supersede-types`, a comma list
of the memory types supersession applies to (`semantic,entity`); left out or empty, it is every
type, as before, and a profile without it keeps its hash. A type the registry does not know stops
the server, and so does a scope with `supersede: false`. `memory.server.admission.supersede-types`
sets it without a profile, and `/api/v1/config` reports it as `supersedeTypes`. The arms that would
justify scoping (Accurate_Retrieval against `supersede=false`, conflict resolution against the
blanket setting, n=3) have not run, so no shipped profile sets it: every profile carries the
blanket setting and that cost. For harness and assistant it is the setting E112 and E113 ran under, and they did not compare
it against `false`.

**swe is unmeasured.** No protocol exists for the coding segment (§6.3), so the file says so on its
first line (decision 7, #62).

No arm in `benchmark-results/` ran under any of these profiles. The harness profile could not
reproduce E112 as it stands, because that harness writes without an `agentId` and the profile
refuses such writes.

## What a profile cannot set yet

The schema (`ProfileLoader`) carries admission, isolation, validation, events and review. The other
§6.1 columns are not profile fields yet, and the files list them as not set: the unit and surface
(the file projection layout), retrieval defaults (BM25-only, the 3-hop walk, the recall budget),
the consolidation cadence (`memory.server.dreaming.*`, #30), expiry and TTL, per-store mounts
(attachments, #23), and the derived-source policy
(`memory.server.derived.on-source-retired`, #267; a server property, off by default). That policy
decides only what the store does to a derived record whose source is retired; the consolidation
tier re-derives its summaries on a correction, a `PUT`, a `DELETE` or a forget under every value.

## Tests

- `ShippedProfilesTest` (memory-server) loads each profile by name, checks it against the values
  documented here, and reads every field back from the built `Memory`: the engine's write policy,
  the secured store's isolation policy and validator, the admission settings, and the review queue.
  It also exercises the file-citation root on a cited memory and the event webhook. Then it resets
  each changed setting to the default on its own and requires the built memory to change. A key
  that does nothing fails the test. The test also checks that the four profiles all differ from
  one another.
- `BundledProfileHttpTest` boots the server with `memory.server.profile=enterprise` and checks what
  `/api/v1/config` reports.

`validation.validator` also accepts `source-span` (#266): a fact is re-read against its cited span in
its `source` record on every read. `memory.server.retrieval.source-channel` (default `false`) fuses
source text into text recall; it is a property, not a profile key.

`memory.server.admission.source-layer` (default `false`, #266) is a property, not a profile key: it
keeps the text facts were extracted from as a `source` record each fact cites. A profile file does
not carry it yet; `/config` reports it in `admission` when on.
