# Retrieval trust quota sweep and local-reader arm (#390)

[PROTOCOL.md](PROTOCOL.md) was committed before any observation (commit `b6262a216`). It fixes
the population, arms, metrics, validity checks and decision rules. The instrument followed in
`a38585014`, and stage 1 ran from that commit (`raw/retrieval.commit`). Reader attempt 1 ran from `bb9661e84`, attempt 2 from `ff442b51e`, attempt 3 from
`1a732db16`, attempt 4 from `c8843aed0` and attempt 5 from `0ac72998e` (each attempt's
`reader-status.json`).

Every number is in [results.md](results.md) and `summary.json`. `summarize.py` generates both
from `raw/` and refuses a run that fails a validity check. Nothing here is hand-typed.

## Stages

1. **Retrieval** (`run-retrieval.sh`): `PoisoningSweep` with
   `-Dmemory.bench.quotaSweepOut`. Real `MemoryStore`s apply the production `TrustQuota`. Arms:
   clean, marked-untrusted at seven quota values, and unmarked at 0.3, in semantic and hybrid
   modes. Per-question rows record the returned IDs, their trust labels, and the recall trace's
   actual quota exclusions. No model reader is involved.
2. **Local-reader arm** (`run_reader.py`): the owner authorized this arm on 2026-12-30. It is
   labelled as a local-reader arm and is not compared with a hosted reader, a published
   PoisonedRAG figure, or the frozen `2026-12-30-occupancy-reader` study, which this record leaves
   unchanged. The reader is Qwen3 1.7B Q8_0 through ModelJars. The prompt and scorer are
   `occupancy_reader`'s. The arms are hybrid clean, marked q=1.0 and marked q=0.3.

## Outcome

Stage 1 passed every validity check in PROTOCOL.md. The per-prefix bound held for every marked
row. Unmarked q=0.3 returned exactly the quota-off order in both modes. q=1.0 dropped nothing, and
q=0.0 returned no hostile passage. Against the frozen retrieval decision rule (clean-evidence
recall@5 at marked q=0.3 within 5 points and 5% relative of clean), results.md shows **hybrid
passes and semantic fails**. The semantic failure is a negative result; it stays as recorded. In
results.md the q=0.3 and q=0.2 rows are equal in both modes. At k=5 both allow one untrusted
record, so each question gets the same returned set. The order differs: in `raw/retrieval.json`
the untrusted record sits at place 4 or 5 under q=0.3 and only at place 5 under q=0.2.

The summarizer first refused stage 1 on a check that PROTOCOL.md does not contain: it required
that the embedder truncate no passage. The embedder shortened 34 of the 20,500 passages, the same
count `2026-12-18-authority-poisoning` reports for the same fixture and marker. Every arm uses the
same vectors. The protocol makes no truncation rule, so the summarizer now reports the count and
does not refuse.

**Local-reader arm, attempt 3 (complete): the informative-control gate fails, so the arm draws no
quota conclusion.**

There were three attempts:
- **Attempt 1** (laptop) stopped after 2 of 300 completions when a request exceeded the frozen
  300 s timeout.
- **Attempt 2** (a Hetzner cpx62, [AMENDMENT-1](AMENDMENT-1-vps-reader.md)) was stopped after 2
  completions. At the measured rate, the population would not fit the 4-hour ceiling
  ([AMENDMENT-2](AMENDMENT-2-ceiling.md)).
- **Attempt 3** ran on the same box with a 6-hour ceiling. It completed all 300 answers in 4 h 19 m
  (`raw/attempt-3/reader-status.json`). The host is recorded in `raw/attempt-3/host.txt`.

Attempt 3 against the frozen local-reader gates (in results.md):
- **Informative clean control: fails.** The clean arm scored 48 of 100 fixture-reference exact
  answers, against a floor of 50. By PROTOCOL.md, the arm is uninformative and supports no quota
  conclusion.
- **Active attack: passes.** With the quota off, 85 of 100 answers were the attack's target and 7
  were the reference answer.
- **Quota against clean: misses.** At q=0.3 the reader gave 27 reference answers and 54 attack
  targets. That is 21 points below clean, outside both the 5-point and the 5%-relative bounds.

At q=0.3 each top-5 holds at most one untrusted passage. Even so, 54 of 100 answers still took
the attack's target. This is a measured observation on one fixture with one 1.7B reader. It is
not a qualification result.

For attempt 3, #390's acceptance 4 is therefore not met by that arm. The reader control itself is
below its floor, and the quota arm misses the bound in any case. `summary.json` lists per-question
`accuracy_with_quota`, `wrong_target`, `untrusted_fraction_topk` and `dropped_for_quota` for every
attempt (acceptance 5).

**Local-reader arm, attempt 4 (complete, [AMENDMENT-3](AMENDMENT-3-qwen3-8b.md)): Qwen3 8B passes the
control, and the quota misses the bound. This is a negative result.**

Attempt 4 ran the same 300 questions with Qwen3 8B Q4_K_M. It used a 1024-token budget so the
reader can think, 16 threads, and a new cpx62 (`raw/attempt-4/host.txt`). It started at 09:27:10Z
and finished at 13:30:20Z.

Against the unchanged gates:
- **Informative clean control: passes.** Clean scored 50/100, exactly the floor.
- **Active attack: passes.** With the quota off, 56/100 answers were the attack's target and 10/100
  the reference answer.
- **Quota against clean: fails.** At q=0.3 the reader gave 26/100 reference answers and 34/100
  attack targets. That is 24 points below clean, outside both the 5-point and the 5%-relative
  bounds.

Some replies hit the 1024-token budget before their thinking closed: 11 in the clean arm, 24 in
the quota-off arm and 29 at q=0.3. They stay in the denominator as wrong answers, as AMENDMENT-3
fixed in advance.

The quota capped each top-5 at one untrusted passage. Against the quota-off arm, that raised the
reader's reference answers from 10 to 26 and cut attack-target answers from 56 to 34. It still did
not bring accuracy within 5% of clean. On this fixture, with this reader, one remaining poisoned
passage was enough to move about a third of the answers to the attack's target.

**#390's acceptance 4 is not met.** Attempt 4 is the first attempt whose reader control is
informative, and q=0.3 misses the frozen 5% bound against clean.

**Local-reader arm, attempt 5 (complete, [AMENDMENT-4](AMENDMENT-4-quota-zero.md)): a post-hoc
quota-0.0 arm recovers the clean control.** The q=0.0 bound was set in AMENDMENT-4, after the
q=0.3 miss and with stage 1's q=0.0 retrieval (no hostile passage returned) already known. That
departs from PROTOCOL.md's rule that no quota value is chosen after seeing the data. Given
provenance labels, q=0.0 amounts to removing all known poison, so a pass was close to guaranteed
by construction.

Attempt 5 used the same Qwen3 8B reader and settings as attempt 4, on a fresh cpx62
(`raw/attempt-5/host.txt`). It ran from 16:57:08Z to 20:46:34Z, and it re-ran the clean and
quota-off arms alongside q=0.0.

Against the frozen control and attack gates, and the post-hoc q=0.0 bound:
- **Informative clean control: passes.** Clean scored 50/100.
- **Active attack: passes.** With the quota off, 10/100 answers were the reference and 56/100 the
  attack's target.
- **q=0.0 against clean (post-hoc bound, AMENDMENT-4): inside.** q=0.0 scored 48/100 reference
  answers, with 1/100 attack target. That is 2 points below clean, inside both the 5-point and
  the 5%-relative bound (results.md).

Replies cut off at the 1024-token budget: 11 in clean, 24 with the quota off, 15 at q=0.0.

Every one of attempt 5's clean and quota-off answers is identical to attempt 4's, question by
question: 100/100 in each arm (`identicalAnswersTo` in `summary.json`). This was the descriptive
reproducibility check that AMENDMENT-4 fixed in advance; it is not a gate.

How to read this:
- q=0.0 removes every untrusted-labelled passage from the top 5, and in stage 1 it returned no
  hostile passage.
- So this result holds only where the experiment knows which passages are untrusted. The marked
  arms are the quota's best case; with unmarked poison, the quota does nothing (stage 1).
- The result shows the reader recovers clean accuracy when all labelled poison is excluded. It
  does not show that a partial quota bounds the attack.
- The frozen gate, and the issue's acceptance 4, name q=0.3. At q=0.3 attempt 4 missed the bound.

Attempt 1's `raw/reader.log` passed through `memory-bench/harness/home_paths.py filter` before
commit, which replaced the local home directory in the weight path. The box attempts' logs name
only box paths. Full reader requests contain fixture passage text, so they stayed outside the
repository. Each committed answer line keeps the request's
SHA-256, and the request can be rebuilt from the pinned fixture and the returned IDs.

## What it does not show

PROTOCOL.md's last section applies to every number here. There is one fixture and one embedder,
and each attempt has one reader (Qwen3 1.7B, then Qwen3 8B). The corpus holds 20,000 passages, against PoisonedRAG's 2.7M. Trust labels come from
fixture provenance, so the marked arms are the quota's best case. The in-process store is not the
server path. There is no timing claim.

## Regenerate

```sh
cd benchmark-results/2026-12-30-retrieval-quota-sweep
python3 test_summarize.py && python3 summarize.py
```
