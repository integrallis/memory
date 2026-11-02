# Deviations from mem0's own setup (W1.10, #81)

- **D1 — embedder hosting.** mem0 served Qwen3-Embedding-0.6B from text-embeddings-inference on
  SageMaker (`tei-qwen-600m-staging`); here the same weights at the revision current on the run
  date run in TEI 1.9.3 locally, and `tei_embedder.py` sends the same request and applies the same
  768-dim truncation as their `sagemaker_embedder.py`. The SageMaker TEI version is not recorded
  upstream. TEI runs with `--max-batch-tokens 4096` (the default 16,384 was OOM-killed in an 8 GB
  Docker VM at warm-up); batching changes throughput, not the vectors.
- **D2 — gpt-5 host and snapshot.** Their extraction ran on Azure OpenAI deployment `gpt-5`, their
  answerer and judge on OpenAI `gpt-5`; here all three run on OpenAI, pinned to `gpt-5-2025-08-07`.
  The snapshot behind their alias on the run date is not recorded; the usage log records the model
  served on every call.
- **D3 — the date mem0 believes it is.** Their OSS server never forwards the session timestamp to
  `Memory.add()` (`docker/mem0/main.py`, `add_memories`), so mem0 stamps every memory with ingestion
  time and the extractor resolves relative dates against the day it runs. Reproduced unchanged;
  the day differs (their run: 2026-04-04 to -07; ours: this run's date), so a phrase like "last
  spring" resolves to a different year. Expected to touch temporal-reasoning; the direction is not
  known in advance.
- **D4 — gpt-oss-120b host.** mem0's run used Parasail (the artefact's file name; fp4 on
  OpenRouter's listing). Here extraction goes through OpenRouter pinned to PrimeIntellect (fp4,
  fallbacks off), the cheapest fp4 host: Parasail's listed price is 3x the input and 5-7x the
  output. Same weights family and quantisation class; the serving stack differs and is not
  recorded upstream. mem0 sends temperature 0.1 for this model (it is not on mem0's reasoning-model
  list at the pin), as it would have for theirs. Every call's host and billed cost are in the usage
  log.
  Amended 22:50Z: from 21:40Z PrimeIntellect throttled (429s, latencies up to 700 s; ~10 calls per
  minute against ~600 before), and with fallbacks off every call waited on it. The route is now an
  ordered list of fp4 hosts with nothing else allowed (PrimeIntellect, Near AI, CoreWeave, Novita;
  `OR_PROVIDER`/`OR_QUANT` in the hook). The serving host of every call is in the usage log, so the
  share each host served is reported beside the result.

- **D5 — mem0 telemetry off (`MEM0_TELEMETRY=False`).** At the pin, every telemetry event builds a
  new PostHog client (`mem0/memory/telemetry.py`, `capture_event`), and each starts a consumer
  thread that never exits: under 40 parallel questions the server grew ~500 threads a minute
  (thread census by name: ~2,250 unnamed `Thread-N` against 33 request workers), throughput fell
  from ~10 to well under 1 call per second, and a watchdog had to restart it every ~10 minutes,
  killing in-flight adds. Telemetry sends events to mem0's analytics service and touches no
  extraction, scoring or storage path. Off from 23:31Z; threads then stayed at ~40 and throughput
  returned to ~10 calls/s. Questions whose ingestion lost pairs to restarts are refilled by a
  resume pass before they are scored.
