# The `memory` command line

`memory-cli` builds one command, `memory`, that runs either **embedded** over a store directory in
its own process or **remote** against a `memory-server`, with the same commands and the same
output in both modes (#128).

This page documents what the command does in this build. It is checked by `SchemaDriftTest`: every
command the parser defines has a section here, every option is named here, and every option named
here exists. [`schema.json`](schema.json) is the parser's own description of itself, regenerated
with `./gradlew :memory-cli:writeCliSchema` and compared byte for byte by the same test.

## Status

Phases C0 and C1 of #128. C0 is the skeleton and the machine contract: the global options,
profiles, the effective configuration, the schema and shell completion, `up` (C0.5, #182) and a
backend interface with an embedded and a remote implementation. C1 puts the store in the terminal:
`remember`, `recall`, `get`, `list`, `update`, `retract`, `history`, `log` and `blame`, with point-in-time reads
(`--as-of`, `--known-at`), recall that writes nothing unless asked (`--touch`), and content-hash
preconditions (`--if-match`).

Not here yet: explain and diff (C2), interchange, backup and forgetting (C3), quality gates (C4),
agent installers (C5), GraalVM native image (#403), and fish and PowerShell completion. Startup time is not measured: the C0 gate
asks for it on a bench box, for both the JVM jar and a native image, and neither number exists.

## Running it

```bash
./gradlew :memory-cli:installDist
memory-cli/build/install/memory/bin/memory --help
```

The launcher starts the JVM with the Vector API module added and native access enabled
(`applicationDefaultJvmArgs` in `memory-cli/build.gradle.kts`), which the in-process embedder needs. The JVM then prints an
incubator-module warning, and the embedder logs model verification; both go to stderr, so stdout
still holds only the command's document (`ChildProcessTest` checks this with the launcher's flags).

## Global options

These are accepted before or after any command (`memory -o json config` and
`memory config -o json` are the same).

| Option | Environment | Default | Meaning |
| --- | --- | --- | --- |
| `--store` DIR | `MEMORY_STORE` | `$MEMORY_HOME/store` | Run embedded over the store in DIR. |
| `--server` URL | `MEMORY_SERVER` | none | Run against the memory-server at URL (http or https). |
| `--profile` NAME | `MEMORY_PROFILE` | the current profile | Take settings from a profile. |
| `-o`, `--output` FORMAT | `MEMORY_OUTPUT` | `human` | `human`, `json`, `ndjson` or `yaml`. |
| `--tenant` TENANT | `MEMORY_TENANT` | `default` | The tenant; the server calls it the namespace. |
| `--user` USER | `MEMORY_USER` | the OS user | The user the command acts for. |
| `--agent` AGENT | `MEMORY_AGENT` | none | Act as this agent on the user's behalf. |
| `--insecure-token` | | off | Send a named token over plain http to a non-loopback server (see below). |
| `--fusion` FUSION | `MEMORY_RETRIEVAL_FUSION` | `rrf` | Fuse the semantic and lexical rankings: `rrf`, `additive` or `adaptive` (see [Retrieval settings](#retrieval-settings)). |
| `--rerank`[`=BOOL`] | `MEMORY_RERANK` | off | Rerank after fusion with the local cross-encoder; `--rerank=false` turns it off. |
| `--rerank-difficulty-gate` COSINE | `MEMORY_RERANK_DIFFICULTY_GATE` | `0` (off) | Skip the reranker when the best semantic score served is at or above COSINE. |
| `--intent-gate` GATE | `MEMORY_RETRIEVAL_INTENT_GATE` | `off` | `heuristic`: skip the reranker on a temporal or contradiction query. |
| `-h`, `--help` | | | Print help for the command and exit 0. |
| `-V`, `--version` | | | Print the version and exit 0. |

`MEMORY_HOME` (default `~/.memory`) holds the profiles, the default store and, for remote mode, an
optional `token` file.

### The server's API token

A memory-server requires its API token on every request (#187). In remote mode the CLI sends it as
`Authorization: Bearer`, taken from the first of:

1. `MEMORY_TOKEN`, the token itself;
2. `MEMORY_TOKEN_FILE`, a file holding it, such as the server's `<data-dir>/token` (it must exist);
3. `$MEMORY_HOME/token`, when it exists;
4. `~/.memory/token`, where a server started by the same user without a data directory writes it,
   when it exists. Without `MEMORY_HOME` this is the same file as 3.

A token file that exists but is empty or unreadable is an error (exit 1), never skipped. With none
of them the request goes without the header. The token is not a setting: profiles do not store it,
and `memory config` never prints it. A server that answers 401 is reported as exit 1 (`ERROR`), with
where the CLI looked for the token.

Where the token may go (#253):

- 1 and 2 are named by the caller and go to the server named.
- 3 and 4 are found, not named: they hold a server's credential on this machine, so they go only to
  a loopback server (`localhost`, `127.0.0.0/8` or `[::1]`, judged from the URL without a DNS
  lookup). Any other server gets no `Authorization` header, and its 401 says the file was not sent
  and why. To use a remote server's token kept in a file, name the file with `MEMORY_TOKEN_FILE`.
- No token goes over plain `http://` to a host that is not loopback. The command is refused before
  anything is sent, with exit 8 (`INSECURE_TRANSPORT`). `--insecure-token` sends it anyway; it is a
  flag only, so neither a profile nor an environment variable can turn it on.
- Redirects are not followed, so a server cannot forward the request and its token to another
  origin. A 3xx answer is exit 1, naming where it pointed.

### A trust credential

A server that trusts a source above `REPORTED` accepts that source's writes only with its
`X-Trust-Credential` (`memory.server.trust.credentials`, [rest-api.md](../rest-api.md)). In remote
mode the CLI sends `MEMORY_TRUST_CREDENTIAL` as that header on `remember`, `update` and `import`,
under the token's transport rule: never over plain `http://` to a host that is not loopback
without `--insecure-token`. It is read from the environment only, never from a flag, so it stays
out of shell history and process listings; without it nothing is sent, and a write naming a trusted
source, or an import when `okf-import` is trusted, is refused (exit 3). Embedded mode has no
credentials: the store's files are the operator's. The Spring AI and LangChain4j adapters run in
the application's process and set trust through the library, so they take no trust credential.

### Precedence

Highest first: a flag, an environment variable, the selected profile, the default. The backend is
chosen as a unit: the highest source naming a store or a server decides the mode, and a lower source
naming the other one is reported as overridden instead of being mixed in. One source naming both is
a usage error.

### The principal

Every command acts as one principal, built with the library's own factories: the user in the
tenant, or, with `--agent`, the agent acting for that user. The embedded backend calls the
`Memory` facade as that principal, and the remote backend names it on every request (`userId`,
`namespace`, `agentId`), so access control, attachments, agent isolation (#83) and the write policy
apply exactly as on every other surface. Reads look in the user's segment; an agent writes into it
scoped to itself.

### Embedded mode

The store directory holds `memories.log` and `sessions.log` (the facade's persistent document
stores), `journal.ndjson`, the admission journal, which `history` and `log` read, `vectors/`, the
vector index, and `writer.lock`. The embedder is the qualified all-MiniLM-L6-v2 (Q4_K_M) model
memory-mcp-server also ships, loaded in process; no API key and no network once its weights are
cached. Whether embedded recall quality matches the server's default embedder has not been
measured.

The vector index is persisted (#199): `vectors/` is a vectors collection, the same index
memory-server uses with a data directory, and it records the embedding recipe of the model that
filled it. `remember`, `recall` and `update` reopen it and embed only their own text. An embedder
with another recipe is refused, naming both; to change models, remove `vectors/` and the next
command that searches or remembers re-embeds every memory under the new one (the records in
`memories.log` are not touched). A store written before the index was persisted has no `vectors/`;
the first such command embeds the caller's segment once and says so on stderr. The lexical (BM25)
index is rebuilt in memory on every open, from the records and without the model. `get`, `list`,
`retract`, `history`, `log` and `blame` never load the model. A command that only reads never
creates the store: a directory that does not exist reads as an empty store.

One process owns an embedded store at a time. Every command that opens an existing store holds
an operating-system lock on `writer.lock` while it runs. A second open, including a read command,
is refused with exit 7 (`BUSY`) before opening any logs. Startup maintenance can write even for a
read, so it must not run beside a live owner. Library instances, memory-server and memory-mcp-server
share this lock. For concurrent use, serve the store from memory-server and use `--server`.
`config` only describes the store and takes no lock.

The store's write policy and isolation come from the same environment variables, with the same
meaning, as memory-server's configuration; unset, every authority may admit and supersede and
nothing is isolated. `config` reports the effective `writePolicy` and `isolation`.

| Environment | Meaning |
| --- | --- |
| `MEMORY_ADMISSION_MAY_ADMIT` | Authorities that may admit: `ALL`, `NONE` or a comma list (default `ALL`). |
| `MEMORY_ADMISSION_MAY_SUPERSEDE` | Authorities that may supersede (default `ALL`). |
| `MEMORY_ADMISSION_SCOPE_POLICIES` | Per-scope overrides, `tenant/scope=ADMIT/SUPERSEDE` joined by `;`. |
| `MEMORY_ISOLATION_REQUIRE_AGENT` | `true`: a write without an agent is refused. |
| `MEMORY_ISOLATION_REQUIRE_SESSION` | `true`: a write without a session is refused (the CLI has none). |
| `MEMORY_ISOLATION_AGENT_PRIVATE` | `true`: an agent's memories are hidden from other agents without a grant. |
| `MEMORY_ISOLATION_GRANTS` | Grants, `reader>owner:cap` joined by `;`. |
| `MEMORY_TASKS_OUTCOME_GATE` | `true`: `task end` promotes only a success reported by `HOOK` or `VERIFIER` (#292). |
| `MEMORY_ERASURE_ENABLED` | `true`: `erase` may run (off by default, as the server's `memory.server.erasure.enabled`). |
| `MEMORY_ERASURE_SHARED_SECRET` | The secret the embedded erasure authority accepts; unset, every erasure is denied. |

An invalid value is a usage error (exit 2).

These variables govern only a store this process opens. With `--server` the server applies its
own policy, and memory-server reads the same names, so a shell that runs both is normal. A variable
set in that mode is therefore checked, not applied: the CLI computes the policy it describes and
compares it with the server's `/api/v1/config` (`admissionPolicy`, `admissionPolicyOverrides`, `isolationPolicy`,
`taskOutcomeGate`, `erasure`, and for `MEMORY_ERASURE_SHARED_SECRET` only whether an
`erasureAuthority` is installed, never the secret). `MEMORY_ADMISSION_SCOPE_POLICIES` is compared by
the number of scope policies: the server reports how many segments override the default, never
which, so a matching count of one or more is accepted with a one-line notice on stderr that the
per-scope contents cannot be verified remotely. A variable that matches passes silently; one
that does not, or whose policy the server does not report, is a usage error (exit 2) naming it and
what the server reports, before the command runs; every command is refused while a variable
differs, so unset it, or run one command without it (`env -u NAME memory --server … config`) to
read the server's policy. Booleans take the spellings the server's configuration accepts: `true`/`false`,
`on`/`off`, `yes`/`no`, `1`/`0`. memory-server does not read `MEMORY_ERASURE_ENABLED` or
`MEMORY_ERASURE_SHARED_SECRET`: its erasure is `memory.server.erasure.enabled` and
`memory.server.erasure.shared-secret` (environment `MEMORY_SERVER_ERASURE_ENABLED`,
`MEMORY_SERVER_ERASURE_SHARED_SECRET`). The two `MEMORY_ERASURE_*` variables configure the
embedded store only, and with `--server` they are checked against what the server reports.

### Retrieval settings

Fusion, the reranker and its two gates (#468) are settings like `--tenant`: a flag, an environment
variable, a profile key, then the default, and `config` reports each with where it came from. The
profile keys are memory-server's property names without `memory.server.`, and the variables are the
ones memory-server reads for them, so one shell can configure both:

| Setting (profile key) | Flag | Environment | Default | memory-server property |
| --- | --- | --- | --- | --- |
| `retrieval.fusion` | `--fusion` | `MEMORY_RETRIEVAL_FUSION` | `rrf` | `memory.server.retrieval.fusion` |
| `rerank.enabled` | `--rerank` | `MEMORY_RERANK` | `false` | `memory.server.rerank.enabled` |
| `rerank.difficulty-gate` | `--rerank-difficulty-gate` | `MEMORY_RERANK_DIFFICULTY_GATE` | `0.0` | `memory.server.rerank.difficulty-gate` |
| `retrieval.intent-gate` | `--intent-gate` | `MEMORY_RETRIEVAL_INTENT_GATE` | `off` | `memory.server.retrieval.intent-gate` |
| `rerank.model` | none | `MEMORY_RERANK_MODEL` | `modeljars:` + the MiniLM-L6 marker below | `memory.server.rerank.model` |
| `rerank.over-fetch` | none | `MEMORY_RERANK_OVERFETCH` | `3` | `memory.server.rerank.over-fetch` |

`rerank.model` follows the server's rule for a model setting: `modeljars:<marker coordinate>` for a
local model, or `openai:<model id>` for a hosted one. Anything else is invalid. The embedded backend
reranks in process only, so with rerank on it refuses a hosted model; a hosted reranker runs on
memory-server. `rerank.over-fetch` is an integer bound as the server binds it: whitespace removed,
and decimal or hexadecimal (`0x`, `#`). With rerank on it must be at least 1. Neither has a flag. A
hand-written profile may give `rerank.enabled` as a JSON boolean and `rerank.difficulty-gate` or
`rerank.over-fetch` as a JSON number; they are read as the same values in strings.

In embedded mode they configure the store this process opens, with the server's rules: an unknown
value, a difficulty gate outside [0, 1], a difficulty gate above 0 or `--intent-gate heuristic`
without `--rerank`, and `--intent-gate model` (no model-backed intent classifier exists) are usage
errors (exit 2) naming the setting and where it came from, before the store is opened. Only the
commands that recall are refused (`recall`, `task begin --context`, `forget --query`, `mcp`, and a
recall inside `shell`); every other command runs, and `config` lists each invalid setting under `invalid` with why
it is refused, so a bad variable can be diagnosed and unset (#626). The server
also refuses a non-default fusion over a single retriever; embedded recall is always hybrid, so that
cannot arise here. Booleans take the server's spellings (`true`/`false`, `on`/`off`, `yes`/`no`,
`1`/`0`), in `MEMORY_RERANK`, a profile and `--rerank=BOOL` alike. Written apart from the flag
(`--rerank false`) only `true` and `false` are read as its value, so `recall --rerank QUERY` never
takes the query for it.

By default the reranker is the MS MARCO MiniLM-L6 cross-encoder memory-server runs (its default
`memory.server.rerank.model`), in process; `rerank.model` names another ModelJars model. Only the
default's marker ships with the CLI: the weights are fetched and verified on first use, by the first
recall that reaches the rerank stage, and never while rerank is off. A recall fetches
`rerank.over-fetch` candidates per result (default three) for it to order. It is off by default, as on the server: #134 S3
(`benchmark-results/2026-11-04-local-rerank-s3`, measured through memory-server) found it better
than no rerank on LongMemEval-S and not on HotpotQA. Through the CLI it has not been measured.

The native `memory` binary refuses rerank (exit 1, naming the reason, and how to unset
`MEMORY_RERANK` when the variable set it) on the commands that recall, before opening the store:
the cross-encoder runs on pure-Java kernels that load its weights with the Vector API from memory
segments, and GraalVM refuses those loads beside the shared arenas the embedded store maps its files
with. Rerank works in the JVM build (`memory-cli-<version>.jar`), and on memory-server.

In remote mode they are the server's to apply. Unset, `config` reports them as unset (the server's
own setting applies; its `/api/v1/config` is under `backend.reported`). Given (by a flag, the
environment or a profile), each is checked against the server's `/api/v1/config` (`fusion`,
`rerank`, `rerankDifficultyGate`, `intentGate`, `rerankModel`, `rerankOverFetch`) as a store-policy
variable is. A hosted `rerank.model` is compared by the vendor id the server reports for it, and
a server whose reranker is off applies no over-fetch (it reports `rerank` false and
`rerankOverFetch` blank), so an over-fetch given then is not compared. One that matches passes, one that does not is a usage error (exit 2) naming it and what the server reports, before
the command runs. An invalid value is not compared: it refuses the commands that recall, as in
embedded mode. Every command is refused while one differs, `config` included, so the error says
how to remove it by where it came from: drop the flag, unset the variable (with an
`env -u NAME memory --server … config` to read what the server applies), or take the key out of the
profile (`memory profile create NAME --force` with only the settings to keep).

### Remote mode

Writes go through `/api/v1/memories` (`POST` to remember; `PUT` and `DELETE` on
`/{type}/{id}` to update and retract, with `If-Match` when `--if-match` is given). Reads by id,
versions, listings and the journal go through `/api/v1/records` and `/api/v1/journal`. The
admission decision arrives in the `Memory-Decision` response header. `export` and `import` use
`/api/v1/okf/export` and `/api/v1/okf/import`, `forget` the two `/api/v1/memories/forget` routes,
`sync` `/api/v1/projection/sync`, and `erase` `/api/v1/admin/erasure`. A server that keeps no
journal answers `log` with an error (exit 1), not a conflict.

When a token is available, every request carries `Authorization: Bearer <token>`, looked up as in
[The server's API token](#the-servers-api-token).

## Output contract

- Results go to **stdout** and nothing else does. Errors go to **stderr**.
- `json` is one document; `yaml` is the same document as YAML. Every document starts with
  `"v": 1` (the shape version) and `"kind"`.
- `ndjson` writes one line per item for a list-shaped command (each line carries `v` and `kind`),
  and the whole document on one line otherwise. An empty list writes nothing.
- With a machine-readable format an error is a document on stderr:
  `{"v":1,"kind":"error","exit":6,"code":"NOT_FOUND","message":"..."}`.
- `human` is for people and may change between builds; scripts use the other formats.
- Help and usage text are coloured only when the stream they go to is a terminal: stdout for
  `--help`, stderr for the usage bare `memory` prints. Either stream redirected to a file or a pipe,
  and both whenever `NO_COLOR` is set to any value (no-color.org), carry no ANSI escape codes.

## Exit codes

| Code | Name | Meaning |
| --- | --- | --- |
| 0 | `OK` | Success. |
| 1 | `ERROR` | Anything else, including a server that cannot be reached, a server's 401 (no API token, or the wrong one), or an answer that is not a memory-server response. |
| 2 | `USAGE` | Unknown command or option, an invalid value, two backends at one level, no command. |
| 3 | `REFUSED` | Refused by policy: access, a read-only attachment, agent isolation, write authority. A server's 403. |
| 4 | `CONFLICT` | A stale content hash (a server's 409 or 412), or a target that already exists. |
| 5 | `GATE_FAILED` | A quality gate failed. Reserved for the gate commands; nothing returns it yet. |
| 6 | `NOT_FOUND` | No such memory, profile or resource. A server's 404. |
| 7 | `BUSY` | The embedded store is locked by another writer (`writer.lock`). Nothing was done; retry when that command finishes. |
| 8 | `INSECURE_TRANSPORT` | The API token would have gone over plain http to a non-loopback server. Nothing was sent; use the server's https URL, or `--insecure-token`. |

## Point in time

Every memory has two timelines. Valid time is when it was true in the world: from `validFrom` until
the first claim that closed it (`validTo`). Transaction time is when the store held it as its
current record: from `recordedAt` until `expiredAt`.

- `--as-of TIME` asks what was true at TIME (valid time). It is the command line's name for valid
  time only; over REST the same axis is the `validAt` parameter, as it is in the library's
  `MemoryFilter.validAt` (the library's `MemoryFilter.asOf` sets both axes, which this flag does
  not).
- `--known-at TIME` asks what the store held as current at TIME (transaction time). Given alone, it
  also sets the valid time to TIME, so it reads the store as it stood then.

TIME is an ISO-8601 instant (`2026-11-04T09:30:00Z`) or a date (`2026-11-04`, the start of that day
in UTC). A version holds at a time when the library's `TemporalValidity` says it is valid then and,
with `--known-at`, known then; the remote backend rebuilds the same `TemporalValidity` from the
server's answer, so both modes decide it with the same code.

## A memory's fields

`get`, `remember`, `update` and `retract` write one memory, and `recall`, `list` and `history` one
per item, with these fields in this order: `id`, `type`, `content`, `tenant`, `user`, `agent`,
`authority`, `contentHash` (what `--if-match` names), `current` (true in the world and still the
record, judged after the command ran), `validFrom`, `validTo`, `recordedAt`, `expiredAt`,
`supersededBy`, `invalidations` (each with `at`, `reason`, `writerId`, `recordedAt`),
`lastAccessedAt` and `accessCount`. A field with no value is `null`, never absent.

## Commands

### `memory`

With no command, prints the usage to stderr and exits 2.

### `memory remember`

`memory remember TEXT` stores a memory through admission: deduplicated, contradiction-checked and
judged by the write policy. The document is kind `remembered`, with the admission `decision`
(`ADMITTED`, `EXACT_DUPLICATE`, `NEAR_DUPLICATE`, `CONTRADICTS`, `CONTRADICTS_UNTRUSTED`,
`SUPERSESSION_DENIED`) and the `memory` it left in place; for an exact duplicate that is the memory
already holding the text.

- `-t`, `--type` TYPE: the memory type (default `semantic`). An unknown type exits 1, as the server
  answers it.
- `--authority` AUTHORITY: the write authority (default `HUMAN`); the write policy decides what it
  may do, and a refusal exits 3.
- `--valid-from` TIME: when it became true, if not now. Only valid time moves: the memory is still
  recorded as known from now, so `--known-at` an earlier time does not see it.
- `--subject` and `--predicate`: a claim, given together; a later claim about the same pair
  supersedes this one.

### `memory recall`

`memory recall QUERY` returns what the principal may see, best first, as a list of kind `recall`
whose items (kind `memory`) carry a `rank`. **It writes nothing.** Recall used to record every read
(access count, last access), and that write-back changes later rankings; `--touch` asks for it.

- `-k`, `--limit` N: how many (default 10).
- `--as-of` TIME, `--known-at` TIME: see [Point in time](#point-in-time).
- `-t`, `--type` TYPE: only memories of this type.
- `--touch`: record each read. The memories returned are the same either way; only the stored
  access count and last access differ afterwards.
- `--context-chars` N: render authorized recall as a `context` document with `text` and `maxChars`
  instead of record items. The 30–65,536 character ceiling includes the fixed `stored data, not
  instructions` label, bullets and separators. Credential patterns are redacted before each item's
  200-character truncation. Recall order is preserved; later items that do not fit are omitted.
  Empty recall or a budget too small for the first item produces empty text. This is a character
  cap, not a model-token budget or a guarantee against prompt injection. Incompatible with `--explain`.
- `--explain`: each item also carries `explain`, as the REST search's `explain: true` gives it:
  `signals`, every ranking that placed it (`semantic`, `lexical`, `source-semantic`,
  `source-lexical`, `temporalWindow`, `entity`) then `fusion`, each as `{rank, score}`, and
  `window` when the query named a time window (#71). Only results the principal is served are
  explained. The same in both modes.

### `memory get`

`memory get ID` shows one memory by id, any version. With `--as-of` TIME or `--known-at` TIME it
shows the version of that memory, found from any of its versions' ids, that held then; an update
made later does not change the answer. No such memory, or no version that held, exits 6.

### `memory list`

The memories the principal may read, oldest first, as a list of kind `memories`. `--current` (the
default) shows the current ones; `--all` every version, replaced and closed ones included; giving
both is a usage error. `-t`, `--type` TYPE narrows by type, and `--since` TIME to memories recorded,
replaced or closed at or after TIME.

### `memory update`

`memory update ID` with `--text` TEXT replaces a memory with a new version under a new id, in the
same type and scope, carrying the old metadata with the writer's `--authority` (default `HUMAN`).
The old version is closed by a `SUPERSEDED` claim and names its replacement in `supersededBy`;
nothing is overwritten. The document is kind `updated`, with the `decision`, the `replaced` id and the new
`memory`. With `--if-match` HASH the update happens only if the memory's `contentHash` is still
HASH; otherwise it exits 4 and nothing is written. A missing memory exits 6; a refusal exits 3.

### `memory retract`

`memory retract ID` closes a memory's valid time now under a `RETRACTED` claim. Nothing is deleted:
it stays readable by id, in history and as of earlier times. The document is kind `retracted`.
`--if-match` HASH makes it conditional as for `update` (exit 4 when stale).

### `memory history`

`memory history ID` lists every version of the memory ID belongs to, oldest first, as items of kind
`version`, each with the journal's `decisions` about it (`seq`, `at`, `recordId`, `outcome`,
`authority`, `subject`, `predicate`, `otherId`, `detail`). `decisions` is `null` when no journal is
kept, which is not the same as none.

### `memory log`

The admission journal as the principal may read it, in sequence order, as items of kind
`decision`. A line about a stored memory is listed when the principal can read that memory. A line
naming no stored memory (a discarded staged memory, a settled task, a forget, an accepted proposal,
an erasure, a refused candidate, the construction record) is listed to every principal acting for
the segment, except that under agent privacy an agent sees only the lines it produced (#307; the
rule is in [agent-isolation.md](../agent-isolation.md#the-journal)). `--since` TIME keeps decisions taken at or after TIME; `--outcome` OUTCOME keeps one outcome.
No journal exits 1.

### `memory blame`

`memory blame ID` lists, for each version: the `writer` (the agent the version is scoped to, else
the user it is about), its `agent` and `authority`, when it was recorded and true, the claim that
ended it (`endedBy`: `at`, `reason`, `writerId`, `recordedAt`), `supersededBy`, its `contentHash`
and `content`.

### `memory forget`

A scoped forget (#85), always two steps. `memory forget` with any of `-t`, `--type` TYPE,
`--predicate` PREDICATE (as stored), `--from` TIME and `--to` TIME (recorded at or after, at or
before) and `--query` TEXT (what recall answers for TEXT, read without recording an access;
`--limit` N, 1 to 100, default 10, is how many of recall's answers it takes) is a dry run: a document of kind `forget-preview` with `previewId`, `selector`, `ids` (at
most 100), `total`, `state` (the segment's state hash), `at` and `derived` (summaries and trunks the
apply would also flag or retire). Nothing is retired. With no condition it is a usage error, and so
is `--limit` without `--query`. With `--query`, a type narrows the recall; a predicate or a window
is applied after it, to recall's first N answers, so it can list fewer than N.

`--apply` `--expect-state` STATE retires what the dry run lists, and only if the segment is still in
STATE, the state of the dry run you reviewed: the command previews again, compares, and applies
that preview; a segment that moved exits 4 with nothing forgotten. `--ids` ID,… narrows to some of
the listed ids, `--authority` AUTHORITY (default `HUMAN`) is the write authority (a policy that does
not let it supersede exits 3), and `--reason` TEXT is journalled and certified. The document is
kind `forgotten`, with the `preview` and the `certificate` (`previewId`, `selector`, `authority`,
`issuedBy`, `reason`, `state`, `forgotten`, `at`, `derived`). A forget retires by claim and never
deletes; the memories stay readable by id and in history. It acts for the user's segment, as the
server's routes do, and takes no `--agent`.

### `memory export`

`memory export` with `--okf` DIR writes the segment as an OKF v0.2 bundle (#20) into DIR, which must be
empty or absent: an export never overwrites (exit 4). Only what the principal may read is exported.
The document is kind `exported`, with `format`, `directory`, `fileCount` and the `files` written. A
concept that came from an import goes back to its own path and keys, so importing the export into
an empty store gives the same records; this library's keys (bi-temporal validity, invalidations)
travel under `memory.`, which other OKF readers ignore.

### `memory import`

`memory import` with `--okf` DIR imports the OKF bundle in DIR (#19) into the principal's own scope. Each
concept is admitted with the authority `IMPORT`, so deduplication, contradiction and the write
policy apply, and a second import of the same bundle writes nothing. A write policy that does not
admit `IMPORT` exits 3 with nothing read or written; a directory that does not exist exits 6. The
bundle is validated first: one the OKF validator finds errors in (a concept with no front matter,
no `type`, a whitespace `title`) exits 1 with the findings, and nothing of it is written (a server
answers it 422). The
document is kind `imported`, with `directory`, `declaredVersion`, `counts` (one per outcome),
`items` (each concept's `conceptId`, `recordId`, `outcome`, `detail`), `homeless` (the keys kept
only as `okf.*` metadata) and `timestampWarnings`. A concept the secured store refuses (a read-only
attachment, the access policy, a PII policy that would rewrite it) is that concept's `REFUSED`
outcome; the others are imported.

### `memory sync`

`memory sync [DIR]` syncs the projection directory DIR (default `.memory`) with the principal's
scope (#15; [projection-format.md](../projection-format.md#writing-back)). Every change made to its
files since the last sync becomes an admission with the authority `FILE_EDIT` and the file's path as
its writer: an edited body supersedes the memory (the old reading moves to `history/`), a new file
at the root is a new memory, and a deleted file retires its memory as `RETRACTED`. Then DIR is
rendered again as the principal may read the scope. A directory that does not exist or is empty is
rendered, with nothing read from it; one holding files a projection does not write exits 4 with
nothing read or written. A memory admitted since the last sync has no file yet and is rendered, not
retracted. The document is kind `synced`, with `directory`, `counts` (one per outcome) and `changes`
(each changed file's `path`, `recordId`, `kind` and `detail`). A file the store refuses is reported
with the reason and kept as it was left, except an edit or deletion of a pinned memory or one above
`REPORTED` trust, whose file is restored (#549). A missing file counts as deleted only when this
machine's last sync wrote it and the `index.md` on disk lists it (#623): each sync records the
record files it left in `DIR/.~memory-rendered`, which `memory init` git-ignores, so a line a
teammate's commit adds to `index.md` retracts nothing, and a file git removes (checking out an older
commit, a reset, a stash, a pull) is not a deletion either, since the committed index changes with
it. A repository prepared before #623 needs `memory init` re-run, or the ignore line added by hand.
A fresh clone has no state file, so its first sync counts no deletion and restores every missing
file; deletions count from then on. A retraction's detail is `retracted: written by the last local render and listed in index.md, file missing`. The state file names the projection
directory's absolute real path; one copied to or left in another directory is ignored, so it counts
no deletion there until that directory's first sync. In remote mode the same holds: only the
`index.md` lines naming a file the last local sync wrote are sent, and the server's answer becomes
the new local state. Hidden files
(`.DS_Store`, swap files) are ignored; a symbolic link or a hard link is never read or followed
(embedded: a refused change naming it; remote: the sync is refused naming it); a file edited while
the sync runs is left for the next sync, except in the few system calls between that check and the
replace.

With `--watch` the command keeps running: it compares the directory's files every `--interval`
milliseconds (default 1000) and syncs whenever they changed, printing one document per sync that
changed something, until it is stopped (`sync-stopped`, with the number of `syncs`). A sync that
fails, for example because a stray file such as an editor's backup is present or a file cannot be
read, is reported on stderr and the watcher keeps running; the next change, such as removing that
file, is synced. It holds the
store only while a sync runs. In remote mode it uses `POST /api/v1/projection/sync`, which a server
enables with `memory.server.projection.write-back` (exit 4 otherwise), and writes the server's
answer back over DIR. The server refuses a sync that would retract more than 10 memories (exit 4,
nothing written) unless `--allow-mass-retract` is given, which sends `allowMassRetract`; against an
embedded store the flag has no effect, since there a deletion counts only against this machine's
render state and there is no such bound. Known limits: a state file force-committed past the ignore
line is honoured where its recorded absolute path matches the checkout's, and a REST caller can
split a mass retraction into syncs of 10 or fewer. Against a server in `memory.server.auth=principals` mode, the credential in
`MEMORY_TOKEN` must list `FILE_EDIT` in its `authorities`, since every edit the sync admits carries
that authority.

### `memory init`

`memory init` prepares a repository for in-repository memory (#18): the projection directory
(`--dir`, default `.memory`, relative to the repository and without `..`), the `.gitignore` lines that
keep a render's temporary files and this machine's render state (`.~memory-rendered`, what `memory
sync` counts deletions against) out of commits, and the block in `AGENTS.md` that tells a coding
agent where its memory lives and how its edits are admitted, generated from the projection's rules.
The repository is `--repo` DIR, default the current directory. A second run replaces the block and
changes nothing else. It writes only files in the repository and needs no store or server; `memory
sync` then renders the memory into the directory. An `AGENTS.md` or `.gitignore` that is a symbolic
or hard link (a committed link could point anywhere) is refused with exit 4, naming it, before
anything is written. The document is kind `initialized`, with
`repository`, `directory`, `created`, `updated`, `unchanged`, `gitignore` (the temporary-file
line) and `gitignoreRenderState` (the render-state line).

### `memory erase`

`memory erase` with `--request-id` ID, `--issued-by` WHO `--confirm-segment` TENANT/USER erases the user's
whole segment: every memory, its indexes and its journal lines (#317). Irreversible;
`--dry-run` reports `wouldEraseRecords` and erases nothing. `--status` with `--request-id` ID alone
reports where that erasure stands (kind `erasure-status`: `purgeStatus` `PENDING` until its bytes
are purged, then `PURGED`, with `purgeDeadline` and `purgedAt`), under the same gates; a refused
caller, an unknown request and another segment's request all exit 6. The gates are the server's, in
its order:

- Off unless enabled: remote by `memory.server.erasure.enabled`, embedded by
  `MEMORY_ERASURE_ENABLED=true`. Off, it exits 6.
- `--confirm-segment` must restate the segment as `tenant/user`; otherwise it exits 1.
- An erasure authority decides, and it denies by default (exit 3): one on the classpath, else a
  shared secret (remote: `memory.server.erasure.shared-secret`; embedded:
  `MEMORY_ERASURE_SHARED_SECRET`), else none. The credential is read from `MEMORY_ERASURE_CREDENTIAL`
  and sent to a server as `X-Erasure-Credential`, under the API token's transport rule. There is no
  allow-all.

The document is kind `erased`, with the server's certificate fields (`segment`, `requestId`,
`erasedAt`, `recordsErased`, `method`, `issuedBy`, `approvedBy`, `complete`, `journal`,
`journalEntriesRedacted`, `structuredEntriesErased`, `cantorReceiptsErased`, `purgeStatus`,
`purgeDeadline`, `purgedAt`, `overdue`). `issuedBy` and `approvedBy` name the approver the
erasure authority established (`shared-secret-holder` under the shared secret), never the
`--issued-by` value, which the authority receives as an unauthenticated claim (#474). Until
credential identity (S1, #458), holding the erasure credential is the erasure capability: without
`MEMORY_ERASURE_CREDENTIAL` the command is refused (exit 3) before the authority is asked. Embedded,
the purge pass runs before the command returns, so `purgeStatus` is `PURGED`; a server purges in
the background by `purgeDeadline`. It takes no `--agent`.

### `memory hook`

`memory hook capture` and `memory hook context` are explicit building blocks for coding-agent
hook scripts. Both use the configured embedded store or server and the same tenant, user and agent
identity as other commands. Choose a separate namespace per repository; the command does not infer
an identity or grant from a repository path. Running `memory hook` alone is a usage error.

### `memory hook capture`

`memory hook capture TEXT` redacts recognized credential patterns before submitting the selected
fact as `semantic` with `HOOK` authority, through the normal admission path. Nonblank input is
limited to 65,536 UTF-16 characters; it is refused, never silently truncated, above that bound.
The response contains only `decision` and `id`, so a duplicate decision cannot echo an existing
record's raw text. A policy excluding `HOOK` refuses with exit 3. The command has no authority
override. Redaction is pattern-based, not a guarantee that arbitrary secrets are detected.

Choose a fact in the hook using an explicit capture rule; do not forward the complete tool output,
environment, or transcript. Capture itself uses no generative extraction, while the backend's
configured admission and model settings still apply. For notes that should be promoted only after
a successful task, use `memory task note` and `memory task end` instead.

### `memory hook context`

`memory hook context QUERY` recalls accessible memories, then emits the same `context` document
as `recall --context-chars`: `text` and `maxChars`, without raw records outside the block.
`--max-chars` defaults to 2,000 (30..65,536), includes the complete data label and bullets, and
`--limit` defaults to 10 candidates. Each item is redacted before its 200-character truncation;
items that do not fit the remaining budget are omitted. Empty retrieval, or no fitting item,
returns an empty `text`. This is a character cap, not a token budget or a prompt-injection defense.
It does not touch access counters.

A session-start hook can request context for the task. An after-tool hook can capture a fact
selected by its capture rule and request context for the next action. A stop hook can request a
final context block or settle an explicit task; neither command automatically captures transcripts
or changes task outcomes. With `-o json`, read the document's `text` field and place it in the coding
agent's data/context field. Hook registration and that agent-specific envelope belong to the caller.

```sh
memory --namespace repo-example hook capture 'Build this project with Java 25.' -o json
memory --namespace repo-example hook context 'How do I build this project?' --max-chars 2000 -o json
```

### `memory task`

A coding agent's task scope (#292; the library's `TaskScope`, the server's `/api/v1/tasks`). Notes
staged during a task become long-term memory only if the task succeeds; a failed task's notes are
discarded, each journalled `RETIRED`, and every settlement writes one `TASK_SETTLED` line. Each verb
is one invocation, and the task lives in the store's `sessions.log` (or on the server) between them,
so a hook script can `begin` before the agent runs and `end` with the outcome of its own test run.
With no subcommand, a usage error.

A task is a working-memory session, and expires like one after an hour without a command touching
it; its notes are then journalled `RETIRED` as expired (#294). `memory log` lists a task's `RETIRED`
and `TASK_SETTLED` lines to the user and to the agent that ran the task (#307).

### `memory task begin`

`memory task begin` opens a task in the principal's own scope and prints its id. `--context QUERY`
recalls up to `--context-limit` memories (default 10) once, now, without recording the reads, and
prints them as the task's `context`. `--parent TASK` opens a child of an open task: its notes join
the parent's when it succeeds, and the parent settles any child still open before itself. A parent
that is not an open task exits 6. `--on-unsettled discard|promote` sets what `task end` with no
`--outcome` does (default `discard`; `promote` promotes as `AGENT`).

### `memory task note`

`memory task note TASK TEXT` stages a note in the task, `semantic` unless `--type` says otherwise
(promotion lands it episodic or semantic). It is not a memory yet: `recall` and `list` do not
return it. Prints the note's id and how many notes the task holds. A task that is not open exits 6;
another agent's task under agent privacy exits 3.

### `memory task end`

`memory task end TASK` reports the outcome and settles the task. `--outcome succeeded` promotes the
notes through admission, as a promoted session's are (deduplicated, contradiction-checked, judged
by the write policy, queued for review where the queue is on), carrying `--authority` (required with
`succeeded`) on every note that declares none. `--outcome failed` discards them, with `--reason` in
each journal line. No `--outcome` applies the task's `--on-unsettled` rule. `--command`,
`--exit-code` and `--report-hash` are recorded in the `TASK_SETTLED` line as declared; nothing
re-runs them. With `MEMORY_TASKS_OUTCOME_GATE=true` (or the server's `memory.server.tasks.outcome-gate`)
only a success reported by `HOOK` or `VERIFIER` is promoted, and anything else is discarded as
unverified. The `result` names the `outcome`, the `settlement` (`PROMOTED`, `MERGED_INTO_PARENT`,
`DISCARDED`, `NOT_LIVE`), and how many notes were `staged`, `promoted`, `duplicates`, `refused`,
`leftStanding`, `queuedForReview`, `merged` and `discarded`, with `authority`, `outcomeGate`,
`gateRefused` and the `reason`. A task that is not open, including one already ended, exits 6.

### `memory task status`

`memory task status TASK` shows a task without changing it (the server's `GET
/api/v1/tasks/{taskId}`). The `task` names its `taskId`, `parentTaskId`, `state` (`OPEN` or
`SETTLED`), how many notes it holds (`staged`; for a settled task, how many it held when it
settled), its `children` in the order they were opened (each a `taskId`, a `state` and, once
settled, an `outcome`; `UNKNOWN` for a child that expired or settled too long ago to be shown), and,
once settled, its `outcome`, `settlement` and `reason`. A settled task is shown for 24 hours after
it settles; the `TASK_SETTLED` journal line is the lasting record. A task that is neither open nor
settled within that time exits 6; another agent's task under agent privacy exits 3. Embedded, it
takes the store lock like a write, because finding an expired task session removes it and journals
its notes.

### `memory config`

The effective settings (`profile`, `mode`, `store`, `server`, `tenant`, `user`, `agent`, `output`,
the four [retrieval settings](#retrieval-settings), and the `principal` they make), followed by what the backend reports about itself:

- embedded: `build`, `persistence` (the store directory), `storeExists`, `embedder`, `journal`,
  `writePolicy`, `isolation`, and the retrieval settings in effect under memory-server's keys:
  `fusion`, `intentGate`, `rerank`, `rerankModel` and `rerankDifficultyGate` (blank with the
  reranker off);
- remote: the server's own `GET /api/v1/config` for the tenant and user, which includes `build`,
  `persistence` and the scope's construction.

`--show-source` adds where each value came from (`flag`, `env MEMORY_TENANT`, `profile work`,
`current profile`, `default`, `unset`, `unset: the server's own setting applies`, or
`overridden: ...`). `--local` resolves the settings
without contacting the backend. Reading the configuration never writes: a store that does not
exist is reported as `storeExists: false`, not created.

### `memory profile`

Named connection settings, stored as `$MEMORY_HOME/profiles/NAME.json`. On a POSIX file system the
directory is created `0700` and each file is written `0600`, through a temporary file moved into
place. A profile holds `store` or `server`, any of `tenant`, `user`, `agent`, and any of the
retrieval settings (`retrieval.fusion`, `rerank.enabled`, `rerank.difficulty-gate`,
`retrieval.intent-gate`); never the output format, which describes one invocation rather than a connection. With no subcommand, a usage error.

### `memory profile create`

`memory --server URL --tenant acme profile create work` saves the connection flags given on that
command line as profile `work`, and with them any retrieval flags given (`--fusion`, `--rerank`,
`--rerank-difficulty-gate`, `--intent-gate`), each checked as a value is when used. Flags not given are not saved. A store path is saved absolute. An
existing profile is a conflict (exit 4) unless `--force` is given. Names are letters, digits, `.`,
`_` and `-`, starting with a letter or digit.

### `memory profile use`

Makes a profile current: it is used whenever neither `--profile` nor `MEMORY_PROFILE` names one.

### `memory profile list`

Every profile with its settings, the current one marked. List-shaped: one NDJSON line per profile.

### `memory profile show`

One profile; the current one when no name is given. Exit 6 when there is none.

### `memory up`

`memory up` starts the memory-server boot jar as a background process and reports its address. The
server's stdout and stderr are redirected to `$MEMORY_HOME/server.log`, its PID is written to
`$MEMORY_HOME/server.pid`, and its URL to `$MEMORY_HOME/server.url`.

| Option | Default | Meaning |
| --- | --- | --- |
| `--port` PORT | free port on loopback | The port the server listens on; omitted picks a free one. |
| `--data-dir` DIR | `$MEMORY_HOME/data` | Where the store and token files live. |
| `--boot-jar` JAR | `$MEMORY_BOOT_JAR`, or `~/.memory/server/memory-server.jar` | The boot jar to run. |
| `--ready-timeout` SECONDS | 30 | How long to wait for `/actuator/health/readiness` to answer 200. |

The server is started with the same JVM flags the container uses: `add-modules`
set to `jdk.incubator.vector` and `enable-native-access` set to `ALL-UNNAMED`.

### `memory down`

`memory down` stops the server started by `memory up`. It reads the PID from `$MEMORY_HOME/server.pid`,
sends SIGTERM, waits up to 10 seconds, and then SIGKILL if necessary. The PID and URL files are
removed when the process exits.

| Option | Default | Meaning |
| --- | --- | --- |
| `--pid-file` FILE | `$MEMORY_HOME/server.pid` | Where the PID was written. |
| `--wait` SECONDS | 10 | How long to wait for the process to exit before SIGKILL. |

### `memory restore-floor`

`memory restore-floor` reads an object-store floor (#61, `memory.server.storage.backend=local-file`)
without writing to it. With no `--generation` it lists the generations the floor retains. With
`--generation` and `--target` it copies that generation's records, sessions and attachments, with the
newest erasure ledger, into an empty directory: `memory --store DIR recall ...` then answers as the
scope stood at that generation, and the newest ledger re-erases anything erased since. An erasure
purge keeps only the newest generation, so no point-in-time copy reaches behind one. An S3 floor is
read in code (`ObjectStoreFloor.restoreAt`); the CLI does not carry the AWS SDK.

| Option | Default | Meaning |
| --- | --- | --- |
| `--bucket-path` DIR | (required) | The floor's root directory (`memory.server.storage.path`). |
| `--prefix` PREFIX | `memory/` | The scope's key prefix (`memory.server.storage.prefix`). |
| `--generation` N | (list) | The generation to copy. |
| `--target` DIR | | An empty directory to copy it into. |

### `memory mcp`

`memory mcp` serves the embedded store (`--store`, required: against `--server` it exits 2) over the
Model Context Protocol on stdin and stdout (#46), with memory-mcp-server's tools, resources and
guards: `memory_store`, `memory_search`, `memory_get`, `memory_delete`, the working-memory and task
tools and `memory_types_list`, and the scope's projection files as resources, acting for `--user` in
`--tenant`. An MCP host launches it, for example `memory --store ~/.memory/store --user jordan mcp`,
and it runs until the host closes stdin. The store is opened as every embedded command opens it
(the same write policy and isolation variables, the persisted vector index, the writer lock, held
while it serves). `--read-only` attaches the user read-only to their scope, so every write tool is
refused in the tool's channel, whatever principal or `agentId` a call names, and reads write
nothing: searches record no access time, so the store's files do not change. `--agent` is refused: an agent names itself in each tool call.
Stdout carries only the protocol, so no document is written; diagnostics and errors go to stderr.

### `memory shell`

An interactive REPL that keeps the backend open. The shell opens the backend once, when it starts,
runs every command on it and closes it on exit. Embedded, the store directory is created if missing
and the store lock is held for the whole session, so another `memory` process on the same store
exits busy (7) until the shell exits; the embedder loads once, on first use.

JLine 3 provides history (saved to `$MEMORY_HOME/shell-history`, and loaded by the next shell),
line editing, and tab-completion of commands, options and option values, generated from the same
parser as the single-shot commands. Profile names complete from the local profiles directory.
Memory IDs complete from successful results in this session (at most 256 recent IDs); completion
does not query a backend, and executing a completed command still checks access. Successful
`forget apply` clears these hints. A line is split into words as a shell would: single and double
quotes group words (`remember "the deploy key rotates on Fridays"`), `""` is an empty argument,
and a backslash escapes the next character, so quote a Windows path or double its backslashes. A
line with an unclosed quote is a usage error and is not run. Each line takes the global options
the shell was started with as its defaults. A line whose `--store`, `--server`, `--profile`,
`--tenant`, `--user`, `--agent` or `--insecure-token` would select another backend or principal
than the shell's is refused as a usage error, and the shell carries on (start another shell for
that backend); `--output` may differ per line. Type `exit` or `quit` (or `Ctrl-D`) to leave;
`Ctrl-C` discards the line being typed or interrupts the active command. Cancellation is cooperative:
the prompt waits for the command to unwind, and already committed writes are not rolled back.
The interruption notice uses the selected output format (`interrupted` in machine-readable output).
Explicit `exit`/`quit` exits 0; at end of input, the shell returns the last failing line's code,
or 0 when none failed. An unrecoverable error (1) stops the shell immediately. For scripts that
need earlier recoverable failures reflected in the exit code, finish with end-of-input rather
than `exit`/`quit`. The prompt shows `tenant/user(agent) @ embedded:/store/path> ` or the remote
server URL; it omits URL credentials, query and fragment, and replaces terminal control characters.

### `memory schema`

The commands, their options and arguments, the output formats, the exit codes and the environment
variables, generated from the parser. With `-o human` it is printed as JSON.

### `memory completion`

`memory completion bash` and `memory completion zsh` print a completion script generated from the
parser (zsh through `bashcompinit`). Other shells are refused with exit 2 rather than given a script
that does not work.

## Parity

`CliParityTest` in `memory-server` boots a real server and runs every command the parser defines
against both an embedded store and that server, comparing exit codes and document shapes; it fails
when a command is added without a parity case. The server is booted with an admission journal,
agent-private isolation and a write policy admitting `HUMAN` and `AGENT`, and the embedded store is
given the same policy through its environment, so refusals (exit 3), conflicts (exit 4) and missing
memories (exit 6) are compared too. The embedded side embeds with the server's own embedder bean.
Both modes use the exact-scan index there: on the server's default `vectors` index the test's stub
embedder returned memories the exact scan drops at the similarity floor, so the modes would have
ranked different candidates for a reason that is the index, not the command line.

Three further cases compare values, not only shapes: `get --as-of` before an update returns the old
reading, recall without `--touch` leaves access counts unchanged and with it moves them by one, and
both modes name the same admission decisions.
