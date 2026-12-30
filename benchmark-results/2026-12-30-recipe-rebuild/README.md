# Full recipe rebuild qualification (#34)

All three fresh-process replicates pass: an incompatible embedder refuses ordinary open without
altering the old index, explicit rebuilding embeds every record once, rebuilt vectors and ordered
recall match a fresh target-model store, and target-model restart needs zero embeddings. The old
model refuses the rebuilt index. [All component costs](table.md) are reported separately from model
readiness; there is no performance adoption threshold or large-store extrapolation.

The workload is the complete ten-paragraph candidate scope for native HotpotQA question
`5abe953b5542993f32c2a170`, from the pinned published DatasetSweep input. No text was shortened or
replaced. Both production ModelJars embedders use all-MiniLM-L6-v2 at 384 dimensions: Q4_K_M marker
`2.0.0-q4_k_m.2` to Q5_0 marker `2.0.0-q5_0.2`. Full coordinates, verified GGUF hashes, exact record
hashes and per-input token counts are in every result. Maximum input length is within model context.

Measured source `dbc4a79473936a09da4556bed7e427d0266a85b4` is preserved at
`refs/records/2026-12-30-recipe-rebuild`. The [protocol](PROTOCOL.md) was committed before model
execution. The [host amendment](AMENDMENT-ci-host.md) retains the path from failed macOS readiness
to one standard Ubuntu CI host; the workload and >=90% idle gate stayed unchanged. All three
replicates and the preceding control ran on that same host: four visible AMD EPYC 9V74 CPUs,
about 16 GiB RAM, 4 GiB JVM heap, two model threads. Exact JVM, hardware and runtime hashes are
retained. These are descriptive ephemeral-CI component costs, not deployment latency promises.

Successful run: https://github.com/integrallis/memory/actions/runs/52727783175.
`raw/control` is correctness only; its timing is not pooled into the qualification. `raw/measured`
retains every replicate and readiness window. `attempts` retains both failed local preflights and
earlier CI failures: the first could not find the dataset, the second passed correctness but never
reached timing because readiness failed. No failed or interrupted outcome is discarded.
Published evidence excludes durable stores containing corpus text. `publication.json` binds
original and home-redacted bytes. Full external artifacts remain in the audit workspace.

`python3 summarize.py` verifies hashes, immutable protocol, model/input identity, preflights,
complete controls and cost arithmetic, then regenerates `summary.json` and `table.md` byte for byte.
The vector comparison checks every coordinate within absolute tolerance 1e-6 against a fresh B-only
store, in the same runtime; this is a rebuild oracle, not independent embedding-model qualification.
Existing `EmbeddingRecipeRebuildTest` and `EmbeddingRecipeConfigTest` exercise the server's actual
rebuild path and reporting. `RecipeRebuildSweepTest` checks missing, malformed and changed vectors.

The documented operator path and `/api/v1/config` recipe reporting are unchanged. This completes
#34's missing measured-scope evidence; it does not silently migrate collections or change defaults.
