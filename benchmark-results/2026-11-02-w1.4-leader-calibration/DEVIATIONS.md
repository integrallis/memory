# Deviations from MemPalace's own setup

Every way in which the calibration and comparison runs here differ from the leader's published
configuration, recorded as found. Format after `exp004_competitor`.

| # | upstream | here | why | effect on the comparison |
|---|---|---|---|---|
| D1 | `benchmarks/longmemeval_bench.py` run in the repository's own `uv` environment | `memory-bench/harness/mempalace_raw_retrieval.py`, our re-implementation of `build_palace_and_retrieve()` (session granularity) and `evaluate_retrieval()`, read at source, using the same library (`chromadb`, pinned to the range the upstream `pyproject.toml` allows) | executing the external repository's code was refused by the operator's tooling policy on 2026-11-02 (the first `uv sync` + run attempt); the policy does not refuse our own code against a PyPI library | none if the per-question top-5 sets agree with the committed file; the comparison is the calibration |
| D2 | ChromaDB version at their run date (2026-04-14; the repo pins `>=1.5.4,<2`) | the version `uv pip install` resolves inside that range on 2026-11-02 | no lockfile for the benchmark path is committed upstream | the default embedding function and HNSW defaults may differ between minor versions; any ranking difference shows up in the per-question comparison |
| D3 | MemPalace's reader-free protocol (retrieval recall only) | our judged arm reads its retrieval with the LongMemEval reading prompt, reader `gpt-4o-mini-2024-07-18`, judge `gpt-4o-2024-08-06`, floor 5.80 | the leader publishes no judged number; the comparison with E112 must be under one protocol | this is the point of W1.4, not a deviation to minimise |
| D4 | k = 5 sessions (their R@5 headline) | k = 5 and k = 10 sessions | the budget each reader sees is printed beside the number | E112 read 50 turns expanded to rounds; five sessions is of the same order, ten is roughly double. Measured budgets (mean reader history tokens over 500 questions): k=5 13,568; k=10 25,952; E112 25,501 — k=10 is the budget-matched row. |
