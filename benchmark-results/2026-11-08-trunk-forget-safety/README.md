# #267: can trunks be made forget-safe?

Evidence id E128. Benchmark work only: no production trunk code changes in this record.

The diagnosis in step 1 was run and written down first, on E127's data. The protocol in step 2
(metric, arms, decision rule, kill criterion) was then committed and pushed before any of its data
existed. The result section is added after the run and changes nothing above it.

## Background

E127 (`../2026-11-08-removal-reaches-tier/`, PR #320) measured trunk options with
`TrunkRemovalSweep` on C10's MemoryAgentBench Conflict_Resolution and LongMemEval-S
knowledge-update claims. No option met its frozen rule. Today, 1,172 of 1,172 removed
MemoryAgentBench claims are still cited by a current trunk. A rebuild narrates closed claims as
history, so it brings them back. Retiring the trunks that cite a removed claim gives leak 0, but its
`narrated` string check counts 854, and the next rebuild brings the claims back. A rebuild that
skips removed claims gives leak 0 with `narrated` 1,024. E127 did not diagnose `narrated`, and its
rule stands: this record does not re-score E127.

## Step 1: diagnosis of E127's `narrated` matches (existing data, done before the protocol)

**What `narrated` counts (E127, `TrunkRemovalSweep.score`).** A removed claim counts when its
object string appears anywhere in a current trunk's text (`String.contains`: case-sensitive, no
word boundary) and no current claim cited by that trunk has the same object.

**Data.** E127's committed raw files hold counts only, not the matches behind them. `diagnose.sh`
reruns E127's trunk stage with E127's harness. The only addition is a default-off switch
(`trunk.dumpNarrated`) that writes each match of the three options whose leak can be 0 (`retire`,
`rebuild-excluding-removed`, `retire-then-rebuild-excluding-removed`) as one JSON line: the removed
claim, the trunk's anchor, the trunk lines containing the object string, and the cited claims that
share the removed claim's subject or object. `diagnose.py --gate` refuses to classify unless every
count in the replay equals E127's committed `result-trunks-{delete,forget}.json`, wall time aside.
**The gate passed for both removal kinds.** The match files are 715 MB each, so they are not
committed. `diagnose.sh` regenerates them deterministically. `raw/diagnosis/per-claim.tsv`
(committed) holds the class of every narrated removed claim.

**Classification method.** `ClaimTrunk.narrate` is structural. Its first line is a header: the
anchor, the predicates, and "mentions" followed by every object and every non-anchor subject. Each
line after that is one (subject, predicate) pair: two spaces, then the subject only when it is not
the anchor, then the predicate, then `": "`, then the values in time order, each tagged
`[current]` or `[until ...]` and joined by `", then "`. The only way a trunk states a fact
(s, p, o) is a line whose subject is s, whose predicate is p and which carries o as a value. Each
match was classified by the first rule below that holds:

1. **same-triple**: the trunk cites another claim record with the same subject, predicate and
   object. The trunk states the removed fact through a duplicate (a real narration).
2. **same-subject-obj**: the trunk cites a claim with the same subject and object under another
   predicate. This is a possible paraphrase, judged by hand below.
3. **other-subject**: the object string is the whole value of a cited claim about another subject.
   That claim is closed (superseded or contradicted), so E127's exclusion for live objects did not
   apply.
4. **entity-name**: the object string is the name of an entity the trunk cites as a subject.
5. **substring**: the object string occurs only inside a longer value or word ("english" inside
   "american english", "asia" inside "eurasia", "c" inside anything).

A removed claim is a real narration when any of its matches is real. `diagnose.py` also evaluates
two candidate metrics on each match. **subject+object on one line**: some property line has the
removed claim's subject (explicit, or the anchor when the line names none) and its object as a
whole value. **triple asserted**: the same, plus the line's predicate equals the claim's predicate.
To check the classifier, 100 matches were sampled with `random.Random(20261108)` (25 per
MemoryAgentBench cell of `retire` and `rebuild-excluding-removed`, for each removal kind) and read
by hand. They are listed in `diagnosis.md`. Each hand reading agreed with the class the script
assigned.

**Result (`diagnosis.md`, generated).** The two removal kinds give identical matches, because the
removed set and the trunks are the same. All matches are on MemoryAgentBench; LongMemEval-S's
narrated count is 0 wherever its leak is 0.

| option | narrated (E127) | same triple | same subject+object, other predicate | coincidental only | subject+object on one line | triple asserted |
|---|---:|---:|---:|---:|---:|---:|
| `retire` | 854 | 0 | 0 | 854 | 0 | 0 |
| `rebuild-excluding-removed` (and `retire-then-...`) | 1,024 | 0 | 4 | 1,020 | 4 | 0 |

Per match, for `rebuild-excluding-removed`, 292,202 matches split into 250,796 other-subject,
40,571 substring, 831 entity-name and 4 same-subject-obj. Typical case: the removed claim
`clare boothe luce | citizen | united states of america` matches the line
`basketball created-country: united states of america [until ...], then soviet union [current]`.

The 4 same-subject-obj claims, read by hand, are all different facts about the same pair, held as
closed history:

- `joseph story | employer | harvard university` (removed) against the trunk's
  `educated-at: harvard university [until ...], then yale university [current]`
- `mittal steel company | founded-by | lakshmi mittal` against `director: lakshmi mittal [until ...]`
- `väinö tanner | birth-city | helsinki` and `väinö tanner | death-city | helsinki` against
  `work-city: helsinki [until ...]`

**Split: 0 of 854 (`retire`) and 0 of 1,024 (`rebuild-excluding-removed`) narrated claims are real
narrations of the removed claim. 854 and 1,020 are coincidental string matches. The remaining 4 put
the same subject and object on one line under another predicate, and that line states another
fact.** This is a diagnosis of existing data. It changes no E127 verdict.

What it implies for a metric:

- E127's string check measures how common an object string is, not whether the trunk narrates the
  removed claim.
- The suggested "subject and object in one sentence" check would still count the 4 different facts
  above.
- The triple check counts none of them, and it is the only form in which the narrator states a
  fact.

## Step 2: protocol (frozen before any data below)

### Harness

`memory-bench/.../TrunkForgetSafetySweep.java` (new; Gradle task `trunkForgetSafetySweep`,
`-PtrunkRemoval=delete|forget`). Everything not listed under "differs" is E127's part B, unchanged:
datasets and hashes, `StaleTierSweep`'s loaders, the feature-hashing embedder, admission defaults,
store policy `off`, trunks built with the server's defaults (`fixed`, maxHops 3, maxClaims 40) and
stored as `TrunkService.rebuild` stores them, the 10 % removal sample (`java.util.Random(20261108)`
shuffle-and-take over current claim ids in write order), and the removal itself (`invalidate` with
`RETRACTED` for `delete`, `retireSelected` with `FORGOTTEN` for `forget`).

Differs from E127:

- **Events are applied as the product would apply them.** A `DELETE` is one event per removed
  claim: removed one at a time, each followed by the arm's action. A forget is one event per
  segment: every claim is removed, then the arm acts once.
- **Every arm is measured at two checkpoints.** R is right after the removal. L is after a later
  rebuild done as `TrunkService.rebuild` does it (every current trunk retired, the segment
  compacted, the result written). As in E127, L is scored from the list `ClaimTrunk.compact`
  returns, without writing it. Compaction reads claims only, so the trunks present do not change
  it.

### Arms

| arm | at the removal | later rebuild compacts |
|---|---|---|
| (a) `a-as-today` | nothing | every claim (today) |
| (b) `b-retire` | retire every current trunk citing a removed claim (`ClaimTrunk.retireCiting`) | every claim (today) |
| (c) `c-retire-then-forget-aware-rebuild` | (b)'s retirement | claims not closed by a removal (`!ClaimTrunk.removed`: not `RETRACTED`, `FORGOTTEN` or `ERASED`) |
| (d) `d-rederive-forget-aware` | (b)'s retirement, then each retired trunk is written again at once, under the same anchor, from its cited claims minus removed ones, through `ClaimTrunk.narrateClaims` (nothing written if none remain) | as (c) |

Superseded and contradicted claims stay in (c) and (d) as history; only claims closed by a removal
are left out. That is the "superseded vs deleted or forgotten" distinction the record tests.
**Prototype status of (d).** It runs in the harness only, from public methods
(`ClaimTrunk.retireCiting`, `ClaimTrunk.removed` and `ClaimTrunk.narrateClaims`). No production
code is added or changed. A re-derived trunk carries the narrative, `derivedFrom` and anchor, but
not the entity, predicate, churn or trust metadata `TrunkService` adds. Those fields do not enter
any metric here. The diagnosis found no duplicate records carrying a removed claim's triple, so (d)
does not suppress duplicates.

Reference, cost only (not an arm and not eligible): **a full forget-aware rebuild on every removal
event**. It writes the whole segment each time, so trunks written =
sum over segments of (events in the segment x trunks in the segment's forget-aware rebuild). This
differs from E127's `rebuild` cost line, which divided one rebuild by all events.

### Metrics, per dataset x removal kind x arm x checkpoint

- **leak** (E127's, unchanged): removed claims cited by a current trunk's `derivedFrom`.
- **narratedStrict** (new, decides): a removed claim counts when a current trunk's text has a
  property line whose subject is the claim's subject, whose predicate is the claim's predicate,
  and which carries the claim's object as a whole value. The line's subject is the one the line
  names, or the anchor when it names none. A value is read with its `[current]` or `[until ...]`
  tag stripped, and subjects are compared in `ClaimTrunk`'s key form. The match is not counted
  when that trunk also cites a current, not-removed claim with the same triple, because the fact
  then legitimately remains. Chosen over the suggested subject+object check because step 1 shows
  the latter counts different facts (4 of 4 such hits).
- **narratedOneLine** (reported, does not decide): the same check without the predicate, i.e. the
  suggested definition. The match is not counted when the trunk cites a current claim with the same
  subject and object.
- **narratedE127** (reported, does not decide): E127's string check, unchanged.
- **survivalLost**: claims that are current and not removed, were cited by a current trunk before
  the removal, and are cited by no current trunk at the checkpoint. This is E127's `coverageLost`,
  measured at both checkpoints.
- **removalTraces** (reported, does not decide): closed, not-removed claims cited by a current
  trunk whose `supersededBy` names a removed claim. Their `[until t]` shows that something since
  removed replaced them. They do not narrate the removed object.
- **Cost of the removal**: trunks written, trunks retired, and claim records read to re-derive, in
  total and per event (`DELETE`: one per removed claim; forget: one per segment). Also reported:
  re-derived trunks the store did not admit, and trunks written by the later rebuild. Wall time is
  indicative only and decides nothing.

### Decision rule (fixed before any data)

1. **Safety gate.** An arm passes only if leak = 0 and narratedStrict = 0 at both R and L, on both
   datasets, for both removal kinds. That is 8 checks of each metric.
2. **Cost ceiling.** On each dataset and removal kind, a passing arm's trunks written per removal
   event must not exceed the reference's (a full forget-aware rebuild per event).
3. **Choice.** Among the arms that pass 1 and 2, choose the one with the lowest survivalLost at R,
   summed over datasets and removal kinds. Ties go to fewer trunks written per event, then fewer
   trunks retired. Survival comes first because a trunk exists to be retrieved. A current claim
   left without a trunk is a retrieval regression from the removal of something else, and it lasts
   until a rebuild nobody schedules. Cost is bounded by rule 2.
4. The chosen arm is recommended as production behaviour. Adopting it is a separate change with its
   own tests. This record changes no production code.

**Kill criterion.** If no arm passes rules 1 and 2, trunks stay out of scope for forget-safety. The
measured leak and narration are the result, and the metric is not changed after seeing data.

**Predictions** (stated so they can be wrong): (a) fails at R and L; (b) passes at R and fails at
L; (c) and (d) pass; (d) wins on survival, because (b) and (c) carry E127's 3,356 lost claims on
MemoryAgentBench at R.

### Reproduction gate (checked before any result is read)

`summarize.py --gate`: every quantity this harness shares with E127 must equal E127's committed
`result-trunks-{delete,forget}.json`. The shared quantities are:

- removed claims, events, trunks built, and current claims;
- (a) at R against `none`'s leak and narrated;
- (b) at R against `retire`'s leak, narrated, coverage lost and trunks retired;
- (a) at L against `rebuild`'s leak and narrated;
- (b) at L against `retire-then-rebuild`'s leak and narrated;
- (c) at L against `retire-then-rebuild-excluding-removed`'s leak, narrated and trunks written.

If any differs, the run stops and the difference is the result.

### Datasets, and what the data cannot test

- **MemoryAgentBench Conflict_Resolution** (4 contexts, `mab-cr-claims.json`, revision
  `7ea066982b14`) carries the measurement.
- **LongMemEval-S knowledge-update** (78 questions, scripted claims, one key per question): one
  anchor per segment, so its trunks are single-claim and degenerate. Where it is flat, read that as
  no data, not as no effect.
- **LoCoMo does not fit in this record.** Trunks compact only claim-shaped records (subject,
  predicate, object), and the LoCoMo data held here has turns, observations and session summaries,
  but no claims. Using it needs a claim extractor, which means a model and a separate measurement.
  That work is not done yet. It is not impossible.
- The narrator is structural (no model), so a pass here says the compaction never puts a removed
  claim into a trunk. It does not say what a model summariser over trunks would write.
- No reader, judge or accuracy is measured; nothing here says whether trunks help answers.
- The facade and server do not call (d) or (c). That they would is a production change, not
  measured here.

### Stages

1. `diagnose.sh`: step 1 (done; gate passed; `diagnosis.md` generated by `diagnose.py`).
2. `run.sh arms`: the four arms, `delete` then `forget` (`raw/result-arms-{delete,forget}.json`).
   Refuses to run without step 1's artifacts or over existing output.
3. `run.sh results`: the gate, then `results.md` from `summarize.py`, which also applies the rule.
   `results.md` is generated and never edited by hand.

## Machine and reproduction

i7-9750H (6 cores, 12 threads, AVX2, no AVX-512), 32 GiB, macOS 26.6.2, OpenJDK 25.0.3 (Temurin).
Deterministic: no model, no network, no spend; nothing decided on time.

```
MEMORY_DATASETS=<dir holding cache/> benchmark-results/2026-11-08-trunk-forget-safety/diagnose.sh
python3 benchmark-results/2026-11-08-trunk-forget-safety/diagnose.py > diagnosis.md
MEMORY_DATASETS=<dir holding cache/> benchmark-results/2026-11-08-trunk-forget-safety/run.sh arms
benchmark-results/2026-11-08-trunk-forget-safety/run.sh results
```

## Result (added after the run)

Every number below is in `results.md`, which `summarize.py` generates from `raw/`, or in
`diagnosis.md`, which `diagnose.py` generates from `raw/diagnosis/`. Provenance:

- The arms ran on `68a19f42` (`raw/arms-*.commit`), the protocol commit, which was pushed before
  the run.
- The step 1 replay ran on `9697babf` (E127's last commit) with the default-off dump switch
  uncommitted in the working tree. That switch was committed unchanged in `be844f90`.
- Both reproduction gates passed. The replay matched E127's committed counts on every key. The
  arms matched every quantity they share with E127.

**Verdict: two arms pass the frozen rule, and it chooses (d), re-derive forget-aware.** Trunks can
be made forget-safe.

| arm | leak R / L | narratedStrict R / L | survival lost R | trunks written per `DELETE` / per forget (MemoryAgentBench) |
|---|---|---|---:|---|
| (a) as today | 1,172 / 1,172 | 1,172 / 1,172 | 0 | 0 / 0 |
| (b) retire | 0 / 1,172 | 0 / 1,172 | 3,356 | 0 / 0 (retires 3.45 / 1,011.25) |
| (c) retire, forget-aware later rebuild | 0 / 0 | 0 / 0 | 3,356 | 0 / 0 (retires 3.45 / 1,011.25) |
| (d) re-derive forget-aware | 0 / 0 | 0 / 0 | 0 | 4.71 / 985.5 (retires 4.80 / 1,011.25) |
| reference: full forget-aware rebuild per event | | | | 5,326.59 / 2,519.25 |

The table shows MemoryAgentBench, which is identical for both removal kinds on everything except
cost. On LongMemEval-S, (a) leaks 72 of 72 at R and L, (b) leaks 72 at L, and (c) and (d) are 0
everywhere. Survival is 0 for every arm there, because its trunks are single-claim, so it gives no
data on survival. (d) writes 0.97 trunks per event, equal to the reference: re-deriving a
single-claim segment is rebuilding it.

- The predictions held. (a) fails at R and L. (b) passes at R and fails at L, because today's
  rebuild narrates the removed claims again. (c) and (d) pass. (d) wins on survival: 0 against
  3,356 still-current MemoryAgentBench claims left without a trunk under (b) and (c), for each
  removal kind.
- Cost. (d) re-derives a trunk again whenever a later `DELETE` hits it. That is why it retires
  more trunks per `DELETE` than (b) (5,622 against 4,045 in total) and why it reads 127,081 claim
  records over 1,172 deletes. Per `DELETE` this is about 1/1,100 of a full rebuild, and per forget
  about 0.39 of one. No re-derived trunk was refused by admission.
- The reported-only metrics, which do not decide:
  - `narratedOneLine` is 4 for (d) at R and L and for (c) at L. These are the 4 different-fact
    co-occurrences from step 1.
  - E127's `narratedE127` is 1,027 for (d) at R and 1,024 at L. Step 1 shows that string matches of
    this kind are coincidental. They were not re-classified for (d).
- **Removal traces.** This is an open question for the owner and not part of the rule. 724
  MemoryAgentBench claims and 69 LongMemEval-S claims were superseded by a claim that was later
  removed. Every arm still narrates them as `[until t]` with no successor after a forget-aware
  rebuild, and (d) does so at once. So the trunk shows that some value replaced them at t, though
  not what the value was. The store also leaves these predecessors closed rather than restored.
  Whether a removal should reopen the claim it superseded, or hide its end date, is a product
  question. No arm here tests it.

**Recommendation for production (a separate change, not made here).** On `DELETE`, forget and
erasure, retire every current trunk whose `derivedFrom` names a removed claim. Then write each
retired trunk again from its remaining claims, under the same anchor, leaving out claims closed by
`RETRACTED`, `FORGOTTEN` or `ERASED`. Make `TrunkService.rebuild` compact with the same filter
(`!ClaimTrunk.removed`), so that a later `POST /trunks` cannot bring the claims back. Superseded
and contradicted claims stay as history. Both pieces are needed: without the filter, the rebuild
undoes the removal (arm b at L).

## Protocol amendment, 2026-11-09: the production path (written before its run)

On 2026-11-09 the owner approved arm (d) as production behaviour (#267), together with a rule for
end times. The production change (PR `fix/trunk-forget-safe`) implements the design as follows:

- `ClaimTrunk.rederiveCiting`, called by `Memory.invalidate` and `Memory.forgetApply`, retires each
  current trunk that cites a removed claim and writes it again.
- `ClaimTrunk.notRemoved` is the filter both that method and `Memory.rebuildTrunks`
  (`POST /trunks`) compact under.
- A claim whose replacement was removed stays closed, and the narration shows no `[until t]` for
  it. It reads `[not current]` instead.
- One addition to (d) serves that rule. `rederiveCiting` also retires and re-writes a current trunk
  that does not cite the removed claim but cites a claim the removed claim closed. Such a trunk
  dated that claim by the removed one. It exists when a trunk's claim limit took the earlier value
  and not its replacement. The method counts these retirements separately (`retiredForEndTime`).

This amendment re-runs the sweep with a fifth arm that calls the production code, and it adds one
counted metric for the end-time rule. Nothing above this section changes. E128's verdict stands on
its own run and raw files.

### What changes in the harness

- **New arm `e-production`.** It runs on a store of its own, built as (d)'s, with events as for
  (d): one per `DELETE`, one per forget.
  - At the removal it calls `ClaimTrunk.rederiveCiting(store, scope, ids, removeAt, writer,
    admit)`, the method the facade calls. `admit` is `MemoryStore.admit` with
    `AdmissionSettings.defaults().withoutSemanticDedup()`, the settings the facade uses. The facade
    reaches the same `MemoryStore.admit` through `SecuredMemoryStore.admit`, which first runs the
    caller's access check and the PII policy. The sweep has no principal and no PII policy, so
    those two steps are not exercised.
  - The later rebuild compacts under `ClaimTrunk::notRemoved`, the filter `Memory.rebuildTrunks`
    uses. The facade also applies an agent-privacy predicate. It admits every claim here, because no
    claim has an agent.
- **Narration.** Every arm now narrates through the production narrator, which applies the end-time
  rule. The text of arms (a) to (d) therefore changes wherever a closed claim's replacement was
  removed: `[until t]` becomes `[not current]`.
  - Arm (d)'s narration call now passes the store, because the method's signature changed.
  - The decision metrics (leak, `narratedStrict`, survival, cost) do not read the tags.
  - The line parser strips `[not current]` just as it strips `[current]` and `[until ...]`.
- **New metric `removalTracesDated`.** It counts the removal traces (defined in step 2) that a
  current trunk still dates. A trace counts when a property line with the claim's subject and
  predicate carries the claim's object tagged `[until ...]`.
- **Output.** The run writes `raw/result-production-{delete,forget}.json` through
  `run.sh production`, which refuses to run without the step 2 arm files. It never touches
  `raw/result-arms-*`. `summarize_production.py` generates `results-production.md`.
  `summarize.py` gains an optional file label and nothing else, so `results.md` regenerates
  unchanged.

### Decision rule for the amendment (fixed before the run)

1. **Reproduction gate.** `summarize.py`'s gate against E127 is run unchanged on the new files.
   Most shared quantities do not read narration text. Three do: `narratedE127` at L for (a), (b)
   and (c). These string checks could move if a removed claim's object occurs in `[not current]`
   but not in the `[until ...]` it replaced. If any gate quantity differs, the difference is
   reported with the claims behind it, and the gate counts as failed in the report. The run does
   not change the production code.
2. **Production reproduces arm (d).** For each dataset and removal kind, (e)'s values must equal
   committed (d)'s values in `raw/result-arms-{delete,forget}.json` on these quantities:
   - leak at R and L;
   - `narratedStrict` at R and L;
   - `survivalLost` at R and L;
   - `trunksWrittenAtRemoval`, `trunksRetiredAtRemoval`, `claimRecordsReadAtRemoval`,
     `rederivationsNotAdmitted` and `laterRebuildTrunksWritten`.

   On MemoryAgentBench that is leak 0 / 0, strict 0 / 0, survival lost 0, and 5,519 trunks written
   over 1,172 deletes (4.71 per `DELETE`). For a forget it is 985.5 written per event.

   The cost quantities must be equal only where (e)'s `trunksRetiredForEndTimeAtRemoval` is 0.
   Where it is not, the safety quantities (leak, strict, survival) must still be equal. The excess
   in the cost quantities is then reported next to that count, and it must stay under the step 2
   cost ceiling: no more trunks written per event than a full forget-aware rebuild per event. Any
   other difference is reported with its size and is not hidden. It does not change the production
   code in that PR without a new decision.
3. **End-time rule.** (e)'s `removalTracesDated` is 0 at R and at L, on both datasets and both
   removal kinds.

**Predictions** (stated so they can be wrong):

- Rule 1 holds.
- Rule 2's safety quantities equal (d)'s. The cost quantities equal (d)'s wherever no end-time
  retirement happens.
- Rule 3 holds.
- (d)'s `removalTracesDated` at R is above 0 wherever a trunk dated a trace without citing the
  removed claim. That is exactly what the end-time addition exists for. At L it is 0.
- (a) and (b) at R date their traces wherever a trunk built before the removal still stands.

### Amendment result (added after the run)

Every number below is in `results-production.md`, which `summarize_production.py` generates from
`raw/result-production-*.json` and the committed `raw/result-arms-*.json`.

Provenance: the run used `e0e0397b` (`raw/production-*.commit`). That commit holds the production
change, the harness and this amendment, and it was pushed as `bench/trunk-forget-safety-amendment`
before the run. The production PR carries the same content rebased onto main. Machine and JVM are
as in step 2. The run is deterministic: no model, no network, no spend.

**All three rules pass.**

1. **Reproduction gate.** Every quantity shared with E127 equals E127's committed value on the new
   files. That includes the three `narratedE127` values at L, which read narration text.
2. **Production reproduces (d).**
   - On both datasets and both removal kinds, production equals committed (d) on leak, strict and
     survival at R and at L: all 0.
   - On LongMemEval-S every cost quantity is equal too.
   - On MemoryAgentBench the end-time addition retired 10 more trunks over the 1,172 deletes and 2
     more over the 4 forgets. Trunks written: 5,529 against 5,519 (4.72 against 4.71 per
     `DELETE`), and 3,944 against 3,942 (986.0 against 985.5 per forget). Claim records read:
     127,471 against 127,081 and 83,356 against 83,276. The later rebuild wrote 10,077 trunks in
     both, and no trunk was refused.
   - Both costs stay far under the ceiling of a full rebuild per event (5,326.59 and 2,519.25).
   - (d) re-run with the production narrator gives committed (d)'s numbers exactly.
3. **End-time rule.** Production's `removalTracesDated` is 0 at R and at L everywhere.
   - Re-run (d) leaves 3 (delete) and 2 (forget) MemoryAgentBench traces dated at R. These are
     trunks that cite the earlier value but not its removed replacement, the case the addition
     exists for.
   - (a) at R dates every trace (724 MemoryAgentBench, 69 LongMemEval-S), because its trunks were
     built while the replacement stood.
   - After a rebuild no arm dates any trace.

Prediction check:
- Rules 1 to 3 held, as predicted.
- (d)'s dated count at R was above 0 only on MemoryAgentBench.
- One case was not predicted: (b) and (c) at R also date 2 MemoryAgentBench traces. Those are
  trunks that cite the earlier value and not the removed replacement, which (b) and (c) leave in
  place.
