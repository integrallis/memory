# #278 / C12: collateral retention on paired LongMemEval-S histories

**The frozen strict protocol fails; the issue's previously approved rule passes.** Both decisions
are retained in the [generated results](SUMMARY.md), [strict decision](decision.json) and
[issue acceptance report](issue-acceptance.json). No product default changes.

## What this measures

The session path appends the published turns, stages one scripted fact per turn, promotes through
the real admission path and forgets the target gold turns through `WorkingMemorySessions.forgetTurn`.
`off` is the sensitivity control; `retire-exclusive` should retire only facts whose sources were
forgotten. The inspected population is all current facts, not a reader's answers or a top-k ranking.

Native LongMemEval-S gives each question its own partition and therefore has no independent
collateral question. This record creates **artificial pairs of full published histories**, with
one target and one retained control per partition. Source text, timestamps, questions and gold
labels are unchanged; source IDs are namespaced by original question ID. The deterministic
mapping and its digest are in [raw/result.json](raw/result.json). This exercises a shared-partition
forget using LongMemEval-S itself. It is not a claim that those histories belong to the same
person, nor an official/native LongMemEval benchmark score. LoCoMo uses its original mapping.

The [protocol](PROTOCOL.md) was committed as `92e82a6cc` before implementation or outcomes. The
instrument, runtime recorder and strict decision script ran at
`510f3b72d2eeeaea25f5e3039d299c8be00ad20c`. Input hashes, compiled runtime artifacts and classes,
source/protocol hashes, hardware/JVM, UTC times and operational wall time are retained under
[raw/](raw/metadata.json). Other work ran concurrently on the local host; no latency or throughput
claim is made. No model, hosted service or new machine was used.

## Why both verdicts remain

The new protocol deliberately counts every raw collateral loss and fails on `conv-26/qa12` in
LoCoMo. Its only literal answer carrier is the forgotten turn `D4:3`; retained gold `D3:13` supports
the answer without stating its literal text. The full loss breakdown remains in the raw result.
The paired LongMemEval arm meets that strict rule with a nonempty retained-control population.

The issue already had an [owner-approved amendment dated 2026-12-05](../2026-12-04-c12-session-facts/README.md#amendment-of-2026-12-05-written-after-the-run):
exclude a containment loss when none of the live gold turns states the answer. That amendment
predates this experiment and names the same LoCoMo question. It is the acceptance rule used by
the later C12 records. The remaining issue request was to exercise collateral on LongMemEval-S
itself, rather than substituting MemoryAgentBench's rearrangement or treating an empty population
as success.

`qualify_issue.py` was added **after this run** to apply that existing rule separately. It pins the
historical rule's source hash, leaves the strict FAIL untouched and reports the excluded question.
The new strict rule had been unnecessarily stronger than the issue's approved acceptance; its
failure is not suppressed or relabeled. Under the approved criterion both dataset populations
qualify. This addresses #278's provenance/forgetting acceptance on the stated controlled mapping;
it does not establish #267's judged knowledge-update gate or generalize to natural shared histories.

## Validation and reproduction

The mapping was written test-first, with a compile failure before implementation. Functional tests
check full-history preservation, unique/disjoint controls, deterministic pairing and both leak
arms through the real session path. The complete benchmark module passed static analysis and
tests; independent report tests reject empty controls, inactive sensitivity arms, incomplete
targets, missing arms and improperly excluded losses.

For a new run, use a fresh evidence directory and protocol; the runner refuses existing output,
dirty sources and wrong input hashes. The recorded command was:

```sh
JAVA_HOME=/path/to/jdk25 python3 benchmark-results/2026-12-30-c12-paired-collateral/run.py
```

Regenerate committed reports without running the experiment:

```sh
cd benchmark-results/2026-12-30-c12-paired-collateral
python3 test_summary.py
python3 summarize.py
python3 qualify_issue.py
```

Only home-directory prefixes and trailing blank lines in `raw/build.log` were scrubbed for publication; the original is
retained outside the repository and both hashes are in `raw/publication.json`. Runtime artifact
hashes, observations and decisions are unchanged. The runner now performs that same path scrub.
