# Trunk rebuild contention: material write-latency signal in attempt 4

The original GitHub attempt exhausted its 13,320-second execution budget after the complete
1,020-command baseline and 137 commands in the first contended fork. It did not complete the
required three pairs. There is no qualifying p99 comparison or null-effect verdict.

Every downloaded artifact from run `52749657833` is retained losslessly in
`attempt-1-github/`; `publication.json` records original and compressed hashes. These partial
observations inform capacity planning only. They are never combined with another attempt.
`python3 verify_archive.py` checks the complete file set against those hashes, the original
manifest, the timeout receipt and the retained command counts. CI runs this archive check.

The original [protocol](PROTOCOL.md) and [PUT-contract correction](AMENDMENT-put-contract.md)
remain. The [capacity amendment](AMENDMENT-vps-capacity.md) defines a bounded same-host pilot
before any new full workload. The new source uses Vectors 0.1.52 and requires fresh qualification;
the original source and runtime remain recorded with the failed attempt.

## Attempt 2: ccx33 capacity pilot (refused full qualification)

The [host amendment](AMENDMENT-ccx33-host.md), committed in `26f84fb7e` before the box existed,
replaced the ccx43 with one dedicated Hetzner ccx33 (8 vCPU, 32 GB, fsn1), the largest dedicated
server the account allows. Nothing else changed. The box cloned the public repository at that
commit, ran `run.py --capacity vps-pilot`, then `run.py --capacity vps-qualify` against that pilot,
and was deleted about 33 minutes after creation. `attempt-2-ccx33/` keeps every file the box
produced, gzip-compressed, with original and compressed hashes in `publication.json`. The host
spec (`lscpu`, kernel, JDK package, `java -version`, meminfo, clean-checkout status) is in
`attempt-2-ccx33/host/`.

`python3 regenerate_capacity.py` verifies the archive and the pilot receipt, re-derives the
projection from the pilot's arm durations, and repeats the runner's budget rule. Its output is
committed as [`attempt-2-capacity.txt`](attempt-2-capacity.txt). The pilot projected
342,348 seconds for the unchanged six forks. The qualification budget at the moment of refusal was
79,200 seconds, so the admissible projection was at most 75,600 seconds. The runner refused with
`pilot projection exceeds capacity including one-hour evidence reserve`, and no qualification fork
ran. Almost all of the projection comes from the contended arm, which took 1,468.2 seconds for 20
warm-up writes against 21.8 seconds in the baseline. These are capacity observations from warm-up
commands. They are not a latency result.

Under the frozen protocol, #656's latency measurement is still not done. The full trace on this
host would need about four days of box time. Running it needs an owner decision: either a
lifetime amendment past 24 hours, which the runner's 24-hour window would also have to allow, or a
different protocol frozen before data. Neither was made here. No hosted model inference is part of
this study.

The pilot always seeds all 2,764 native claims but executes only the first twenty original warmup
commands in each arm. Its output is a capacity estimate, never a performance result. The full run
refuses a different-source/different-host pilot or a projection beyond available time. If admitted,
it starts a new seed and executes the unchanged six forks and all 1,020 commands per fork.

The independent reporter rejects pilot/incomplete receipts, checks native inputs and final state,
compares all actual overlap intervals and re-derives the complete result. To check the instrument:

```sh
python3 -m unittest discover -s memory-bench/harness -p 'test_trunk*.py'
```

A successful result would address #656's remaining latency measurement. Until that result exists,
#656 stays open. These are synthetic functional controls and published-data workload instruments;
they do not establish production traffic behavior, an SLA or answer quality.

## Attempt 3: short plan (frozen before its data)

After the attempt-2 refusal, the owner chose a shorter trace sized for about 20 hours on one
ccx33. [PROTOCOL-short.md](PROTOCOL-short.md) keeps the decision rule, the metric, the three
pairs and every gate. It shortens the trace to 10 warm-ups and 200 measured writes (100 per
method) and scales the overlap floor to the same 20%. `run.py --plan short` runs it. The plan's
reduced power is quantified there, from `power_short.py` (output in
[`power-short.txt`](power-short.txt)): a null from this plan does not rule out effects below
about 5–10×.

### Attempt 3 result: qualification admitted, failed in its first contended fork

A second ccx33 (fsn1, AMD EPYC-Milan, 8 vCPU, 32 GB, OpenJDK 25.0.5.1) cloned the public
repository at the freeze commit `8c9d5ecb3`, ran the short-plan pilot and then the
qualification against it. `attempt-3-ccx33-short/` keeps every file the box produced,
gzip-compressed, with original and compressed hashes in `publication.json`; `host/spec.txt` holds
`lscpu`, `uname`, os-release, meminfo and `java -version`. `python3 regenerate_short.py` verifies
the archive and both run manifests and re-derives every line of
[`attempt-3-short.txt`](attempt-3-short.txt).

- The pilot projected 70,602 s against a 75,600 s admissible ceiling, and the runner admitted the
  qualification.
- Fork 1 (baseline) completed all 210 commands with HTTP 200, and the runner's state and content
  checks passed.
- Fork 2 (contended) completed all 210 commands and 211 rebuilds with HTTP 200. The runner then
  requested the record inventory that state verification reads (`run.py:170`,
  `trunk_latency.py:70-73`). The server answered with an error: its log shows
  `java.lang.OutOfMemoryError: Java heap space` in `RecordController.records`
  (`RecordController.java:141`) under the protocol's `-Xmx8g`. The runner raised
  `ValueError: record inventory failed` and exited 1 at 2026-12-31T05:24:31Z. Forks 3 to 6 never
  ran.

The inventory lists every stored version, and each `POST /trunks` writes a new version of every
trunk without removing the superseded ones. The 211 rebuilds returned 534,559 distinct trunk ids.
For scale, the pilot's 20-rebuild contended fork had already listed 54,198 trunk versions, 2,571 of
them current. This is a property of the server and of the instrument's design. It is not a
reporting defect: `report.py` was never reached on the box, and run locally on the unchanged
archive it refuses at `report.py:33` (`incomplete source/runtime receipt`, because the receipt
status is `failed`). The protocol requires every command's observed state transition
(PROTOCOL.md, "Every command must have its expected HTTP outcome and observed state transition")
and forbids retrying outcomes or reducing data. No reporting code was changed after collection.

Verdict against the frozen decision rule: **not evaluated.** One of six forks was verified, so
there are no three pairs and no paired p99 ratio. This is neither a material signal nor a null,
and the "no material signal detected at this trace length" wording does not apply. No latency
figure from either fork is published. Under the frozen protocols, #656's latency measurement is
still not done. Another attempt needs a protocol change frozen before data, such as an inventory
that does not hold every trunk version in one response, or a different heap. Only the owner can
make that decision, and none was made here.

## Attempt 4: short plan with a paged state check (frozen before its data)

After attempt 3, the owner had the server fixed first: #840 (PR #845) keeps unchanged trunks on
rebuild and pages `GET /records`. [AMENDMENT-paged-inventory.md](AMENDMENT-paged-inventory.md)
makes the state check read the inventory in pages and records that the server under test now
includes #840. Everything else in PROTOCOL-short.md is unchanged. `run.py --plan short` records the
amendment's hash in the receipt, and `report.py` requires it.

### Attempt 4 result: material contention signal

One dedicated ccx33 (fsn1, AMD EPYC, 8 vCPU, 32 GB, OpenJDK 25.0.5.1) cloned the public repository
at the freeze commit `8fce49c04` and ran the short-plan pilot, then the qualification. The box
existed for about 53 minutes and was deleted in the same run that pulled its artifacts.
`attempt-4-ccx33-paged/` keeps every file it produced, gzip-compressed, with original and
compressed hashes in `publication.json`, and `host/spec.txt` holds the host spec.
`python3 regenerate_attempt4.py` verifies the archive and runs the frozen `report.py` on the
qualification. report.py re-checks every receipt, gate, state and content check, and regenerates
each fork summary and `result.json` byte for byte. Its output is
[`attempt-4-result.txt`](attempt-4-result.txt), with the dataset fetched by `fetch_data.py`.

- The pilot projected 2,881 s, so the runner admitted the qualification. Its contended warm-up arm
  took 35.5 s; attempt 3's took 1,465.5 s before #840.
- All six forks completed with the paged state check passing. Every measured write in each
  contended fork overlapped a rebuild (100 of 100 per method, against the floor of 20). Each
  contended fork ran 210 rebuilds.
- Paired nearest-rank p99 ratios (contended ÷ baseline, pairs 1-2, 4-3, 5-6):
  - PUT: 1.943, 1.887, 1.899 (median 1.899).
  - DELETE: 7.808, 6.506, 5.523 (median 6.506).

  Contended p99 is above baseline in all three pairs for both methods.

**Verdict against the frozen decision rule: material contention signal**, for both PUT and DELETE.
Per [PROTOCOL-short.md](PROTOCOL-short.md), a material signal from this shorter trace is evidence
of a large effect. It is not a confidence statement about a population. The protocol's next step
applies: retain this baseline result before proposing either optimistic pre-embedding with
validation and retry, or queued re-derivation. Either implementation then needs its own
correctness controls and a paired rerun.

What this does and does not show:
- It measures the synchronous design as it is after #840, on a synthetic trace built from
  published MQuAKE claims, on one host type.
- The baseline is itself heavy-tailed. Its PUT p99 is tens of seconds, set by the few writes whose
  claims sit in large trunks.
- It makes no production-traffic, SLA or answer-quality claim, and it is not combined with any
  earlier attempt.

## Attempt 5: paired rerun with the optimistic trunk embedding build (frozen before its data)

After attempt 4's material signal, the owner chose optimistic pre-embedding with validation and
retry (#656). [AMENDMENT-optimistic-rerun.md](AMENDMENT-optimistic-rerun.md) reruns the unchanged
short plan, with the paged state check, on that build, with a fresh baseline arm on the same box.
It fixes two rules before data. The first is the within-run rule, unchanged. The second is an
improvement rule against attempt 4's median paired ratios, using the same 1.20 threshold. The
amendment also lists its correctness controls.

### Attempt 5 result: contention reduced, at the cost of much slower rebuilds

One ccx33 (server 184131985, fsn1) cloned the public repository at the freeze commit
`6c69d8be2`, which carries the optimistic build and the amendment. It ran the pilot (projected
2,399 s, admitted) and the qualification. It existed about 42 minutes and was deleted in the same
run that pulled its artifacts. `attempt-5-ccx33-optimistic/` keeps every file it produced, with
hashes. `python3 regenerate_attempt5.py` runs the frozen `report.py` on it and on attempt 4,
checks the build identity, and applies both rules. Its output is
[`attempt-5-result.txt`](attempt-5-result.txt).

- Controls: the functional control and every fork's state and content checks passed, and every
  fork's `/config` reports `trunkEmbeddingMaxAttempts` = `3`.
- **Rule 1 (within run): material contention signal** for both methods. Paired p99 ratios:
  - PUT: 1.267, 1.264, 1.155 (median 1.264).
  - DELETE: 1.170, 1.354, 1.266 (median 1.266).
- **Rule 2 (against attempt 4): materially reduces contention** for both methods.
  - PUT: R5 1.264 against R4 1.899, reduction bound 1.583.
  - DELETE: R5 1.266 against R4 6.506, reduction bound 5.422.

  This is a cross-run comparison on two ccx33 instances, not a paired estimate.

What the table also shows, and the rules do not weigh (wording corrected after review of #856):
- **Rule 2 mixes two effects.** The contended arm's rebuild client is closed-loop: it calls
  `POST /trunks` again as soon as the previous call returns. Rebuilds became much slower, so the
  contended forks ran far fewer of them: 9 to 11 per fork at a p50 of 15.2 to 23.6 s, against
  attempt 4's 210 at 0.73 to 0.76 s. The lower write p99 ratios therefore combine fewer rebuilds
  with shorter lock holds, and this run cannot separate the two.
- **p99 here rests on very few writes.** Nearest-rank p99 over 100 writes per method is the 99th
  of 100, so each fork's p99 is set by its one or two slowest writes.
- Every measured write overlapped a rebuild interval (100 of 100 per method). A rebuild's interval
  now includes time it spends outside the lock, so overlap no longer implies waiting for it.
- The owner did not accept the rebuild slowdown (2027-01-01). The cause is in the diagnostic
  below, and attempt 5 is not the design's qualifying run.

### Diagnostic, 2027-01-01: why optimistic rebuilds were slow (not a measurement of record)

A ccx33 (server 184216742, about 12 minutes, deleted in the pull) ran commit `13adec599`. That
commit adds per-rebuild phase logging. It also ran `memory-bench/harness/trunk_rebuild_diagnostic.py`:
the native seed, then the first 60 trace commands with the same closed-loop rebuild client.
`diagnostic-2027-01-01-rebuild-phases/` keeps the server log and the harness's JSON, and
`python3 regenerate_diagnostic.py` re-derives
[`diagnostic-2027-01-01-rebuild-phases.txt`](diagnostic-2027-01-01-rebuild-phases.txt). No rule
reads it. What it shows:
- **Validation by re-planning costs what a whole old rebuild did.** Every lock hold of an
  optimistic attempt was 0.73 to 1.38 s, the time to plan the segment again, and almost every
  attempt found its plan stale.
- **Each rebuild embeds hundreds of trunk texts, not a few.** One claim is cited by many trunks,
  so the writes during one rebuild change many trunks. Rebuilds embedded 206, 247, 485 and 94
  texts while preparing, with preparation phases of up to 35.8 s. A longer rebuild sees more
  writes, and a closed-loop client starts the next rebuild at once.
- **The under-lock fallback is the worst case.** It embeds the missing texts under the lock, and
  held it for 8.3 s and 40.5 s. The 37 to 42 s write maxima come from those holds.
- **The suggested fix is already how the fallback works.** Prepared embeddings are already reused
  by text across attempts, and only missing texts are embedded. Embedding only the delta under
  the lock is the fallback, and it is what held the lock for 8 to 40 s. It does not restore the
  rebuild's cost.

## Attempt 6: rerun on the option-B build (frozen before its data)

After the diagnostic, the owner chose option B with a deferral bound (#656, 2027-01-01):
- A rebuild plans and embeds outside the segment's trunk lock once.
- Under the lock it reads only the change log of what the writes' re-derivations changed
  meanwhile.
- It commits every untouched anchor and leaves touched anchors to those re-derivations.
- An anchor deferred 3 rebuilds in a row is taken under the lock by the next one.

[AMENDMENT-deferral-rerun.md](AMENDMENT-deferral-rerun.md) reruns the unchanged short plan on that
build. It keeps both write rules and adds a rebuild-latency rule against attempt 4's retained
contended-rebuild distribution. Contended-fork median rebuild p50 must be <= 896.9 ms and median
p99 <= 45,718.7 ms (attempt 4's medians × 1.20). A deferral-lag report, descriptive only, comes
from the per-rebuild log lines.

### Attempt 6 result: write contention reduced, rebuild-latency rule not met

One ccx33 (server 184248145, fsn1) cloned the public repository at the freeze commit `01cf944f3`
and ran the pilot (projected 2,756 s, admitted) and the qualification. It existed about 41
minutes and was deleted in the same run that pulled its artifacts. `attempt-6-ccx33-deferral/`
keeps every file it produced, with hashes. `python3 regenerate_attempt6.py` runs the frozen
`report.py` on it and on attempt 4, checks the build identity, and applies the amendment's rules.
Its output is [`attempt-6-result.txt`](attempt-6-result.txt).

- **Controls** passed. Every fork's `/config` reports `trunkRebuildMaxDeferrals` = `3`.
- **Rule 1 (within run): material contention signal**, from DELETE alone.
  - PUT: paired p99 ratios 1.162, 1.149, 1.154 (median 1.154), not material.
  - DELETE: paired p99 ratios 1.344, 1.172, 1.231 (median 1.231), material.
- **Rule 2 (against attempt 4): materially reduces contention** for both methods. PUT R6 is 1.154
  against R4 1.899; DELETE R6 is 1.231 against R4 6.506. This is a cross-run comparison.
- **Rebuild-latency rule: not met. The rebuilds are worse than attempt 4's.**
  - The median contended rebuild p50 is 4,498.9 ms against a bound of 896.9 ms.
  - The median rebuild p99 is 45,732.7 ms against a bound of 45,718.7 ms.
  - The contended forks ran 20, 16 and 56 rebuilds, against attempt 4's 210 each.
- **Deferral-lag report, descriptive:** the three contended forks deferred 3,015, 3,368 and 3,317
  anchors in total, with up to 507 in one rebuild. No anchor reached the bound of 3 consecutive
  deferrals, so none was forced.

What this shows:
- Writes contend much less with rebuilds. Under the lock, the rebuild reads only the change log,
  and the lock holds are short.
- Each rebuild now absorbs far more writes. Writes run freely instead of queueing behind the
  rebuild's lock, and each write's re-derivation can rewrite hundreds of trunks, because one claim
  is cited by many trunks. The rebuild embeds the changed candidates, most of which a write then
  touches, so they are deferred.
- The closed-loop client makes this visible as rebuild latency: fewer, longer rebuilds.
- The frozen rule says the rebuild is slower than attempt 4's, and that is the result as measured.
  The median contended rebuild p50 is 4,498.9 ms against a bound of 896.9 ms, and the p99 is
  45,732.7 ms against 45,718.7 ms. The rule is not re-read after the fact.
- **Owner decision, 2027-01-01, after this result:** option B is accepted, with rebuild latency
  treated as background work. The rebuild-latency rule still failed. Accepting the build is a
  product decision made knowing that, not a change of rule. Cutting rebuild latency under write
  load is a follow-up with its own frozen rerun.
