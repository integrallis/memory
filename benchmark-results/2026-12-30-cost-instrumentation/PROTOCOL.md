# Local cost instrumentation qualification (#79)

Frozen before live observations. This qualifies reporting on real runner/server/model paths;
it is not a reader-quality, retrieval-quality, model-selection or performance comparison.

## Inputs and configuration

Run the production Python LongMemEval-S, LoCoMo and MemoryAgentBench harnesses against a
fresh loopback Memory server, using only a local ModelJars reader and judge. No hosted calls,
paid machines or changes to production defaults. Source and runtime jar hashes, model marker
coordinates and weight hashes, dataset revisions/hashes, JVM/hardware and UTC times are recorded.

Reader and judge: `org.modeljars.huggingface:ggml-org.qwen3-0.6b-gguf.q4_0:3.0.0-q4_0.1`,
served by Memory's LocalReader, maximum context 8192. Server embedder: `minilm`
(`org.modeljars.huggingface:second-state.all-minilm-l6-v2-embedding-gguf.q4_k_m:2.0.0-q4_k_m.2`),
one embedder worker. Extraction, reranking and summarization disabled. No replay. Retrieve two
records. LongMemEval uses direct reading; other prompt/completion settings stay the runner defaults,
except MemoryAgentBench completion budget 32. No accuracy threshold or model tuning.

Three fresh replicates per dataset, each with new storage and a distinct run tag. LongMemEval-S:
first three published questions in file order, full histories, user-turn indexing. LoCoMo: first
published conversation, its first three questions, complete conversation. MemoryAgentBench:
Accurate_Retrieval, first published sample and its first three questions, complete context, default
window chunking. Dataset content is never rewritten. MemoryAgentBench revision is the runner pin
`7ea066982b140a19337e17e60d45d4076e042faf`; other dataset hashes must match their checked-in protocols.

## Pass and stop rules

Every selected question must finish without errors; partials, timeouts and missing inputs are failures,
not zero cost. Each final cost block must contain measured ingestion time and count, rejection count,
search timings and reader token usage. Local reader/judge calls must reconcile with resolved-model
counts and token call counts; hosted counts must be exactly zero. Disabled server stages must show
zero, while enabled stages lacking counters must remain explicitly unmeasured. Three-replicate
summaries must show the observed columns. Historical E112/E113/W1.4 outputs retain n/a wherever the
old artifacts lack observations; no invented or backfilled estimates.

Allow at most 3600 seconds per dataset replicate (including server startup and ingestion), at most
nine replicates. Preserve every attempt and stop a failing cell rather than retrying until green.
Corrections require a documented amendment and fresh source identity. Sampling and thresholds will
not be changed after outcomes. All existing cost/resume/budget-warning tests must pass, and committed
summaries must regenerate. Time values describe this busy local host only; no latency or throughput
qualification is claimed and no seed/fork noise comparison is made.
