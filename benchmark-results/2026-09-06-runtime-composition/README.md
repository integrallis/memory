# Small-model runtime composition — first controlled run

## Question

Does a second, tool-specialist model improve a five-turn memory workflow enough to justify its
additional state, switching cost, and memory? The cheapest alternative is tested first: one Qwen3
1.7B session, with and without constrained decoding on tool turns.

This is an authored engineering control, not a published quality benchmark. It can reject a design
that fails these five interactions; it cannot establish broad model quality from five successes.

## Protocol

The pinned `memory-tool-fidelity-v1` fixture has SHA-256
`8af9170124200d09f4cf8aac8e00c7a111b7159ace9c47e838c0e5f9539bf8df`. It exercises, in order:

1. cold prose;
2. same-model warm prose;
3. a `remember` tool call;
4. prose after the tool result, which must recover the otherwise-unavailable id `mem-2048`; and
5. a `recall` tool call.

Every arm ran in a separate JVM with Java 25.0.3, the pure-Java Models backend, 64 maximum output
tokens, NMT summary enabled, and released artifacts only: ModelJars 0.1.34, Models 0.3.31, and
vectors 0.1.20. The host was an x86-64 Mac with 12 reported processors. Qwen3 1.7B Q8_0 was the
prose model in every arm; Rung 2 added the 43.6M-parameter Needle2 CQ2 specialist.

```bash
./gradlew --no-daemon \
  -PreleasedArtifactsOnly=true \
  -Dmemory.bench.composition.arm=control \
  -Dmemory.bench.composition.maxTokens=64 \
  :memory-bench:runtimeCompositionSweep
```

Repeat with `rung-1` and `rung-2`. Each report contains the environment, exact artifact digests,
load time, outputs and output digests, phase timings, token counts, prompt-cache reads/writes,
process RSS, heap/non-heap/buffer use, and NMT totals.

## Result

| arm | models | completed | turn wall clock | model generation | RSS after load | observed peak RSS |
|---|---|---:|---:|---:|---:|---:|
| control | Qwen, unconstrained | 5/5 | 150.309 s | 150.179 s | 204.9 MiB | 2.20 GiB |
| Rung 1 | Qwen, constrained tool turns | 5/5 | 129.694 s | 129.565 s | 212.3 MiB | 2.24 GiB |
| Rung 2 | Qwen prose + Needle tools | **2/5** | 103.198 s | 103.087 s | 437.9 MiB | 2.66 GiB |

One process per arm is enough to reject Rung 2 on correctness, but not enough to claim a latency
advantage for either later arm. Run order, JIT state, file-page residency, and host load were not
counterbalanced; in fact, the failing two-model arm happened to finish fastest. Rung 1 therefore
records a 5/5 quality tie and **no demonstrated speed benefit**, not a reliable latency comparison.

Rung 2 failed the stop gate. Needle returned an empty call for `remember`, Qwen therefore never saw
the `mem-2048` tool result and could not answer the handoff turn, and the later Needle turn also
refused. Adding the specialist took the run from 5/5 to 2/5. RSS after load was 233.0 MiB higher and
the observed peak was 462.8 MiB higher than the control in these individual runs.

The cache measurements establish that each model retained only its own prefix lineage:

| boundary | model | cache read | cache write |
|---|---|---:|---:|
| Qwen warm turn | Qwen | 190 | 29 |
| first tool switch | Needle | 0 | 196 |
| prose switch-back | Qwen | 215 | 72 |
| tool switch-back | Needle | 194 | 74 |

Needle's first turn read zero cached tokens; each switch-back read only the prefix previously
produced by that same model. No KV state crossed model identities. These failed and successful
transcripts are different, so the token counts do not isolate a general switching-cost delta.

## Decision

- Do not build composite packaging or a Memory product abstraction for this pair.
- Keep constrained decoding as a correctness mechanism, but do not claim it improved this already
  correct five-turn Qwen control.
- Revisit turn dispatch only with a specialist that passes the Memory tools themselves, then run
  multiple counterbalanced processes before making latency or memory claims.
- Keep one session per model identity and use actual cache read/write counts at every handoff.

## Method correction during the run

The exploratory fixture originally asked what seat the user preferred after `remember`. That answer
was already present in the user's request, so the turn did not prove tool-result handoff. The
retained fixture instead asks for a server-assigned id that appears only in the tool result. All
three retained JSON reports were rerun after this correction.
