# Exact index token-budget qualification (#135)

Frozen before running the new implementation. This is a corrective experiment after the retained
December 18 entry-estimate experiment exceeded its 4,000-token allowance. It does not retune or
replace that earlier result, choose a selector, or establish reader/retrieval quality.

Reuse the exact 10,000 distinct published LongMemEval-S turns, order and input SHA-256 from
`2026-12-18-capped-reader-budget` (d6f21ea9d60a0d56f34a05b609c79c88a451d2ae03597821ea3d5a9678c3a442).
Keep all three arms: unlimited; 60-entry cap plus exact 4,000 tokens; 192-entry cap plus exact
12,800 tokens. The decimal hypothetical reader contexts 40,000 and 128,000 are budget labels,
not supported context claims. MOST_RECENT remains the existing opt-in selector.

Use production ModelTokenizer and ProjectionPolicy.TokenBudget to bound the complete index,
including navigation. Overflow pages and per-record files must retain every admitted ID exactly
once in the index/page listing; every overflow page has a parent listing and valid page chain.
Token budgets exclude chat templates, tools and other prompt text; callers must reserve those.

Tokenizer marker: org.modeljars.huggingface:ggml-org.qwen3-0.6b-gguf.q4_0:3.0.0-q4_0.1.
GGUF SHA-256 da2572f16c06133561ce56accaa822216f2391ef4d37fba427801cd6736417d4.
Marker hash/descriptor, dataset, source, runtime model provenance and oracle are checked by the
pinned scripts. Independent oracle: llama.cpp b9960 a935fb5, llama-tokenize --ids --no-bos
--no-escape; binary SHA-256 d2dc0cea7f2fa6cad05d0fd3a20bf7317bc7486112d25d763cd905545c2e54a3.

Pass: Java/oracle counts agree on identical bytes, both capped arms fit their declared exact
budgets and 200-line/25,000-byte ceilings, and all 10,000 IDs remain covered. The unlimited
control must reproduce the December 18 and #21 index digest/count. Any missing or conflicting
input is a failed attempt, retained; no parameter changes after outcomes. Run once from clean
committed source in a fresh 4 GiB JVM, stop after 15 minutes. No generation, hosted calls, paid
resources or production default change. Existing local experiments may overlap: this is
functional sizing, with no latency/throughput claim. Record CPU, memory, JVM and artifact hashes.

Raw index text remains in private external output. Commit count/hash metadata and console logs,
including failed attempts. Summaries must regenerate from retained metadata, with negative tests
for altered inputs, missing arms and an exceeded budget. #135 remains open for selector parity.
