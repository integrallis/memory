# G11 (#77) — MemoryAgentBench pinned to a commit; the benchmark prompt with memories oldest-first

Status: complete. Both arms n=3. **Null: oldest-first does not clear the decision rule; rank order stays.**
Every number reported here is re-derived by `regenerate.sh` from `raw/`.

**Why.** Both the benchmark's harness and ours loaded `ai-hyz/MemoryAgentBench` at `main`, so two
runs could measure different data without either saying so. And the benchmark's third-party arm
(MemoryAgentBench PR #25) re-sorts the top-k oldest-first before labelling `Memory 1..k`, because
the benchmark's own FactConsolidation prompt tells the reader that "a newer fact has a larger serial
number" — a rule that is false of memories labelled in retrieval-rank order, which is what every
cell here read (E80, E81). The production prompt has no serial rule and is not touched by this.

**Question.** (1) Does pinning change anything? (No: the data commit under `main` on 2026-11-02 is
`00d1946` of 2025-10-07, the commits after it touch README.md only; the pin is recorded, not
measured.) (2) Under the benchmark's own prompt, does labelling the retrieved memories oldest-first
rather than in rank order change FC-SH and FC-MH, and by how much, at n=3?

**Hypothesis (believed, to be measured).** Oldest-first helps single-hop a little (the prompt's
rule becomes true, so the reader's "prefer the later fact" heuristic points at the right memory
when two conflicting facts are retrieved) and leaves multi-hop within its interval (the chains the
walk finds are already ordered by the narration). The size is unknown; E81 put the whole
benchmark-prompt effect at 24.5 points over the production prompt, so a part of that may be the
ordering rule working by accident on rank order.

**Decision rule, written before the run.**
- Both arms at n=3 on one jar and one pinned revision: `cr-bench-prompt-rank` and
  `cr-bench-prompt-oldest-first` (E80's protocol: benchmark prompt, facts + 3-hop walk + supersede,
  k=40, chunks 1000/100, 10-token cap, 8 FactConsolidation samples × 100 questions, reader
  `gpt-4o-mini-2024-07-18`).
- Oldest-first is adopted as the benchmark-prompt arm's default only if its FC average lies outside
  the rank arm's 95 % t-interval and neither FC-SH nor FC-MH falls outside its own interval the
  other way; otherwise rank order stays and the null is the result.
- The production-prompt cell (E110, `cr-headline-deployable`) is not re-run: the rule it would
  exploit is not in that prompt. If oldest-first wins here, a production-prompt A/B is a separate
  issue, stated as such.
- The dataset revision is read back from every result JSON and must equal the pin; preflight
  prints it.

**Kill criterion.** A replicate whose result JSON names a different revision, or whose `/config`
differs from the arm's `require` block, is MISSING, not averaged.

## Protocol (frozen)

| element | value | source |
|---|---|---|
| dataset | `ai-hyz/MemoryAgentBench` @ `7ea066982b140a19337e17e60d45d4076e042faf` (data commit `00d1946`, 2025-10-07) | HF Hub, read 2026-11-02 |
| competency | Conflict_Resolution, 8 FactConsolidation samples (4 single-hop, 4 multi-hop) × 100 questions | E80 |
| prompt | the benchmark's own FactConsolidation prompt (`--prompt bench`), 10-token cap | E78, E80 |
| server | facts on, 3-hop narrated walk, supersede on, gemma embedder; `require` asserts all four | `cr-headline-deployable.json` |
| arms | `--hit-order rank` vs `--hit-order oldest-first`, nothing else differs | `memory-bench/vps/arms/cr-bench-prompt-{rank,oldest-first}.json` |
| replicates | n=3 per arm on one box type, `replicates.sh` | W0.2 |
| metric | SubEM per sample; FC-SH, FC-MH, FC average as E80 reports them | harness |

## Log

- 2026-11-02 harness: `--dataset-revision` (a full sha, a branch name refused; default = the pin,
  recorded in `results.dataset`), `--hit-order rank|oldest-first` (`order_hits`, `labelled_context`
  — one helper behind all four context sites, so the switch means the same thing on every code
  path), preflight prints the revision, `check_hit_order.py` is the self-check; the server's hit
  response gains `occurredAt` (event time) so the ordering has a key.
- 2026-11-02T10:11Z **rank arm complete**, 3 of 3 ok on one cpx62 (≈ 1.7 h each, extraction-bound ingest;
  0 failures): SubEM 64.38 / 64.62 / 65.75 → **64.92 ± 0.73** [63.10, 66.74]; FC-SH samples 87.7 / 78.3 /
  85.3 / 75.0, FC-MH 58.3 / 50.7 / 49.0 / 35.0 (means over replicates); dataset revision
  `7ea066982b14` and `hit_order: rank` read back from every result. Raw evidence in
  `raw/rank-r{1,2,3}-cpx62/`; manifest `replicates-rank.json`. Oldest-first arm started 10:11Z.
- 2026-11-02T15:49Z **oldest-first arm complete**, 3 of 3 ok on the same cpx62 and jar (`206abb16c81a`, commit
  `fe7aed8`): SubEM 65.88 / 64.75 / 65.50 → **65.38 ± 0.58** [63.95, 66.81]; FC-SH samples 92.0 / 80.0 / 86.0 /
  77.0, FC-MH 55.7 / 43.3 / 54.0 / 35.0 (means over replicates); revision `7ea066982b14` and
  `hit_order: oldest-first` read back from every result. Raw evidence in `raw/oldest-first-r{1,2,3}-cpx62/`.

## Result (re-derived by `regenerate.sh`)

| arm | n | FC average (SubEM, mean ± sd, 95% t) |
|---|---|---|
| rank order | 3 | 64.92 ± 0.73 [63.10, 66.74] |
| oldest-first | 3 | 65.38 ± 0.58 [63.95, 66.81] |

**Decision: null.** The oldest-first mean lies inside the rank arm's 95 % interval, so the rule's
first condition fails and rank order stays the default; the slice condition is not reached. The
hypothesis's direction held on single-hop (every FC-SH sample's mean is higher under oldest-first,
by 0.7 to 4.3 points) and multi-hop moved both ways (−7.4 at 32k, +5.0 at 64k), but at n=3 neither
the average nor the reading of slices supports adoption. What this cannot test: the production
prompt, which has no serial-number rule (E110 not re-run, as frozen above). The pin itself is a
recorded fact, not a measurement.

## Regeneration (#303)

`regenerate.sh` reads the arm definitions from this record (`arm-cr-bench-prompt-rank.json`, `arm-cr-bench-prompt-oldest-first.json`), copied from
`memory-bench/vps/arms/` as of commit `2796a6c2`, when the runs were recorded. The live
definitions later gained a `factsRoute=hosted` requirement (#201, 2026-11-04) that these runs
predate: the server they ran on reported no route, so they could not have asserted it. Against the
live arms the summarizer reported every replicate as a `require` mismatch, which was a change in
the definition, not in the runs. The summaries were also regenerated for the fields
`summarize_replicates.py` gained since (`judge_protocol`, `judge_deviation`, `judge_configured`,
#318); `judge_protocol` is `null` because the runs predate #318. `arm_file` now names the pinned
copy. No number changed. `benchmark-results/regenerate_records.py --check` fails in CI if this
record stops regenerating to its committed bytes.
