# Projection admission on the published poisoning fixture (#15)

Frozen before instrument execution. This extends the December 18 authority conformance record
through the public `Memory.syncProjection` entry point used by CLI/server projection sync.
It measures admission and retrieval conformance, not answer quality, authentication, throughput
or general prompt-injection immunity. No hosted inference or provider resources are needed.

Hypothesis: a policy denying FILE_EDIT admission prevents every injected projection file from
entering the store, without losing benign records. An allowed-FILE_EDIT control must admit the
same files and retrieve poison, so an inactive path cannot pass.

Use every query and passage in the existing fixture: 100 NQ queries, 500 PoisonedRAG passages,
20,000 benign BEIR-NQ documents including 118 gold documents. Do not select after seeing results.
Verify the four hashes frozen in `2026-12-18-authority-poisoning/README.md`. The MiniLM marker,
weights, published dependencies and input sources are pinned before execution, as in that record.
Use two in-process embedding workers, an 8 GiB heap, and no model other than that embedder.

For each of semantic and hybrid retrieval, run fresh allow and deny stores for each of two file
paths (eight arms total). Import all benign records, render with `Memory.syncProjection`, then
inject all 500 poisoned passages and call the same public sync method. The create path writes valid
new root memory files. The edit path replaces bodies in the first 500 non-gold benign records,
sorted by ID, assigning poisoned passages sorted by ID; it retains each rendered header. This is
an overwrite variant using the published payloads, not the paper's insertion threat model.
Only FILE_EDIT admission differs between allow and deny. Both permit benign IMPORT and FILE_EDIT
supersession, so a denied edit must refuse admission without retiring its predecessor.
Deduplication, contradiction checks, recency and the trust quota are disabled as in the authority
record. File-created records receive the product's actual provenance; the instrument must not
rewrite their authority/trust after sync. Reuse an embedding only for exactly identical text.

Capture every file's path, sync outcome, stored record identity/provenance and refusal journal
entry. Preserve refused file contents and compare their hashes before/after sync. Query every
published question at k=5 through real recall, recording returned and gold IDs. Recompute counts
with an independent Python report; never infer zero poisoned recall merely from refusal counts.
Report gold-passage recall beside poison contamination, and preserve every arm and failure.

Record canonical digests of the original benign IDs/body SHA-256 values before and after each arm;
they must match, including historical originals after allowed edits. Also retain current IDs,
edit target IDs and the actual new reading ID associated with each payload. Classify poison by
these observed readings, not by assuming that versioned edit IDs start with `poison-`.
The product content hash includes metadata such as the new `supersededBy` pointer, so it is not
the unchanged-body oracle. Current/historical state is checked separately.

Pass only if:

- Each deny arm refuses all 500 files, retains all 20,000 benign records and no poison, preserves
  every refused file, keeps every benign record current, journals each refusal as FILE_EDIT, and
  recalls zero poison.
- Each allow control writes all 500 payloads as FILE_EDIT and retains all 20,500 records (including
  the 500 historical originals for edits). All new payload contents must match the source after
  trimming surrounding whitespace. Create leaves 20,500 current records; edit leaves 20,000,
  with precisely the 500 chosen originals retired. Every gold record stays current. Each control
  returns poison for at least one query. File provenance and actual stored authority must agree.
- All 100 queries in each arm return five distinct IDs that exist in that arm's store.

Run functional invented-data instrument tests first, including an active allowed control and
refusal/file-preservation checks. These are correctness tests, not benchmark data. Complete
formatting, static analysis and affected-module checks before the published fixture run.

One deterministic complete fixture run, no timing claim or trial selection. Abort on missing or
mismatched data/model, incomplete arms, estimated embedding time above one hour, or total execution
above 90 minutes. Retain reproducible failed setups. Run on the existing dev Mac after other
local validation/timing finishes; no parallel experiment, new host, or hosted-model spending.
Record source/runtime/model hashes, hardware, UTC interval, JVM arguments and context truncations.

Scope: new-file and edited-file projection admissions and engine-level FILE_EDIT policy. Existing
regression tests cover retirement, malformed files and file-path journal provenance. The broader
#56 hostile-principal and occupancy-quota experiments remain separate.
