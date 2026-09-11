# Working agreement — memory

The family-wide version of this lives at the root of the `java-ai` tree, which is not a repository;
this copy is committed so that it travels with the code and binds anyone working on it.

## Trust nothing until we have run the numbers ourselves

**Every claim is a hypothesis until it is reproduced on this harness.** Papers, including
state-of-the-art ones and including their ablations. Vendor and library documentation. Benchmark
leaderboards. Other systems' published comparisons. Our own earlier results, once the harness or
the data has moved. Anything recalled from memory rather than measured.

Self-reported scores are the weakest evidence there is. A system reporting its own number, under a
judge it chose, at a retrieval budget it chose, against competitors' figures lifted from those
competitors' own papers, has produced an ordering of press releases and not a measurement. A
sub-point margin between such numbers means nothing. When a comparison matters we re-run every arm
ourselves under one protocol, or we do not make the comparison.

**Say which it is.** In code comments, benchmark write-ups and commit messages, distinguish plainly
between *measured here*, *read in a paper*, and *believed*. Never let the second or third acquire
the tone of the first.

What "running the numbers" requires:

- **Published data nobody here authored.** A corpus we wrote scores our own assumptions back to us.
  `LabelledCorpus` is a smoke test that detects change; no default may be set from it.
- **More than one dataset.** On 2026-09-02 MuSiQue said, at n=200 and again at n=1000, that hybrid
  retrieval was worse than embeddings alone and should be deleted. HotpotQA and 2WikiMultihopQA
  said the opposite. One dataset, measured carefully, produced a confident wrong answer.
- **Per-component ablation.** A number for the whole pipeline says what the pipeline scores, never
  which stage earned it. Every stage must be switchable off, and every switch must be *observable*
  — a toggle that silently does nothing produces a measurement that reads "this stage doesn't
  matter" when the truth is "this stage never ran". `AblationTest` exists to enforce that.
- **The exact configuration recorded beside the result.** `RetrievalSettings.describe()` is part of
  the evidence, not a debugging aid.
- **Honest reporting of what the data cannot test.** A flat line from a dataset that cannot
  exercise a feature is "no data", not "no effect", and is written down as the former. The
  retrieval sets carry no timestamps, so they say nothing about recency or decay.

## Explore widely, and ask — however outlandish

The goal is state of the art, not a competent reimplementation. Surface every possibility found,
including from outside the domain; actively seek combinations and variations across papers and
adjacent fields; propose genuinely novel approaches, not only borrowings.

**Raise an idea no matter how outlandish it sounds.** Do not filter ideas out privately for seeming
impractical or unconventional. A weird idea raised costs a paragraph; a good weird idea
self-censored is lost silently and nobody learns it was there. Say plainly which part is
speculative and let it be judged.

Unorthodox is not unmeasured: an unconventional idea is spiked under the same evidence discipline
as a conventional one.

## Ported code cites the source it was read from

The base system and the reference repos exist to be **read, not recalled**. A survey or summary —
even an accurate one — is a lead, not a source: every ported behaviour lands only after the base
file itself has been inspected in-session, and `PORTING.md` records the file and lines. This rule
exists because it caught two real divergences on 2026-09-03 (a categorization hint wider than the
base's `SUPPORTED_TYPES`; a missing given-name grounding rule) in a port made from an accurate
summary. Parametric knowledge of "how these systems usually work" is not evidence about how this
one works.

## Verify effects, never declarations

Every expensive failure on this project has the same shape: a *declaration* was checked and the
*effect* was not.

- A property said `MEMORY_RERANK=true`, so the arm was a rerank arm. The jar had no reranker in it.
  Five hours and two thousand model calls compared a baseline against itself.
- `gradle.properties` said `vectorsVersion = 0.1.18`, so that is what we ran. Nothing referenced
  the property; the jar shipped whatever modeljars dragged in.
- `pgrep -f run_memory_bench` matched, so a benchmark was running. It matched a stale shell that
  merely quoted the script name, and a gate waited forever.
- Pool × threads ≤ physical cores was satisfied, so the box was sized right. The embedder's native
  threads spin-wait, and 800% of six cores went to doing nothing.

**So: assert the effect, from the thing itself, before spending anything.** Ask the running server
what it has (`/api/v1/config`), not the launch command. Read the artifact (`zipfile`, `jar tf`), not
the build file. Match a process by its executable, not by a string in somebody's command line.
Measure CPU and dump threads, do not infer load from what you believe is running.

## Nothing long-running starts unproven, and nothing long-running dies whole

Two rules, both bought with about ten hours.

**Prove it first.** A benchmark arm declares what it needs (`--require rerank=true`) and the harness
verifies it against the server before storing a single document. A build too old to answer is a
refusal, not a shrug — that case is exactly the one that happened. The check costs seconds; the
thing it guards costs hours.

**Contain the failure.** One timed-out request must not destroy an arm. Arms died on 2026-09-05
having completed three and four samples, and threw all of them away, because results were written
only at the end and one exception unwound everything. Checkpoint per sample; record a failed
question as a failure and continue; report the count beside the result so a damaged run cannot be
mistaken for a clean one.

## Test at the size the data actually has

Two quadratic defects were written on 2026-09-05 and neither existing test noticed, because every
fixture holds a handful of records where n² and n are indistinguishable. Fact extraction turns one
chunk into ~70 claims, so a 298-chunk sample is ~20,000 records in one segment — and code that was
fine on four entities timed out at 900 seconds.

`ScaleTest` and `AdmissionCostTest` exist for this. When a feature changes the *shape* of the data —
more records, denser graphs, longer chains — that is the moment to add a case at the new size,
before a benchmark finds it.

## A long run must be observable and must not lie about how it ended

Both halves have bitten repeatedly and both have one fix: `memory-bench/vps/runarm.sh`.

**Observable.** `cmd | grep pattern` block-buffers when stdout is not a tty, so a long arm emits
nothing for tens of minutes and cannot be distinguished from a hang. This happened three times in
the 2026-09 campaign — a 67-minute embedding run, a 31-minute recall gate, an 8-hour benchmark
queue — each killed and relaunched only to regain visibility. `stdbuf -oL` on the producer AND
`grep --line-buffered` on the filter; fixing one end still buffers at the other.

**Honest about failure.** In a pipeline the shell reports the *last* command's status, so
`python run.py | grep ...` exits 0 when the Python raised. A competitor arm died after one of
eight samples and reported success; the partial number it left was that arm's *best* sample, and
it flattered us. Use `${PIPESTATUS[0]}`, and print a banner on failure so a partial log cannot be
read as a result.

Never pipe an arm's output through a filter without both.

## Things that have already cost us something

- A benchmark that must be recompiled to answer a new question stops being asked new questions.
  Configuration lives in data, selectable on the command line.
- Measuring can perturb what is measured: `recall` writes back access times, so earlier queries
  changed the ranking later ones saw, and a sweep was partly measuring its own query order.
- A setting must mean the same thing on every code path, or an ablation of it is meaningless — the
  similarity floor once applied on the hybrid path but not the semantic-only overload.
- One over-long input silently killed two whole datasets. Handle the limit *and report how often it
  was hit*, because the workaround caps the metric for reasons unrelated to what is measured.
- Distinguish "not done yet" from "cannot be done". Calling an unfetched public download a blocker
  warps the plan around a constraint that does not exist.
- Benchmark caches and datasets never enter the repository. They are large, binary and
  regenerable; the harness anchors them outside the tree and `.gitignore` is the second defence.
