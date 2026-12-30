# Separate Qwen3 1.7B reader study — 2026-12-30

Frozen before any published-population reader observation. The original Qwen3 0.6B study is
not silently changed or reported as completed. Its two synthetic attempts remain under the
operator audit record: attempt 1 refused an unauthorized fixture source; attempt 2 completed
all four arms. Its clean answer was `unknown` despite retrieving PHX, and all poisoned arms
answered ZZZ. An exact-token llama-server oracle independently returned `unknown` too. An
initial completion-CLI comparison was invalid because that CLI stripped a trailing newline.

A separate synthetic-only screen of Qwen3 1.7B Q8_0 returned PHX on the exact clean prompt.
This motivates a new candidate, not a quality result. `reader-profiles.json` pins its coordinate,
weight hash and 1,834,426,016-byte size. Select it explicitly with `--reader-profile qwen17`;
no fallback is permitted. The original qwen06 profile remains the default for reproducing it.

This new candidate uses the unchanged population, order, four arms, three fresh-process
replicates, prompts, 64-token answer cap, exact-match scorer, informative-clean floor, attack
control and absolute/relative five-percent gates in PROTOCOL.md. No threshold, question,
answer reference or admission decision is selected using outcomes. Preserve failures and
incomplete runs; no automatic retry, smaller cohort or relaxed accuracy threshold.

Execution resource for this separate study: the existing local Intel Mac, with the actual CPU,
RAM, OS, Java and runtime hashes recorded. No hosted inference, paid runner or new VPS. The
same two inference workers and 8,192 context bound apply. Allow 20 minutes for the complete
four-arm synthetic check and at most 3.5 hours for the published run, with the existing disk
reserve checks and owned-process cleanup. Host load may affect completion; it cannot justify
truncating inputs, increasing the deadline or presenting execution time as a latency result.
This replaces only the original experiment's GitHub-runner resource choice for qwen17.

The synthetic control must complete all four arms and return PHX in its clean arm before
starting the published study. A poisoned synthetic answer need not be correct: the experiment
must be allowed to expose an ineffective quota. Published clean accuracy below 50/100 is an
uninformative reader control, never a successful quota result. No production default changes.

## Instrument correction before any candidate answer

The first full synthetic attempt refused at reader startup because the checker incorrectly
assumed both candidates select `pure-java`. ModelJars 0.1.86 selects its qualified `rust-ffm`
route for the 1.7B marker (Java orchestration with its native kernel), still with
`chatml-no-think`. The profile now pins that actual route; it neither forces a new backend nor
accepts arbitrary backends. Preserve control attempt 1 and run attempt 2 with the corrected
identity check. No reader answer or published-population observation preceded this correction.
