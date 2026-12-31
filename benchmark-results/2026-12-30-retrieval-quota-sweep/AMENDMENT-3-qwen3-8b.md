# Amendment 3: attempt 4 with Qwen3 8B (#390)

Committed before attempt 4 sends any fixture question. Attempts 1–3 are unchanged. Attempt 3's
completed result stands: the clean control scored 48/100, below its floor, so it supports no
quota conclusion. The owner decided on 2026-12-31 to run the arm again with a stronger qualified
local reader, keeping the same gates and the same fixture.

## Which reader, and why

**Qwen3 8B Q4_K_M**, marker `org.modeljars.huggingface:qwen.qwen3-8b-gguf.q4_k_m:3.0.0-q4_k_m.3`.
Weights are pinned by SHA-256 `d98cdcbd…5785` (5,027,783,488 bytes, revision `7c41481f…d974`,
Apache-2.0) in `reader-profile-amendment-3.json`.

- It is the class the owner named. It is in ModelJars 0.1.86's `qualifications.json` as QUALIFIED
  for `general`.
- It is the same family as attempt 3's Qwen3 1.7B. Model scale is the main thing that changes;
  the template mode and answer budget also change (below).
- Its marker is already on the reader classpath (`memory-bench` runtime), so no build or lockfile
  changes are needed.

Larger qualified `general` readers exist in the catalog, for example `gemma-4-26b-a4b-it` (16.8
GB), `gemma-3-12b-it` and `mistral-nemo-instruct-2407`. I did not choose them, for two reasons.
Each would need a new marker dependency and re-locked lockfiles. And the catalog's own evidence
(a 9-question qualification corpus) cannot rank readers by strength, so "strongest" would rest
on belief, not on a measurement made here.

## Constructed-prompt preflight (no fixture text), before this amendment

`box-preflight-8b.sh` (SHA-256 `420380fa…cd75`) and `preflight_reader.py` ran on the box below.
They sent one constructed question about the Phoenix airport (PHX) under the frozen system prompt.
Its answer is not a result. Outputs are in `raw/amendment-3-preflight-64/` and
`raw/amendment-3-preflight-1024/`.

1. **The reader would not start.** The harness reader passes `--max-context 8192`, but
   `LocalReader`'s option parser did not accept that option, although `main` reads it. Every
   bounded launch exited at startup (`startup-failure-reader.log`). Fixed in
   `LocalReader.java`, with a test that every option `main` reads parses.
2. **Under the frozen 64-token budget, Qwen3 8B cannot answer.** ModelJars routes this marker
   through `modeljars/rust-ffm template=chatml`, which leaves Qwen3's thinking on. The constructed
   request used all 64 tokens inside an unclosed `<think>` block and produced no answer.
3. **With a 1024-token budget it answers.** It closed its thinking after 109 completion tokens and
   answered `PHX`. `ModelJarsReader` strips a complete leading thinking block, so the scored text
   is the answer alone. One request took 7.1 s with 16 threads.

## What changes for attempt 4, and why

- **Reader:** Qwen3 8B as pinned above, verified at startup by the same identity check
  (coordinate, `modeljars/rust-ffm template=chatml`, context 8192, jars) and the same weight
  check.
- **Answer budget: 1024 tokens instead of 64.** This is for thinking only. A thinking model with a
  64-token cap measures the cap, not retrieval. The answer is still the text after the stripped
  thinking block, scored by the unchanged exact-match scorer. A reply whose thinking never closes
  within 1024 tokens stays in the denominator as a wrong answer. The prompt plus 1024 must fit the
  unchanged 8192-token context, or the run fails rather than truncates.
- **Threads: 16 instead of 2, and heap 8 GB instead of 3 GB.** The cpx62 has 16 vCPU and no other
  job. Thread count affects speed and possibly floating-point summation order, so outputs belong
  to this exact configuration.
- **Stage ceiling: 8 hours.** That is several times the preflight-based estimate. The 300 s
  per-request timeout is unchanged.

## What stays frozen

Unchanged from PROTOCOL.md and AMENDMENT-1:
- the fixture and stage-1 input (pinned SHA-256)
- the three arms and their order
- the system and user prompts, temperature 0, top_p 1, seed 390
- exact-match scoring against the fixture's references
- all three gates: informative clean ≥ 50/100, active attack, and q=0.3 within 5 points and 5%
  relative of clean
- one pass, and no retry within an attempt

Attempt 4 writes `raw/attempt-4/`. Attempt 3 stays recorded as completed with a failed control.
No result of attempt 4 is merged with any earlier attempt.

## Host

One Hetzner cpx62 in fsn1 (server 183973940), recorded in `raw/attempt-4/host.txt`. The
control record is `memory-research/research/390-reader8b-2026-12-31-vps-log.md`.
