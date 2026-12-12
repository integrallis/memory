# Admission dataset (admission-v2) — labels from published data (#35, #618)

The labelled set the admission gates are scored on: #33 (typed-decision gate: memory-worthy /
contradicts-incumbent / duplicate / type / derivable), #25 (validator hit rate per outcome) and #32
(extractor parity). Every label is a field a published dataset states. No label is a judgement
made here, and a label a source cannot give is `null` — "no data", never "false".

Nothing derived is committed. `admission_dataset.py` (beside this file) derives the set from pinned
inputs, and `DatasetSource.named("admission-v2")` resolves it from the dataset cache
(`memory-datasets/cache/admission-v2.json`) under its recorded SHA-256, the same way as every other
dataset here.

```bash
cd memory-bench/harness
python3 -I admission_dataset.py build --sources <empty dir> --fetch \
    --out ../../../memory-datasets/cache/admission-v2.json
python3 -I admission_dataset.py check ../../../memory-datasets/cache/admission-v2.json
python3 -I admission_dataset.py stats ../../../memory-datasets/cache/admission-v2.json  # the tables below
python3 check_admission_dataset.py   # self-check, no data or network (runs in CI)
```

`build` verifies every input against its SHA-256 before reading it and refuses a mismatch; the
output is byte-identical across runs. V1 was verified from both fresh and cached downloads; v2
applies a deterministic filter to that frozen selection. The only dependency outside the standard
library is `pyarrow` for the two parquet inputs, which arrives with `datasets`. Use `-I`: the script
reads downloaded files.

Frozen v2 digest: `dd1392392e1dba6420c59fd738f8c24b27ba6e87b523d1d934ecd1b9a85e6dee` (pinned in
`admission_dataset.py` as `EXPECTED_SHA256` and in `DatasetSource`).

V1 remains available for reproducing earlier work, with its original digest
`a8fd062e56a31a4d3343e4a636f153ee67c071e2bec61f980412d1fd293196b0`. Build it with
`build --version admission-v1` and the same source/output arguments. Its 6,378 rows include 37 exact
texts in both splits, affecting 76 dev rows and 208 held-out rows. Do not use v1 for new calibration.
An existing frozen v1 file can produce v2 without downloading the source files again:

```bash
python3 -I admission_dataset.py upgrade \
    --input ../../../memory-datasets/cache/admission-v1.json \
    --out ../../../memory-datasets/cache/admission-v2.json
```

`upgrade` verifies the v1 digest and refuses to overwrite its input. Both routes produce the same
v2 bytes. V2 retains all 5,132 held-out rows unchanged, removes the 76 dev rows sharing any exact
claim or incumbent text with held-out, and does not refill the dev strata. It has 6,302 rows. The
deduplication spans all sources and both text roles; it does not claim semantic deduplication.

## Calibration and evaluation restriction

**A model or threshold tuned on admission-v1 or admission-v2 must not be reported on
MemoryAgentBench Conflict_Resolution or LongMemEval-S.** MQuAKE supplies the FactConsolidation
material used by MemoryAgentBench's Conflict_Resolution split; the LongMemEval-oracle sessions are
the evidence sessions of LongMemEval-S. Internal dev/held-out text isolation does not remove this
overlap with those evaluation benchmarks. Use an independent evaluation dataset for a tuned model
or threshold, and retain the exact calibration dataset/version in the run record.

In result JSON or an individual `replicates.json` entry, record for example
`"calibration_datasets": ["admission-v2"]`. `summarize_replicates.py` checks declarations on both
inputs before reporting, carries them into summary rows, and rejects the forbidden combinations
through the shared table/protocol guards. An older record without this field remains readable;
absence does not establish independent calibration. The guard cannot infer undeclared tuning.

## Sources

| Source key | Dataset | License | Exact version |
|---|---|---|---|
| `mquake-cf-3k-v2` | MQuAKE-CF-3k-v2 (Zhong et al., 2023) | MIT | github.com/princeton-nlp/MQuAKE commit `fb43dadc2d8cd19d08ce81c63d957b59deb3f3cd`, `datasets/MQuAKE-CF-3k-v2.json` |
| `paws-wiki-validation` / `paws-wiki-test` | PAWS-Wiki labeled_final (Zhang et al., 2019) | PAWS terms: "may be freely used for any purpose, although acknowledgement of Google LLC as the data source would be appreciated" | HF `google-research-datasets/paws` revision `161ece9501cf0a11f3e48bd356eaa82de46d6a09` |
| `snli-validation` / `snli-test` | SNLI 1.0 (Bowman et al., 2015) | CC BY-SA 4.0 | HF `stanfordnlp/snli` revision `cdb5c3d5eed6ead6e5a341c8e56e669bb666725b` |
| `fever-paper-dev` / `fever-paper-test` | FEVER 1.0 paper_dev / paper_test (Thorne et al., 2018) | CC BY-SA 3.0 (Wikipedia-derived annotations) | fever.ai download; no release tag, identified by its digest |
| `longmemeval-oracle` | LongMemEval oracle (Wu et al., 2024) | MIT | HF `xiaowu0162/longmemeval` revision `2ec2a557f339b6c0369619b1ed5793734cc87533`, `longmemeval_oracle` (the digest `DatasetSource` already pins) |

Input digests, as `SOURCES` in the script pins them and the built file's header repeats them:

| Source key | SHA-256 |
|---|---|
| `mquake-cf-3k-v2` | `f82091cbb668cef8f2537f79f1768af1840184450b347ff8c344336090ddc71e` |
| `paws-wiki-validation` | `7760d829453764ba342a6f562809a8ed21c2c3eec3fd9ffa544089f145d42f6d` |
| `paws-wiki-test` | `ae342ff12bb84b84b95f468abf5db6cb7c7bd578271299fe9c99be75b8132f4d` |
| `snli-validation` | `00f5ed8deaed007fef3022f0215b287efbab815b1bb31ac3f3ff4f4129d41ffe` |
| `snli-test` | `4696deda851c4d2385f26b58f2e13f9ed9f08ea7b42a3f4c2b97a9d08448878c` |
| `fever-paper-dev` | `41158707810008747946bf23471e82df53e77a513524b9e3ec1c2e674ef5ef8c` |
| `fever-paper-test` | `fb7b0280a0adc2302bbb29bfb7af37274fa585de3171bcf908f180642d11d88e` |
| `longmemeval-oracle` | `821a2034d219ab45846873dd14c14f12cfe7776e73527a483f9dac095d38620c` |

The memory repository is Apache-2.0 and commits only the derivation script and this README, never the
data. The share-alike sources (SNLI, FEVER) bind anyone who redistributes the derived rows; we do
not.

### Which label each source provides, and which it cannot

| Source | memory_worthy | contradiction | duplicate | type | derivable |
|---|---|---|---|---|---|
| MQuAKE | — | yes (`target_true` vs `target_new`) | yes (`answer_alias`) | — | — |
| PAWS | — | — (a non-paraphrase need not contradict) | yes (`label`) | — | — |
| SNLI | — | yes (gold `label` 2) | — (entailment is not duplication) | — | — |
| FEVER | — | — | — | — | yes (`label`: SUPPORTS / REFUTES / NOT ENOUGH INFO) |
| LongMemEval oracle | yes (`has_answer`) | — | — | yes (`question_type`) | — |

### Candidates evaluated and not used

- **MemoryAgentBench FactConsolidation** (HF `ai-hyz/MemoryAgentBench` revision
  `7ea066982b140a19337e17e60d45d4076e042faf`, MIT; already pinned by `run_memory_bench.py` and parsed
  into `mab-cr-claims.json` by `export_cr_claims.py`). Its fields are `context`, `questions` and
  `answers`; which numbered statements conflict is not a field. Pairing them requires
  `ground_truth.py`'s regular expressions, which is a heuristic of ours, so it is not a label source
  here. Its statements are MQuAKE-CF-3k-v2 sentences (checked here: the MQuAKE rewrite sentences
  occur verbatim among the parsed FactConsolidation statements), so MQuAKE — which states the
  conflicting pair outright — is used in its place. The contradiction rows are therefore the same
  material FactConsolidation tests.
- **LongMemEval knowledge-update**: both the old and the updated value are `has_answer` turns, but
  which turn supersedes which is not a field; it supplies memory-worthy and type labels only.
- **LoCoMo** (`snap-research/locomo`): CC BY-NC 4.0 (its `LICENSE.txt`). Non-commercial; not used.
- **ANLI** (`facebook/anli`): CC BY-NC 4.0. Not used.
- **QQP and MRPC** (via GLUE, whose card defers to "the original licenses accompanying each
  dataset"): QQP is under Quora's first-dataset-release terms, MRPC under Microsoft's; neither was
  confirmed here to permit our use. Not used; PAWS covers duplicate labels with a clear license.
- **MultiNLI** (`nyu-mll/multi_nli`): mixed per-genre licenses (CC BY 3.0, CC BY-SA 3.0, MIT,
  other). Not needed beside SNLI; not used.
- **OKF `type`**: OKF is this project's own interchange format; no published dataset is labelled
  with it, so a mapping onto OKF types would be a judgement made here. `type` is LongMemEval's
  `question_type` verbatim.

## Derivation rules

Each row names its `source` and its `rule`; `check` refuses a row whose rule does not apply to its
source, a label its rule does not derive, or a label its rule derives left empty. The rule texts
below are also carried in the built file's header.

- **mquake-rewrite** — for each `requested_rewrite` (subject, `relation_id`), first occurrence in
  case order: incumbent = `prompt.format(subject) + " " + target_true.str + "."`, claim = the same
  with `target_new.str`. contradiction = true, duplicate = false.
- **mquake-alias** — for each `single_hops` entry with an `answer_alias` that holds a letter or digit
  and differs from the answer, first occurrence of the cloze: incumbent = cloze + answer, claim =
  cloze + alias (picked by the smallest seeded SHA-256). duplicate = true, contradiction = false.
- **mquake-distinct-hops** — consecutive `single_hops` j, j+1 of one case: two different (subject,
  relation) triples. contradiction = false, duplicate = false.
- **paws-label** — incumbent = `sentence1`, claim = `sentence2`, duplicate = (`label` == 1).
- **snli-gold-label** — incumbent = `premise`, claim = `hypothesis`, contradiction = (`label` == 2);
  rows with `label` −1 (no gold label) are excluded.
- **fever-label** — claim = `claim`, derivable = `label` verbatim; `context.evidence_sets` lists each
  evidence set as [Wikipedia page, sentence index] pairs (empty for NOT ENOUGH INFO).
- **longmemeval-has-answer** — every turn of every evidence session of every non-abstention question
  (ids ending in `_abs` are excluded), keyed by session id and turn index: claim = `content`,
  memory_worthy = `has_answer` (absent = false), type = the citing question's `question_type` when
  memory-worthy, else null.

## Schema

The file is one JSON document: `{"header": {...}, "rows": [...]}`, one row per line. The header
carries the seed, caps, every source (license, version, URL, SHA-256), every rule's text, the pool
size of every stratum before the cap and the exclusion counts. A row:

| Field | Meaning |
|---|---|
| `id` | `<source>:<rule>:<native_id>`, unique |
| `source`, `rule` | keys of `SOURCES` and `RULES` |
| `split` | `dev` or `heldout` |
| `group` | rows sharing a group are always in the same split |
| `native_id` | the record's identity inside the published file (case/rewrite index, PAWS id, SNLI row index, FEVER id, LongMemEval `session_id/turn`) |
| `incumbent` | the existing memory the claim is compared with, or null (FEVER, LongMemEval) |
| `claim` | the candidate text |
| `context` | published side fields: `relation_id`, `evidence_sets`, or LongMemEval session/turn/role/date |
| `published` | `{field, value}`: the published field the labels come from, verbatim |
| `labels` | `memory_worthy`, `contradiction`, `duplicate`, `type`, `derivable`; null where the rule derives none |
| `second_rule` | on the 10 % sample only: `{labels, unresolved}` from the second rule |

## Split, declared before any model has seen the set

- Sources with a published split keep it: PAWS validation, SNLI validation and FEVER paper_dev are
  `dev`; PAWS test, SNLI test and FEVER paper_test are `heldout`.
- MQuAKE and LongMemEval have none: a row is `dev` when `sha256("admission-v1:split:" + group)` mod 100
  is below 20, else `heldout`. The MQuAKE group is the incumbent's subject and relation (its cloze),
  so a rewrite, its alias row and the hop pairs that start from it share a split; the LongMemEval
  group is the session. This is v1's initial assignment; v2 then removes dev rows sharing text with
  held-out, including a claim matching an incumbent and a turn duplicated under another session id.
- Every (source, rule, split, label value) stratum is capped at 100 dev / 400 held-out rows, taken
  in seeded-hash order. V2's dev exclusions follow this selection without replacement, so some
  classes are no longer near-balanced. The natural pool sizes are the "available" column below;
  the header also records the number retained after exclusion. LongMemEval's memory-worthy rows
  are stratified by type.
- `dev` is for choosing thresholds (Graphiti's 0.7 duplicate / 0.8 contradiction are #33's first
  setting); every reported number comes from `heldout`. The id lists are frozen by these digests
  (sorted ids joined by newlines): held-out `34289280d37f66c40f08c295f4f4ab8c185af8049a15afa32b41eda9d63d66d3`,
  dev `b310a7ee0d8383d7fd924956b0b9958457176d5711f8d7bb6f53dbd9c77e4da1`.

## Size and class balance

Generated by `admission_dataset.py stats` from the frozen file; not hand-typed.

| split | source | rule | labels | rows | available |
|---|---|---|---|---|---|
| dev | fever-paper-dev | fever-label | `{"derivable": "NOT ENOUGH INFO"}` | 100 | 3333 |
| dev | fever-paper-dev | fever-label | `{"derivable": "REFUTES"}` | 100 | 3333 |
| dev | fever-paper-dev | fever-label | `{"derivable": "SUPPORTS"}` | 100 | 3333 |
| dev | longmemeval-oracle | longmemeval-has-answer | `{"memory_worthy": false, "type": null}` | 100 | 1571 |
| dev | longmemeval-oracle | longmemeval-has-answer | `{"memory_worthy": true, "type": "knowledge-update"}` | 23 | 23 |
| dev | longmemeval-oracle | longmemeval-has-answer | `{"memory_worthy": true, "type": "multi-session"}` | 57 | 57 |
| dev | longmemeval-oracle | longmemeval-has-answer | `{"memory_worthy": true, "type": "single-session-assistant"}` | 13 | 13 |
| dev | longmemeval-oracle | longmemeval-has-answer | `{"memory_worthy": true, "type": "single-session-preference"}` | 4 | 4 |
| dev | longmemeval-oracle | longmemeval-has-answer | `{"memory_worthy": true, "type": "single-session-user"}` | 10 | 10 |
| dev | longmemeval-oracle | longmemeval-has-answer | `{"memory_worthy": true, "type": "temporal-reasoning"}` | 38 | 39 |
| dev | mquake-cf-3k-v2 | mquake-alias | `{"contradiction": false, "duplicate": true}` | 99 | 690 |
| dev | mquake-cf-3k-v2 | mquake-distinct-hops | `{"contradiction": false, "duplicate": false}` | 30 | 645 |
| dev | mquake-cf-3k-v2 | mquake-rewrite | `{"contradiction": true, "duplicate": false}` | 97 | 575 |
| dev | paws-wiki-validation | paws-label | `{"duplicate": false}` | 100 | 4461 |
| dev | paws-wiki-validation | paws-label | `{"duplicate": true}` | 100 | 3539 |
| dev | snli-validation | snli-gold-label | `{"contradiction": false}` | 100 | 6564 |
| dev | snli-validation | snli-gold-label | `{"contradiction": true}` | 99 | 3278 |
| heldout | fever-paper-test | fever-label | `{"derivable": "NOT ENOUGH INFO"}` | 400 | 3333 |
| heldout | fever-paper-test | fever-label | `{"derivable": "REFUTES"}` | 400 | 3333 |
| heldout | fever-paper-test | fever-label | `{"derivable": "SUPPORTS"}` | 400 | 3333 |
| heldout | longmemeval-oracle | longmemeval-has-answer | `{"memory_worthy": false, "type": null}` | 400 | 7745 |
| heldout | longmemeval-oracle | longmemeval-has-answer | `{"memory_worthy": true, "type": "knowledge-update"}` | 117 | 117 |
| heldout | longmemeval-oracle | longmemeval-has-answer | `{"memory_worthy": true, "type": "multi-session"}` | 266 | 266 |
| heldout | longmemeval-oracle | longmemeval-has-answer | `{"memory_worthy": true, "type": "single-session-assistant"}` | 43 | 43 |
| heldout | longmemeval-oracle | longmemeval-has-answer | `{"memory_worthy": true, "type": "single-session-preference"}` | 40 | 40 |
| heldout | longmemeval-oracle | longmemeval-has-answer | `{"memory_worthy": true, "type": "single-session-user"}` | 56 | 56 |
| heldout | longmemeval-oracle | longmemeval-has-answer | `{"memory_worthy": true, "type": "temporal-reasoning"}` | 210 | 210 |
| heldout | mquake-cf-3k-v2 | mquake-alias | `{"contradiction": false, "duplicate": true}` | 400 | 2862 |
| heldout | mquake-cf-3k-v2 | mquake-distinct-hops | `{"contradiction": false, "duplicate": false}` | 400 | 2658 |
| heldout | mquake-cf-3k-v2 | mquake-rewrite | `{"contradiction": true, "duplicate": false}` | 400 | 2189 |
| heldout | paws-wiki-test | paws-label | `{"duplicate": false}` | 400 | 4464 |
| heldout | paws-wiki-test | paws-label | `{"duplicate": true}` | 400 | 3536 |
| heldout | snli-test | snli-gold-label | `{"contradiction": false}` | 400 | 6587 |
| heldout | snli-test | snli-gold-label | `{"contradiction": true}` | 400 | 3237 |

Total: 6302 rows; dev 1170, heldout 5132.

Held-out ids (sorted, newline-joined) sha256 `34289280d37f66c40f08c295f4f4ab8c185af8049a15afa32b41eda9d63d66d3`; dev ids sha256 `b310a7ee0d8383d7fd924956b0b9958457176d5711f8d7bb6f53dbd9c77e4da1`.

Exclusions: cross_split_dev_rows: 76; longmemeval abstention questions excluded: 30; longmemeval turns shared by two questions (kept once): 94; mquake-alias hop with no usable alias: 567; mquake-rewrite repeated in a later case: 3357; snli-test rows with no gold label (-1): 176; snli-validation rows with no gold label (-1): 158

## Second-rule agreement on a 10 % sample

One row in ten (seeded hash of the id) carries a second derivation of its labels where one exists.

| rule | sampled | unresolved | agree | agreement | confusion (primary -> second) |
|---|---|---|---|---|---|
| longmemeval-has-answer | 135 | 0 | 64 | 0.474 | `{"memory_worthy": false} -> {"memory_worthy": false}`: 41; `{"memory_worthy": false} -> {"memory_worthy": true}`: 2; `{"memory_worthy": true} -> {"memory_worthy": false}`: 69; `{"memory_worthy": true} -> {"memory_worthy": true}`: 23 |
| mquake-distinct-hops | 46 | 0 | 46 | 1.000 | `{"contradiction": false, "duplicate": false} -> {"contradiction": false, "duplicate": false}`: 46 |
| mquake-rewrite | 44 | 11 | 33 | 1.000 | `{"contradiction": true, "duplicate": false} -> {"contradiction": true, "duplicate": false}`: 33 |

What each second rule is, and what it can and cannot tell:

- **mquake-rewrite / mquake-distinct-hops**: the same labels recomputed from the Wikidata ids in
  `orig.triples` / `new_triples` instead of the strings. Full agreement says the strings and ids of
  each record are consistent; it is not an independent annotation. A rewrite on a hop only the
  counterfactual chain reaches has no original triple, hence "unresolved". Neither rule can see the
  dataset's main known weakness: some relations are multi-valued in reality (citizenship, for
  instance), so a `target_new` does not always contradict `target_true` outside MQuAKE's
  one-value-per-edit model.
- **longmemeval-has-answer**: a lexical rule (the normalized gold answer of a question citing the
  session occurs in the turn). It cannot match an answer that is computed rather than quoted
  (counts, durations, totals across sessions), and which disagreements are of that kind was not
  broken down here. The 0.474 measures what a string match recovers of the published label, not
  label noise.
- **mquake-alias, paws-label, snli-gold-label, fever-label**: no second rule. MQuAKE's alias rows
  cite one triple and nothing restates the alias; PAWS and FEVER publish one label per item (FEVER's
  `verifiable` restates `label`); this SNLI release drops `annotator_labels`, and the original
  Stanford archive that carries them returned HTTP 403 when this set was built. With that archive,
  an individual annotator's label against the gold label would be a real second rule for SNLI;
  that is not done yet.

## What this set cannot test

- **Derivable, as a validator would use it**: FEVER rows carry the evidence *identifiers*; the
  sentence text is in FEVER's 2017 `wiki-pages` dump, which this build does not fetch. A validator
  harness for #25 must resolve it before scoring; until then the `derivable` label can be scored only
  against a claim-only decision.
- **Memory-worthy negatives**: `false` means "not evidence for any published LongMemEval question",
  which includes turns a person would want remembered. A gate that admits more than the evidence
  turns is penalized for it here; report precision and recall separately.
- **Type** is LongMemEval's question taxonomy, not a memory-type taxonomy; it is all the published
  data offers, and no mapping onto OKF types is applied.
- No source labels contradiction and duplicate *between conversational turns*; those labels come
  from encyclopedic facts (MQuAKE, PAWS) and image captions (SNLI).
