# #21: projection index cost

## Protocol frozen before measurement

Question: what does an unlimited projection index cost at 100, 1,000 and 10,000
published conversation turns, and when does a bounded reader need search?

Source code starts at `c92623beadefe966d52740598f9ec203d7f7c17d`.
Use `IndexTokenCost` and `ProjectionRenderSweep` over the same deterministic
nested prefixes of distinct LongMemEval-S turns, with synthetic one-dimensional
vectors only to satisfy storage; no embedding, generation or retrieval score.
Dataset SHA-256: `d6f21ea9d60a0d56f34a05b609c79c88a451d2ae03597821ea3d5a9678c3a442`.
The dataset source is pinned in `memory-bench/harness/lme_protocol.json`.
Do not commit conversation text or weights.

Count the complete `MEMORY.md` and its first 200 lines with the raw tokenizer
from `org.modeljars.huggingface:ggml-org.qwen3-0.6b-gguf.q4_0:3.0.0-q4_0.1`.
No chat template, generation or context allocation contributes to these counts.
Verify both counts with llama.cpp `llama-tokenize --ids --no-bos --no-escape`
on exactly the same UTF-8 bytes. Any disagreement rejects the token result;
retain the failed attempt and investigate before reporting a corrected run.

Render in two fresh JVM processes, sequentially, with a 4 GiB maximum heap.
At each size discard two fresh-directory and two in-memory warmups, then record
five fresh-directory, five in-memory and five unchanged-directory observations.
"Cold" means a new directory, not cold OS caches or JVM startup. Time covers the
entire projection (record files and journal included), not just `MEMORY.md`.
Require identical corpus, tree and index hashes across replicates, and identical
index hashes between timing and token-count instruments. Report each replicate's
median separately; do not pool trials or select a faster replicate.

This is a developer-host baseline on a shared Intel Mac, not a server throughput
claim. Preflight found no running Java workload; desktop background processes
are active. Do not run builds/tests concurrently with the timed Java processes.
Record CPU, memory, OS, JDK, filesystem, flags and hashes with the raw outputs.
No candidate optimization, cross-machine comparison or default change is planned.

Decision rule: a whole index that exceeds the reader's 200-line envelope or the
existing cap's 25,000-byte envelope needs a paginated index plus secured search.
For a token budget, compare the measured raw tokens against the budget remaining
after instructions, conversation and tool schemas; do not pretend all model
context is available for memory. Report any exact entry threshold only for this
corpus/format and distinguish it from the invariant line ceiling. A projection
remains a view, not a qualified retrieval path: this experiment does not measure
answer quality, projection/hybrid parity, or #135's record-selection policy.

Stop without a performance conclusion if a replicate fails, hashes disagree,
or another benchmark starts. Keep all attempted runs. Local execution has no
provider spend and cumulative instrument execution must finish within one hour;
no VPS is provisioned. Editing and review time are outside that compute limit.

## Instrument corrections before the reported runs

`attempts.json` retains failed preflights and the rejected first timing run.
The runtime task omitted the small reader's marker from its classpath. After
fixing that, all six Java/llama.cpp counts agreed. The first timing run revealed
two metadata bugs: JVM argument lists were not valid JSON, and the portable
tree hash included `.~memory-rendered`, whose contents name the temporary
directory. Regression tests fail on both defects before their fixes.

The corrected serializer uses Jackson and redacts workstation paths through
`DisplayPaths`. The portable tree hash excludes **only** `RenderState.FILE`;
the timed operation and its file/byte counts still include that state. Thus a
complete on-disk render has N+6 files, while its portable tree has N+5. No
timed production behavior or decision threshold changed. Both reported forks
are fresh runs after these corrections; rejected timings remain as text with
home paths redacted. They are not used to select or average reported results.
