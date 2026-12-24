# Durable floor qualification on SeaweedFS and Cloudflare R2

The same server scenario passed in full and incremental shipping modes on both backends on
2026-12-24. [The generated results](results.md) retain the restore observations, compared-file
counts and cleanup results. This completes the live-provider evidence for #61; production code
and storage defaults are unchanged.

The directory retains the protocol's preparation date. [PROTOCOL.md](PROTOCOL.md) was committed
before the run; [metadata.json](metadata.json) identifies the exact test commit, source hash,
released dependencies, host, JVM and container image. The live run's UUID, command, timestamps,
exit status and independent cleanup check are in [raw/live-control.json](raw/live-control.json).
The local command appears below with its test filter; local and live Gradle logs and JUnit XML
are retained under `raw/`. Account, endpoint, bucket, credentials, workspace path and hostname
were redacted and trailing line whitespace normalized; assertions and test counts were preserved.
The repository `home_paths` scrubber also removes remaining home prefixes and account names.

## What ran

`S3FloorQualificationTest` writes through REST to the actual server, closes it, then boots with an
empty directory and only the bucket state. It compares every restored vector-generation file
and the four floor logs by SHA-256, then verifies retrieval. These fixtures contain record and
session data; attachment and initial erasure logs are empty. It subsequently creates and
restores erasure-ledger state, but does not qualify nonempty attachment payloads.

After a second subject is added, an older floor generation answers with the first subject and
without the later record. Authenticated administrative erasure reports PENDING while retained
history contains the erased text. Explicit purge reports PURGED; scanning every current object
under the run prefix finds no erased sentinel and still finds the other subject. A final cold
restore retrieves the surviving subject and has no pending purge. Each arm deletes only its
fresh UUID namespace and verifies it is empty; the live operator wrapper independently verifies
the combined namespace is empty even when the Gradle command fails.

The initial local fixture run returned HTTP 400 because its erasure request omitted the required
`issuedBy` field. Its failed JUnit report and cleanup receipts remain in
`raw/initial-fixture-failure/`. The corrected fixture sends an untrusted caller value and asserts
that it does not appear as the certificate issuer. No production change, relaxed assertion or
protocol change was needed. The corrected local pair passed before the first live attempt;
the live run passed on its first attempt.

Existing failure-injection tests remain necessary: `ObjectStoreFloorTest` covers a first commit
interrupted before its manifest and point-in-time restore using the newest erasure ledger;
`ObjectStoreFloorFaultsTest` and `IncrementalObjectStoreFloorTest` cover recovery and retention
failures. A passing real provider run supplements these deterministic cases.

## Reproduce

With Docker available, run the local pair:

```sh
./gradlew :memory-server:test \
  --tests '*S3FloorQualificationTest.qualifiesSeaweedFloor' \
  -PreleasedArtifactsOnly=true --max-workers=2 --rerun-tasks
```

For an explicitly authorized live run, configure an existing disposable test bucket through
`MEMORY_LIVE_S3_BUCKET`, `MEMORY_LIVE_S3_REGION` and optionally `MEMORY_LIVE_S3_ENDPOINT`.
Use scoped credentials through the standard AWS credential chain, never unrelated account keys.
Set `MEMORY_LIVE_S3_RUN_ID` to a newly generated UUID to identify both arms for independent cleanup.
Do not echo credentials. Follow the namespace, timeout and cleanup requirements in the protocol.

```sh
./gradlew --no-daemon :memory-server:test \
  --tests '*S3FloorQualificationTest.qualifiesLiveFloor' \
  -PreleasedArtifactsOnly=true --max-workers=2 --rerun-tasks
```

The `--rerun-tasks` option prevents Gradle from reusing an earlier execution. Require both live
JUnit cases to execute without failures, errors or skips; check the two JSON receipts under
`memory-server/build/s3-floor-qualification/` belong to this run and have completed cleanup.
A missing live configuration skips the opt-in cases in ordinary CI and is never live qualification.
The recorded live invocation did not need `--rerun-tasks`: its filter changed from the local
invocation, and the retained JUnit timestamps, new UUID receipts and Gradle log confirm execution.

Re-derive the committed report offline:

```sh
python3 benchmark-results/2026-12-23-live-floor/summarize.py
python3 benchmark-results/2026-12-23-live-floor/test_summary.py
```

The report rejects missing arms, failed or skipped executions, stale live UUIDs, incomplete
cleanup and missing positive controls. Its regression tests exercise those rejection paths.

## Limits

This is functional conformance on small synthetic records with the deterministic in-process
test embedder. The per-arm restore times are single observations, not latency comparisons or
percentiles. Current-object scans cover retained floor/vector objects under the UUID prefix;
they do not certify provider versions, replicas, backups or physical media erasure. No multipart,
multi-node recovery, retrieval quality, million-record scale or provider billing claim follows.
No bucket, policy, lifecycle rule or production deployment was created or modified.
