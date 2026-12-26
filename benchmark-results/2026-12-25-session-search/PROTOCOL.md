# Conversation-search retrieval qualification (#443)

This protocol is frozen before running published queries. It evaluates the shipped
`SemanticSearchSessionRepository`, not a replacement retriever. No hosted model, reader,
judge, provider resource or latency measurement is used. Product defaults stay unchanged.

## Inputs and scope

- LoCoMo-10, all ten conversations, source SHA-256
  `79fa87e90f04081343b8c8debecb80a9a6842b76a7aa537dc9fdf651ea698ff4`.
  Source: https://github.com/snap-research/locomo/blob/main/data/locomo10.json
  (CC BY-NC 4.0). Preserve session-number and turn order. A message contains its published
  speaker followed by `: ` and the original text. Both speakers are user messages.
- LongMemEval-S, SHA-256
  `d6f21ea9d60a0d56f34a05b609c79c88a451d2ae03597821ea3d5a9678c3a442`.
  Source: https://huggingface.co/datasets/xiaowu0162/longmemeval (MIT).
  Select fifty questions by ascending SHA-256 of question ID, independent of labels or
  retrieval outcomes. Keep each selected question's complete haystack, in published order,
  as one searchable log; retain user/assistant roles and exact text. This is a registered
  subset, not a full LongMemEval-S score or an oracle-session evaluation.

LoCoMo categories one through four are eligible. Category five (adversarial/unanswerable),
empty evidence, noncanonical evidence IDs and missing targets are individually recorded as
exclusions; do not repair labels after observing retrieval. A gold target is an exact `dia_id`
from the published evidence list. LongMemEval gold targets are exactly the turns annotated
`has_answer: true`; a selected question with no such turn is reported, not scored as a miss.
No answer text is used by ingestion, keyword construction or retrieval. All IDs are scoped
by dataset and conversation. Input manifests retain every included/excluded question and
the source-to-event mapping. Raw corpus text stays outside the repository.
The prepared input and its complete text-hash/query/gold manifest are hashed into
`fixture-spec.json` before retrieval. The runner checks the input hash, and the independent
report checks the manifest hash before accepting any ranking or computing any metric.

## Query and arms

The fixed query constructor lowercases the question, extracts ASCII alphanumeric words,
removes the stopword list committed in `prepare.py`, discards one-character words, retains
the first occurrence of each remaining word and takes at most twenty. If none survive,
use the first twenty unique words before stopword removal. No answer-derived keywords.
This is a deterministic query-construction control, not an evaluation of a model choosing
tool arguments. The primary mode is `ANY`; `ALL` is a separately reported sensitivity arm.

For identical events and keywords, run Spring AI's default keyword search and the shipped
hybrid repository at fixed cosine floors zero and one half, in each match mode. Page zero,
page size ten, no since/type filter. Report recall@1, @5 and @10 (fraction of annotated
evidence turns returned), hit@1/@5/@10 and MRR@10. Never pool datasets or match modes.
Also report empty results and how often the keyword channel already fills ten slots.
The hybrid must preserve every keyword result at the same rank; verify this for every query.

Embedder: released marker
`org.modeljars.huggingface:second-state.all-minilm-l6-v2-embedding-gguf.q4_k_m:2.0.0-q4_k_m.2`,
via Memory's `ModelJarsEmbedder` and `WindowedEmbedder` split-and-pool policy. Pin and record
the resolved model file hash, dependency versions, instrument and production source before
the attempt. Cache exact-text vectors across fixed arms; no different embedding recipe,
truncation, approximation or substitute provider. Record window-splitting counts.

## Gates and interpretation

First qualify the instrument on synthetic conversations with known keyword/semantic results,
including both match modes, both floors and multiple conversations. Published observations
are collected once into a new output directory, under a two-hour ceiling. A failure or
incomplete run is retained and reported; never silently resume, change a floor or resample.
Record source/hardware/JVM provenance and retain all per-query ordered results. An independent
Python report reconstructs metrics and validates completeness, unique known hits, gold IDs,
prefix preservation and the input manifest; malformed or partial evidence fails closed.

A positive retrieval claim for an arm requires its mean recall@10 to exceed its keyword
control on both datasets; otherwise report the result as mixed or null. All fixed arms stay
visible. No significance, general retrieval superiority, answer accuracy or default floor
recommendation follows. The issue's evaluation requirement can be completed by a valid null
result. Runtime is only an operational receipt on this shared workstation, not performance
evidence. Do not rerun earlier measurements or change product behavior to improve this result.
