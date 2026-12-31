## gemma (`org.modeljars.huggingface:ggml-org.embeddinggemma-300m-gguf.q8_0:3.0.0-q8_0.1`)

Dev selection: cosine 0.97, Jaccard 0.50, score 0.4223. At cosine 0.97 every Jaccard cut from 0.00 to 0.50 (11 cuts) scores the same; the protocol's tie-break (higher Jaccard) picks 0.50. Held-out arms use cosine 0.97, Jaccard 0.50.

| Source | Stratum | Arm | Admitted | Exact duplicates | Semantic refusals |
|---|---|---|---:|---:|---:|
| mquake-cf-3k-v2 | alias | exact-hash | 400/400 (100.00%) | 0 | 0/400 (0.00%) |
| mquake-cf-3k-v2 | alias | selected | 244/400 (61.00%) | 0 | 156/400 (39.00%) |
| mquake-cf-3k-v2 | alias | shared-0.85 | 292/400 (73.00%) | 0 | 108/400 (27.00%) |
| mquake-cf-3k-v2 | alias | cosine-0.85 | 22/400 (5.50%) | 0 | 378/400 (94.50%) |
| mquake-cf-3k-v2 | distinct-hops | exact-hash | 400/400 (100.00%) | 0 | 0/400 (0.00%) |
| mquake-cf-3k-v2 | distinct-hops | selected | 400/400 (100.00%) | 0 | 0/400 (0.00%) |
| mquake-cf-3k-v2 | distinct-hops | shared-0.85 | 400/400 (100.00%) | 0 | 0/400 (0.00%) |
| mquake-cf-3k-v2 | distinct-hops | cosine-0.85 | 400/400 (100.00%) | 0 | 0/400 (0.00%) |
| mquake-cf-3k-v2 | rewrite | exact-hash | 400/400 (100.00%) | 0 | 0/400 (0.00%) |
| mquake-cf-3k-v2 | rewrite | selected | 399/400 (99.75%) | 0 | 1/400 (0.25%) |
| mquake-cf-3k-v2 | rewrite | shared-0.85 | 395/400 (98.75%) | 0 | 5/400 (1.25%) |
| mquake-cf-3k-v2 | rewrite | cosine-0.85 | 215/400 (53.75%) | 0 | 185/400 (46.25%) |
| paws-wiki-test | duplicate=false | exact-hash | 400/400 (100.00%) | 0 | 0/400 (0.00%) |
| paws-wiki-test | duplicate=false | selected | 208/400 (52.00%) | 0 | 192/400 (48.00%) |
| paws-wiki-test | duplicate=false | shared-0.85 | 127/400 (31.75%) | 0 | 273/400 (68.25%) |
| paws-wiki-test | duplicate=false | cosine-0.85 | 10/400 (2.50%) | 0 | 390/400 (97.50%) |
| paws-wiki-test | duplicate=true | exact-hash | 399/400 (99.75%) | 1 | 0/400 (0.00%) |
| paws-wiki-test | duplicate=true | selected | 138/400 (34.50%) | 1 | 261/400 (65.25%) |
| paws-wiki-test | duplicate=true | shared-0.85 | 118/400 (29.50%) | 1 | 281/400 (70.25%) |
| paws-wiki-test | duplicate=true | cosine-0.85 | 6/400 (1.50%) | 1 | 393/400 (98.25%) |
| snli-test | contradiction=false | exact-hash | 400/400 (100.00%) | 0 | 0/400 (0.00%) |
| snli-test | contradiction=false | selected | 397/400 (99.25%) | 0 | 3/400 (0.75%) |
| snli-test | contradiction=false | shared-0.85 | 397/400 (99.25%) | 0 | 3/400 (0.75%) |
| snli-test | contradiction=false | cosine-0.85 | 368/400 (92.00%) | 0 | 32/400 (8.00%) |
| snli-test | contradiction=true | exact-hash | 400/400 (100.00%) | 0 | 0/400 (0.00%) |
| snli-test | contradiction=true | selected | 400/400 (100.00%) | 0 | 0/400 (0.00%) |
| snli-test | contradiction=true | shared-0.85 | 400/400 (100.00%) | 0 | 0/400 (0.00%) |
| snli-test | contradiction=true | cosine-0.85 | 397/400 (99.25%) | 0 | 3/400 (0.75%) |

| Synthetic example | Arm | Embedding cosine | Outcome |
|---|---|---:|---|
| ac2 | cosine-0.85 | 0.8477 | admitted |
| ac2 | selected | 0.8477 | admitted |
| ac3 | cosine-0.85 | 0.2677 | admitted |
| ac3 | selected | 0.2677 | admitted |

## minilm (`org.modeljars.huggingface:second-state.all-minilm-l6-v2-embedding-gguf.q4_k_m:2.0.0-q4_k_m.2`)

Dev selection: cosine 0.97, Jaccard 0.50, score 0.3272. At cosine 0.97 every Jaccard cut from 0.00 to 0.50 (11 cuts) scores the same; the protocol's tie-break (higher Jaccard) picks 0.50. Held-out arms use cosine 0.97, Jaccard 0.50.

| Source | Stratum | Arm | Admitted | Exact duplicates | Semantic refusals |
|---|---|---|---:|---:|---:|
| mquake-cf-3k-v2 | alias | exact-hash | 400/400 (100.00%) | 0 | 0/400 (0.00%) |
| mquake-cf-3k-v2 | alias | selected | 234/400 (58.50%) | 0 | 166/400 (41.50%) |
| mquake-cf-3k-v2 | alias | shared-0.85 | 292/400 (73.00%) | 0 | 108/400 (27.00%) |
| mquake-cf-3k-v2 | alias | cosine-0.85 | 70/400 (17.50%) | 0 | 330/400 (82.50%) |
| mquake-cf-3k-v2 | distinct-hops | exact-hash | 400/400 (100.00%) | 0 | 0/400 (0.00%) |
| mquake-cf-3k-v2 | distinct-hops | selected | 400/400 (100.00%) | 0 | 0/400 (0.00%) |
| mquake-cf-3k-v2 | distinct-hops | shared-0.85 | 400/400 (100.00%) | 0 | 0/400 (0.00%) |
| mquake-cf-3k-v2 | distinct-hops | cosine-0.85 | 400/400 (100.00%) | 0 | 0/400 (0.00%) |
| mquake-cf-3k-v2 | rewrite | exact-hash | 400/400 (100.00%) | 0 | 0/400 (0.00%) |
| mquake-cf-3k-v2 | rewrite | selected | 400/400 (100.00%) | 0 | 0/400 (0.00%) |
| mquake-cf-3k-v2 | rewrite | shared-0.85 | 396/400 (99.00%) | 0 | 4/400 (1.00%) |
| mquake-cf-3k-v2 | rewrite | cosine-0.85 | 279/400 (69.75%) | 0 | 121/400 (30.25%) |
| paws-wiki-test | duplicate=false | exact-hash | 400/400 (100.00%) | 0 | 0/400 (0.00%) |
| paws-wiki-test | duplicate=false | selected | 144/400 (36.00%) | 0 | 256/400 (64.00%) |
| paws-wiki-test | duplicate=false | shared-0.85 | 126/400 (31.50%) | 0 | 274/400 (68.50%) |
| paws-wiki-test | duplicate=false | cosine-0.85 | 12/400 (3.00%) | 0 | 388/400 (97.00%) |
| paws-wiki-test | duplicate=true | exact-hash | 399/400 (99.75%) | 1 | 0/400 (0.00%) |
| paws-wiki-test | duplicate=true | selected | 101/400 (25.25%) | 1 | 298/400 (74.50%) |
| paws-wiki-test | duplicate=true | shared-0.85 | 117/400 (29.25%) | 1 | 282/400 (70.50%) |
| paws-wiki-test | duplicate=true | cosine-0.85 | 9/400 (2.25%) | 1 | 390/400 (97.50%) |
| snli-test | contradiction=false | exact-hash | 400/400 (100.00%) | 0 | 0/400 (0.00%) |
| snli-test | contradiction=false | selected | 395/400 (98.75%) | 0 | 5/400 (1.25%) |
| snli-test | contradiction=false | shared-0.85 | 397/400 (99.25%) | 0 | 3/400 (0.75%) |
| snli-test | contradiction=false | cosine-0.85 | 376/400 (94.00%) | 0 | 24/400 (6.00%) |
| snli-test | contradiction=true | exact-hash | 400/400 (100.00%) | 0 | 0/400 (0.00%) |
| snli-test | contradiction=true | selected | 400/400 (100.00%) | 0 | 0/400 (0.00%) |
| snli-test | contradiction=true | shared-0.85 | 400/400 (100.00%) | 0 | 0/400 (0.00%) |
| snli-test | contradiction=true | cosine-0.85 | 399/400 (99.75%) | 0 | 1/400 (0.25%) |

| Synthetic example | Arm | Embedding cosine | Outcome |
|---|---|---:|---|
| ac2 | cosine-0.85 | 0.7504 | admitted |
| ac2 | selected | 0.7504 | admitted |
| ac3 | cosine-0.85 | -0.0897 | admitted |
| ac3 | selected | -0.0897 | admitted |

