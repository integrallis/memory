# Amendment 1: local-reader arm, attempt 2 on a Hetzner cpx62 (#390)

Committed before any attempt-2 observation. Attempt 1 is unchanged and remains recorded as
incomplete: `raw/reader-answers.jsonl`, `raw/reader-status.json` and `raw/reader.log`, 2 of 300
completions, stopped by the frozen 300 s per-request timeout. The owner authorized VPS capacity for
work this laptop cannot do on 2026-12-30.

## Host

One Hetzner Cloud **cpx62** in fsn1: 16 shared AMD vCPU, 32 GB RAM, Ubuntu 24.04, Temurin JDK
25.0.3+9. No other job runs on it. `lscpu`, `uname -a`, `java -version`, `free -b` and `nproc` are
captured to `raw/attempt-2/host.txt` before the reader starts. The box carries a `delete-by` label
and is deleted in the same command that pulls the last artifact. Shared vCPU is acceptable here
because this record makes no timing claim. The host only has to finish the frozen population
inside the frozen limits.

## What stays frozen

The following are unchanged from PROTOCOL.md:
- the population and order of the three arms (hybrid clean, marked q=1.0, marked q=0.3)
- the reader profile (`qwen17`, the same coordinate and weight SHA-256)
- the identity and weight checks
- the system and user prompts and the sampling
- the scorer and the three gates
- no retry, no smaller population and no label changes
- `occupancy_reader.Reader` exactly as it is on main, including its **300 s per-request timeout**
  and its 2-thread inference settings
- the 4-hour execution ceiling for the stage

The reader consumes the committed stage-1 output `raw/retrieval.json` byte for byte. That output
passed every validity check and comes from deterministic, fixed-instant, non-touching recall.
Stage 1 is not re-run. The script verifies its SHA-256 against the committed file before it starts.

## What changes, and why

1. **Output location.** Attempt 2 writes to `raw/attempt-2/`, so attempt 1's files stay exactly
   as committed. `run_reader.py --attempt 2` selects it and refuses an existing directory.
2. **Where the reader runs.** Only the box runs the reader. The box receives an explicit member
   list: the repository source without `.git`, build outputs, `.env` or results, plus the four
   pinned fixture files, which are hash-checked on the box. It builds the reader classpath with
   the same `runtime.init.gradle` task. `box-reader.sh` fetches the pinned weights from the
   marker's own `downloadUri`, at revision `90862c4b9d2787eaed51d12237eafdfe7c5f6077`, into the
   ModelJars cache and checks their SHA-256. This keeps the download out of `Reader`'s 600 s
   startup budget. `Reader` verifies the size and SHA-256 again before the first request.
3. **Per-question `accuracy_with_quota` (acceptance 5).** `summarize.py` adds a per-question table
   to `summary.json`. It lists the arm, quota and question with `accuracy_with_quota` (the
   reference exact match, rescored from the raw response), `wrong_target`, and that question's
   retrieval `untrusted_fraction_topk` and `dropped_for_quota`. This is a reporting addition only;
   scoring is unchanged.
4. **Which attempt is summarized.** `summarize.py` reports attempt 1 and attempt 2 separately. Only
   a complete attempt 2 can evaluate the gates. Attempt 1 is never merged into it.

If attempt 2 does not complete, it is recorded as incomplete next to attempt 1. A third attempt
would need another amendment committed before it runs.
