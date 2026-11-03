# W2.8 (#20): OKF export of a real scope, validated

**Question.** Does a scope built from published benchmark data export as an OKF v0.2 bundle that
passes `okf validate --strict --drift`?

**Run.** `./gradlew :memory-bench:okfExportCheck --args="<out>/result.json <longmemeval-s.json> 1000"`:
- stores the first 1,000 distinct LongMemEval-S turns in file order, one episodic record per turn,
  authority `IMPORT`
- exports the scope with `OkfExport.exportScope`
- validates the bundle with `OkfValidator`, the port of `okf validate --strict --drift` from
  `okf-agent-memory` at `d0139dc`

**Data.** `memory-datasets/cache/longmemeval-s.json`, sha256
`d6f21ea9d60a0d56f34a05b609c79c88a451d2ae03597821ea3d5a9678c3a442`.

**Result (`result.json`).**
- 1,000 records exported as 1,002 files: 1,000 concepts, the `MEMORY.md` index concept and the root
  `index.md`.
- 0 errors, 0 warnings, 0 gate findings, 0 broken links, 0 orphans; declared version `0.2`.

**What this does not show.**
- The `okf` binary itself was not run. Building and executing the third-party tool waits on the
  owner's go-ahead, so this is conformance to the port, which holds every rule it relies on to a
  broken copy in `ProjectionFormatTest`.
- No timing was measured; this is a conformance check, not a benchmark.
