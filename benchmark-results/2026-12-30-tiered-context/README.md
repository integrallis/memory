# Tiered context and scoped expansion on native sessions (#521)

Three fresh JVMs completed the frozen 1,654-question population. Independent reconstruction
verifies every selected tier, initial rendered hash, estimated cost, expansion choice and returned
source, and identical semantic choices across replicas. This qualifies the optional mechanism's
observed behavior. **It does not establish reader quality, summary faithfulness, an exact tokenizer
budget, or a recommended policy. The feature remains off by default.**

## Data and source

The study uses the first 125 LongMemEval-S questions (119 with native gold turns) and all ten
LoCoMo conversations (1,535 resolvable category 1–4 questions). It retains 5,702 LongMemEval session
occurrences and 272 LoCoMo sessions, all with their authors' published summaries. Session dates
are native; no finer timestamps or answer-bearing identities are invented. Six LongMemEval
questions without gold, 446 LoCoMo category-5 questions and five unresolved-evidence questions
remain explicitly excluded. Five unresolved citation tokens are counted. Exact hashes and parsing
are in `prepare.py`; inputs stay outside the repository.

Records are whole sessions, not individual turns. Full sessions frequently exceed the smaller
initial budget. These results cannot be compared directly with turn-based retrieval or the separate
budget-slice study. LongMemEval's summaries come from its published Llama-3.1-8B-Instruct zeroshot
cache; LoCoMo has no per-summary producer identity, reported as unspecified. The source hash binds
an imported derivative to that exact assembled source, not to semantic truth.

The immutable measured source and all runtime hashes are in `published-1/receipt.json.gz`,
publicly retained on `records/2026-12-30-tiered-context`. Controlled native records are imported
through the engine, then read through the secured facade and real MCP expansion catalog. This
measures representation selection and issued-window expansion, not live extraction, admission,
PII classification or a production privacy workload. Subsequent admission-only PII hardening has
separate failing-before/passing-after security and real-server regressions.

## Arms and costs

Secured lexical retrieval supplies the same up-to-100 ranked IDs to all arms, with recency and
touch disabled. At estimated context ceilings 512 and 2,048, compare full only, full+summary and
full+summary+pointer, each with expansion off or on. These are the shipping facade's
`ceil(UTF-16 code units / 4)` ceilings. Headers, provenance, actual random window IDs and every
selected representation count. The real Qwen3 0.6B tokenizer independently observes actual text
costs; no question or chat-template budget is claimed.

Expansion chooses the first three presented non-full entries without reading gold labels. It
uses the real issued window, rechecks readability and the content version, and returns full
source text. Those extra tokens are **outside** the initial budget. Turning expansion on also
adds a window header, so even an arm that makes no expansion calls can select differently.

The generated [table](table.md) shows all arms; [summary.json](summary.json) includes tier counts,
all/any gold citation, full-source availability, answer-substring proxies and token observations.
Means pool three equal replicas; actual UUID token costs vary, while semantic selections agree.
The table's citation column counts referenced native sessions, including pointers and derivatives.
It must not be read as full evidence delivery or answer accuracy.

For example, at the 512 estimated ceiling, pointer+expand makes 2.86 calls per LongMemEval question
and adds about 8,189 actual tokens; full gold-source availability rises from zero before expansion
to 0.958 afterwards. LoCoMo adds about 2,410 actual tokens for 2.79 calls, reaching 0.7954 full-source
availability. These are additional-content results, never equal-total-budget superiority.

The estimator is a material limitation: pointer+expand's initial text exceeds 512 actual tokens
in every LongMemEval case and about 97.8% of LoCoMo cases. The table retains overruns for every arm.
A hard model-token ceiling remains unqualified; this record does not complete #73 or #392.

## Reproduction and controls

The protocol, instrumentation and policies were frozen before outcomes. No reader or judge ran,
no summary was generated here, and no stage or budget was tuned against these observations.
Three processes were bounded to 4 GiB and 45 minutes each. The shared development host provides
no latency or throughput result.

`published-1/` retains eleven compressed observation/receipt transports with raw and compressed
SHA-256 values. `regenerate.py` checks their inventory and frozen instrument/runtime identities,
reconstructs the native input hash, and runs the independent scorer. Actual tokenizer counts are
runtime observations; CI checks arithmetic and provenance without retokenizing model weights.
Controls reject changed sources, incomplete attempts, corrupt transports, invalid tiers, wrong
expansion IDs, changed hashes, duplicate windows and inconsistent costs. Functional tests cover
mandatory full records, unreadable/changed/erased/unissued windows, credentials and expired grants.

```sh
export MEMORY_DATASETS=/path/to/memory-datasets
python3 benchmark-results/2026-12-30-tiered-context/fetch_data.py
python3 -m unittest discover -s benchmark-results/2026-12-30-tiered-context -p 'test_*.py'
python3 benchmark-results/2026-12-30-tiered-context/regenerate.py
```

The existing LongMemEval fetch step supplies `cache/longmemeval-s.json`. The new fetch verifies
public LoCoMo and one exact regular member of the pinned LongMemEval summary archive; wrong caches
are refused rather than overwritten. Raw dialogue and prepared inputs are never committed.
