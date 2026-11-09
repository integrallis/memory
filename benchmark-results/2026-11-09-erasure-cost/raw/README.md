# Raw artifacts

| directory | what it is | may be cited for |
|---|---|---|
| `smoke-laptop-draft1/` | the first pilot, on the development laptop, with the draft design (three background threads at 10 Hz, no probes) | the byte counts that changed the design (README, "Changes after the pilot"); its timings are not results |
| `smoke-laptop/` | the pilot of the frozen design, on the development laptop, tier `smoke` | proof that the harness runs end to end, and the inputs to `PROJECTION.md`; its timings are not results |
| `box/` | the measured run (not yet run) | the result |

Every `machine.txt` names the commit and jar hashes it ran (`--- bundle`). Laptop timings are
smoke only: the laptop is a shared development machine and no number from it is reported as a
measurement.
