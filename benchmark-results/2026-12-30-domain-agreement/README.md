# Object-domain agreement on published extraction outputs

The same object-domain threshold does not pass the frozen preliminary safety screen across these
six extraction cohorts. Only Gemma 3 4B has a passing threshold, 0.10: seven of ten labelled
same-relation pairs recovered with no fusion among 266 labelled different-relation pairs. The
current Qwen3.5 4B cohort recovers at most two of thirteen positive pairs without a forbidden
fusion. SmolLM3 and Qwen3.5 2B have insufficient positive labels; they are not successful controls.

[Generated results](table.md) and [all thresholds and pair outcomes](summary.json) retain the
negative results. No production default or threshold is changed. A passing retrospective screen
does not establish held-out safety, extraction quality or an answer-quality improvement.

## Scope and provenance

The [protocol](PROTOCOL.md), [inputs](inputs.json), production probe, labeler and source-template
inventory were committed before this analysis at
`83e1e8a29e7e0641e4e3399b6726cbd00270688c`. This was a retrospective analysis of the final six
complete S1 extraction outputs in `../2026-11-03-local-extraction-s1/`, not a fresh model trial.
Each output covers the same first twenty chunks of FactConsolidation's 32k context. The earlier
failed extraction attempts remain in that original record. This does not cover all eight samples
required by #52 or supply a second independent dataset.

The source-grounded labels use complete normalized subject/object matches to complete numbered
statements in the same input chunk. Predicate spelling and candidate domain overlap do not assign
the labels. Eligible names need three distinct source statements, one source relation, and no
ambiguous match. Unsupported facts remain in the production domains but cannot supply labels.
All source matches, excluded predicates and denominators are retained. The template inventory is
not human adjudication; limited coverage prevents interpreting the label set as all possible
semantic mistakes.

`DomainProbe.java` replays every extracted claim through the production Memory engine and calls
the real Memory facade's domain-agreement preview at all 21 frozen thresholds. All 126 previews
agree with an independent Python Jaccard/connected-component oracle. The report also independently
checks the actual merge-member claim/subject counts, shared subjects, selected target, direct
signal edges, key moves and before/after totals. It checks transitive forbidden fusions, including
pairs whose direct overlap would not merge them.

This is a reconstruction for a dry run, not a restored historical deployment: timestamps are
fixed and no historical admission policy, extractor cardinality registry or review state is
replayed. The retained `newlyFiring`/`stoppedFiring` projections use that default single-valued
configuration and are not observed applied supersessions. No proposed merge was applied. Every
preview leaves the actual records and journal equal to their pre-preview snapshots, and the
installed-none control proposes no merges. There are no inference calls or latency claims.

## Retained attempts and verification

- `control-1/`: synthetic bridge control through the actual production preview. It passes all
  thresholds and unchanged-state checks; the published-data reporter refuses to score it.
- `published-1/`: the single complete attempt, including source chunks, raw labels and plans,
  runtime JAR hashes, instrument hashes, JDK, platform, source commit, UTC timestamps and logs.
  JSON compression is lossless; transport hashes are in each attempt's `manifest.json`.
- `test_analysis.py`: label ambiguity, unsupported facts, repeated overlap, transitive forbidden
  fusions, zero-positive coverage, object normalization and malformed input checks.
- `test_record.py`: byte-for-byte regeneration plus deliberately corrupted retained observations.
  It rejects changed labels, missing cohorts/thresholds, false state checks, changed domains,
  components and evidence counts, including when the transport manifest is deliberately removed.

Authenticated HTTP regression tests also pass: `PredicateConsolidationHttpTest` and
`PredicateConsolidationReviewHttpTest` cover explicit domain thresholds, read-only preview,
operator review, stale-plan compare-and-set refusal, journalled application and revert, and an
agent's inability to accept or revert its own proposal. These are functional tests, not dataset
quality measurements.

Regenerate without Java, inference, network or external data:

```sh
python3 benchmark-results/regenerate_records.py --check --record 2026-12-30-domain-agreement
```

To rerun the actual Java preview against the pinned revision, generate a runtime classpath with
`runtime.init.gradle` (task `:memory-bench:domainProbeRuntime`), extract the retained source chunks,
and invoke `run.py qualify --chunks <json> --classpath <file> --java-home <jdk25> --out <new-dir>`.
The runner requires clean committed source and refuses an existing output directory. A new source
revision produces a new attempt; it must not overwrite this record.

## Issue boundaries

This supplies #53's labelled threshold sweep and #54's actual benchmark-scope dry run with evidence
counts. Domain agreement remains opt-in and review-gated. This record does not establish the
catch-up plan's CR headline after applying a pass, nor a reduction in fragmentation across the
full #52 population. Those unmeasured requirements remain open; there is no recommendation to
apply a dataset-selected threshold or declaration that all acceptance criteria are complete.
