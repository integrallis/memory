# Raw artifacts

| directory | what it is | may be cited for |
|---|---|---|
| `smoke-laptop-draft1/` | first pilot of the superseded inline design (#325 as first written), development laptop, three background threads at 10 Hz, no probes | the byte counts that changed the design (README, "What the pilots showed"); its timings are not results |
| `smoke-laptop-inline/` | pilot of the frozen inline design, laptop, both arms (`rewrite` = #325 inline) | history, and inputs to `PROJECTION.md`; timings are not results |
| `smoke-laptop-purge/` | pilot of the asynchronous design (`purge-smoke`), laptop; the candidate arm is #325 inline with `Memory#reindexAll` standing in for the purge call | proof that the purge harness runs end to end, and inputs to `PROJECTION.md`; it measures no purge |
| `box/` | the measured run (not yet run) | the result |

Every `machine.txt` names the commits and jar hashes it ran (`--- bundle`). Laptop timings are
smoke only and no number from them is reported as a measurement.
