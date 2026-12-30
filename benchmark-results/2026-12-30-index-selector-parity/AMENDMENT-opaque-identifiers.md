# Remove label-bearing native IDs before selector qualification

Attempt 1 used source 40e38537ed2e47d31aeae5d6d7d90ee36d25682f. While the run was in progress,
source review identified that native LongMemEval session identifiers distinguish answer sessions
with an `answer_` prefix. BY_ID would sort benchmark annotation information, rather than neutral
storage identity. Its selector comparison is inadmissible irrespective of its scores. Two complete
replicates and the interrupted third are retained. No aggregate selector results were read to make
this correction; the defect follows from the source identifiers and the BY_ID algorithm.

For attempt 2, every stored ID is the first 32 hexadecimal characters of SHA-256 over UTF-8
`question_id + NUL + native_turn_id`. Use the same mapping for every arm and recall comparator.
This fixed mapping uses no answer text, labels, selector or outcome and exposes no lexical answer
prefix. Native IDs remain recoverable from the pinned dataset and this explicit mapping; preserve
native gold IDs separately in raw output. Refuse any collision. Independently reconstruct the
mapping and selector order in the reporter. This also removes label-bearing IDs from recency's
tie-break and retrieval's tie-break. There is no hash seed search.

All input text, timestamps, vector bytes, 125/119 question population, both budgets, tokenization,
arms, metrics, three fresh replicates and 2-point decision gate remain unchanged. Index token cost
may differ because actual link text now uses opaque 32-character IDs; measure that cost rather
than carrying over counts from the rejected run. Commit the amendment and regression before the
new run. Attempt 1 must never be summarized as qualification evidence.
