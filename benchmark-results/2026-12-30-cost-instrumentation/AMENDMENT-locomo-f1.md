# Native LoCoMo scoring for the local cost smoke

Attempt 2 at ec62320ab retained three complete LongMemEval cells, then failed all three
LoCoMo questions: the 0.6B local judge emitted plain `CORRECT` under a JSON-object request.
LocalReader correctly rejected that response; nine attempted judge generations did not become
successful API responses. This is an unsupported judge/protocol pairing, not zero-cost judging.
The complete attempt and its reader request log remain a failed qualification attempt.

For a new, explicitly separate cost-only campaign, LoCoMo uses its native deterministic F1
scorer with a new opt-in `--judge-mode f1`. The existing default still runs the pinned Mem0
judge protocol. F1 mode constructs no judge client, sends no judge probe or request, records
`judge_model: null`, and leaves judged accuracy unmeasured. Do not coerce invalid JSON,
rewrite the vendor prompt, or count the failed attempt as a pass. This does not qualify Qwen
as a judge or assert any answer-quality threshold.

Inputs, first-three-question sampling, three fresh replicates per dataset, reader model,
retrieval settings, cost completeness criteria, and no-spend rule stay fixed. Run all nine
cells anew after the F1-only path and its no-judge assertions pass. LongMemEval continues to
exercise live reader and judge calls; LoCoMo exercises live reader calls plus native F1;
MemoryAgentBench uses its native scoring as before. Count LoCoMo's reader preflight call even
though it has no judge; MemoryAgentBench has no preflight. Any further failed cell stops the
campaign and is retained.
