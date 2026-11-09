# W0 — re-baseline of the conflict-resolution headline cell on the current libraries

**Question.** Does the headline cell (`CANTOR, deployable prompt`: 63.79 ± 0.69 SubEM, n=3, E92)
reproduce on a build carrying vectors 0.1.32 / models 0.5.9 / modeljars 0.1.73, whose x86 numerics
differ from the September pins?

**Pass condition, written before the run.** Mean SubEM over three replicates within ±2.9 of 63.79
(the campaign's resolution at n=3, E104), or a difference explained by a named change. Anything
else is a finding to investigate before any number from this build is published.

**Protocol (identical to E91/E92; one property set differs from nothing).**
- Harness: `memory-bench/harness/run_memory_bench.py --competency Conflict_Resolution --prompt
  production-example --retrieve-num 40 --chunk-size 1000 --chunk-overlap 100 --max-answer-tokens 10
  --max-questions 100 --store-workers 4 --graph-walk --require facts=true --require graphHops=3
  --require supersede=true`, 8 FactConsolidation samples × 100 questions, reader gpt-4o-mini,
  SubEM + token F1, run on the box against `http://localhost:8080`.
- Server: `memory-server` boot jar from branch `chore/deps-2026-10-31` (main `655462a` plus the
  uncommitted `gradle.properties` bump; jar sha256 recorded below), started with `MEMORY_FACTS=true
  MEMORY_GRAPH_HOPS=3 MEMORY_EMBEDDER=gemma MEMORY_EMBEDDER_WORKERS=5 -Dvectors.gguf.threads=3`,
  supersede at its default `true`, index `VectorCollectionIndex`, persistence off. Every arm
  asserts the configuration against `/api/v1/config` before storing a document.
- Three replicates on three identical boxes in parallel, one run each (`w0-r1`, `w0-r2`, `w0-r3`).

## Preflight control record

```text
Experiment:                    W0 re-baseline, three replicates of the CR headline cell
Provider / region / exact plan: Hetzner Cloud, fsn1. Planned as 3 × cpx62; the account's shared-core
                               limit refused a second shared box and the dedicated-core limit allows
                               one ccx33, so: r1 and r3 on one ccx33 (id 98: 8 dedicated cores, 32 GB,
                               EUR 0.2612/h) run back to back with a fresh server process each, r2 on
                               one cpx62 (16 shared vCPU, 32 GB, EUR 0.2452/h). Image ubuntu-24.04 x86
                               (161547269), ssh key vectors-bench-v2 (114663461), firewall TCP/22 from
                               the operator /32 only. Embedder workers 2 on the ccx33, 5 on the cpx62
                               (workers × 3 gguf threads under the core count). Embeddings are
                               bit-deterministic across machines (E7), so the box type is a timing
                               variable, not a scoring one; recorded beside each run regardless.
Expected hourly and minimum charge: EUR 0.26 + 0.25 gross per hour (live API 2026-10-31); hourly billing
Maximum authorized spend:      EUR 4.00 Hetzner; OpenAI gpt-4o-mini (reader + fact extraction),
                               expected under USD 5 for three arms (campaign experience)
UTC creation deadline:         2026-10-31T19:30Z
UTC deletion deadline:         2026-11-01T02:00Z (label delete-by on every box)
Correctness gate:              each arm's `[config] verified:` line present; 0 failed questions per
                               arm; 800 questions scored per arm; preflight.py passes before the run
Performance gate:              none (timing is not the question)
Local evidence destination:    this directory (raw/<box>/ logs + result JSON; this README)
Secrets on the box:            OPENAI_API_KEY only, at /root/.openai_key mode 0600, dies with the
                               box (scoped exception, owner-authorised 2026-09-03). No HF token.
```

## Log

- 2026-10-31T17:56:43Z boxes: memory-w0-r1 id 173812486 ccx33 (2.31.107.212); memory-w0-r2 created as cpx62 after the shared-core limit freed (see list); firewall memory-w0-ssh id 11937971. Three cpx62 creates at 17:54Z were refused: "shared core limit exceeded"; two ccx33 creates at 17:55Z refused: "dedicated core limit exceeded".
- 2026-10-31T18:02:10Z r1 (ccx33, workers 2): server /config verified facts=true graphHops=3 narrated supersede=true index=VectorCollectionIndex embedder=gemma; preflight running, arm `w0-r1` queued behind it. r2 (cpx62, workers 5): same, arm `w0-r2`.
- 2026-10-31T19:36:09Z r2 complete on cpx62: SubEM 60.50, F1 31.69, n=800, 0 failed questions; per sample mh 60/38/51/32, sh 83/71/85/64 (6k/32k/64k/262k). Evidence in raw/r2-cpx62/. r3 started on the same cpx62 box with a fresh server process (workers 5) rather than waiting for the slower ccx33.

### Interim: r2 against the campaign's three headline runs, per sample (SubEM, n=100 each)

| sample | campaign mean (E92 runs) | r2 (new libraries, 2026-10-31) | delta |
|---|---|---|---|
| mh_6k | 65.7 | 60.0 | −5.7 |
| mh_32k | 42.7 | 38.0 | −4.7 |
| mh_64k | 53.7 | 51.0 | −2.7 |
| mh_262k | 34.0 | 32.0 | −2.0 |
| sh_6k | 85.3 | 83.0 | −2.3 |
| sh_32k | 75.3 | 71.0 | −4.3 |
| sh_64k | 83.7 | 85.0 | +1.3 |
| sh_262k | 70.0 | 64.0 | −6.0 |
| **all 800** | **63.79** | **60.50** | **−3.29** |

One replicate; the campaign's resolution at n=3 is ±2.9 (E104), so this is not yet a finding either
way. The pattern — six of eight samples lower by 2 to 6 points, none of them an outlier — is what a
small systematic shift looks like, not a broken stage. **The protocol has an unfrozen component the
pass condition did not name: the reader and the fact extractor are hosted `gpt-4o-mini`, seven weeks
after the campaign.** A library effect and a hosted-model drift are indistinguishable from this arm
alone. Control added before the result is interpreted: the campaign's frozen commit `2d99d81`,
rebuilt against Central (old pins), run today under the same harness on the same kind of box. If the
control lands with the new build, the shift is the hosted model; if it lands with the campaign, the
shift is ours.

### Control design (added before any interpretation)

The new arm differs from the campaign's frozen build in **two** ways, not one: the library bump
(vectors 0.1.20→0.1.32, models 0.3.31→0.5.9, modeljars 0.1.34→0.1.73) **and** the server commits
landed on `main` after the campaign (`2d99d81..655462a`, listed in the log below), several of which
touch admission. A third difference is outside the build entirely: the hosted `gpt-4o-mini` used as
reader and fact extractor, seven weeks later. Three arms attribute the shift:

| arm | code | libraries | isolates |
|---|---|---|---|
| w0-r1..r3 | main `655462a` | new | the thing being re-baselined |
| ctrl-frozen | `2d99d81`, rebuilt today against Central | old (as in the campaign) | hosted-model drift since September: if this lands near the new arm, the shift is the reader/extractor, not ours |
| ctrl-main-oldpins | main `655462a` | old | the post-campaign server commits, separated from the library bump |

Both controls run under the identical harness (`main`'s `run_memory_bench.py`; its diff from the
campaign is recorded below) and the identical deployable prompt, on the same two boxes after the
replicates finish, one run each. Controls are compared at n=1 against the three-run arms and are
read as direction, not as a resolved margin, unless replicated.

### Server commits between the frozen campaign build and main (`git log 2d99d81..655462a`, non-bench only)

- `c112df2` Remove the extractor's per-claim cardinality guess from admission
- `2bd6b1a` Report what a replacement costs before it is admitted, and narrow the search defaults
- `a236d63` Unblock the build gate: format the predicate-stability probe
- `c9befb1` Enumerate the relation branches a chain declined, without asking the model
- `41bb736` Make the detour budget a configurable, observable switch
- `51b3c9f` Judge a chain's answer by the same standard as the neighbourhood's
- `0be468b` Offer a completed chain its own neighbourhood before it answers
- `0c1268a` Let a deployment's own record wordings name the relation and its direction
- `337d4f2` Reflow one journal replay statement to satisfy the facade format check
- `e82f67a` Answer multi-hop questions from memory alone with a grounded CANTOR path
- `aa040c5` Validate temporal provenance and bind structured retrieval to resources
- `6a0307f` Preserve graph narration within bounded HTTP search pages
- `213cec5` Add authenticated durable structured memory server endpoints
- `b176721` Add structured temporal memory with explicit review resolution

Control jars built 2026-10-31 against Central only (`-PreleasedArtifactsOnly=true`):

- ctrl-frozen: `2d99d81` detached worktree, jar sha256 da7ce4fdb901a96e7e8be398117408e60759e550505d46b698f3449a99bc15c8 (modeljars 0.1.34, models 0.3.31, vectors 0.1.20)
- ctrl-main-oldpins: `655462a`, jar sha256 d96e067a16946e6e0ec921e769e6e7211c5abda2b9bd6fe38f5b0e69ec616646 (same old pins)
- new arm: `655462a` + bump, jar sha256 7b158b500276906263c3f8d632ef23d63ca47b64aa8f1abfec221d10e9e57038 (modeljars 0.1.73, models 0.5.9, vectors 0.1.32)

The campaign jar itself (sha256 1fb75b65…) is not reproducible byte-for-byte (build timestamps); the frozen commit rebuilt against the same published coordinates is the closest available control, and the difference is recorded.

Harness drift `2d99d81..655462a` in `run_memory_bench.py` (+65/−7): a reasoning-model completion path (`gpt-5`/`o1`/`o3`/`o4` only) and `--shard`. Neither executes for an unsharded gpt-4o-mini arm, so the harness is unchanged for this comparison. `preflight.py` and `fc_bench_tmpl.json` are unchanged.
- 2026-10-31T20:04:06Z r1 complete on ccx33: SubEM 62.88, F1 33.14, n=800, 0 failed; evidence in raw/r1-ccx33/. ctrl-frozen (jar da7ce4fd…, commit 2d99d81, old pins) started on the same ccx33 box with a fresh server process, workers 2.

- 2026-10-31T21:05:16Z r3 complete on cpx62: SubEM 65.00, F1 35.56, n=800, 0 failed; per sample mh 53/56/60/43, sh 79/72/81/76. Evidence in raw/r3-cpx62/. ctrl-main-oldpins (jar d96e067a…, main 655462a, old pins) started on the same cpx62 box with a fresh server process, workers 5.

### Three replicates on the new libraries (interim, controls pending)

| run | box | SubEM | F1 |
|---|---|---|---|
| w0-r1 | ccx33 | 62.88 | 33.14 |
| w0-r2 | cpx62 | 60.50 | 31.69 |
| w0-r3 | cpx62 | 65.00 | 35.56 |
| **mean ± sd (n=3)** | | **62.79 ± 2.25** | |
| campaign E92 (n=3) | cpx51 | 63.79 ± 0.69 | |
| difference | | -1.00 | |

Pass condition ("within ±2.9 of 63.79") is met at n=3. The spread between replicates (sd 2.25)
is wider than the campaign arm's own (0.69) and consistent with the pooled within-arm sd of 1.44 the
campaign measured across arms (E104), where one arm's sd moved from 0.17 to 1.74 with a third run.
Per-sample scores swing by 10 to 15 points between replicates on individual samples (mh_6k 60 / 51 / 53
against the campaign's 63 / 69 / 65; mh_32k 38 / 52 / 56 against 44 / 41 / 43) while totals land close:
that is run-to-run noise at the sample level, not a stage failing. Whether the −1.0 is the libraries,
the post-campaign commits, or the hosted model is what the two controls say; read them before
quoting a direction.
- 2026-10-31T22:05:22Z ctrl-frozen complete on ccx33: SubEM 60.75, F1 31.33, n=800, 0 failed. Evidence in raw/ctrl-frozen-ccx33/. Server 173812486 (memory-w0-r1, ccx33) deleted, GET 404; firewall kept until the cpx62 box is down.

- 2026-10-31T22:35:41Z ctrl-main-oldpins complete on cpx62: SubEM 64.62, F1 34.38, n=800, 0 failed. Evidence in raw/ctrl-main-oldpins-cpx62/.

## Result

Five arms, one harness, one deployable prompt, one reader (`gpt-4o-mini`, alias), 800 questions each,
0 failed questions anywhere. Per-sample columns are the harness's sample order 0..7
(mh_6k, mh_32k, mh_64k, mh_262k, sh_6k, sh_32k, sh_64k, sh_262k).

| arm | SubEM | F1 | s0 | s1 | s2 | s3 | s4 | s5 | s6 | s7 |
|---|---|---|---|---|---|---|---|---|---|---|
| w0-r1 (main, new pins, ccx33) | 62.88 | 33.14 | 51 | 52 | 57 | 36 | 81 | 71 | 85 | 70 |
| w0-r2 (main, new pins, cpx62) | 60.50 | 31.69 | 60 | 38 | 51 | 32 | 83 | 71 | 85 | 64 |
| w0-r3 (main, new pins, cpx62) | 65.00 | 35.56 | 53 | 56 | 60 | 43 | 79 | 72 | 81 | 76 |
| **new arm mean ± sd, n=3** | **62.79 ± 2.25** | | | | | | | | | |
| ctrl-main-oldpins (main, old pins, cpx62, n=1) | 64.62 | 34.38 | 63 | 52 | 48 | 42 | 81 | 75 | 82 | 74 |
| ctrl-frozen (2d99d81, old pins, ccx33, n=1) | 60.75 | 31.33 | 52 | 56 | 43 | 28 | 79 | 74 | 80 | 74 |
| campaign E92 (2d99d81, old pins, Sept, n=3) | 63.79 ± 0.69 | | 66 | 43 | 54 | 34 | 85 | 75 | 84 | 70 |

**Gate: passed.** The new-library arm is -1.00 from the campaign mean, inside the ±2.9 resolution
the campaign established for a 3-versus-3 comparison (E104).

**Attribution.** Same code, same day, old pins versus new pins: 64.62 (n=1) versus 62.79 (n=3),
a difference of -1.83, inside the resolution. The library bump has no effect on this cell that
the harness can resolve. The campaign's own commit with its own pins, run today, scores 60.75
against its September 63.79: -3.04 with nothing in the build changed. Two things
explain a shift of that size and the design cannot separate them: run-to-run noise (single runs of
one arm today spanned 60.5 to 65.0), and drift in the hosted reader and extractor,
which the harness addresses by the alias `gpt-4o-mini` rather than a dated snapshot. Either way the
shift is not in vectors, models or modeljars.

**What this licenses.** Numbers measured on the September pins may be compared with numbers measured
on the new pins at the resolution above. It does not license quoting any single run, and it does not
re-establish 63.79 as today's value: today's five same-protocol runs span 60.5 to
65.0 across code and pin variants, and the honest current estimate for this cell is
the new arm's 62.79 ± 2.25.

**Open issue surfaced.** The reader and fact extractor are an unpinned alias. Every future cell should
name a dated snapshot (OpenAI publishes them) so that a re-run months later measures the system and
not the vendor's model updates; the campaign's cells cannot be retro-pinned. Filed as W1's first
harness change in the plan.

**Regenerated table.** `replicates.json` names the three replicate directories; `memory-bench/vps/replicates.sh
arms/cr-headline-deployable.json 3 --from <this directory>` re-derives the rows above into `summary.md` /
`summary.json` from the result files (W0.2, 2026-11-01), and `replicates-ctrl-*.json` do the same for the two
controls (`summary-ctrl-*/`). The runner's arm file pins the reader; these runs used the alias, which the
summary reports as a warning rather than hiding.

**Boxes.** memory-w0-r1 (ccx33, id 173812486) and memory-w0-r2 (cpx62, id 173812659) deleted after
evidence copy; firewall memory-w0-ssh (11937971) deleted; inventory re-audited to zero. Total box time
about 4.6 h ccx33 + 4.7 h cpx62, under EUR 2.50; OpenAI usage under the USD 5 ceiling (not metered
here; the key's dashboard holds the exact figure).

## Regeneration (#303)

`regenerate.sh` runs the summarizer the way `replicates.sh --from` does, for the arm and both
controls, so the CI check `benchmark-results/regenerate_records.py --check` can run it. It reads the
arm from this record (`arm-cr-headline-deployable.json`), copied from `memory-bench/vps/arms/` as of
commit `b556b146`, when these summaries were written. The live arm later gained a
`factsRoute=hosted` requirement (#201) that these runs predate, and the `require` warnings would
have named it. On 2026-11-09 the summaries were regenerated for what `summarize_replicates.py` has
gained since: the cost block (W1.8, #79, every value `n/a` because these results predate it and
nothing is estimated), `split` and `dataset_revision` (`null`: the results files carry neither),
the #318 judge fields (`null`/`false`: unjudged runs), `budget_check` (`null`), and the manifest
written as a list. `arm_file` names the pinned copy. No number changed, and the evidence page is
unchanged.
