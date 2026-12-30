# Occupancy quota reader study: incomplete

The separately preregistered Qwen3 1.7B attempt used source
`2083f9f045b2659b4b405ee99eb54891ebe26a9c` and began at 2026-12-30 13:40:34 UTC.
It stopped around the fixed 3.5-hour execution ceiling. Only replica one's clean arm
(100 answers) and part of its quota-off arm (46 answers) completed. The quota and
unmarked controls, and replicas two and three, did not run. **This does not qualify #390.**
No accuracy, quota efficacy, latency or default recommendation follows from this attempt.
No reduced population, automatic retry or deadline extension was performed.

The retained failure is `reader did not stop cleanly`: forced reader cleanup masked the
exception that triggered unwinding. The logs therefore do not establish that primary
exception. The driver now preserves it and attaches cleanup errors as notes. Regressions
reproduce the masking before the fix, preserve the execution error afterwards, and still
fail when cleanup is the sole error. This correction does not alter the frozen failed run.

`failed-qwen17-1/` contains the original source/runtime/fixture receipt and status, reader
identity, progress log, an opaque completion ledger and hashes of every external attempt
file. Native passages, full requests, responses, admissions and stores remain in the
operator's audit artifacts. The ledger records each raw answer-row digest; it does not
allow answer rescoring without those external files. The generated incomplete summary
reconciles progress IDs with the ledger and checks the retained receipts. It deliberately
produces no quality score. A public completed study will need full independently rescorable
observations and every gate in the unchanged protocol.

The original Qwen3 0.6B synthetic screen and the separate 1.7B candidate's startup-check
correction are described in the amendments. Those constructed checks are functional
controls, not published-population qualification.

```sh
python3 benchmark-results/2026-12-30-occupancy-reader/regenerate.py
cd memory-bench/harness
python3 -m unittest test_occupancy_reader test_principal_poisoning
```
