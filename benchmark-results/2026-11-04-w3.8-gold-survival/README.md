# W3.8 (#85): gold survival under each profile's decay constants

Protocol written and frozen before the run. The result section is added after the run and does not
change anything above it.

## Question

When the type lifecycle (`LifecycleMaintenance`: authored staleness, TTL expiry, relevance
forgetting) runs over a conversation's memories at the moment its questions are asked, how much of
the dataset's gold evidence is still eligible for recall? The answer is reported per profile, per
memory type and per dataset. Retrieval and reading are not measured. This measures only whether the
evidence still exists to be retrieved.

E10 answered this for LongMemEval by date arithmetic over 854 gold sessions, without running the
store. This run executes the shipped lifecycle code on the stored records, on two datasets.

## Hypothesis

From E10's arithmetic: gold stored as `episodic` (7-day TTL, 30-day cap, 24-hour half-life with a
0.1 importance floor) survives well below 100 % on LongMemEval-S at question time. The five timeless
built-in types (`semantic`, `procedural`, `entity`, `persona`, `toolbox`) survive at 100 %. No
prediction is made for LoCoMo, whose sessions are spread over months, or for `workflow` (90-day TTL,
365-day cap, LRU eviction above 1,000 memories). Those cells are left to the data.

## Profiles and the constants each runs

The profile schema (`ProfileLoader`, `memory-server/.../profile/ProfileLoader.java:40-47`) has
sections for admission, isolation, validation, events and review, and none for lifecycle.
`docs/profiles.md` lists "expiry and TTL" among the settings a profile cannot set yet. The server's
type registry is `TypeRegistry.discover()` when no verticals file is named
(`MemoryServerConfig.typeRegistry`, `memory-server/.../MemoryServerConfig.java:262-268`). So every
bundled profile (`swe`, `harness`, `enterprise`, `assistant`) and the no-profile `adhoc` run the
built-in constants in `TypeRegistry.builtIns()` (`memory-core/.../types/TypeRegistry.java:111-136`).

The harness still reports one row per profile. It takes each profile's registry from one function,
so when a profile can set lifecycle constants, the rows will differ without a change to the
protocol. Rows that are identical today say so, and they are not five independent results.

## Data

- **LongMemEval-S**, `memory-datasets/cache/longmemeval-s.json`, sha256
  `d6f21ea9d60a0d56f34a05b609c79c88a451d2ae03597821ea3d5a9678c3a442` (MIT). It is read with the
  harness's existing loader (`LongMemEvalEvalSet`). Each turn of the question's haystack, user and
  assistant, is one memory, dated by its session's `haystack_dates` entry. Gold is every turn whose
  `has_answer` flag is set, which is the loader's `relevant` set. Questions with no flagged turn are
  skipped by the loader, and the count skipped is reported. "Now" is the question's
  `question_date`. Each question gets its own segment.
- **LoCoMo-10**, `memory-datasets/cache/locomo10.json`, sha256
  `79fa87e90f04081343b8c8debecb80a9a6842b76a7aa537dc9fdf651ea698ff4` (CC BY-NC 4.0, read from outside
  the repository and never copied into it). Each dialogue turn is one memory, dated by its session's
  `session_N_date_time`. Gold is the distinct union of every QA item's `evidence` dialogue ids in that
  conversation. An evidence id that names no turn is counted and reported, not dropped silently.
  LoCoMo's questions carry no date, so "now" is the conversation's last session date-time: the
  questions are asked after the conversation ends. Each conversation gets its own segment.

## Procedure

For each dataset, segment, profile and built-in type T:

1. Write every turn as a memory of type T directly into a `MemoryStore` (in-memory document store,
   brute-force index, constant 1-dimensional vector). The write uses `MemoryStore.remember(record,
   vector)`, which bypasses admission. This measures the lifecycle, not deduplication or
   supersession. Each record is created with `MemoryRecord.create`, so `validFrom`, `recordedAt` and
   `lastAccessedAt` all equal the session's date, and importance is the default.
2. Run `LifecycleMaintenance.maintain` once at each horizon: now + 0, 1, 7, 30, 90 and 365 days,
   each on a fresh store. Nothing is recalled between write and maintenance. The record is evidence
   nobody touched since it was written, which is E10's assumption. Without accesses, a single pass
   at a horizon retires the same records as daily passes up to it: TTL expiry is a fixed instant,
   and the decayed score only falls. The one exception is count eviction (`maxMemories` 1,000),
   which no segment here reaches. The harness reports the largest segment so that this can be
   checked.
3. A gold memory **survives** if after the pass its validity is still open and it is still the
   current record. That is what recall requires.

Reported per cell: gold memories, surviving count, survival fraction, and the fraction of questions
(LongMemEval) or QA items (LoCoMo) whose gold evidence all survives. Also reported: the type's
constants as the registry describes them, the segment counts, the largest segment, the skipped and
unresolved counts, and the profile-to-registry mapping.

Deterministic: no model, no embedder, no network, no clock read (every instant comes from the
data). A repeat run must produce byte-identical output, and the run is done twice to check this.

## Decision rule (from #85, fixed before the run)

- The decision cells are horizon 0, the dataset's own question time, for every (profile, type,
  dataset).
- **Any decision cell below 100 % is a null for that type's default decay under that profile, and
  that decay ships off.** It may not run as a default in that profile.
- A type at 100 % in every decision cell on both datasets keeps its constants.
- The later horizons are reported to show how survival falls with time. They do not decide
  anything, because a question asked a year after the conversation is not something either dataset
  contains.

## Kill criterion for the harness itself

If any timeless type (TTL none, forgetting never) shows less than 100 %, the harness is wrong, not
the lifecycle. The run is discarded and the harness is fixed before anything is reported. The same
applies if a LongMemEval episodic cell disagrees in direction with E10, for example by showing 100 %
episodic survival at question time.

## What this cannot test

- Gold that someone recalled before the question. An access extends episodic TTL (`extendOnAccess`,
  6 hours) and resets the decay clock. Neither dataset records reads, so survival here is a lower
  bound for evidence that was used and exact for evidence that was not.
- Which type a writer would actually assign to a turn. That depends on the extractor and the
  surface. The table is "if gold were stored as T", for every T.
- Admission effects: duplicates merged, supersession closing a claim. Admission is bypassed on
  purpose.
- Accuracy. No reader runs. A decay that traded survival for accuracy would need a judged run, which
  this is not.

## Run

```
./gradlew :memory-bench:goldSurvival \
  --args="benchmark-results/2026-11-04-w3.8-gold-survival/result.json \
          ../memory-datasets/cache/longmemeval-s.json ../memory-datasets/cache/locomo10.json"
```

Machine: Intel Core i7-9750H, 12 logical CPUs, 32 GiB, Temurin 25.0.3. No timing is reported, so the
machine does not affect the numbers.

## Result (added after the run; nothing above was changed)

The run was done from a git worktree. The task's default dataset paths resolve beside the repository
root, which a worktree moves, so it ran with `--args` giving the absolute paths of the same two files
(the sha256 values above). The two runs produced byte-identical `result.json`. `summary.md` is
generated from that file by `python3 summarize.py`, and the full tables are there. The figures below
are copied from `summary.md`.

**Harness checks.** Every timeless type is at 100 % on both datasets at every horizon. On the bench
classpath `TypeRegistry.discover()` registers eleven types: the seven built-ins plus `summary.arc`,
`summary.global`, `summary.section` and `trunk` from a `MemoryTypeProvider`. All four extra types
are timeless. LongMemEval's gold covers 854 distinct sessions, the same count E10 used. Episodic
survival on LongMemEval is well below 100 %, the same direction as E10. The kill criterion did not
fire. The largest segment holds 689 memories, below the 1,000-memory eviction cap.

**Decision cells (horizon 0). All five profiles share one registry, so these are one measurement
reported five times.**

| dataset | type | gold surviving | questions with all gold surviving |
|---|---|---|---|
| LongMemEval-S | episodic | 324 of 896 (36.16 %) | 138 of 479 (28.81 %) |
| LongMemEval-S | workflow | 853 of 896 (95.20 %) | 441 of 479 (92.07 %) |
| LoCoMo-10 | episodic | 77 of 1,430 (5.38 %) | 106 of 1,981 (5.35 %) |
| LoCoMo-10 | workflow | 708 of 1,430 (49.51 %) | 912 of 1,981 (46.04 %) |
| both | the nine timeless types | 100 % | 100 % |

**Verdict under the frozen rule: `episodic` and `workflow` are nulls on both datasets under every
profile.** Their default decay ships off. That covers episodic's 7-day TTL with a 24-hour
half-life and 0.1 floor, and workflow's 90-day TTL with a 365-day cap. The other nine types keep
their constants, which are none.

**Caveats that bound the numbers:**
- 67 LongMemEval gold turns are dated after their own question (`goldDatedAfterQuestion`). They are
  not yet valid at the decision horizon, so maintenance passes over them, and they count as
  surviving. LongMemEval's episodic and workflow figures are therefore upper bounds, by at most 67 of
  896. This cannot rescue a null.
- LoCoMo: 5 of 2,824 evidence ids name no turn (listed in `result.json`), and 5 of 1,986 QA items are
  left with no resolvable evidence and are not scored.
- 21 of 500 LongMemEval questions have no flagged turn and are skipped by the loader.
- As the protocol says, this is untouched evidence. An access would extend episodic TTL by 6 hours
  and workflow TTL by 7 days, and it would reset the decay clock.

**What changed as a consequence.** Nothing in the defaults yet. The rule says the two decays may not
run as a default under any profile. Today a profile cannot carry lifecycle constants, and the
lifecycle runs only when an operator calls `POST /api/v1/memories/maintenance`. Whoever runs that
call over episodic or workflow memories gets the losses above. Turning the defaults off is a change
to `TypeRegistry.builtIns()` or to the profile schema (W6), and it is left open on #85. The data
here decides it.

## Addendum: the verdict applied (same PR, later commit)

The verdict is now applied in `TypeRegistry.builtIns()`. Every built-in is timeless by default. The
reference constants stay available through `TypeRegistry.withReferenceDecay()`. Two runs on the new
build:

- `result-defaults-off.json` and `summary-defaults-off.md` come from the task as run before, under
  the new defaults. Every decision cell is at 100 %, and so is every other horizon; `summarize.py`
  lists 0 null cells.
- With `-Dmemory.bench.goldSurvival.referenceDecay=true`, the harness reproduces `result.json`. Every
  cell and every dataset note is equal; only the `registry` label differs, naming
  `withReferenceDecay()`. E119 therefore remains reproducible on a build whose defaults have changed.
  That run's output is not committed, because it duplicates `result.json`.
