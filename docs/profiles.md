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

## Retrieval, dreaming and surfaces (#36)

Three sections are optional. A profile that leaves one out keeps the matching `memory.server.*`
properties in force, and `/api/v1/config` reports `profile.<section>=properties`. A profile written
before these sections existed therefore loads unchanged and keeps its `profileHash`. A section that
is present must carry every key, and it is checked like the others, with the file and line. It
enters `profileHash` and wins over its properties: each property it discards is named in
`profile.overridden`. `/config` reports every field as `profile.<section>.<key>`, and it reports
the values applied in `retrieval`, `graphHops`, `dreaming.*` and `surfaces.*`.

```yaml
retrieval:              # memory.server.retrieval.*
  mode: hybrid          # hybrid | semantic | lexical
  graph-hops: 0
  narrate-expansion: true
  recency: "off"        # "off" (the default, #842) or a weight on relevance in [0, 1], e.g. "0.80"
  source-channel: false
  fusion: rrf           # rrf | additive | adaptive; not rrf needs hybrid, the source channel, the temporal window or the entity boost
  temporal-window: false  # optional (#68): the question's time window adds a ranking
  entity-boost: false     # optional (#71): the entities the query names add a ranking
  trust-quota: 1.0        # optional (#390): the largest fraction of results untrusted memories may hold; 1.0 is off
dreaming:               # memory.server.dreaming.trigger.* and .stages.*
  every-turns: 0        # 0 is off
  every-admissions: 0
  on-session-end: false
  schedule: ""          # an ISO-8601 period such as PT24H; empty is off
  stages: ""            # comma list: duplicate-merge, stale-invalidation, verification-backfill, pattern-notes
surfaces:               # memory.server.surfaces.*
  tools: true           # every agent tool route: /api/v1/memories/tools, and the structured and guarded modules' tools
  projection: true      # /api/v1/projection
```

`temporal-window` and `entity-boost` are optional keys: left out they are `false`, and while false
they are not part of the canonical YAML, so a profile written before them keeps its `profileHash`.
`trust-quota` is optional the same way: left out it is `1.0` (off), and at `1.0` it is not part of
the canonical YAML.
The values above are the server's defaults. A surface switched off answers every route under it
with a 404 naming the switch. None of the four shipped profiles sets these sections. No arm in
`benchmark-results/` compared a value of them under a profile, so a shipped profile has no
evidence to set one from.

## Per-type decay (#85)

A profile may add an optional `lifecycle` section with one key, `decay`. It sets each named type's
expiry and decay, and every other type keeps its constants. Without the section a profile has no
decay, and its YAML and `profileHash` are what they were before the section existed. No shipped
profile sets it. With no profile named, `memory.server.lifecycle.decay` supplies the same value,
and a named profile overrides that property (reported in `profile.overridden`).

```yaml
lifecycle:
  decay: "episodic=ttl:P7D;workflow=reference"
```

Entries are `type=spec`, separated by `;`. A spec is one of:

- `reference`: the reference constants, for `episodic` and `workflow` only.
- A comma list drawn from:
  - `ttl:<ISO-8601 duration>`: a fixed lifetime, not extended by access;
  - `half-life:<ISO-8601 duration>`: relevance decays with this half-life;
  - `floor:<0..1>`: maintenance retires a memory whose decayed importance falls below it. Required
    with `half-life` and above 0, since a half-life without a floor retires nothing; refused
    without `half-life`.

A typo, an unknown type or an out-of-range value stops the server. Durations are kept in ISO form
(`Duration#toString`), so `P7D` reads back on `/api/v1/config` as `PT168H`. Decay takes effect when
maintenance runs. `/api/v1/config` reports the setting as `profile.lifecycle.decay`, and each
type's resulting constants as `type.<id>.ttl` and `type.<id>.forgetting`.

Every value is unmeasured as a default. Under the reference constants, E119 measured episodic
and workflow gold that did not all survive on either dataset (`benchmark-results/EVIDENCE.md`,
`benchmark-results/2026-11-04-w3.8-gold-survival/`), which is why every built-in type ships
timeless.

## What a profile cannot set yet

The other §6.1 columns are not profile fields yet: the unit and the file projection layout, the
recall budget, per-store mounts (attachments, #23), and the derived-source
policy (`memory.server.derived.on-source-retired`, #267; a server property, off by default). That
policy decides only what the store does to a derived record whose source is retired. Under every
value, the consolidation tier re-derives its summaries on a correction, a `PUT`, a `DELETE` or a
forget. `memory.server.retrieval.deepening`, `memory.server.retrieval.intent-gate` and the
`memory.server.rerank.*` switches stay properties: they configure the store and the reranker, not
`RetrievalSettings`. REST itself is not a switchable surface, because it is the server: the profile is loaded
by the REST server, and the MCP server (`memory-mcp-server`) is a separate process that reads no
profile.

## File citations

The `file-citation` validator resolves its configured root and each cited file before reading.
Links that resolve inside the root work; targets outside it and malformed or unreadable paths
are `UNRESOLVABLE`. An unresolved citation is still returned with that status, rather than
being confirmed or refuted from an outside file's contents. The host must control the configured
root and its parent directories; this path check does not isolate concurrent filesystem changes.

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

A fact citing a source is derived from it, and the derived-source policy applies when the source is
retired. Under `flag` the fact is marked `staleSource` and a review item is raised. Under
`retire-exclusive` a fact with no other source is retired (`SOURCE_RETIRED`). An edited fact stays
derived from its source, as an edited summary does (#554): a `PUT` keeps `sourceId`, so forgetting
the source applies the policy to the edit. New text drops `sourceSpan`, whose offsets were found for
the old text; the same text re-stored keeps it.
