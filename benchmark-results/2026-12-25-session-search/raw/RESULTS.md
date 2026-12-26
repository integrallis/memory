# Conversation-search retrieval results

Generated from retained per-query rankings. Recall measures the fraction of annotated evidence turns; hit rate measures whether any is returned. No reader or latency claim.

| Dataset | Mode | Arm | Questions | Recall@1 | Recall@5 | Recall@10 | Hit@10 | MRR@10 | Empty | Keyword full |
|---|---|---|---:|---:|---:|---:|---:|---:|---:|---:|
| locomo10 | ALL | hybrid-0.0 | 1527 | 0.215804 | 0.403455 | 0.487576 | 0.547479 | 0.335128 | 0 | 5 |
| locomo10 | ALL | hybrid-0.5 | 1527 | 0.209255 | 0.362034 | 0.410093 | 0.466274 | 0.310424 | 86 | 5 |
| locomo10 | ALL | keyword | 1527 | 0.060163 | 0.063401 | 0.064274 | 0.072037 | 0.068435 | 1359 | 5 |
| locomo10 | ANY | hybrid-0.0 | 1527 | 0.001310 | 0.017712 | 0.036682 | 0.056320 | 0.014878 | 0 | 1523 |
| locomo10 | ANY | hybrid-0.5 | 1527 | 0.001310 | 0.017712 | 0.036355 | 0.055665 | 0.014796 | 0 | 1523 |
| locomo10 | ANY | keyword | 1527 | 0.001310 | 0.017712 | 0.036355 | 0.055665 | 0.014796 | 0 | 1523 |
| longmemeval-s | ALL | hybrid-0.0 | 48 | 0.194444 | 0.635417 | 0.774306 | 0.875000 | 0.496263 | 0 | 0 |
| longmemeval-s | ALL | hybrid-0.5 | 48 | 0.145833 | 0.395833 | 0.395833 | 0.520833 | 0.335764 | 17 | 0 |
| longmemeval-s | ALL | keyword | 48 | 0.020833 | 0.031250 | 0.031250 | 0.041667 | 0.031250 | 43 | 0 |
| longmemeval-s | ANY | hybrid-0.0 | 48 | 0.000000 | 0.052083 | 0.062500 | 0.125000 | 0.035995 | 0 | 48 |
| longmemeval-s | ANY | hybrid-0.5 | 48 | 0.000000 | 0.052083 | 0.062500 | 0.125000 | 0.035995 | 0 | 48 |
| longmemeval-s | ANY | keyword | 48 | 0.000000 | 0.052083 | 0.062500 | 0.125000 | 0.035995 | 0 | 48 |

Every registered arm is retained. Datasets and match modes are not pooled.
