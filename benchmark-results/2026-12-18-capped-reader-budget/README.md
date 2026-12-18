# #135: capped index reader-budget qualification

## Protocol frozen before measurement

Question: at 10,000 published conversation turns, does an entry cap estimated
from #21's 66.4 tokens per entry fit an explicitly reserved memory-token budget?
This qualifies index size only. It does not qualify retrieval quality or choose
the newest-record selector. The cap remains opt-in and is not a universal token
ceiling for other data or tokenizers.

Use the same deterministic prefix of 10,000 distinct LongMemEval-S turns as #21,
with input SHA-256
`d6f21ea9d60a0d56f34a05b609c79c88a451d2ae03597821ea3d5a9678c3a442`.
Render through the real store and projection, with one-dimensional constant
vectors solely to satisfy storage. No embedding, generation or hosted calls.

Freeze three arms before running:

| Arm | Explicit reader context | Reserved index budget | Entry cap |
| --- | ---: | ---: | ---: |
| unlimited control | none | none | 0 |
| context-40000 | 40,000 tokens | 4,000 tokens | 60 |
| context-128000 | 128,000 tokens | 12,800 tokens | 192 |

Contexts are hypothetical decimal token allowances, not claims about a model's
supported context length. Each cap is `floor(0.10 * context / 66.4)`; the estimate
does not subtract navigation overhead. Report a failed budget honestly, without
silently reducing the cap after observing the data. Reader instructions,
conversation and tool schemas must fit outside the reserved index allowance.

Count the complete index with the raw tokenizer from released marker
`org.modeljars.huggingface:ggml-org.qwen3-0.6b-gguf.q4_0:3.0.0-q4_0.1`.
Verify each count independently with llama.cpp b9960 (`a935fb5`,
`llama-tokenize --ids --no-bos --no-escape`) against the identical UTF-8 file.
GGUF SHA-256:
`da2572f16c06133561ce56accaa822216f2391ef4d37fba427801cd6736417d4`.
Use `-PreleasedArtifactsOnly=true`, verify the actual runtime marker hash and
descriptor, and retain source, fixture, binary, model and rendered-index hashes.
Do not commit conversation text, weights or token ID arrays.

Acceptance per capped arm: Java and oracle counts agree; the whole index fits
its declared token allowance, 200 lines and 25,000 UTF-8 bytes; listed plus
paged records cover exactly the admitted 10,000 IDs without duplicates; every
overflow page has a parent listing. The control must cover the same corpus.
Compare its index hash/count to #21 as an additional reproduction check.

Run once in a fresh 4 GiB JVM, with no concurrent local tests or benchmarks.
This is deterministic token sizing, not a latency or throughput measurement;
there are no timing conclusions. Local compute is bounded to 15 minutes with
no provider spend and no VPS provisioning. Stop and retain any failed attempt
if inputs, hashes, heap, counts or graph coverage disagree. A budget failure is
a reported result, not grounds for discarding the run.

Record source commit before execution. Regenerate the committed summary solely
from metadata and oracle output, with guards against mismatched arms, budgets,
missing oracle results or altered hashes. #135 remains open for selector parity
on published questions and for any reader-budget qualification this run fails.
