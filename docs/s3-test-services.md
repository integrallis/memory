# S3 integration test services

The local and CI S3 fixture is SeaweedFS `4.59`, pinned by release and multi-platform image digest in
`SeaweedS3Fixture`. It replaces the Pigsty-built MinIO image after the upstream
[MinIO community repository](https://github.com/minio/minio) was archived. The service is a disposable
test container; Memory continues to use its existing AWS SDK adapter and configured S3 endpoint.

The fixture enables authentication and waits for the S3 endpoint to reject an unsigned request
before starting tests. Credentials are test constants. Docker is optional locally and mandatory in
CI: missing Docker fails CI rather than silently passing with no storage tests.

## What the tests establish

`SeaweedStorageContractTest` runs the released Vectors storage contract against the real endpoint:
26 checks for read/write, ETags, conditional writes, listing, deletion and range edge cases. Two
additional cases start eight concurrent conditional writers. Both creation and replacement must
have exactly one successful writer, whose bytes remain stored.

`S3FloorRestoreTest` exercises full-generation and incremental shipping through the running Memory
server. A second server starts with an empty directory and restores from the bucket. The tests
check restored log hashes, configuration and retrieval. The separate real-provider case remains
opt-in through `MEMORY_LIVE_S3_BUCKET`, `MEMORY_LIVE_S3_REGION` and, optionally,
`MEMORY_LIVE_S3_ENDPOINT`.

`S3FloorQualificationTest` adds the same complete scenario on SeaweedFS and an opt-in live provider:
all restored vector files and floor logs match, an older generation answers independently,
authenticated erasure progresses from PENDING to PURGED, every retained current object is scanned,
and a final cold restore preserves the other subject. Each arm uses a fresh UUID prefix and verifies
cleanup. [The retained qualification record](../benchmark-results/2026-12-23-live-floor/README.md)
contains the successful SeaweedFS and Cloudflare R2 runs, reproduction commands and limitations.

Run the container cases with Docker available:

```sh
./gradlew :memory-server:test \
  --tests '*SeaweedStorageContractTest' --tests '*S3FloorRestoreTest' \
  --tests '*S3FloorQualificationTest.qualifiesSeaweedFloor' \
  -PreleasedArtifactsOnly=true --max-workers=2
```

The first qualification on 2026-12-23 passed all 30 container cases with zero failures or skips,
using Vectors 0.1.48, Models 0.5.26 and ModelJars 0.1.84 from Central. The real-provider case was
skipped because no live bucket was configured. The container checks also run in the normal build.

This does not qualify large multipart uploads, multi-node failures, bucket versioning, provider-level
physical erasure or production performance. The concurrency cases are functional checks, not a
formal linearizability proof. Keep real S3/R2 qualification separate.

## Other candidates

- [SeaweedFS](https://github.com/seaweedfs/seaweedfs) provides the single-process `weed mini` mode
  used here. Its broader feature claims are not substitutes for the application tests above.
- [RustFS](https://docs.rustfs.com/en/reference/s3-compatibility) publishes tested S3 subsets and
  explicit exclusions. It is a candidate for a second independent implementation; run these same
  contracts and restore scenarios before adding it to CI or recommending a deployment.
- [Garage](https://garagehq.deuxfleurs.fr/documentation/design/goals/) targets lightweight,
  storage across geographic locations. Its
  [compatibility table](https://garagehq.deuxfleurs.fr/documentation/reference-manual/s3-compatibility/)
  lists no bucket versioning. Evaluate that narrower surface against deployment requirements and
  qualify conditional writes explicitly.

No existing bucket or deployment is migrated by this fixture change.
