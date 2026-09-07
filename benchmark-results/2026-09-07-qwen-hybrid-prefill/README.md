# Qwen hybrid composition and background prefill

Date: 2026-09-07

## Question and stop gates

Can a 0.6B chat member and a qualified 1.7B tool member act as one semantic conversation while
retaining independent model-specific KV lineages? If so, does eagerly prefilling the inactive
member hide enough switch latency to improve the five-turn control?

The run stops on any incorrect prose requirement, malformed or incorrect tool call, cross-model
cache attribution, or background-prefill failure. A performance change is reported only after the
5/5 correctness gate; this single-process screen is directional and does not establish a production
latency claim.

## Setup

- Temurin 25.0.3, macOS 26.6.2, x86-64
- Intel Core i7-9750H, 6 physical / 12 logical cores, 32 GiB memory
- Java Vector API, 256-bit active vectors, persistent GGUF executor
- chat: Qwen3 0.6B Q4_0, SHA-256 `da2572f16c06133561ce56accaa822216f2391ef4d37fba427801cd6736417d4`
- tools: Qwen3 1.7B Q8_0, SHA-256 `061b54daade076b5d3362dac252678d17da8c68f07560be70818cace6590cb1a`
- protocol: `memory-tool-fidelity-v1`, five back-to-back chat/tool interactions
- pure-Java backend for both models; no external inference runtime

Each JSON report contains the exact marker coordinates, qualification evidence, harness and fixture
hashes, JVM arguments, vector runtime configuration, memory snapshots, per-turn output hashes,
cache-token counts, TTFT, phase timings, and task assessment. Every retained report records an empty
`harnessChanges` array.

## Result

All five arms passed 5/5. The caches remained model-specific: without background prefill, the first
1.7B tool turn read 0 of 258 prompt tokens; eager prefill raised that to 215 of 258. On switch-back,
the tool member read 321 of 350 rather than 254 of 350.

| policy | GGUF workers | five-turn total | cold chat | first tool switch | tool switch-back |
| --- | ---: | ---: | ---: | ---: | ---: |
| demand catch-up | 12 | 104.514 s | 13.091 s | 57.953 s | 22.532 s |
| eager background prefill | 12 | 107.272 s | 26.136 s | 44.601 s | 20.226 s |
| demand catch-up | 6 | 121.949 s | 11.798 s | 67.756 s | 30.375 s |
| eager background prefill | 6 | 109.169 s | 29.404 s | 42.471 s | 18.902 s |
| after-turn background prefill | 12 | 131.215 s | 12.865 s | 66.977 s | 33.241 s |

At the default 12 workers, eager prefill reduced the first tool switch 23.0% but increased the
five-turn total 2.6% because foreground chat and catch-up competed for the same CPU and memory
bandwidth. At six workers it improved the matched demand-catch-up total 10.5%, but still remained
4.5% slower than the best result: 12 workers with no background work.

Starting catch-up only after each response protected the initial chat turn, but was the worst
back-to-back policy. Two queued tool-prefix updates produced a 54.086 s wait at the first switch;
the policy was rejected and the product retains eager prefill only as an explicit opt-in.

## Decision

- Ship the virtual conversation and prefill primitive: correctness, semantic-history portability,
  per-member rendering, cache isolation, and switch telemetry all passed.
- Keep background prefill disabled by default. It trades foreground latency for future switch
  latency and is not a universal throughput win.
- Do not package this Qwen pair as a preconfigured composite yet. It passes task correctness, but
  the one-shot screen does not beat the single scheduling baseline on total time.
- The next performance experiment belongs in a scheduler: prioritize foreground stages and batch
  compatible sessions using the same physical model. Different model weights cannot share one
  weight pass, and one model's raw KV cannot be installed directly in another. A separately
  calibrated cross-model translation is a later quality-gated experiment, not batching.

## Files

- `rung-2.json` — demand catch-up, default 12 workers
- `rung-3.json` — eager background prefill, default 12 workers
- `rung-2-threads-6.json` — demand catch-up, six workers
- `rung-3-threads-6.json` — eager background prefill, six workers
- `rung-3-post-turn.json` — rejected after-turn scheduling screen
