# Raw artifacts

| directory | what it is | may be cited for |
|---|---|---|
| `smoke-laptop-draft1/` | first pilot of the superseded inline design (#325 as first written), development laptop, three background threads at 10 Hz, no probes | the byte counts that changed the design (README, "What the pilots showed"); its timings are not results |
| `smoke-laptop-inline/` | pilot of the frozen inline design, laptop, both arms (`rewrite` = #325 inline) | history, and inputs to `PROJECTION.md`; timings are not results |
| `smoke-laptop-purge/` | pilot of the asynchronous protocol before its branch existed (`purge-smoke`); the candidate arm is #325 inline with `Memory#reindexAll` standing in for the purge call | inputs to `PROJECTION.md`; it measures no purge |
| `smoke-laptop-async/` | `purge-smoke` against the real async-purge branch (`fix/317-erase-async-purge`), `PURGE_CALL=Memory#purgePending`; commits in its `machine.txt` | proof that the real purge entry point, the hide check and the residue scan work end to end (candidate residue 0, 22 of 22 hidden at once); its timings are not results |
| `box/` | the measured run (not yet run) | the result |

Every `machine.txt` names the commits and jar hashes it ran (`--- bundle`). Laptop timings are
smoke only and no number from them is reported as a measurement.
