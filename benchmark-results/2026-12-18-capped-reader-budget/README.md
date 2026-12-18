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

## Reproduce

Create a clean worktree at `environment.json`'s `sourceCommit`. The protocol,
instrument and input digests are pinned there; later source changes are a new
measurement. With JDK 25, the released marker, cached GGUF and pinned oracle:

```bash
record="$PWD/benchmark-results/2026-12-18-capped-reader-budget"
output="$(mktemp -d)"
dataset="$MEMORY_DATASETS/cache/longmemeval-s.json"
model="$HOME/.modeljars/cache/sha256/da/da2572f16c06133561ce56accaa822216f2391ef4d37fba427801cd6736417d4/model.gguf"
python3 "$record/prepare.py" "$output/metadata" "$dataset" "$model"
./gradlew :memory-bench:cappedIndexBudget -I "$record/measurement.gradle" \
  --args="$output/indexes $dataset modeljars:org.modeljars.huggingface:ggml-org.qwen3-0.6b-gguf.q4_0:3.0.0-q4_0.1" \
  -PreleasedArtifactsOnly=true --console=plain --quiet --max-workers=1
python3 "$record/capture.py" "$output/indexes" "$model" "$output/metadata/results.json"
```

Stop on a failed command. Use fresh paths; the scripts refuse to overwrite prior
observations. The private output contains conversation excerpts in index files;
retain only count/hash metadata in a public record. The experiment needs no
network calls when the published artifacts and weights are already cached.

Regenerate this committed report without models or data:

```bash
python3 benchmark-results/2026-12-18-capped-reader-budget/test_summary.py
python3 benchmark-results/2026-12-18-capped-reader-budget/summarize.py
python3 benchmark-results/regenerate_records.py --check --record 2026-12-18-capped-reader-budget
```

## Observations and decision

[The generated table](table.md) retains both capped arms and the unlimited
control. All independent token counts agree. The control reproduces #21's
complete index hash and count, and each arm's index plus pages covers exactly
the same 10,000 admitted records without duplicate record listings.

The smaller arm **fails** its declared token allowance: the average cost per
entry did not budget enough for the selected records and navigation overhead.
The larger arm passes; its byte ceiling binds before the requested entry cap.
No cap was retuned after observing the result, and no selector or default
changed. The existing entry, line and byte bounds do not imply a hard token
bound. Measure the actual formatted index with the reader's tokenizer before
reserving a context allowance; automatic token-budget enforcement remains
unimplemented. Retrieval parity for newest-record selection is still unmeasured.

The instrument ran once on December 18. Before execution the initial preflight
verified clean source, dataset, GGUF and oracle hashes, then the sandbox denied
the CPU `sysctl` query. Hardware metadata collection was retried with approval
and completed after the token JVM; `environment.json` records this ordering.
No source or input changed, no local test overlapped, and no timing conclusion
depends on the metadata collection. `raw/console.log` retains the actual
instrument output, with the workstation's home directory redacted.
