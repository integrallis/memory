# Projection format, v1

A projection renders one scope (`tenant/scope`) of the store as a directory of Markdown files: one
file per record, an index, a log of the admission journal, and the closed readings under
`history/`. Two kinds of reader consume the same directory:

- **OKF v0.2 tools** (`okf-agent-memory`): the directory is a conformant bundle under
  `okf validate --strict --drift`.
- **Spring AI `AutoMemoryTools`** (`spring-ai-agent-utils`): `MEMORY.md` is the index the agent
  reads first, in the line shape its tool descriptions prescribe, and each record file carries the
  `name`, `description` and `type` front matter those descriptions ask for.

This document fixes the format. `Projection` (memory-core, #14) renders it and
`ProjectionWriteBack` (#15) admits edits made to it. Both are held to the fixture this document
describes.

**Fixture.** `memory-core/src/test/resources/projection/v1` is the rendering of
`ProjectionScenario` (same test package), a store history built through `MemoryStore`'s own
operations at fixed instants. Every hash, bound and sequence in the fixture is what the store
produced. `ProjectionFormatTest` parses each file back and compares it with the store's records and
journal. A renderer that does not reproduce the fixture byte for byte is wrong, or the fixture
and this document change together.

## Layout

```
index.md                 OKF bundle root: okf_version, the format version, every root concept listed
MEMORY.md                AutoMemoryTools index; an OKF concept of type memory-index
log.md                   the admission journal, newest first, one `## YYYY-MM-DD` per UTC day
<file>.md                one per current record
history/index.md         OKF sub-index (no front matter), every history/ concept listed
history/CLOSED.md        OKF concept of type memory-history listing every closed reading
history/<file>.md        one per closed record
```

**Current and closed.** A record is *closed* when its validity window has an invalidation
(`!validity.isOpenValidity()`) or its transaction window has ended
(`!validity.isCurrentRecord()`). Closed records render under `history/`; all others render at the
root. Every record renders exactly once.

**File names.** A record's file is `<id>.md` when the id matches `^[a-z0-9][a-z0-9_.-]*$`, does
not start with `m-`, is not one of `index`, `log`, `memory`, `closed`, `agents` or `readme`, and is
not `more-<n>`, an overflow page's name (#135) (all compared ignoring case, because the default
macOS and Windows file systems ignore case).
Otherwise the file is `m-<first 16 hex digits of SHA-256(id)>.md`. Names in the `m-` space can
only come from hashing, so a verbatim name never collides with one. `memory.id` always holds the
real id.

**Navigation names no scope.** `index.md`, `MEMORY.md`, `history/index.md` and `CLOSED.md` do
not contain the tenant or scope id. The scope id is the data subject: after `MemoryStore.erase`,
the segment has no records and its journal is redacted down to one `EXCISED` line with no subject,
so a re-render must not still write the subject's name into the navigation. Each record file
carries `memory.tenant` and `memory.scope` because its content hash covers them, and an erased
segment has no record files.

**Why `MEMORY.md` is a concept.** OKF counts a concept as an orphan when no *concept* links to it.
Links from `index.md` do not count (`pkg/okf/bundle.go` `buildGraph`), so a bundle of independent
memories would fail `--strict`. `MEMORY.md` links every current record and `history/CLOSED.md`, and
`CLOSED.md` links every closed record. A superseded record and its successor link each other.
Every concept then has degree at least one. `AutoMemoryTools` does not parse `MEMORY.md` (below),
so the three front-matter lines cost its reader nothing but three lines of context.

## Record files

```
---
<front matter, keys in the table's order, absent keys omitted>
---
<content>
[blank line, `<!-- memory:links -->`, link lines]
```

The body is the record's `content` followed by one newline. Navigation, when there is any, follows
after a blank line and the marker line `<!-- memory:links -->`. A reader recovers the content as
everything before `\n\n<!-- memory:links -->\n`, minus the final newline. Link lines:

- `Supersedes [<stem>](history/<stem>.md)` on a record that some record names in its
  `supersededBy` metadata, one line per predecessor in id order. The path is `<stem>.md` when
  both records are in the same directory.
- `Superseded by [<stem>](../<stem>.md)` on a closed record whose `supersededBy` metadata names a
  record in the projection, or `[<stem>](<stem>.md)` when the successor is itself closed.

`<stem>` is the file name without `.md` (see **File names**). It labels links instead of the id
because an id may hold characters, such as `]`, that would break a Markdown link.

Every string value is written as a JSON string literal in double quotes, which is also a valid
YAML double-quoted scalar. Timestamps are quoted too, so a YAML reader yields strings, not dates.
Lists of mappings are block lists indented two spaces. OKF's parser is line-based
(`pkg/okf/parser.go` `ParseConcept`): it reads `generated` and `verified` as block mappings and
keeps unknown blocks verbatim.

## Front-matter keys

Every key has a record-model source. A key without one is not in the format. `ProjectionFormatTest`
reads this table and requires that its keys are exactly the keys the fixture uses.

| key | where | record-model source | rule |
|---|---|---|---|
| `okf_version` | `index.md` | the format | `"0.2"`; makes OKF apply its v0.2 checks |
| `memory.projection` | `index.md` | the format | `1`, this document's version |
| `memory.construction.fingerprint` | `index.md` | `MemoryStore.constructionOf(scope)` (#55) | the fingerprint of the construction the scope was last built under, quoted; `"none"` when it was built while no construction was installed. The same on disk and in the projection a server serves |
| `memory.construction.revision` | `index.md` | `Construction.Revision.number` | that construction's revision number for the scope, an integer; `0` with `"none"` |
| `memory.construction.since` | `index.md` | `Construction.Revision.since` | the instant that revision took effect, quoted; `"none"` with `"none"` |
| `type` | record, `MEMORY.md`, `CLOSED.md` | `MemoryRecord.typeId` | the type id verbatim; `memory-index` and `memory-history` on the two navigation concepts |
| `name` | record, `MEMORY.md`, `CLOSED.md` | `MemoryRecord.id` | the id; `MEMORY` and `CLOSED` on the navigation concepts |
| `description` | record, `MEMORY.md`, `CLOSED.md` | `MemoryRecord.content` | first line of the content, whitespace collapsed; over 150 characters, the first 149 and `…`; `(empty)` for blank content |
| `status` | records | `TemporalValidity`, `AuthoredStatus` (metadata `status`, #58) | `deprecated` when the record is closed, whatever its author said; otherwise the authored `draft`, `stable` or `deprecated` when the record has one; absent otherwise. The authored value also stays in `memory.metadata` |
| `generated` | records | `WriteAuthority` (metadata `authority`), `TemporalValidity.recordedAt` | `by: "authority:<AUTHORITY>"` (`UNKNOWN` when the record has none), `at:` recordedAt |
| `verified` | records | `Verification.allOf(metadata)` | one entry per event in stored order: `by: "writer:<by>"`, `at`, `trust` (the conferred `Trust`), `note` when present |
| `attestation` | attested records | `Attestation.of(metadata)` (metadata `attestation.*`, #59) | present exactly when the record is attested, absent when it is asserted. A flat mapping of the stored entries without their `attestation.` prefix, in `runtime`, `computation`, `executor`, `attester`, `parameters`, `inputs`, `output` order, each when non-empty; `parameters` and `inputs` are the stored encoded lists (entries split by `;`, fields by `\|`). The entries also stay in `memory.metadata` |
| `memory.id` | records | `MemoryRecord.id` | verbatim, whatever the file name |
| `memory.tenant` | records | `MemoryScope.tenantId` | |
| `memory.scope` | records | `MemoryScope.scopeId` | |
| `memory.agent` | records | `MemoryScope.agentId` | when present |
| `memory.session` | records | `MemoryScope.sessionId` | when present |
| `memory.contentHash` | records | `MemoryRecord.contentHash()` | the version a writer names to supersede or invalidate (#24) |
| `memory.validFrom` | records | `TemporalValidity.validFrom` | |
| `memory.validTo` | records | `TemporalValidity.validTo()` | when an invalidation exists; the earliest claim's `at` |
| `memory.recordedAt` | records | `TemporalValidity.recordedAt` | |
| `memory.expiredAt` | records | `TemporalValidity.expiredAt` | when the transaction window has closed |
| `memory.invalidations` | records | `TemporalValidity.invalidations` | ordered by `at`, then `recordedAt`: `at`, `reason`, `by: "writer:<writerId>"`, `recordedAt`, `causeContentHash` and `provenanceRef` when present |
| `memory.metadata` | records | `MemoryRecord.metadata` | every entry except `authority` (in `generated`) and `verified` (in `verified`), sorted by key |

**Actors.** OKF requires `generated.by` and `verified[].by` to match
`^(?:[a-zA-Z][\w.-]*:\S+|[^\s/]+/[^\s/]+)$` (`pkg/okf/types.go` `IsValidActor`). The record holds
the *class* of the writer (`WriteAuthority`), not who wrote it, so `generated.by` is
`authority:<AUTHORITY>` and does not name a person. Verifications and invalidations do record a
writer id, and render as `writer:<id>`. A writer id containing whitespace produces an OKF warning
rather than a rewritten id.

**The hash is recomputable from the file.** `contentHash` covers the segment (tenant and scope),
the type id, the content and the metadata except `authority`. All of these are in the file: the
metadata is `memory.metadata` plus `verified` re-encoded with `Verification.encode`. The write path
(#15) relies on this, and the fixture test recomputes it for every file.

**Attested and asserted (#59).** A record whose value came from a computation carries an
`attestation` mapping; every other record is asserted and has none, so the two are told apart
from the file alone. The mapping is flat because the write path reads one level of nesting; the
OKF export (`docs/okf-import.md`) writes OKF's nested shape instead, with `parameters` as a list of
mappings and `inputs` as a mapping. The key is the store's: an edit to it is refused, like any
other derived key. An edited body does not inherit the attestation of the text it replaces: the
write-back drops it, unless the editor changed the `attestation.*` entries in `memory.metadata`
too, in which case the new declaration stays for a validator to check. Declaring an attestation
proves nothing on its own; see `docs/attested-computation.md`.

**Not rendered, and why.**

- `importance`, `accessCount`, `lastAccessedAt`: retention signals that change on every recall.
  Rendering them would turn every read into a diff, which defeats a projection meant to be reviewed
  as a change set.
- `access` (`AccessPolicy`): a projection renders what one principal may read. Visibility labels
  written into files would be read as if they were enforced, and on a file system they are not.
  This is a decision, open to reversal if a consumer needs the labels.
- OKF `title`, `resource`, `tags`, `sources`: no record field carries them. The
  issue text listed `title`, `resource`, `tags` and `timestamp` as required OKF keys; the OKF source
  requires only `type` (`pkg/okf/validator.go` `Validate`) and flags `timestamp` on a v0.2 bundle as
  legacy.
- OKF `stale_after` as a top-level key (#58). The record does carry it (metadata `stale_after`,
  `StaleAfter`), and it renders in `memory.metadata`, but it is not promoted: OKF's validator
  warns that a concept is stale against the wall clock (`today >= stale_after`), so a projection
  that validates clean today would start drawing that warning on a later day with no change, while
  the store has already said what staleness means here: maintenance closes the reading with a
  `STALE` claim and it renders under `history/` as `deprecated`. The OKF export
  (`docs/okf-import.md`) does write the key, because its reader is OKF.

## `MEMORY.md`

```
---
type: "memory-index"
name: "MEMORY"
description: "Index of the current memories in this projection."
---
- [<stem>](<stem>.md) — <description>
...
- [Closed readings](history/CLOSED.md) — superseded and retracted readings, kept for audit; none of them is current
```

One line per current record, sorted by id, in the shape `AutoMemoryTools` prescribes:
`- [Title](filename.md) — one-line hook (≤150 chars)`. The title is the file stem and the hook is
the `description`. The closed-readings line comes last. `history/CLOSED.md` uses the same line shape
for the closed records.

**Capped (#135, off by default).** With `memory.server.projection.index-max-entries` set (the
facade's `Builder.projectionPolicy(ProjectionPolicy.capped(n))`), `MEMORY.md` lists at most `n`
current records, newest valid-from first, and fewer when that many would take it past 200
lines or 25,000 bytes. A line before the closed-readings line links `MORE-0.md` and says how many
records are not listed: `- [More memories](MORE-0.md) — <count> more not listed here; search finds
any of them`. `MORE-<i>.md` (type `memory-more`) lists the rest, `n` per page, each linking the
previous and next page. Every record keeps its own file and stays reachable by search. The served
projection and the directory a sync writes cap alike. The write path reads `MORE-<i>.md` as
navigation, never as a memory, while the render it compares with writes that page or this machine's
last render did; with the cap off, a `MORE-<i>.md` nobody's render wrote is refused and kept, as any
file with a name a memory cannot have is. An OKF import skips `memory-more` concepts as it skips
`memory-index`. The root `index.md` lists every overflow page with its description so OKF's
parent-listing and drift checks can follow the complete graph.

Compatibility tests exercise a capped projection with closed history against both the Java
validator and the pinned OKF v0.7.2 binary with `--strict --drift`, requiring no findings and
checking that deleting an overflow page is detected. All six unmodified `AutoMemoryTools`
operations also run through the facade's capped sync path, checking admission, supersession,
retraction and the retained history. These are functional checks. Reader token-budget
qualification and retrieval parity for the capped index's record selection are separate concerns.
The [fixed-cap reader-budget measurement](../benchmark-results/2026-12-18-capped-reader-budget/README.md)
shows that an entry cap estimated from average token cost can still exceed the reserved token
allowance. Entry, line and byte ceilings alone do not enforce a token ceiling.

For an exact bound, set `MEMORY_PROJECTION_INDEX_MAX_TOKENS` to the allowance reserved for
`MEMORY.md` and `MEMORY_PROJECTION_INDEX_TOKENIZER` to the reader's GGUF ModelJars marker
coordinate. The marker must be on the server classpath; Qwen3 0.6B Q4_0 is included. The default
budget is `0` (off), which loads no tokenizer. A positive budget requires an explicit tokenizer;
`/api/v1/config` reports `projection.indexMaxTokens` and `projection.indexTokenizer` from the
policy actually used. The verified GGUF tokenizer loads without a generation backend.

The count covers the complete index, including front matter and overflow navigation. Chat
wrappers, tools, conversation and reserved output must fit outside this allowance. The server
keeps an eligible prefix that fits the configured entry, line, byte and token bounds;
remaining records retain their files and linked overflow pages. Without an entry cap, selection uses stable ID order and overflow
pages hold at most 200 entries. A budget too small for navigation, or a tokenizer failure,
refuses rendering before modifying an on-disk projection. This does not limit the size of
individual record files or overflow pages a caller explicitly opens.

The library equivalent is `ProjectionPolicy` with an optional `TokenBudget` holding the
allowance, tokenizer identity and exact counting function. The [selector qualification](../benchmark-results/2026-12-30-index-selector-parity/README.md)
found that neither tested static selector meets retrieval parity; use the cap for navigation and
query-driven recall for relevant records.

`index.md` and `history/index.md` list the same concepts as `- [<stem>](<stem>.md) - <description>`,
with an ASCII hyphen. OKF's drift check compares a listing with its concept's description only
when the separator is `-`, `–` or `:` (`pkg/okf/validator.go`, `entryRegex`). An em dash there
would make the check skip every line silently.

### Measured index cost (#21)

The table is generated from the [pinned LongMemEval-S measurement](../benchmark-results/2026-12-14-index-token-cost/README.md).
Counts use the Qwen3 0.6B Q4_0 marker's raw tokenizer, independently checked with
llama.cpp on the same bytes. They exclude chat-template and tool-schema overhead.
Times are medians of five observations in each of two fresh JVMs on a shared
Intel developer Mac. Fresh-directory render includes every record file and the
journal; it does not mean cold OS caches or server request latency.

<!-- BEGIN GENERATED projection-cost -->

| Entries | Index lines | UTF-8 bytes | Qwen3 tokens, full / first 200 lines | Fresh-directory render (ms), forks 1 / 2 | Unchanged render (ms), forks 1 / 2 | In-memory tree (ms), forks 1 / 2 |
|---:|---:|---:|---:|---:|---:|---:|
| 100 | 106 | 17,381 | 6,520 / 6,520 | 57.25 / 79.55 | 23.32 / 25.66 | 10.14 / 13.89 |
| 1,000 | 1,006 | 183,501 | 66,354 / 13,391 | 390.73 / 403.04 | 77.39 / 78.19 | 26.23 / 25.95 |
| 10,000 | 10,006 | 1,828,913 | 659,871 / 13,199 | 3742.90 / 3753.75 | 825.89 / 850.69 | 287.71 / 293.21 |

<!-- END GENERATED projection-cost -->

**When search must back the index.** For a reader limited to 200 lines, an
unlimited index cannot be loaded whole beyond 194 records: this format adds six
navigation/front-matter lines. A byte-limited reader can hit its ceiling sooner;
compare the rendered UTF-8 length with its budget. The measured 100-entry index
fits both the existing cap's line and byte ceilings; the 1,000- and 10,000-entry
indexes exceed both. For a token-limited reader, compare the full count with the
tokens left after instructions, conversation, tools and reserved output. Reading
only the first 200 lines omits records; it is not a substitute for search.

At that boundary, enable `memory.server.projection.index-max-entries` to keep a
bounded navigation view and use secured hybrid retrieval (including the vector
tier) to reach records outside it. The byte/line limits can reduce the actual
listing below the requested entry cap. These measurements establish size and
render cost, not that vectors outperform lexical retrieval or that newest-first
capping preserves recall. The projection is a **view, not a qualified retrieval
path**. The [selector comparison](../benchmark-results/2026-12-30-index-selector-parity/README.md)
retains the negative parity result and the unlimited default.

## `log.md`

```
# Journal

## <YYYY-MM-DD>

- <HH:mm:ss>Z #<seq> <OUTCOME> <recordId>[ -> <otherId>] by <AUTHORITY|unknown>[ [<subject> <predicate>]] — <detail>
```

One line per `AdmissionJournal.Entry` in the scope (`docs/journal-format.md`), newest first, under
the UTC date of its `at`. Within a date, lines run by descending sequence. Newest-first follows
OKF's own `knowledge/log.md`. The log is a view of the journal for a reader skimming the directory;
the journal file stays the record of truth, and the log omits the line-format version and the
scope (one directory is one scope). A `detail` holding a newline renders the newline as a space.
The time is `DateTimeFormatter.ISO_LOCAL_TIME`, so a fractional second appears only when nonzero.
When the subject or predicate is absent but the other is present, the absent one is `-`.

When the store has no journal, or its journal cannot be read back, `log.md` is
`# Journal`, a blank line, and `No journal was readable when this projection was rendered.` An
empty log would read as "nothing happened", which is a different claim.

## Rendering into a directory

`Projection.render(store, scope, dir)` writes the tree for the scope's whole segment: every agent
and session, current and closed. A file is rewritten only when its bytes change (written to a
hidden temporary file, `.<name>.~memory-<16 hex digits>.tmp`, created fresh under a random name,
and moved into place; a replaced file keeps its mode, a new one takes the mode the umask gives any
new file), and the files of a previous render that the new
tree lacks are deleted. A second render of an unchanged store writes nothing.

It refuses, without touching anything, a directory that is not empty and has no `index.md`
carrying `memory.projection`, or that holds anything other than `.md` files at the root and in
`history/`. A render deletes files, and it must not delete files it did not write because a caller
gave it the wrong path. A render's own temporary files left by an interrupted render (that exact
name pattern, and older than 60 seconds, so another sync's in-flight file is not touched) are
removed without being opened or followed; any other hidden file is left alone.

## Writing back

`ProjectionWriteBack.apply(store, scope, dir, embedder, settings, now)` (#15) admits the changes made
to a rendered directory, then re-renders it. The projection is not a second store: every change goes
through `MemoryStore` with the authority `FILE_EDIT`, the scope's write policy, dedup and
contradiction detection, and the content hash the file was rendered from. Its writer id is
`file:<path>`, so the admission journal's `RETIRED` line for the old version names the file. A caller
that knows who edited the tree passes that authority instead (`apply(..., authority)`); the writer id
is then `file:<path> (<AUTHORITY>)`.

| change on disk | outcome |
|---|---|
| a record file's body or `memory.metadata` edited | the record is superseded by a new reading, id `<base id>--<12 hex digits of the edit's digest>`; the old reading renders under `history/` |
| only `description` edited, or nothing the content hash covers | no-op; the re-render restores the derived text |
| a record file deleted | the record is retired as `RETRACTED` with writer `file:<path>`; nothing is hard-deleted. Only a file this machine's last render wrote counts (#623): the render records them in `.~memory-rendered` (see below), so a memory admitted since that render, which has no file yet, is rendered, not retracted, and a line a commit adds to `index.md` retracts nothing |
| a pinned record's file, or one above `REPORTED` trust, edited or deleted | refused (#490, #549): an editor holds no credential and acts at `REPORTED`; the refusal is journalled `REFUSED`, the memory stays current, and the re-render restores the file |
| any other front-matter key changed | refused, naming the key: those keys are the store's |
| malformed front matter | refused, naming the line and key; nothing reaches the store |
| a file under `history/` edited or deleted | refused; an edit is kept, a deleted closed reading is restored |
| a file rendered from a version that is no longer current | conflict; nothing is written |
| a new `.md` file at the root | a new memory (#16): the stem is the id, `type` the type id (`semantic` when absent), the body the content; read by `AgentHeader`, see below |
| a new file under `history/`, or with a stem that is not a verbatim file name | refused and kept |
| a record file renamed, its content intact | not a retraction: the record stays current and its canonical name is restored |
| text added after the `<!-- memory:links -->` line | refused: the content ends at that line, so the text would otherwise be dropped silently |
| the write policy refuses `FILE_EDIT` (admit or supersede) | refused; the memory stays current |

**What counts as a deletion** (#623). The projection is meant to be committed (owner decision
2026-12-06), so the `index.md` on disk says what some render wrote, not what this machine's did: a
teammate's commit, or a forged line, can list any record. Each render therefore records the record
files it left in place, current and closed, in a hidden state file at the projection's root,
`.~memory-rendered` (a `#` comment line, a `directory: ` line naming the projection directory's
absolute real path, then one relative path per line). A state file whose recorded directory is not
the one being synced (copied with the directory, committed from another checkout, or left behind
when the directory moved) is ignored, so it counts no deletion until that directory's own first
sync. It is local state:
`memory init` adds `.memory/.~memory-rendered` to `.gitignore`, and it must never be committed. A
repository prepared before #623 has only the temporary-file line: re-run `memory init` there, or add
the line by hand. A sync on this machine counts a missing file as deleted only when the state file
lists it **and** the `index.md` on disk lists it. The state rules out a line a commit added or a
forged one; the index rules out a file that git removed, since the ignored state file survives a
`git checkout` of an older commit, a reset, a stash or a pull of a teammate's deletion while the
committed files and index change under it. A directory with no state file, such as a fresh clone or
a projection rendered before #623, counts no deletion: the first sync restores every missing file
and writes the state, and a file deleted after that is retracted. A retraction's detail says what it
rests on: `retracted: written by the last local render and listed in index.md, file missing`.

Over REST (`POST /api/v1/projection/sync`) the directory is a temporary copy of the caller's, with
no state of this machine's, so the server reads the `index.md` it is sent as the evidence, and the
detail is `retracted: listed in index.md, file missing`. A remote `memory sync` sends only the index
lines naming a file its own last sync wrote (by its local `.~memory-rendered`, which it rewrites
from each answer): the same rule, a file both the state and the index on disk list, so a committed
line retracts nothing there either, and a fresh clone sends none.
A REST caller other than the command line is trusted for the index it sends, within a bound: a
body whose index lists more than 10 record files missing from `files` is refused with 409 unless it
carries `"allowMassRetract": true`, which `memory sync --allow-mass-retract` sends. The bound is the
server's; an embedded sync has none, since there a deletion counts only against the local state.

Known limits, not guarded against: a state file force-committed (past the ignore line) whose
recorded absolute path matches the checkout's, as it does where every checkout lives at the same
guessable path, is honoured as if this machine wrote it; and a REST caller can retract any number of
records by splitting them into syncs of 10 or fewer, each of which needs no confirmation.

**The directory is untrusted input** (review of #606). The whole directory is read and checked
before anything is admitted: a file or directory outside the format refuses the sync with nothing
written. Hidden entries (a name starting with `.`, such as `.DS_Store` or an editor's swap file,
and everything under a hidden directory) are not the projection's and are ignored. A symbolic link
is never read, written through, deleted or followed: a link at a projection file's place is a
`REFUSED` change naming it, left as it is (so a record whose file is a link is neither edited nor
retracted), and a symlinked `history/` refuses the sync. Hard links are refused the same way: a
projection file with more than one name (`unix:nlink` above 1, where the file system reports it)
shares its contents with a file elsewhere, so it is a `REFUSED` change, never read or replaced.
Every file is read once, without following a link, and everything later parses that text. The
re-render writes each file to a new temporary file created under a random name beside it (never an
existing file, link or FIFO) and moves it into place, so nothing planted at a hidden name can
redirect a write. A file is read only if, once opened, it is still the regular file that was
checked (the same file key); a FIFO swapped in between the check and the open does not hang the
read.

The re-render replaces or deletes a file only while it still holds what the sync read, so a file
edited, added or removed while a sync runs is left for the next one. That check and the replace are
not one atomic step: an edit landing in the few system calls between them is overwritten. The
remote command line's write-back makes the same check, with the same window.

A refused or conflicting file is left exactly as the editor left it: the re-render keeps it, so the
edit and the reason it was refused can both be read. The exceptions are a deleted file and an edit
of a pinned or more trusted memory, whose files the re-render restores. Navigation files are regenerated, never read.
A new reading does not inherit `trust`, `supersededBy`, `supersedes` or `verified`: verification
vouched for the old content, which the edit replaced. Reading back is strict (`FrontMatter`): the
reader accepts exactly the subset the renderer writes, so a typo is a refusal, not a stored memory.

### The surfaces that reach it

- **`Memory.syncProjection(who, scope, dir)`** (memory-facade) applies the write path as a
  principal: each new or edited reading passes `SecuredMemoryStore.admissible` (write permission,
  agent ownership, a read-only attachment, the PII policy), admission compares, supersedes and
  retires only what `SecuredMemoryStore.viewOf` lets the principal touch, and the files compared
  with and rendered are the records and journal lines `Memory.projection(who, scope)` shows it. A
  record outside that view is never written into the directory, and its absence is never read as a
  deletion. A caller's refusal is that file's `REFUSED` outcome; the other files still apply.
- **`memory sync [DIR]`** (memory-cli, default `.memory`) runs it once, embedded or against a
  server; **`memory sync --watch`** keeps running and syncs again whenever the files change. The
  watcher compares a digest of the directory's projection files every `--interval` milliseconds
  (default 1000) rather than using the platform's file events, so it behaves the same on every
  file system, and it opens the store for each sync only, holding no lock in between. A sync that
  fails (a stray file, a symbolic link) is reported on stderr and the watcher keeps running.
- **`POST /api/v1/projection/sync`** (memory-server) takes the caller's directory as `files`
  (relative path to text), syncs it in a temporary directory and answers each change and the
  directory as it now stands. It is off unless `memory.server.projection.write-back` is true (409
  otherwise) and takes at most `memory.server.projection.max-files` files (413 otherwise);
  `/api/v1/config` reports `projection.writeBack` and `projection.maxFiles`. In remote mode the
  command line refuses a directory holding a symbolic link, naming it, before sending anything. `memory sync` uses it in remote mode
  and writes the answer back over the local directory.

## Agent types in `memory.metadata` (#40)

Four types, `task`, `skill`, `decision` and `identity`, are declared in
`memory-server/src/main/resources/examples/agent-types.tsv` (no Java needed to register them) and
read by typed views in memory-core (`com.integrallis.memory.core.types`). A record of one of them
renders like any other record: `type` is the type id, and every field of its own is an ordinary
metadata entry under `memory.metadata`. **No front-matter key is added for any of them**, so the
key table above, the fixture, and the content-hash rule are unchanged, and an edit to one of these
fields in a projected file is an admission like any other `memory.metadata` edit.

| type | content | metadata | view |
|---|---|---|---|
| `task` | the description | `taskId` (the key edges name), `progress` (`open`, `in-progress`, `done`; absent is `open`), `blockedBy`, `blocks` (comma-separated task keys). Before #614 progress was written as `status`; for one release a `status` holding a progress value is accepted and stored as `progress`. A task stored before then is not rewritten: its progress stays under `status` in `memory.metadata`, and the board reads it as progress. A task's `status` is otherwise its authored lifecycle | `TaskGraph`: `ready()` is the frontier, open tasks whose every blocker is `done` |
| `skill` | the procedure | `skill` (the name), `trigger` (when to use it) | `SkillIndex`: `lines()` is one `- <name>: <trigger>` line per skill; `skill(name)` loads the procedure |
| `decision` | the decision | `rationale`, `derivedFrom` (the store's derivation key: evidence ids, same segment) | `DecisionLog`: chronological; `evidenceOf` splits evidence into believed, no longer believed, missing |
| `identity` | the statement | `aspect` (what it is about) | `IdentityProfile`: only `validated()` statements are for use |

**Keys survive edits.** The write path gives an edited record a new id, `<base id>--<12 hex
digits>`. Each view knows an entity by its key field when present and otherwise by the base id,
so a task created as a file and marked done in the file is still the task its dependents name.
Every view reports what it cannot read (an unknown status, a dangling or cyclic edge, two current
records for one key, a skill with no trigger, a decision with no rationale or evidence) instead
of dropping it.

**Over REST** the same fields are written under `metadata` on `POST /api/v1/memories` and the
views are read under `GET /api/v1/views/...` ([rest-api.md](rest-api.md), "Agent types").

**A verified identity statement is not the editor's to change.** A verified statement is held above
`REPORTED` trust, so an edit of its file is refused and the file restored (#549), as a deletion is.
An unverified one is edited like any record; the write path does not carry `verified` or `trust`
over to a new reading, so `IdentityProfile` withholds the new reading until it is checked again.

## Spring AI `AutoMemoryTools` against a projection (#16)

`AutoMemoryToolsCompatibilityTest` (memory-spring-ai) points `spring-ai-agent-utils` **0.13.0**,
unmodified, at a rendered projection, calls each of its six tools as an agent would, runs the write
path with `AGENT_TOOL`, and asserts the store's state:

| tool | effect on the store |
|---|---|
| `MemoryView` | none; reads the index and topic files |
| `MemoryCreate` (plus its `MemoryInsert` pointer in `MEMORY.md`) | a new memory, authority `AGENT_TOOL`, type id from the header's `type` |
| `MemoryStrReplace` on a topic body | the memory is superseded; the old reading renders under `history/` |
| `MemoryInsert` into a topic body | superseded likewise |
| `MemoryDelete` | retired as `RETRACTED`, writer `file:<path> (AGENT_TOOL)`; nothing hard-deleted |
| `MemoryRename` | none: the memory stays current and its canonical name is restored |

A consolidation pass through the same tools (merge two memories into one, delete the other), which
is what `AutoMemoryToolsAdvisor`'s consolidation reminder asks for, leaves one current memory.

**Layout deviations an agent meets, all deliberate:**

- A memory's first line is also its `description`, so it occurs twice in the file. `MemoryStrReplace`
  on exactly that line returns the tool's own error, "old_str appears 2 times … provide more
  surrounding context". That is the behaviour the tool's description prescribes, and the model
  retries with context. The test pins the error.
- `name` and `description` from a `MemoryCreate` header are not kept: the stem is the id, and the
  description is derived from the content on every render. `type` is kept as the type id, so
  `user`, `feedback`, `project` and `reference` become type ids of their own.
- `MEMORY.md` is regenerated after every apply. The agent's own pointer line is replaced by the
  rendered one, whose title is the file stem and whose hook is the derived description.
- A file name outside `^[a-z0-9][a-z0-9_.-]*$` (upper case, spaces) cannot become a memory and is
  refused and kept. A case-insensitive file system could otherwise hold two memories in one file.
- The tools write files and nothing else; the store learns of a change only when the write path
  runs. An application wires `apply` after its tool calls, for example from a `ToolCallListener`.

## As MCP resources (#17)

`MemoryResources` (memory-mcp) lists a user's projection as MCP resources, one per file, with the
uri `memory://<tenant>/<user>/<path>` and the MIME type `text/markdown`. Both listing and reading go
through `Memory.projection(who, scope)`: the records come through access control, and `log.md` keeps
only the journal lines about records the caller can read, so agent isolation (#83) holds for
resources as it does for tools. Reading renders the file afresh; nothing is cached.

MCP resources are read-only in the protocol. Each listing says whether the caller may write the
scope (#23): a read-only attachment makes every resource `writable = false` and says so in its
description. Writes go through the tools, which answer a read-only scope with a "Not permitted"
message rather than an exception crossing the boundary.

`MemoryResourcesTest` runs the official MCP Java SDK 2.1.0 (test scope only) on both ends: a stdio
server built from the resource specs in a child JVM, and a stock `McpSyncClient` that lists the
resources and fetches `MEMORY.md` and a topic file. The module itself stays SDK-free. The
production binding of the specs and the tool catalog is `memory-mcp-server` (#46), which serves them
over stdio and re-registers the resource list after every tool call, so a file a write creates is
listed without a restart.

## Repository mode (#18)

A projection can live inside a code repository, where a coding agent `grep`s, reads and edits it like
any other file. `RepositoryMode.init(repo, dir)` (the CLI's `memory init [--repo DIR] [--dir PATH]`)
prepares it, and `memory sync .memory` renders it and admits its edits:

- the projection directory, `.memory/` by default, left empty: the first sync renders into it, and
  a sync of a directory that is not yet a projection renders rather than reading every memory's
  file as deleted;
- two `.gitignore` lines: `.memory/**/.*.~memory-*.tmp`, so a render's temporary files are never
  committed, and `.memory/.~memory-rendered`, this machine's render state, which is what a sync
  counts deletions against (#623) and so must not arrive in a commit;
  everything else, index, topics, `history/` and `log.md`, is meant to be committed, so memory
  changes review as diffs;
- a block in `AGENTS.md` between `<!-- memory:begin … -->` and `<!-- memory:end -->`, replaced on
  every init and never touching text outside the markers.

Init never writes through a link: an `AGENTS.md` or `.gitignore` that is a symbolic link, a hard
link, or not a regular file is refused, naming it, before anything is written (`memory init` exits
4). Both are written as a temporary file moved into place, keeping their mode.

The block is generated from the projection's own constants and rules, so it cannot describe a
different format from the one the write path enforces. For `.memory/` it reads, verbatim (a test
holds this quotation equal to the generator's output):

```markdown
## Memory

Long-term memory for this repository lives in `.memory/`, a projection of a memory store. Every
change you make there is admitted by the store, or refused with a reason; nothing you
write bypasses it.

- Read `.memory/MEMORY.md` first: one line per current memory. `grep` the directory freely.
- To remember something, create `.memory/<name>.md` whose body is the memory. The name must match
  `^[a-z0-9][a-z0-9_.-]*$`. An optional header may give `type:`.
- To change a memory, edit its body (or `memory.metadata`). The old reading is kept under
  `.memory/history/`, never overwritten.
- To retire a memory, delete its file. It is retracted, not destroyed.
- Everything else is the store's: other front-matter keys, `MEMORY.md`, `index.md`,
  `log.md` and everything under `history/` are regenerated, and edits to them are refused.
- Changes reach the store when the projection is synced; until then they are only files.
```

## Validation

- **OKF.** `OkfValidator` (memory-core, `com.integrallis.memory.core.okf`) ports `okf validate --strict --drift` from
  `okf-agent-memory` at `d0139dc`: `pkg/okf/validator.go`, the concept parser, link resolution, the
  orphan graph and the actor rule. It omits the scorecard and `--stale-within`. The fixture passes
  it with no error, warning, gate finding, broken link or orphan. A ported validator that never
  reports anything would pass any fixture, so a second test breaks each rule the fixture relies on
  in a copy and requires the port to report it.
- **The `okf` binary (#13).** The tests also run the real `okf validate --strict --drift`: the
  `okf-agent-memory` release `v0.7.2` (MIT), whose tag is commit `d0139dc`, the commit the port
  reads. `PinnedOkfBinary` (memory-core test sources) downloads the release asset for the host
  (linux or darwin, amd64 or arm64) into `memory-core/build/okf-validator/`, and checks its SHA-256
  against the release's `checksums.txt` digest pinned in the source. A digest mismatch, of a
  download or of a cached file, fails the test and the file is deleted.
  The binary is used only by tests and is in no jar, distribution or image. The check fetches the
  binary on its first run and reuses the verified copy after that. Offline and uncached, the tests
  skip with the reason, as the repo's real-model tests do; CI sets `MEMORY_REQUIRE_OKF_BINARY=1`,
  so there an unavailable binary fails, and caches it keyed on the pinned digest. The owner chose
  this pinned check on #13. What it shows:
  - The fixture passes it with no error, warning, gate finding, broken link or orphan
    (`ProjectionFormatTest.theFixturePassesTheRealOkfValidateUnderStrictAndDrift`).
  - Each broken copy above is reported by the tool in the same list as by the port
    (`theRealOkfValidateCatchesEveryBreakageThePortCatches`).
  - An OKF export of the pinned example bundles passes it. An export of the edge bundle gets one
    `--strict` gate finding from the tool and none from the port: a verification older than
    `generated.at` (`superseded verification`). That is the documented divergence in
    [OKF import](okf-import.md), where the port follows the normative text
    (`OkfBinaryConformanceTest`).
- **AutoMemoryTools.** `spring-ai-agent-utils` 0.13.0 has no parser for memory files. `MemoryView`
  lists directories two levels deep and returns file text with line numbers, and the
  front-matter and index shapes exist only as prose in its `@Tool` descriptions
  (`AutoMemoryTools.java`, `MemoryView` and `MemoryCreate`). So the check in `memory-spring-ai`
  (`AutoMemoryToolsProjectionTest`) reads those descriptions from the pinned jar at test time,
  holds `MEMORY.md` to the line shape they state, and runs `MemoryView` over the fixture. If a new
  version changes the stated shape, the test fails.
- **A known divergence.** `AutoMemoryTools` asks for `type: <user | feedback | project |
  reference>`. A record's `type` is its own type id (`semantic`, `episodic`, `procedural`, or a
  vertical's), because OKF reads the same key and the record has no source for those four values.
  An agent using `AutoMemoryTools` sees type ids outside its four.
