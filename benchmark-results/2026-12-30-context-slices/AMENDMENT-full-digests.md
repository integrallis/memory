# Instrument correction before the second attempt

The first attempt at source dc9014b2faa84ddfd4a500bc697ddc4e63cafc01 completed all
three replicas, but the independent report rejected `casesSha256`. The Java instrument called
EmbeddingCache.digest, whose documented cache-key implementation returns only the first 16 bytes
of SHA-256. The input, rendered-text and cases fields were therefore incorrectly named full digests.
No coverage result was accepted or used to select a policy.

Retain the rejected attempt and frozen source. Replace only the instrument digest helper with the
full standard SHA-256 output, add the known `abc` functional control, and rerun the same populations,
policies, budgets, replicas and resource ceilings from a newly committed source. The independent
report and original protocol stay unchanged. This is a provenance correction, not a new outcome
threshold or an allocation adjustment.
