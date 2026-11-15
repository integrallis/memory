# Experiment: OKF concept compilation before admission (#368)

## Hypothesis

Compiling raw supporting passages into OKF concepts before admission improves
retrieval, because the concept format (title, description, normalized links) is
more structured and less noisy than raw multi-sentence passages.

## Protocol (frozen before data)

Arms run at a **matched token budget**, never a matched k.

### Arms

- **0:** admit raw supporting passages as-is.
- **1:** a local open model compiles passages into OKF concepts, validated with
  `OkfValidator`, then imported with `OkfImport`.
- **1+L:** arm 1 with 1-hop link expansion along `okf.links` at recall.
  The expansion count is observable per query.

### Data

- HotpotQA (published, multi-hop QA)
- 2WikiMultihopQA (published, multi-hop QA)

Both datasets are authored by nobody here; two datasets are required per the
working agreement because one dataset has produced a confident wrong answer.

### Metrics

- Recall@k and precision@k of retrieved evidence supporting the gold answer
- Per arm: total tokens (budget-matched)
- Compilation failures: count and rate (unparseable output, missing `type`)
- Seed replicates per arm
- Link expansions fired per query (arm 1+L)

### Decision rule

- Adopt compilation if arm 1 beats arm 0 on **both** datasets by more than the
  seed-replicate spread at the same budget.
- Adopt link expansion only if 1+L beats 1 on both.
- **Kill:** arm 1 does not beat arm 0 on either dataset. Publish the null.

## Kill criteria

- Compilation failure rate > 20% on pilot (n=50)
- No improvement outside CI on either dataset after pilot

## Cost

No spend. Local open models only (ModelJars). Pilot at n=50, project full run
before scaling. No external `okf` binary.
