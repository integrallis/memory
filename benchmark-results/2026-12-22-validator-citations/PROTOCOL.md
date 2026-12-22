# Memory #25: published-code citation validation

Frozen before corpus preparation or validator execution. This is a correctness experiment,
not a model-quality, semantic truth, retrieval-quality or latency benchmark.

## Question and decision

Does the shipped file-citation validator distinguish surviving, stale and unavailable
citations derived from published software fixes? Report the confusion matrix and hit rate
separately for CONFIRMED, REFUTED and UNRESOLVABLE. A resolvable hit means a correctly
confirmed or refuted citation, not merely a response from the validator.

PASS requires every case to match its independently prepared label, at least ten cases in
each outcome, and at least one refutation caused by a published patch. Missing populations,
input/hash mismatch, missing cases, invalid preparation or an incomplete run are VOID.
Any outcome mismatch is FAIL. No threshold changes after the run. If a defect is found,
retain the failing observations, fix it test-first, and record the candidate separately.
No default or admission-policy change follows from this experiment.

## Published source and prospective selection

Use [SWE-bench Verified](https://huggingface.co/datasets/princeton-nlp/SWE-bench_Verified),
revision `c104f840cc67f8b6eec6f759ebc8b2693d585d4a`, file
`data/test-00000-of-00001.parquet`. These are published issue/patch pairs; they do **not**
contain native citation-validation labels. The labels below are constructed from their
code states and availability controls. Do not present them as SWE-bench task-solving scores.

Order all instance IDs by SHA-256 of UTF-8 `memory25:` followed by the ID. Select the first
30 eligible instances. Eligibility, determined without calling any Java validator: the
published patch modifies an existing regular UTF-8 file and removes a nonblank line with
at least 16 non-whitespace characters. Choose the first eligible file in path order, then
its first such removed line. Record every selection and rejection with its reason.
Download that file from the task's exact `repo` / `base_commit`, verify the removed line at
the patch's old line number, and apply that file's published patch using `git apply`.
Network, source-line or patch failures abort preparation; they are not silently skipped.

Prepare three citations for each selected instance, all naming the old line number and
literal old line:

1. Original file: CONFIRMED, after asserting its bytes contain that line at that location.
2. Patched file: the independent preparer labels the old location CONFIRMED if it still
   contains the literal old line, REFUTED if the location exists but no longer contains it,
   or UNRESOLVABLE if the location no longer exists.
3. Unavailable source: the same citation under a deliberately absent checkout, labelled
   UNRESOLVABLE. This availability fault is synthetic and reported separately.

The patched arm uses real published changes. Absolute line references can become stale
when code moves; this experiment tests the current positional contract, not whether the
old statement is semantically false elsewhere. All snapshots and labels are prepared
before the Java run, independently of the validator. There is no model or hosted service.

## Evidence and checks

Keep the dataset revision/hash, selected instance IDs, repository/base commits, original
and patched file hashes, citation-text hashes, corpus manifest hash, source commit,
JDK/OS/hardware, exact commands, and one raw outcome per case. Corpus source files are
downloaded into an external cache; they are not redistributed in this repository.
The deterministic report must regenerate from committed raw observations and labels.
The summary rejects duplicate IDs, missing cases, unknown labels, empty populations and
hash disagreements. Test those rejection cases, not only the all-pass table.

Exercise the existing HTTP validation/configuration and core verification tests as well
as the new harness tests. Require the repository build, static/reachability/config gates,
benchmark-record regeneration and exact-head CI before merging. This provides #25's
missing labelled-data result alongside its already implemented surface behavior.

## Resources and limits

Local correctness only, maximum 30 published source-file downloads plus dataset metadata
and one parquet file. No paid API, model inference, provider resource or dedicated host.
No timing claim. A run budget of 300 seconds applies to the Java evaluation; compilation
and corpus download are outside it. Before reporting, capture host/JVM identity anyway.
Unknown/failed source availability must not be confused with a refuted memory.
