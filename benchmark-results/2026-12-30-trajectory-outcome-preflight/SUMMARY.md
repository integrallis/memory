# Outcome-filtered prior-task recall

**Decision: KILL**

File-localisation proxy only; no generated lessons, reader, agent resolve rate, or general failure-memory claim.

| Dataset | Queries / repositories | All precision | Resolved precision | Paired difference [95% CI] | Unresolved slots |
|---|---:|---:|---:|---:|---:|
| python | 233 / 8 | 0.008361 | 0.007794 | -0.000567 [-0.001712, 0.000244] | 21.202% |
| java | 20 / 3 | 0.011504 | 0.009160 | -0.002344 [-0.008475, 0.001778] | 50.000% |

Exact cosine retrieval; top five bounded records. Paired hierarchical bootstrap by repository and query,
10,000 draws, seed 295. Three insertion-order seeds are averaged within a query, not independent replicates.
S/F and A/L equivalence is asserted. The status-rendered arm has no reader and cannot test use of that label.

No production default changes. The adoption rule did not pass; X2 is not run.
