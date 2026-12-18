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
claim. Preflight found no active Java workload beyond an idle Gradle daemon; desktop
background processes are active. Do not run builds/tests concurrently with the timed Java processes.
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

## Reproduce

Run from the repository root with JDK 25, the dataset at the pinned digest,
the pinned marker on Maven's classpath, cached model weights and llama.cpp b9960.
`capture_tokens.py` checks the GGUF digest before invoking the oracle. It writes
counts and output hashes, never dataset excerpts or token ID arrays, to the record.

```bash
measurement_record="$PWD/benchmark-results/2026-12-14-index-token-cost"
measurement_output="$(mktemp -d)"
measurement_dataset="$MEMORY_DATASETS/cache/longmemeval-s.json"
measurement_model="$HOME/.modeljars/cache/sha256/da/da2572f16c06133561ce56accaa822216f2391ef4d37fba427801cd6736417d4/model.gguf"
./gradlew :memory-bench:indexTokenCost -I "$measurement_record/measurement.gradle" \
  --args="$measurement_output/tokens $measurement_dataset modeljars:org.modeljars.huggingface:ggml-org.qwen3-0.6b-gguf.q4_0:3.0.0-q4_0.1" \
  -PreleasedArtifactsOnly=true --console=plain --quiet --max-workers=1
python3 "$measurement_record/capture_tokens.py" "$measurement_output/tokens" \
  "$measurement_model" "$measurement_output/tokens.json"
for measurement_fork in 1 2; do
  ./gradlew :memory-bench:projectionRenderSweep -I "$measurement_record/measurement.gradle" \
    --args="$measurement_output/fork-$measurement_fork $measurement_dataset" \
    -PreleasedArtifactsOnly=true --console=plain --quiet --max-workers=1
done
```

Re-execution writes to a new directory: do not overwrite the historical timings.
To regenerate the committed table and documentation from the committed metadata
(no model, dataset or oracle installation required):

```bash
python3 benchmark-results/2026-12-14-index-token-cost/test_summary.py
python3 benchmark-results/2026-12-14-index-token-cost/summarize.py
python3 benchmark-results/regenerate_records.py --check --record 2026-12-14-index-token-cost
```

CI re-derives the table from raw observations and checks the documentation for
drift. It does not rerun the external tokenizer oracle or reproduce timing.
The report rejects missing sizes/forks/trials, mixed tokenizers, mismatched
index/corpus/tree hashes and count disagreements. The public documentation's
generated-block exemption is limited to this one registered block and separately
checks its content against `table.md`; numbers outside it remain guarded.

## Resumption on December 18

The first corrected December 14 fork was complete, but audit of its saved
`maxHeapBytes` found 8 GiB rather than the declared 4 GiB: the project's lazy
JavaExec defaults overrode the init script. Those observations are preserved in
`raw/rejected-heap`, excluded from the table. The init script now applies the
heap in `doFirst`, and the report rejects a wrong heap. Both reported forks
were collected after that correction, without overlapping local tests.
The token counts are deterministic, independently verified, and unaffected.

The legacy `memory-bench/harness/index_tokens.py` now also refuses to join
token counts to timing files without an identical `memoryMdSha256`. Its older
bench-box outputs predate that field and cannot be silently reused with new
rendered indexes; the generated table here uses the recorded matched forks.

A fresh token preflight also reported 8 GiB after moving the heap setter into
`doFirst`: the explicit `-Xmx8g` in extra JVM arguments overrode the property at
launch. Its metadata is retained in `raw/rejected-token-heap`. The init script
now removes extra heap flags before setting the final heap properties. No render
timings were collected under this second incorrect configuration.

Before any reported render timing, a classpath audit found that `mavenLocal()`
resolved a reader marker with the same coordinate and weights but different
qualification metadata from the public artifact. The final protocol therefore
requires `-PreleasedArtifactsOnly=true`, as release CI does; the init script
refuses its absence. The local-marker token preflight remains in
`raw/tokens-local-preflight.json`. Final token counts and both render forks use
publicly released dependencies, so reproducing them needs no unpublished jar.

## Result and decision

[The generated table](table.md) reports both forks separately. Both forks completed
on December 18 with the declared heap; every corpus, portable tree and index hash
agreed, and all full-index and prefix token counts matched the independent oracle.
The machine-readable observations and source/environment record accompany the table.

The smallest measured index fits both reader ceilings; the larger two exceed them.
Keep the existing opt-in cap as a navigation view and use secured hybrid search
for records outside it. The fixed six-line overhead makes 194 records the largest
possible whole index under a 200-line ceiling; bytes can force a smaller limit.
This is not evidence that truncating to newest records preserves retrieval quality:
that policy and projection/search parity remain #135. No default changes here.
