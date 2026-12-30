# Full embedding-recipe rebuild on a published scope (#34)

Frozen before model opening, rebuilding or timing. This is rebuild correctness and cost, not a
model-quality comparison. Use the complete candidate-paragraph set of the first question returned
by the pinned HotpotQA DatasetSweep loader. Keep all paragraphs and the native query; no text
truncation, filtering or authored replacements. Retain the dataset hash, native IDs, exact input
hashes, record count and model-token counts. If the chosen models cannot embed an input, stop and
retain that failure rather than quietly narrowing the scope.

Model A is the existing ModelJars all-MiniLM-L6-v2 Q4_K_M marker; model B is its Q5_0 marker,
both 384-dimensional. Resolve exact marker versions and GGUF hashes before execution. Both use
the production ModelJarsEmbedder and declare no text prefixes. One model instance, two kernel
threads, a fresh JVM per replicate, local CPU only. No hosted calls or provisioned resources.

For each of three independent fresh data directories:

1. Open A, record model readiness separately, and persist every native paragraph with its ID.
2. Close A. An ordinary B open must refuse and name both recipes; compare all index file hashes
   before and after refusal. No document or index file may change.
3. Follow the documented production VectorCollectionIndex.rebuildIn plus Memory.reindexAll path
   under B. The new index must be empty before reindex, and reindex must report every record,
   with exactly one B embedding call per record. Report index recreation, reindex and total wall
   time separately from model readiness. Durable records must retain their identities/content.
4. Compare the rebuilt vectors and ordered query results with an independent fresh B-only store
   over the same records. Compare normalized vectors within 1e-6 absolute error and preserve
   every returned ID. This is the exact same-runtime rebuild oracle, not an external model oracle.
5. Cold reopen under B: recipe unchanged, every vector present, reindex count and embedding calls
   zero. Opening A must now refuse. Existing server tests independently prove /config reports
   the actual collection recipe and that the server invokes this rebuild path.

Before timing, require a recorded idle-host preflight (last three two-second samples >=90% idle,
no other active build/qualification/model process) and sufficient free disk. Run correctness
controls before retaining performance observations. Preserve every failed preflight and run.
No latency threshold is imposed: acceptance requires complete rebuild, parity and measured cost
on this native scope. Report all three replicates without extrapolating to larger stores.
Commit source/protocol before execution; retain JVM/runtime/model/dataset hashes, hardware,
invocations and UTC boundaries. Publish only IDs, hashes, counts and observations, not corpus
text. Derived summaries must regenerate byte-for-byte.
