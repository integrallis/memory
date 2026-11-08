# Reproduce

No special hardware, no model, no network once the dataset is cached.

Re-derive the tables from the committed raw artifact:

```bash
python3 benchmark-results/2026-11-08-x1-partition-vs-global/summarize.py          # rewrites summary.md
python3 benchmark-results/2026-11-08-x1-partition-vs-global/summarize.py --check  # fails if stale
```

Re-run the experiment (writes `raw/result.json` and `raw/machine.txt`):

```bash
benchmark-results/2026-11-08-x1-partition-vs-global/run.sh
```

`run.sh` pins `datasets==5.1.0`, `PYTHONHASHSEED=0` and dataset revision
`7ea066982b140a19337e17e60d45d4076e042faf`. If the dataset is not in the local Hugging Face cache,
unset `HF_DATASETS_OFFLINE` once to download it (public). The run is deterministic: a second run
must produce a byte-identical `raw/result.json`.
