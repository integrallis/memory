# Capped index selector qualification (#135)

Frozen before observing selector outcomes. Completes the retrieval comparison left open by
the November 18 proposal and the exact-token enforcement in #800. No production default changes.

Use source main f910a2aedd50d197da3bf83ac18b9da6a93fdc0f. LongMemEval-S cleaned, MIT,
SHA-256 d6f21ea9d60a0d56f34a05b609c79c88a451d2ae03597821ea3d5a9678c3a442.
Scan exactly the first 125 native questions; retain the 119 with native `has_answer` turn labels.
Preserve all user and assistant turns, native timestamps, IDs and question dates. No turn sampling,
invented histories, extraction or generation. Each question has an isolated store.

Use the retained complete November 10 EmbeddingGemma 300m Q8_0 vector cache, read-only:
SHA-256 fe8c6cc3357236a7e978629dbd401ff5b0436ec8798299abd000ba6480dd7617,
260065 distinct 768-dimensional vectors. It covers all 54845 distinct texts in this slice.
Marker org.modeljars.huggingface:ggml-org.embeddinggemma-300m-gguf.q8_0:3.0.0-q8_0.1;
historical cache, not a fresh qualification of the current inference backend. Refuse missing,
conflicting, nonfinite or wrong-dimensional vectors. Record runtime and source hashes separately.

Arms: production Projection.renderTree with BY_ID and MOST_RECENT, each with 60-entry / 4000-token
and 192-entry / 12800-token ceilings; the existing 200-line / 25000-byte limits still apply.
These are the two predeclared December 18 budget configurations, not tuned caps. Use the released
Qwen3 tokenizer and GGUF pinned in ../2026-12-30-exact-index-budget/model.json. Count the entire
rendered index, including navigation. Also retain the unlimited index as the coverage control.
Every record must remain listed exactly once across MEMORY.md and MORE pages, with no dangling
record link. Extract selected IDs from actual rendered links, not a reimplementation of selection.

For each capped arm and question, let k be the number of record links actually fitting its index.
Compare with MemoryStore hybrid recall at exactly k, default settings (RRF 1, overfetch 4,
recency .8), exact BruteForceVectorIndex, BM25 and touch=false at the native question date.
The matched-k unlimited comparator is its first k BY_ID links, not its full unbounded contents.
Report all comparators. Also report k, token count, overflow, raw selected/recalled IDs and gold IDs.

Primary scores: macro gold-turn recall and fraction of questions with at least one native
answer-bearing turn reachable via a listed record link. Report all-gold-turn coverage too.
These are evidence availability after opening the linked records, not generated-answer accuracy,
not proof that a short index preview answers the question, and not official session-level LME QA.
No reader or judge is run. Overflow/search remains available but is not counted as a primary hit.

Decision: preserve the proposal's 2 percentage-point maximum loss in answer-bearing coverage,
at matched k. A candidate must stay within that loss against both matched-k unlimited BY_ID and
hybrid recall at both budgets. If neither qualifies, retain the unlimited default and report the
cap as an opt-in navigation constraint, without recommending either selector as retrieval-equivalent.
If both qualify, choose the higher macro gold-turn recall pooled over budgets; exact tie keeps
the existing MOST_RECENT opt-in. No default changes are authorized by this experiment.

Three fresh JVM replicates, identical deterministic inputs and no random selection; require exact
ID/score agreement, not a confidence interval over identical repetitions. Four-GiB heap and
45-minute ceiling per replicate. Other local studies may overlap: make no latency claim. Freeze
tests/instrument and commit before the published-data run. Preserve every failed attempt. Summaries
must regenerate from raw per-query output and independent input/selection/score checks, with
corruption tests. A failure or unmet acceptance remains visible, never converted into a pass.
