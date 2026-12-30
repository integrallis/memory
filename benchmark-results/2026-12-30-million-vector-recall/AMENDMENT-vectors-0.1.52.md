# Released zero-norm fix before attempt 2

The native-zero census exposed a Vectors defect in addition to the experiment reader's refusal.
An unnormalized COSINE HNSW build accepted a zero vector but then failed when its queue received
NaN. Normalized cosine and IVF handled zeros differently. Vectors PR #270 defines raw cosine zero
(normalized score 0.5) for finite zero-norm inputs at the shared vector-operation boundary, with
database and portability tests. The actual Memory brute/HNSW adapter zero control passes against
that corrected build.
Its release preparation is #271, version 0.1.52.

Attempt 2 must use the published Vectors 0.1.52 artifacts, resolved without mavenLocal. Retain
every actual runtime JAR hash and reject a mixed Vectors runtime. The original failed attempt used
0.1.51 and remains in this record. Do not run the qualification until the release has passed its
Central publication and independent consumer checks.

This is a dependency correction after an ingestion failure, before any full-corpus retrieval
outcome. Together with AMENDMENT-native-zero-rows.md it preserves every native zero row. It does
not change the source, populations, dimensions, index/search settings, fork order, heap, deadline,
recall thresholds or timing gates. Commit this amendment and the corrected controls before the
next observation; no automatic retry or tuning based on the outcome is authorized by this record.
