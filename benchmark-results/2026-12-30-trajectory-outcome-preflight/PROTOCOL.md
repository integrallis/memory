# X1: outcome-filtered trajectory recall (#295)

Frozen before embeddings, retrieval, file-overlap scores, or arm comparisons. The earlier
input-availability preflight inspected schemas and immutable file listings, not retrieval outcomes.
All execution is local; downloaded trajectories are inert data. No commands, patches, or test
instructions from submissions are executed. No agentic X2 run is authorized by an X1 failure.

## Population and ordering

Use all 273 tasks in the pinned SWE-Bench-CL curriculum and all 43 tasks from the six Java
repositories in the pinned SWE-bench Multilingual split (pins and hashes in README.md).
Python follows the published per-repository sequence positions; do not describe that ordering as
chronological unless separately verified. Java follows `(created_at, instance_id)` within repository.
Never retrieve another repository's task, the current task, or a later task. The first five tasks
per repository are warm-up memories, not scored queries. Do not remove unresolved, empty-patch,
or empty-file-list memories. A query is eligible after five prior tasks, irrespective of their labels.

Published status labels come from `_stats/resolved.json` at each pinned submission revision.
Check available per-instance `report.json` labels against that map. A mismatch, unknown task,
missing trajectory, malformed action, missing label, or unparseable gold diff stops qualification.
Absent standalone `patch.diff` is allowed: `info.submission` is the published submitted diff.
Retain the first availability manifest, including all missing-file observations. Never treat a
missing evaluation report as independently verified success or failure: the map is the authority.

## A bounded memory representation, held constant across arms

This is a file-localisation proxy, not a test of generated lessons, agent resolve rate, or the
general value of failure memories. One memory per earlier task contains that task's problem text
and literal file paths from its assistant tool commands and submitted diff. No gold patch, test
outcome explanation, hidden reasoning text, or tool-output directory listing enters a memory.

Extract command strings from assistant `extra.actions[].command` (the pinned mini-SWE schema).
Extract explicit paths with extensions `.py`, `.pyi`, `.java`, `.xml`, `.gradle`, `.properties`,
`.md`, `.rst`, `.txt`, `.json`, `.yaml`, `.yml`, `.toml`, `.cfg`, `.ini`, `.html`, `.css`, `.js`,
`.ts`, `.sh`, `.sql`, `.csv`. Preserve first occurrence order, then append submitted-diff paths
not already named. Exclude URLs, glob paths, paths containing `..`, and absolute paths outside
`/testbed/`; strip `/testbed/` and leading `./`. Do not resolve basenames using gold files or a
future checkout. Literal paths can be mistaken or nonexistent; report that limitation. A file
not explicitly rendered in the bounded memory cannot contribute to its score.

Use the pinned EmbedGemma GGUF tokenizer to count a maximum of 512 tokens per memory, including
headings. Allocate at most 384 tokens to the initial problem text; append complete path lines
until the combined record would exceed 512 tokens. Keep paths in first-occurrence order; skip
an overlong path and continue. Empty file lists stay empty. The query is the initial problem
text under a 512-token limit. Truncation preserves an initial Unicode text prefix and is measured
with that tokenizer; no guessed characters-per-token conversion. Record original and retained
token counts, dropped path counts, and SHA-256 of each rendered memory and query.

All arms use identical bounded records and a five-record / 2,560-token maximum recall budget.
Resolved-only may return fewer than five records: do not backfill failures or silently reduce
the evaluation population. Report record/token utilisation and shortages. Status-rendered adds
an audit-only status field after retrieval; reserve eight tokens per returned memory in every
arm's total budget (2,600 including status allowance). There is no reader, so this arm cannot
measure whether a reader benefits from the status.

## Retrieval and arms

EmbedGemma 300M Q8_0, 768 dimensions, no query/document prefixes, marker
`org.modeljars.huggingface:ggml-org.embeddinggemma-300m-gguf.q8_0:3.0.0-q8_0.1`, weights
`b5ce9d77a3fc4b3b39ccb5643c36777911cc4eb46a66962eadfa3f5f60490d63`.
Fresh dedicated embedding cache with hashes, one model instance, two kernel threads. No hosted
calls. Exact cosine retrieval through the production MemoryStore/BruteForceIndex path, semantic
only, semanticWeight=1, no touch, reranking, recency, importance, diversity, or generation.
Equal fixed timestamps. Stable task-ID insertion order; deterministic tie-breaks recorded.
Implementation detail fixed before outcomes: similarity floor -1 includes the full cosine range;
the release's default zero floor is not an extra outcome-dependent exclusion in this experiment.

Arms: (A) all previous memories; (S) resolved-only admitted; (F) all admitted and status filtered
before recall; (L) A's exact retrieved records with status rendered. Assert S=F and A=L rankings
and scores; these are implementation equivalence checks, not four independent experiments.
Run insertion-order seeds 1, 2, 3 to expose tie instability; average within query before bootstrap.
Do not treat deterministic seeds as independent data. Metadata filters must be applied before
top-k; assert this with a functional test that would fail for post-filtering.

## Scores, uncertainty, and decision

Primary file precision@5 is the number of distinct gold-patch paths in the union of explicitly
named paths from five recalled memories, divided by the size of that union; empty union scores
zero. Gold paths come only from the later query's published patch (`diff --git`, both old/new for
renames, excluding `/dev/null`). Report file recall and any-gold-file hit as secondary diagnostics.
This definition measures the files named by top-five memories, not five independently ranked
files and not an official SWE-bench score. Also report all-arm unresolved occupancy as unresolved
memories / returned slots, with empty slots separately counted. Do not hide underfilled S/F arms.

For each dataset separately, compute paired S-minus-A query differences and their mean. Use
10,000 hierarchical paired bootstrap resamples (repository with replacement, then that
repository's eligible queries with replacement), Random seed 295; percentile 95% interval.
Require at least ten eligible queries and two represented repositories in each dataset; otherwise
NO DATA, never a kill/pass. Retain per-repository results; the Java sample is small and not a
general multilingual estimate. Different published mini-agent versions are a limitation.

X1 PASS only if the lower CI bound is >0 and all-arm unresolved occupancy is >=0.20 on BOTH
datasets. If either interval includes zero or favours A, KILL the quality-default proposal: keep
the outcome gate off, retain task scope for hygiene, and do not run X2. If superiority is present
but occupancy misses 20%, the pre-registered adoption rule also fails; no default change or X2.
Do not tune representation, model, thresholds, or exclusions after seeing scores. Any defect
requires a retained failed attempt, an explicit amendment, and a fresh output directory.

## Evidence and tests

Pin actual source/protocol/input/weight/runtime hashes, JVM/hardware and invocation. Retain every
attempt, including partial output and failures. Local concurrent work means elapsed time is not a
performance qualification. Store raw copyrighted trajectory content outside the repository;
publish only hashes, IDs, derived paths, labels, measurements, and provenance needed to reproduce.
Test sequence isolation, gold exclusion, path parsing, token budgets, empty failures, status
filter-before-top-k, arm equivalence, shortages, precision arithmetic, and paired CI logic before
scoring. Summaries regenerate byte-for-byte and the report visibly separates proxy results from
unmeasured agentic quality. X2 only becomes the next task if X1 passes its full rule.
