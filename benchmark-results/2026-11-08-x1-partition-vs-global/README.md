# #288 X1 step 1: oracle partition by source versus one global store, MemoryAgentBench ICL, BM25 only

Protocol written and frozen in a commit before any data was collected. The result section is added
after the run and does not change anything above it.

Issue: integrallis/memory#288. Analysis: `memory-research/research/arxiv-2610.38796-2026-11-08.md`
§4.1. Source paper: Philip et al., *Routed Continual Learning*, arXiv 2610.38796. The paper's numbers
are read in a paper, not measured here, and none of them is compared with anything below.

## Scope of this step

The issue names the cheapest decisive step: **O versus G on family (A)**. "If the oracle partition
does not beat the global store, no router can." This record runs only that step:

- family (A) only: MemoryAgentBench `Test_Time_Learning`, the five ICL sources behind E51;
- arms G and O only, plus one diagnostic arm D defined below that does not enter the verdict;
- the lexical channel only (BM25), no embedder and no model calls.

Not run here, and not claimed: family (B) (HotpotQA + MuSiQue + 2WikiMultihopQA), arms E, L and S,
and the semantic-only and hybrid ablations. A family-(A) kill closes the idea under the issue's own
kill rule without them. A family-(A) pass means step 2 (family B and the routers) is next; it is not a
verdict on partition-aware recall.

## Question

When five unrelated classification sources share one lexical index, does splitting the index by
source (the paper's ground-truth cluster assignment) raise best-in-record accuracy per source at a
fixed context budget?

## Hypothesis and prediction (copied from the issue, written before the run)

- The paper's ReasoningBank result (claim 4) says a retrieval-based memory gains little from
  partitioning. The paper's ICL result (claim 2) says partitioning helps a memory that shows its
  whole history. Our recall is retrieval-based.
- **Prediction:** O > G on (A) for banking77 and clinic150 only. banking77 and clinic150 overlap in
  banking intents with different label spaces.

## Data

- `ai-hyz/MemoryAgentBench`, split `Test_Time_Learning`, revision
  `7ea066982b140a19337e17e60d45d4076e042faf`, read from the local Hugging Face cache (parquet sha256
  `5338753be48f925d03318eed66117286e3489025fabe050a547bd086cd7d79c0`). Published; nobody here
  authored it. It is never copied into the repository.
- The five samples whose `metadata.source` starts with `icl_`: `icl_banking77_5900shot_balance`,
  `icl_clinic150_7050shot_balance`, `icl_nlu_8296shot_balance`, `icl_trec_coarse_6600shot_balance`,
  `icl_trec_fine_6400shot_balance`. 100 questions each.
- Loader and parser: the existing `memory-bench/harness/icl_granularity.py` (`load_dataset`,
  `parse_examples`, `chunk_examples`, `Bm25`), imported, not copied. Unparsed blocks are counted and
  reported.

## Store construction

- Each source's labelled examples are chunked **within that source**, in the dataset's order, with
  `chunk_examples` (E51's chunker). A record never spans two sources. This matches the
  MemoryAgentBench adapter, which chunks each ingested context separately
  (`memory-bench/harness/run_memory_bench.py`, `chunk_text`), so the only thing the shared store
  changes is what else is in the index.
- Each record keeps its source as metadata. Labels are integers local to each source, so a label is
  compared as the pair (source, label). An example from another source is wrong whatever its integer
  label. Without this, banking77 label `3` would score as clinic150 label `3`.
- **Interleaving.** For seed s in {1, 2, 3}, all records of all five sources are shuffled into one
  stream with `random.Random(s)`, and all labelled examples (the reader's per-example index) are
  shuffled with `random.Random(1000 + s)`. Index document order is stream order. BM25 is
  order-independent except for ties, which `Bm25.search` breaks by document order, so for G and O the
  seeds perturb only tie order. Order matters for the routers (E, L), which are not run here; the
  seeds are kept so the step-2 numbers line up.

## Arms

- **G (global).** One BM25 record index over all five sources' records, and one per-example reader
  index over all five sources' examples. Today's behaviour for a shared tenant-wide store (the
  `harness` profile).
- **O (oracle partition).** Five indexes, one per source, each with its own BM25 statistics (IDF,
  average length). A question is answered only from its own source's partition. This is the paper's
  ground-truth assignment.
- **D (diagnostic, not in the verdict).** G's global index statistics, with candidates restricted to
  the question's source: a source filter over a shared index. O − D isolates the IDF / length
  normalisation effect of partitioning; D − G isolates the candidate-pool effect. This is the
  separation the issue's ablation asks for, done inside the lexical channel.

## Budget, reader and metric (E51's protocol)

- Context budget 1,000 tokens (word counts, as E51). k = max(1, 1000 // record_size).
- Record sizes 16, 64, 256 and 1,000 tokens per record, stride 0.9 × size (E51's sweep).
  **The verdict is taken at 1,000 tokens per record (k = 1)**, the MemoryAgentBench adapter's ingest
  (1,000-token windows), which is "as today". The 16-token row is a pre-declared secondary with its
  own verdict line, labelled secondary; it is E51's best unit. 64 and 256 are reported for the curve
  and carry no verdict.
- Reader: **best-in-record**. Among the examples inside the k retrieved records, pick the one ranked
  highest by the arm's own per-example BM25 (G: the global per-example index; O: the source's; D: the
  global one). Correct iff that example's (source, label) equals (question's source, gold label).
  E56 measured best-in-record to be a floor on a real reader, not a ceiling.
- Question with no retrievable record (no query term in the index): scored wrong and counted.

## Statistics

- Per source, per arm: accuracy per seed, and the mean over the three seeds.
- Paired bootstrap over questions, 95 %: for each question, d = mean over seeds of
  (correct_O − correct_G). Resample the 100 questions with replacement 10,000 times
  (`random.Random(288)`), take the 2.5th and 97.5th percentiles of mean(d).
- **O beats G outside the interval** on a source iff the lower bound of that interval is > 0. O
  loses to G outside the interval iff the upper bound is < 0. Otherwise the source is inside the
  interval.

## Decision rule and kill criterion (copied from the issue; step-1 reading stated before the run)

From the issue, unchanged:

> Partition-aware recall goes to a design spike only if both hold:
> - O beats G outside the interval on ≥3 of 5 sources in (A) **and** on ≥2 of 3 sources in (B).
> - E or L recovers ≥ half of O−G on both families.
>
> Kill:
> - O−G inside the interval on either family: close. Record "retrieval-based recall does not
>   benefit from partitioning on these data".
> - O passes but neither E nor L recovers half the gap: record "oracle-only headroom" and close
>   routing.

How step 1 applies it, fixed before the run:

- **Family (A) passes** iff O beats G outside the interval on ≥ 3 of the 5 sources at the
  1,000-token primary row. Then step 2 (family B, arms E and L) runs; nothing is decided yet.
- **Family (A) is "inside the interval"** iff it does not pass, i.e. O beats G outside the interval
  on ≤ 2 of 5 sources. Then the kill applies: close #288 and record "retrieval-based recall does not
  benefit from partitioning on these data", with the scope written beside it (lexical channel only,
  family A only).
- Sources where O is significantly *worse* than G are reported as such; they count as "not beats".
- The 16-token secondary is reported with the same rule applied, labelled secondary. If it disagrees
  with the primary, both are reported and the primary decides.

## What the data cannot test (descriptive, computed by the same script)

A source cannot exercise the effect if the global store retrieves the same records for it as its own
partition does. Reported per source at each record size:

- **intrusion**: fraction of G's retrieved records that come from another source, and fraction of
  G's best-in picks that come from another source;
- **text overlap**: number of the source's questions whose exact text (lower-cased, whitespace
  collapsed) appears as a labelled example in another source, and number of labelled example texts
  shared with another source. TREC coarse and TREC fine are believed (not yet checked) to share
  utterances with different label granularity; this count checks it.

A source whose G record intrusion is below 1 % at a given row is written down as "cannot exercise
the effect on these data" (no data), not "no effect".

## Not measured

- Timing. The laptop is running another benchmark; this is an accuracy-only run and makes no timing
  claim.
- The semantic channel and hybrid fusion. Partitioning can act differently on dense retrieval.
- Mixed-source chunks (records that span sources), which the adapter does not produce.

## Files

- `run_x1.py`: the experiment. Writes `raw/result.json` (per-question correctness per arm, seed and
  record size, plus intrusion and overlap counts) and `raw/machine.txt`.
- `summarize.py`: generates `summary.md` from `raw/result.json`. No number in `summary.md` or in the
  result section is hand-typed.
- `REPRODUCE.md`: commands.

## Amendment before data (committed with the scripts, before any run)

The interleaving paragraph above says `Bm25.search` breaks ties by document order. Reading the code
while writing the script showed it does not: it scores terms in `set` iteration order, so its tie
order depends on Python's per-process string hashing. `run_x1.py` therefore scores with the same
index internals (postings, lengths, average length, k1, b) and breaks ties explicitly by document
position, which is the rule the paragraph intended, and the run pins `PYTHONHASHSEED=0`. Nothing
else in the protocol changes.

## Result (added after the run; nothing above was changed)

All numbers are in `summary.md`, generated by `summarize.py` from `raw/result.json`. Machine:
`raw/machine.txt` (i7-9750H, 6 cores, macOS; shared with another benchmark; no timing recorded).
This section restates calls, not numbers.

**Verdict under the frozen rule: family (A) passes step 1.** At the primary 1,000-token row, O beats
G outside the paired interval on clinic150, nlu and trec-coarse, the minimum the rule requires.
banking77 is inside the interval, with O nominally below G. trec-fine is inside: its lower bound sits
exactly at zero, which the rule counts as not beating G. O is significantly worse than G nowhere. The
16-token secondary agrees (four of five; only banking77 is inside). Under the issue's rule the next
step is step 2: family (B) and the routers E and L. Nothing about partition-aware recall is decided
by this record.

**The prediction was wrong in both directions.** It said O > G for banking77 and clinic150 only.
clinic150 holds. banking77 is a null at every record size, and its G intrusion is the lowest of the
five sources (`summary.md`, "G records from other source"), so the banking-intent overlap with
clinic150 hurts clinic150 queries and barely touches banking77 queries. nlu and trec-coarse, not
predicted, gain.

**What the data can and cannot exercise.** Every source has G intrusion above the 1 % threshold at
every row, so none is "no data". Two caveats limit what the gains mean:

- trec-coarse and trec-fine share thousands of identical utterances with different label granularity
  (`summary.md`, Data table: example texts shared with another source). In G, a TREC query often
  retrieves the same sentence labelled by the other TREC source, which is scored wrong. Their gains
  are mostly a label-space collision between two views of one dataset. That is a real case of
  "experience that may not belong together", but an extreme one. It also makes the TREC rows the
  ones the seed (tie order between identical texts) moves most; elsewhere the seeds barely differ.
- Without the TREC pair, the primary row has two independent gains (clinic150, nlu) and one null
  (banking77). This is context, not a re-reading of the rule: the rule counts five sources and
  passes.

**Where the gain comes from (diagnostic D).** D (shared index statistics, candidates filtered to the
source) matches or beats O almost everywhere (`summary.md`, "IDF versus candidate pool"). The gain is
the candidate pool: removing other sources' records. Per-partition BM25 statistics add nothing and
mostly cost a little. On these data, a source filter over one shared index captures the whole
oracle effect, so a partitioned store is not needed to get it. A router would still be needed to
choose the filter, which is what step 2 measures.

**Cross-check.** Arm O is E51's setting (a per-source index). It reproduces E51 exactly on
banking77 and clinic150 at every size, and nearly so on nlu. It differs most on the TREC sources at
small record sizes, where ties between duplicate texts decide and E51's tie order was hash-dependent
(`summary.md`, last table).

**Scope.** Lexical channel only, family (A) only, best-in-record reader (a floor on a real reader,
E56), 100 questions per source. The semantic and hybrid channels may behave differently and were not
run.
