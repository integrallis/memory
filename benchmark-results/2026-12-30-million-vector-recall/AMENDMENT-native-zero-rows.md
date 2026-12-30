# Native zero-row amendment after an input-validation failure

Attempt 1, GitHub Actions run `52740363253`, source
`f4631ad944a1db3cefd3392207a1ce3889fb3511`, passed its small controls, export and idle preflight,
then stopped during brute ingestion at native training row 7,030. The reader's zero-norm refusal
was stricter than both Memory adapters: their normalizers preserve zero vectors, which the exact
index defines to score zero. No full index, measured query or recall/timing result was produced.
The failed attempt and its partial outputs are retained; it is not a scale qualification.

A full source-array census found ten native zero training rows (zero-based indices):
7,030; 113,718; 141,476; 184,972; 192,125; 224,797; 244,963; 244,966; 618,475; 620,273.
All 1,000 queries have nonzero norms. Neither array contains nonfinite values.

Amend only the reader's zero-norm restriction: preserve all native zero rows exactly and exercise
the adapters' declared zero-similarity behavior. Reject nonfinite values, changed shape, missing
rows and altered bytes as before. No row is removed, replaced, normalized by the exporter or
reordered. Record zero-row indices independently during HDF5 export and Java ingestion and
require them to reconcile. Add controls containing both stored zero vectors and a zero query;
the latter verifies the deterministic equal-score boundary against the exact adapter.

All original source hashes, populations, dimensions, query/cutoff order, HNSW settings, heap,
fork order, timing rules and recall thresholds remain unchanged. This amendment follows an
input-validation failure before retrieval outcomes; it is not a relaxed recall threshold or a
retry of a measured recall failure. Commit the amendment and corrected instrument before attempt 2.
