# Raw artifacts

| directory | what it is | may be cited for |
|---|---|---|
| `smoke-laptop-draft1/` | first pilot of the superseded inline design (#325 as first written), development laptop, three background threads at 10 Hz, no probes | the byte counts that changed the design (README, "What the pilots showed"); its timings are not results |
| `smoke-laptop-inline/` | pilot of the frozen inline design, laptop, both arms (`rewrite` = #325 inline) | history, and inputs to `PROJECTION.md`; timings are not results |
| `smoke-laptop-purge/` | pilot of the asynchronous protocol before its branch existed (`purge-smoke`); the candidate arm is #325 inline with `Memory#reindexAll` standing in for the purge call | inputs to `PROJECTION.md`; it measures no purge |
| `smoke-laptop-async/` | `purge-smoke` against the first async-purge branch (`fix/317-erase-async-purge`, #346, closed), `PURGE_CALL=Memory#purgePending`; commits in its `machine.txt` | proof that the real purge entry point, the hide check and the residue scan work end to end (candidate residue 0, 22 of 22 hidden at once); its timings are not results |
| `smoke-laptop-async-r2/` | `purge-smoke` against `fix/317-erase-async-purge-r2` (#348, superseded by r3; the purge rebuilt on main with the #338 lock fix), baseline main at `8a287c78`, `PURGE_CALL=Memory#purgePending` | the harness check for the candidate the measured run targets: candidate residue 0, 22 of 22 hidden at once, no failed purge or operation; its timings are not results |
| `smoke-laptop-async-r3/` | `purge-smoke` against `fix/317-erase-async-purge-r3` (#353, superseded by r5) with the 2026-11-09 amendment (erase calls during the pass), baseline main at `67386e2c`, `PURGE_CALL=Memory#purgePending` | the harness check for the r3 candidate: residue 0 after the drain, 22 of 22 hides and 4 of 4 during-pass erase calls hidden at once, no failures; its timings are not results |
| `smoke-laptop-async-r5/` | `purge-smoke` against `fix/317-erase-async-purge-r5` (#365, head `307048c2`) with the amendment, baseline main at `7425ebfe`, `PURGE_CALL=Memory#purgePending` | the harness check for the candidate the measured run targets: residue 0 after the drain, 22 of 22 hides and 14 of 14 during-pass erase calls hidden at once, no failures; `erasure_api` in `run.json` records r5's certificate fields, purge window (PT24H) and `repairAsWriter`; its timings are not results |
| `box/` | the measured run (not yet run) | the result |

Every `machine.txt` names the commits and jar hashes it ran (`--- bundle`). Laptop timings are
smoke only and no number from them is reported as a measurement.
