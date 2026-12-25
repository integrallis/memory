# Conversation-search qualification (#443)

The [protocol](PROTOCOL.md), instrument and [input specification](fixture-spec.json) are
registered before published retrieval. The input audit independently compared every prepared
event, query and exclusion with the pinned source documents: 30,491 events, 1,575 eligible
questions and 461 explicit exclusions. No published retrieval result is reported yet.

The [synthetic preflight](preflight/summary.json) passes all twelve expected rankings across
both match modes and both semantic floors. Seven Python tests verify input mapping, known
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
