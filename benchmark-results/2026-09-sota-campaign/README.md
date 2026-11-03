# SOTA campaign, 2026-09-11 → 2026-09-13

Raw artifacts for every arm behind `adjudication-gap/paper` and EVIDENCE.md E90–E107.
**59 completed runs**, all re-derivable from `raw/` with the two scripts here.

    python3 regenerate_table.py     # the canonical results table -> RESULTS.txt
    python3 merge_a2.py             # the A2 generality merge, shard-completeness gated

`regenerate_table.py --evidence` also renders the public evidence page, `docs/evidence.md`, from
these files and from every replicate manifest under `benchmark-results/` (#63); `--check`, run in
CI, fails when the committed page differs from that rendering or when a doc under `docs/` gains a
hand-typed measurement beyond `docs-hand-typed-baseline.json`. Since #63 the script reads result
files in sorted order, so the A2 `runs=[...]` list in `RESULTS.txt` is in replicate order; the
values are unchanged.

## Layout

`raw/<box-ip>/results/` — result JSON per run. `raw/<box-ip>/*.log` — the run logs, which carry
the `[config] verified:` assertion line for every arm and the `!!! ARM FAILED !!!` banner for
every run that died. Both are kept because a score without its assertion line is not evidence
that the arm measured what it claims.

| box | role |
|---|---|
| `5.161.100.228` | HippoRAG-v2 ×5, long-context ×6, plain chunks ×3, CANTOR benchmark-prompt ×3, A2 true 1/3 |
| `178.156.242.133` | A2 true shard 2/3 |
| `178.156.250.91` | A2 true shard 3/3 |
| `178.156.173.194` | gpt-5-mini arms, A11 journal probe, bridge arm, A2 false shard 1/2 |
| `178.156.253.11` | A2 false shard 2/2 |

Local-only arms (CANTOR deployable, ablation, LWW) are under
`memory-bench/harness/results/{decisive,lww}` and are read by `regenerate_table.py` too.

## Protocol

One frozen build for the Conflict_Resolution arms (commit `2d99d81`, jar sha256 `1fb75b653f…`);
the LWW and A2 arms ran on `93fed1d1…`, which adds only the `last-write-wins` switch. Reader
gpt-4o-mini, k=40, chunk 1000/overlap 100, 10-token answer cap, SubEM + token F1, 100 questions
per sample. **Every arm asserted its configuration against the running server's `/api/v1/config`
before storing a document**; the assertion is in each log.

## Deviations, all of which favour a competitor or cost us

- **gpt-5-mini received 2,048 answer tokens, not 10.** It is a reasoning model that spends the
  budget on hidden reasoning and emits the empty string at 10, which would score it 0.00 by
  construction. Measured: empty at caps of 10, 64 and 256; answers only at 1024 after 192
  reasoning tokens.
- **HippoRAG-v2 required three code changes to run at all**, recorded in
  `adjudication-gap/experiments/exp004_competitor/DEVIATIONS.md`.
- **A2 arms were sharded across boxes** (`--shard i/n`, strided not contiguous). Shards are
  disjoint and cover the sample list exactly; `sample_idx` is shard-local, so shards merge over
  questions, never on `sample_idx`.

## What the campaign found

    Conflict_Resolution   CANTOR 63.79 ± 0.69 deployable, 65.62 ± 0.54 benchmark prompt
                          vs published config (gpt-5-mini, re-run by us)  +3.74
                          vs HippoRAG-v2 23.35 ± 0.46 (n=5)              +40.44
                          vs plain chunks 23.00 ± 0.65                   +40.79
                          adjudication attributable                      +30.41
                          role-typing vs last-write-wins                  −0.21  (null)

    Accurate_Retrieval    supersede on 66.83 ± 0.68 vs off 69.43 ± 0.90
                          difference −2.60, 95% CI [−4.41, −0.79]        RESOLVED AGAINST US

**The generality result refuted our own pre-registered prediction.** We predicted no effect from
the inertness proposition and named a negative effect as the damaging outcome; the damaging
outcome occurred. Adjudication must be scoped to conflict-bearing memory, not enabled by default.

## Resolution

Pooled within-arm sd is **1.44** (df=5) on Conflict_Resolution, giving a 95% interval of about
**±2.9** for a 3-vs-3 comparison. This is a property of the run count, not the benchmark. One
arm's own sd moved from 0.17 at n=2 to 1.74 at n=3. Differences below ~3 points on this
competency are not interpreted, in either direction — which removes our own 1.83 affordance
advantage and the 1.08 gap between the two long-context models.
