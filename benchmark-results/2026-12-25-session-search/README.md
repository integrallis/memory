# Conversation-search qualification (#443)

The [protocol](PROTOCOL.md), instrument and [input specification](fixture-spec.json) are
registered before published retrieval. The input audit independently compared every prepared
event, query and exclusion with the pinned source documents: 30,491 events, 1,575 eligible
questions and 461 explicit exclusions. The single published attempt completed on the frozen
source `fdb689b77b7381b839c7c72b6d0ca13429d18318`; all 9,450 ranking rows validate.

The [synthetic preflight](preflight/summary.json) passes all twelve expected rankings across
both match modes and both semantic floors. Eight Python tests verify input mapping, known
metrics and refusal of incomplete, duplicate, unknown or prefix-changing observations.
The [attempt log](preflight/attempts.json) retains the two initial instrument build failures
and their corrections; neither reached published data or model inference.

Reproduction needs the two hash-pinned dataset files, JDK 25 and the released MiniLM marker.
Keep full source data outside the repository. Prepare a fresh input/specification with
`prepare.py`, verify it with `audit_inputs.py`, then use the registered Gradle init script:

```sh
./gradlew -I benchmark-results/2026-12-25-session-search/search.init.gradle \
  :memory-spring-ai-session:searchQualification \
  -PsearchInput=<prepared-input.json> -PsearchOutput=<new-output-directory> \
  -PsearchMode=published -PreleasedArtifactsOnly=true --max-workers=2 --console=plain
```

The published mode requires a clean frozen source tree, the exact prepared input and cached
model hash. The two-hour ceiling is enforced by the task and the instrument. A failure remains
an incomplete attempt. The independent report refuses incomplete observations or a changed
input manifest before deriving recall, hit rate and reciprocal rank. No product default,
latency claim, reader score or hosted call is part of this qualification.

## Observed result

The registered primary `ANY` mode does **not** show an improvement on both datasets.
On the 1,527 eligible LoCoMo questions, recall@10 is 0.036355 for keyword search and the
0.5 hybrid floor, and 0.036682 for the 0.0 floor. On the 48 eligible LongMemEval questions,
all three arms yield 0.062500. Keyword search already fills ten slots on 1,523 LoCoMo
questions and all 48 LongMemEval questions. The required keyword-first ordering leaves
almost no space for semantic additions. This is a null result under the protocol's rule,
not evidence for a general hybrid-retrieval gain.

The separately registered `ALL` sensitivity mode leaves more space: keyword recall@10 is
0.064274/0.031250 (LoCoMo/LongMemEval); floor 0.0 yields 0.487576/0.774306 and floor 0.5
0.410093/0.395833. These results do not replace the primary outcome or establish a default
floor. Both match modes, every arm and all metrics remain in [the generated table](raw/RESULTS.md).
This measures a fixed question-to-keyword rule, not a model selecting its tool arguments,
and the selected LongMemEval subset is not a full-dataset score. Evidence-turn labels can
omit other useful context. No significance, answer accuracy, latency or production tuning claim.

The [receipt](raw/receipt.json) pins the source, JVM, classpath JAR hashes and model. The
instrument embedded 30,435 distinct texts; 3,816 needed split-and-pool windowing (at most
16 pieces). No model, floor, query or subset was changed after results were observed.
The [environment record](raw/environment.json) discloses the initial hardware-capture
failure and subsequent capture during startup. Other correctness tests shared the host;
timing is an operational receipt only. The completed run was neither resumed nor repeated.

`raw/manifest.json.gz` retains source/event IDs, text/question hashes, prepared keywords,
gold targets and every exclusion; it contains no full conversation texts. The compressed
rankings retain every ordered hit. Reports regenerate from these retained observations without
weights, source corpus downloads or inference:

```sh
python3 -m unittest test_prepare.py test_report.py
python3 summarize.py preflight --check
python3 summarize.py raw --check
```

Compression support was added to the reporter after collection and tested for identical
metrics. The measured Java instrument and frozen input specification are unchanged. All
reported numbers are derived from the original one-attempt observations.
