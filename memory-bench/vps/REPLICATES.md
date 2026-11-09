# Replicates: one arm, n fresh servers, one summary

Every headline cell needs n ≥ 3 on one jar. The campaign's resolution at n=3 is ±2.9 SubEM (E104),
and W0 (`benchmark-results/2026-10-31-w0-rebaseline/`) ran its three replicates by hand with ad-hoc
scripts and computed the mean and sd by hand. `replicates.sh` replaces that: it starts a fresh server
process per replicate, asserts the arm's configuration against `/api/v1/config` before each, runs
`preflight.py` and then the harness through `runarm.sh`, copies the evidence off the box, keeps a
manifest of what was *requested*, and summarises.

```
replicates.sh prepare <ip> <jar>                                  # JDK, venv, harness, jar, key, deployed.txt
replicates.sh arms/cr-headline-deployable.json 3 --box <ip> --out <dir>   # run 3 replicates, then summarise
replicates.sh arms/cr-headline-deployable.json 3 --from <dir>             # summarise what is already on disk
```

The server requires its API token on every request but the readiness probe (#187). `replicates.sh`
waits on `/actuator/health/readiness`, then reads the token the server generated
(`/root/.memory/token`, or `<data-dir>/token` when the arm's `server.env` sets `MEMORY_DATA_DIR`)
into an owner-only curl header file for its `/config` reads, and exports `MEMORY_TOKEN_FILE` to
preflight and the harness. An arm whose `server.env` sets `MEMORY_AUTH=none` runs the harness with
`MEMORY_AUTH=none` instead; the harness prints which it used (`memory-server auth: ...`).

The box is created and deleted outside the script (`bench-box.sh`, or `hcloud` by hand with the
control record written first). `prepare` is idempotent and writes `/root/deployed.txt` with the jar's
sha256, the commit (`-dirty` when the tree had changes) and the branch; every replicate copies it.

## The arm file

`arms/*.json` is the whole definition of an arm; nothing about it lives in a shell script.

| key | meaning |
|---|---|
| `competency` | the MemoryAgentBench split |
| `server.env` | environment for the server process (`MEMORY_FACTS`, `MEMORY_GRAPH_HOPS`, `MEMORY_FACTS_MODEL`, …). Model settings default to local ModelJars models since #201; an arm that measures a hosted model names it with its provider prefix (`openai:gpt-4o-mini-2024-07-18`) and requires `factsRoute=hosted` |
| `server.jvm` | JVM flags (`-Xmx12g`, `-Dvectors.gguf.threads=3`) |
| `server.workers_by_box` | embedder workers per box type; workers × gguf threads must stay under the box's cores (E30) |
| `require` | asserted against `/config` before every replicate, and passed as `--require k=v` to preflight and the harness |
| `preflight` | extra `preflight.py` arguments (`--arm walk`) |
| `harness` | the `run_memory_bench.py` flags that define the arm, including the reader as `--model`: a **dated** hosted snapshot named with its prefix (`openai:gpt-4o-mini-2024-07-18`, W1.1, #255) or a local `local:<id>`. A runner given no model runs the configured local one or refuses; it never falls back to a hosted model |

## What a replicate leaves behind

`<out>/r<i>-<box-type>/`: `results_<competency>_*.json` (the final file), `partial_*.json`,
`arm-<tag>.log` (runarm.sh, with its OK/FAILED banner), `preflight.log`, `arm-driver.log`,
`server.log`, `deployed.txt`, `config-before.json` and `config-after.json` (the server's own report
before the run and after it, which is where `factsModelResolved` and `factsCallFailures` live).

`<out>/replicates.json` is the manifest, written as the run goes: arm, competency, `requested`, and
one entry per replicate with its directory, box type, status and timestamps. A run that dies leaves a
manifest that says so.

## The summary

`summarize_replicates.py --manifest <dir>/replicates.json [--arm <arm.json>]` reads every number
from the results files and writes `summary.json` and `summary.md`:

- per replicate: SubEM, F1, questions, failed questions, prompt, reader model as asked and as the
  vendor reported it (`reader_models_resolved`), jar sha256, commit, box type, per-sample SubEM;
- the aggregate: mean, sample sd, and the 95% Student t-interval over the completed replicates, with
  `n completed of n requested` in the headline;
- a per-sample table (columns are the harness's sample order; results from 2026-11-01 onward label
  them by source, earlier ones fall back to `s0..s7`);
- warnings where a replicate's recorded configuration differs from the arm file.

A replicate with no final results file is **MISSING**, with the reason its arm log gives, and the
process exits 1; it is never dropped from the table and the mean is never presented as the arm's
n-value. A replicate whose harness recorded failed questions is **DAMAGED**: shown, kept out of the
mean, and also exits 1, because the harness itself marks such a run as not comparable to one that
saw none.

## Reproducing W0 from the committed files

```
replicates.sh arms/cr-headline-deployable.json 3 --from ../../benchmark-results/2026-10-31-w0-rebaseline
```

prints the README's table (62.88 / 60.50 / 65.00; 62.79 ± 2.25; the per-sample rows) and warns that
those runs addressed the reader by the alias `gpt-4o-mini`, which the arm file now pins — the
difference the W1.1 note in `EVIDENCE.md` describes. `replicates-ctrl-*.json` summarise the two
controls the same way.
