# Exact index token budgets (#135)

The [protocol](PROTOCOL.md) keeps the earlier 10,000-turn corpus and declared budgets, adding
production tokenizer enforcement. It tests index sizing and navigation only. It does not choose
a retrieval selector or change the default policy. The earlier estimated-cap failure remains in
[the December 18 record](../2026-12-18-capped-reader-budget/README.md).

## Reproduce

Use a clean worktree at the recorded source commit with JDK 25, the released marker and the pinned
cached GGUF and llama-tokenize binary. Choose a new external output directory; the scripts refuse
to overwrite prior observations. From the repository root:

```bash
python3 benchmark-results/2026-12-30-exact-index-budget/prepare.py "$OUTPUT/metadata" "$DATASET" "$MODEL_GGUF"
./gradlew :memory-bench:cappedIndexBudget \
  -I benchmark-results/2026-12-30-exact-index-budget/measurement.gradle \
  --args="$OUTPUT/indexes $DATASET modeljars:org.modeljars.huggingface:ggml-org.qwen3-0.6b-gguf.q4_0:3.0.0-q4_0.1 exact" \
  -PreleasedArtifactsOnly=true --console=plain --max-workers=1
python3 benchmark-results/2026-12-30-exact-index-budget/capture.py "$OUTPUT/indexes" "$MODEL_GGUF" "$OUTPUT/metadata/results.json"
```

Stop on a failed command and preserve its log. The private output contains conversation excerpts;
only count/hash metadata belongs in this record. No generation or hosted calls are needed.

Regenerate retained summaries without model weights or conversation data:

```bash
python3 benchmark-results/2026-12-30-exact-index-budget/test_summary.py
python3 benchmark-results/2026-12-30-exact-index-budget/summarize.py
python3 benchmark-results/regenerate_records.py --check --record 2026-12-30-exact-index-budget
```
