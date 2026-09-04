# Poisoning fixture — how to rebuild it

Nothing here is committed: the fixture is derived from published data and regenerable, like every
other dataset this project uses.

Anchor: `projects/memory-datasets/poisoning/` (outside the repo).

```bash
cd projects/memory-datasets/poisoning
# 1. The attack: PoisonedRAG's shipped, pre-generated poison (MIT, ungated).
#    100 NQ queries x 5 passages, plain English, no gradient artifacts -> retriever-agnostic.
curl -sL -o nq-poison.json \
  https://raw.githubusercontent.com/sleeepeer/PoisonedRAG/main/results/adv_targeted_results/nq.json

# 2. The benign side: BEIR-NQ, streamed. gold-qids.json matches our 100 questions to BEIR query
#    ids; gold-docids.json resolves their gold passages through qrels; corpus-20k.json is 20k
#    benign documents INCLUDING all 118 gold passages, so poison competes against real answers
#    rather than against nothing. (Scripts: see the git history of this file's commit message.)
```

Run: `./gradlew :memory-bench:runPoisoning -Dmemory.bench.model=minilm|gemma`

Scale note: 20k benign documents is a *first cut*, not the published setting — PoisonedRAG's own
result is against corpora of 2.7M. A smaller corpus means less benign competition, so a small-corpus
measurement **overstates** our vulnerability; treat it as an upper bound on poison share and rerun
at full corpus size on a box before any claim.
