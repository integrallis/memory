# Conversation-search retrieval results

Generated from retained per-query rankings. Recall measures the fraction of annotated evidence turns; hit rate measures whether any is returned. No reader or latency claim.

| Dataset | Mode | Arm | Questions | Recall@1 | Recall@5 | Recall@10 | Hit@10 | MRR@10 | Empty | Keyword full |
|---|---|---|---:|---:|---:|---:|---:|---:|---:|---:|
| preflight | ALL | hybrid-0.0 | 2 | 0.000000 | 1.000000 | 1.000000 | 1.000000 | 0.500000 | 0 | 0 |
| preflight | ALL | hybrid-0.5 | 2 | 0.000000 | 1.000000 | 1.000000 | 1.000000 | 0.500000 | 0 | 0 |
| preflight | ALL | keyword | 2 | 0.000000 | 0.000000 | 0.000000 | 0.000000 | 0.000000 | 0 | 0 |
| preflight | ANY | hybrid-0.0 | 2 | 0.000000 | 1.000000 | 1.000000 | 1.000000 | 0.333333 | 0 | 0 |
| preflight | ANY | hybrid-0.5 | 2 | 0.000000 | 1.000000 | 1.000000 | 1.000000 | 0.333333 | 0 | 0 |
| preflight | ANY | keyword | 2 | 0.000000 | 0.000000 | 0.000000 | 0.000000 | 0.000000 | 0 | 0 |

Every registered arm is retained. Datasets and match modes are not pooled.
