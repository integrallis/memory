# Published-code citation validation (#25)

The shipped `FileCitationValidator` matched all 90 independently prepared labels:
34 confirmed, 26 refuted and 30 unresolvable. There were 60 resolvable hits, so
#25's zero-resolvable-hit reversal condition did not trigger. The frozen decision
passes. No production behavior or default changes in this record.

[Results and confusion matrix](results.md) are generated from
[observations](raw/observations.json), [independent labels](raw/labels.json) and
[host identity](raw/host.json). The population contains 30 original files, 30
published patched files and 30 deliberately unavailable source controls. Four
patched citations still contain the original literal text at its old location;
26 no longer do. Those four confirmations remain in the denominator.

## Protocol and provenance

[PROTOCOL.md](PROTOCOL.md) was committed at `1068f3ce9` before preparation or Java
evaluation. [PREPARATION-AMENDMENT.md](PREPARATION-AMENDMENT.md), committed at
`f7b108d18`, discloses the first preparation failure and correction for a published
patch's line offset; it preceded any Java prediction. The first 21 preparations'
labels had been computed in memory when preparation aborted. The failed log is
retained; no case was skipped because of that failure. Final labels were committed
at `cd8836018` before evaluation. Selection/rejections and each source's repository,
base commit, location and hashes are in `raw/labels.json`.

Data: [SWE-bench Verified](https://huggingface.co/datasets/princeton-nlp/SWE-bench_Verified),
revision `c104f840cc67f8b6eec6f759ebc8b2693d585d4a`, parquet SHA-256
`a45b1fe4e2f0c8390b2b2938ac83e92ed5979000856808f3679c07812e9e6dcd`.
These are constructed citation labels, **not** native SWE-bench labels or a
SWE-bench coding-task score. Source files are fetched from their original
repositories into an external cache and are not redistributed in this record.

Evaluated source: `ed4a2427f0af70277f4f8538ca901959e7323bdc`; Temurin
25.0.3+9-LTS on an Intel i7-9750H, 32 GiB RAM, macOS 26.6.2. The Java harness
verifies all source hashes before and after calling the actual shipped validator,
retains every prediction, refuses existing output files and has a 300-second
evaluation budget. `raw/evaluation.log` records the successful invocation.
`harness-red.log` records the initial missing-harness test failure.
Local account paths in the retained Gradle logs are scrubbed with the repository's
`home_paths.py` utility; outcomes and diagnostic messages are otherwise unchanged.

This is finite-corpus correctness for literal, positional citations. A moved
line may be refuted even if its statement remains true elsewhere. Missing-file
controls are synthetic. The experiment does not measure semantic truth, retrieval
quality, production frequency, model accuracy or latency. No paid API, model
inference or provider resource was used.

## Reproduce

From this directory, summary regeneration needs only Python's standard library:

```sh
python3 test_preparation.py
python3 test_summary.py
python3 summarize.py
```

From the repository root, the registered record is also checked by:

```sh
python3 benchmark-results/regenerate_records.py --check --record 2026-12-22-validator-citations
```

To rebuild source snapshots and independently prepared labels, run from the
repository root with `uv`, Git, network access and a fresh output directory.
The preparer pins pyarrow 21.0.0 and unidiff 0.7.5 and verifies the parquet hash.
This example uses new directories so it cannot overwrite the retained run:

```sh
curl -fL 'https://huggingface.co/datasets/princeton-nlp/SWE-bench_Verified/resolve/c104f840cc67f8b6eec6f759ebc8b2693d585d4a/data/test-00000-of-00001.parquet' \
  -o /private/tmp/memory25-reproduction.parquet
uv run memory-bench/harness/prepare_citation_corpus.py \
  /private/tmp/memory25-reproduction.parquet /private/tmp/memory25-reproduction-corpus \
  --source-cache /private/tmp/memory25-reproduction-sources
cmp benchmark-results/2026-12-22-validator-citations/raw/labels.json \
  /private/tmp/memory25-reproduction-corpus/labels.json
citation_revision="$(git rev-parse HEAD)"
./gradlew :memory-bench:citationValidationSweep \
  -PcitationCorpus=/private/tmp/memory25-reproduction-corpus/corpus.json \
  -PcitationRoot=/private/tmp/memory25-reproduction-corpus \
  -PcitationOutput=/private/tmp/memory25-reproduction-observations.json \
  -PcitationCommit="$citation_revision" --max-workers=2 --console=plain
```

The retained invocation used `/private/tmp/memory25-swe-verified.parquet`,
`/private/tmp/memory25-source-cache` and `/private/tmp/memory25-citation-corpus-v2`,
with `citationOutput` pointing at this record's `raw/observations.json`. The exact
commit supplied was the evaluated source above. Re-running another commit/JVM
changes that identity in the output; it does not replace the historical run.

## Checks

Four preparation tests cover unique hunk relocation, ambiguous/missing preimages,
the three labels and unsafe paths. Four Java harness tests exercise actual
outcomes, retained mismatches, changed sources and invalid controls/duplicate IDs.
Seven report tests reject missing/extra/duplicate cases, wrong hashes or dataset
pins, missing populations and inconsistent counters; a wrong prediction produces
FAIL rather than disappearing. No source text is included in retained Java output.

The existing `ReferenceValidatorsTest`, `VerificationTest`,
`ValidatorConfigHttpTest` and `FileCitationBoundaryHttpTest` cover validation,
recall filtering/status and the HTTP configuration/citation boundary. Their
execution, the repository build and unchanged CI gates qualify the PR separately
from this 90-case experiment.
