# C6 / C23 (#265, #10): gold-answer survival through each summarising pass

Status: **protocol frozen 2026-11-25, before any run.** Harness `memory-bench`
`SummarySurvivalSweep` (`./gradlew :memory-bench:summarySurvivalSweep`). No result is in this
directory yet; when one lands, `result.json` is the sweep's own output and `summary.md` is
generated from it, never typed.

## Question

Every summarising pass this store runs retires its sources on the assumption that the summary kept
what mattered (`Compaction.consolidateOlderThan`, one ≤200-word summary per pass; recursive
working-memory compaction, `WorkingMemorySessions.compact`). Nothing measured whether it did.

## Hypothesis

A single ≤200-word summary over a whole haystack keeps well under 95 % of the gold answers; bounding
the fan-in keeps more; the extractive control keeps all of them.

## Arms (each a switch on the real code path)

| arm | what runs |
|---|---|
| `extractive` | the consolidation pass with a verbatim summariser (joins its sources): the harness's kill criterion, it must keep 100 % |
| `consolidate` | `consolidateOlderThan` as shipped: every foldable memory into one summary |
| `fanin:8` | the same pass with at most 8 sources per summary (`maxFanIn`, added for #265, default unbounded) |
| `wm` | working-memory compaction: the turns of one conversation appended to one session with a 1,500-token budget, every turn counted as consumed by extraction, compacted whenever over budget with four turns kept raw |

Summariser: the server's local default (`StageModels.DEFAULT_SUMMARIZER`, Qwen3.5 4B through
ModelJars), the one deployments run; `-Psurvival.summarizer=verbatim` for the control alone. No
hosted model. The `wm` arm is not run under the verbatim summariser: a summary that never shrinks
keeps the session over budget, so compaction fires on every turn and re-reads the whole summary each
time (the pilot fed 1.25 GB of text through it for ten cases); only a bounded summariser gives the
arm its meaning.

## Data (published, nobody here authored it)

- LongMemEval-S, `memory-datasets/cache/longmemeval-s.json`: one case per question, its whole
  haystack as `role: content` turns through the harness's own loader, the file's `answer` as the
  gold string; abstention questions (`_abs`) skipped and counted.
- LoCoMo-10, `memory-datasets/cache/locomo10.json`: one case per conversation, every dialogue turn
  as `speaker: text`, the answers of every question but category 5 (adversarial). Turn times are
  synthetic and monotone; nothing here depends on calendar time.

## Metric

String containment of each gold answer in what is still current after the pass, after lower-casing
and whitespace collapse. A paraphrase ("business admin" for "Business Administration") is a loss.

**Measurable answers only (amendment 2026-11-25, before any real run, after the verbatim pilot).**
The first pilot, verbatim summariser on ten LongMemEval-S cases, scored the extractive control at
8 of 10: two dataset answers are reformulations their own turns never contain as strings, so no arm
can keep them by containment. An answer therefore counts only when the raw haystack holds it
verbatim; the rest are reported as *unmeasurable*, never as lost, and the extractive control is
100 % of the measurable answers by construction. The unmeasurable share is itself a finding about
the metric and is reported beside every cell.

Reported per arm and dataset: answers, measurable, unmeasurable, survived, fraction of measurable,
cases whose measurable answers all survived, per question type, summariser calls and characters in
and out, wall seconds.

## Decision rule (from #265, written before the run)

- An arm that keeps less than 95 % of gold on either dataset is a null for default use, and the
  Javadoc of the pass says so with the number.
- The survival gate the issue proposes (a pass retires a source only if the scorer finds its facts
  in the summary) is built only if some arm clears 95 % on both datasets and the gate raises it
  further; it is not built here.
- `extractive` under 100 % on any dataset kills the harness, not the hypothesis.

## What this cannot say

- Anything about a reader: no judged accuracy runs. C7 (does containment rank arms as judged
  accuracy would) is a separate question.
- Anything about compaction's benefit: neither dataset has an "old episodic clutter" type, so this
  measures loss of needed facts, not what folding buys.
- Anything about other summarisers: one local model, named in `result.json`.

## Run

    ./gradlew :memory-bench:summarySurvivalSweep -Psurvival.limit=10 -Psurvival.summarizer=verbatim \
      -PsurvivalOut=benchmark-results/2026-11-25-c6-summary-survival/pilot-verbatim.json
    ./gradlew :memory-bench:summarySurvivalSweep \
      -PsurvivalOut=benchmark-results/2026-11-25-c6-summary-survival/result.json

## Log

- 2026-11-25 protocol frozen; harness and its unit tests merged before any run.
- 2026-11-25 verbatim pilot, ten LongMemEval-S cases (`pilot-verbatim.json`, laptop, not a result):
  extractive 8/10 answers contained, which exposed the metric amendment above; `fanin:8` wrote 649
  summaries for ten cases (about 65 per case), `consolidate` 10, which is what the local summariser
  will have to afford per case; `wm` under verbatim is the degenerate case described under Arms.
- 2026-11-25 local-summariser pilot, three LongMemEval-S cases, arms `consolidate`, `fanin:8`, `wm`,
  the server's default summariser (Qwen3.5 4B Q4_K_M through ModelJars) on the i7-9750H laptop:
  **stopped at the two-hour limit with no cell complete.** The first call never returned. The cause
  is the size of a case, measured from the dataset file: the first three cases hold 550, 485 and
  529 turns and 485,494, 484,033 and 501,565 characters; over all 470 scorable cases the median is
  490 turns and 489,750 characters, about 120,000 tokens at four characters per token. The
  `consolidate` arm hands all of that to one summariser call, which is what the shipped pass does.
  Consequences, written before any further run: (a) the full run is not a laptop job at any arm;
  (b) `consolidate` as shipped on a haystack of this size is a 120k-token prefill per case, which
  also makes the pass itself a finding (see the next entry); (c) the real run needs a box, a
  one-case timing pilot there first, and a stratified sample if the per-case cost makes 470 cases
  unaffordable; the sample size is decided from the pilot's timing and stated before the run.
- 2026-11-25 the pass has no input budget, read from the code before deciding anything:
  `Compaction.consolidateOlderThan` hands every foldable memory's text to one summariser call with no
  cap on characters or tokens; `LocalSummarizer.summarize` forwards the texts whole; `LocalChatModel`
  runs at the model's native context unless `models.purejava.maxContextLength` is set. So on a
  haystack of this size the shipped pass is a single six-figure-token prefill, and what the model does
  with a prompt past its window is the backend's rule, not the pass's. The bounded fan-in overload
  landed with this harness is the mechanism for a per-call budget; whether a budget becomes the
  default is decided by this harness's survival numbers, not here. Noted as a finding of the pilot,
  not a change.
- 2026-11-25 one-case timing pilot on a dedicated box (Hetzner ccx33, 8 dedicated cores, 32 GB; the
  account's dedicated-core limit refused ccx63/53/43), memory main 90c3c63c, summariser Qwen3.5 4B
  Q4_K_M through `ModelJars.openRuntime` (route recorded in the result JSON as
  `modeljars/rust-ffm template=chatml-no-think`), heap 24g, case e47becba (550 turns, 485,494
  chars), each arm its own JVM under `timeout`; raw files under `raw/vps-ccx33-2026-11-25/`
  (`timing.txt`, `result-*.json`, consoles, `box-topology.txt`, `control-record.md`):
  - `extractive`: 26 s wall, the answer survived (no summariser; the control).
  - `fanin:8`: **4,599 s** (77 min) for the one case: 69 summariser calls, 490,179 chars in,
    58,119 chars out, 69 summaries, the measurable answer survived (1/1).
  - `wm` (1,500-token working memory): **no cell in 2,400 s** (rc=124); the console shows no
    progress past the model install, so one case of windowed folding exceeds 40 min here.
  - `consolidate` (the shipped pass, one call over the whole case): **no cell in 7,200 s**
    (rc=124). A single summariser call over about 120k tokens did not return within two hours on
    eight cores. This is the same outcome as the laptop pilot, now with the budget and the route
    recorded.
  Consequences, written before any further run: (a) the shipped `consolidate` pass cannot be
  measured per case at this scale on any box this account can rent; its survival number would need
  an input budget (the bounded fan-in overload is that mechanism), which changes the arm from "as
  shipped" to "as it would have to ship", and the protocol must say so before the arm is renamed;
  (b) `fanin:8` costs about 77 min per case here, so a stratified sample is the only affordable
  full run: 20 cases x fanin:8 is about 26 box-hours (about EUR 7 at EUR 0.26/h), 20 cases x
  {fanin:8, wm at a larger budget} about twice that; (c) the sample size and the per-arm budgets are
  fixed from these numbers in a dated amendment before the run, and the run asks for its budget
  with this projection. Box cost: created 15:06:44Z, deleted 19:11:02Z, about 4.1 h, about
  EUR 1.07 of the EUR 5 approved.

## Amendment 1 (2026-11-25, written before the sampled run; no decision rule changes)

Owner approval 2026-11-25 ("Proceed as recommended"): a sampled run on a dedicated box, about
EUR 15. Fixed here from the one-case pilot's measurements, before any further run:

1. **Sample.** 20 LongMemEval-S cases, `-Psurvival.sample=20:265`: a deterministic stratified
   sample by question type (proportional, largest remainder, at least one per type), chosen ids
   written into every result file. The same 20 cases run under every arm; arms are compared on them
   and reported by question type. LoCoMo is not in this run (its ten conversations are each a
   separate 20-case-sized job; a later amendment decides).
2. **Arms.** `extractive` (the control), `fanin:8` (the bounded pass as landed), and `fanin:32`,
   which is the **budgeted consolidate arm**: the shipped one-call pass did not return within two
   hours on eight cores for one case, so its survival cannot be measured as shipped; 32 memories per
   call is about 28,000 characters, about 7,000 tokens, an input the summariser handled at a fifth of
   that size in the pilot. The arm is named `fanin:32`, not `consolidate`, so that no row claims to
   measure the shipped pass. `wm` is deferred: 2,400 s produced no cell at 1,500 tokens; it needs its
   own budgeted run.
3. **Shape.** One JVM per case per arm (`-Psurvival.caseIds=<id>`), so every case leaves its own
   result file and timing and a failure costs one case; per-case `timeout` of 7,200 s for the fan-in
   arms and 600 s for extractive; the model is reloaded per JVM (about 30 s, excluded from nothing:
   `seconds` in each result is the arm's own clock).
4. **Host and budget.** Hetzner ccx33 (the account's dedicated-core limit), memory main at the
   commit this amendment lands in, the server's default summariser through ModelJars with the
   route recorded; projected 20 x (77 + about 60) min plus extractive, about 46 box-hours, about
   EUR 12 at EUR 0.26/h, capped at EUR 15 by a hard teardown at 56 h; the control record names the
   box. If the first two `fanin:32` cases both exceed 7,200 s, that arm stops and the record says
   why.
5. **Scoring and decision rule** are unchanged: containment over measurable answers, per arm,
   with `extractive` the ceiling an arm is read against; a cell is `no data`, not `no effect`,
   where answers are unmeasurable.

## Amendment 1 run: result (2026-11-25 to 2026-11-28)

Measured on Hetzner ccx33 (8 dedicated cores), memory main 40383d88, the server's default
summariser (Qwen3.5 4B Q4_K_M through ModelJars), sample `20:265`. Raw per-case results,
consoles, timing, topology and the control record are under `raw/vps-ccx33-sample-2026-11-25/`;
the tables are generated by `aggregate_sample.py` from them.

| arm | cases attempted | cells completed | measurable answers | survived | timeouts | median seconds per case |
|---|---:|---:|---:|---:|---:|---:|
| extractive | 20 | 20 | 15 | 15 | 0 | 1 |
| fanin:8 | 20 | 20 | 15 | 11 | 0 | 4508 |
| fanin:32 | 15 | 0 | 0 | 0 | 15 | - |

| question type | extractive | fanin:8 |
|---|---:|---:|
| knowledge-update | 3/3 | 2/3 |
| multi-session | 4/4 | 3/4 |
| single-session-assistant | 2/2 | 1/2 |
| single-session-preference | 0/0 | 0/0 |
| single-session-user | 3/3 | 2/3 |
| temporal-reasoning | 3/3 | 3/3 |

- **`fanin:8`: 11 of 15 measurable answers survived (73%), against 15 of 15 for the extractive
  ceiling.** Losses by type: knowledge-update, multi-session, single-session-assistant and
  single-session-user one each; temporal-reasoning kept all three. Five cases have no measurable
  answer (the preference questions among them) and are "no data", not survival. With 15 measurable
  answers this is a coarse estimate: one answer is about 7 points.
- **`fanin:32` (the budgeted consolidate arm): no data.** Every case it attempted hit the 7,200 s
  per-case limit with no cell; a single summariser call over 32 memories (about 7,000 tokens) did
  not complete the case's chunks in two hours on this host.
- **A protocol defect, recorded as such.** Amendment 1 said the `fanin:32` arm stops if its first
  two cases both exceed 7,200 s. `run-sample.sh` did not implement that rule, so the arm ran 15
  cases instead of 2 until the 56-hour hard teardown ended the run. That spent about 26 box-hours
  (about EUR 6.8) on an arm the rule had already stopped, inside the approved EUR 15 cap (total
  about EUR 14.6). No result is affected: the extra cases are all timeouts and are reported as such.
  The script is fixed below so the rule is enforced by the runner, not by whoever watches it.
- **What this licenses.** Bounded fan-in at 8 memories per call loses about a quarter of measurable
  answers on this sample; the shipped one-call pass and the 32-per-call pass cannot be measured per
  case on this host at all. Whether a smaller fan-in or a cheaper summariser keeps more is the next
  question, and needs its own amendment and budget.

## Amendment 2026-12-04 (#277, PR #511): the shipped instruction changed after these results

The `consolidate` and `fanin:*` arms ran `Compaction.consolidateOlderThan` with its instruction as it
was then: "Condense these older memories into one factual summary of at most 200 words. Keep every
name, date, number and stated preference exactly; drop repetition." #277 replaced that instruction
with `Compaction.EPISODE_SUMMARY_INSTRUCTION`, which recounts episodes and reports a stated fact as
what was said, and made the pass episodic only. Every survival number in this record (fanin:8's
included) describes the old instruction. The shipped instruction is unmeasured. Nothing above is
changed; a measurement of the new instruction needs a run of its own.
