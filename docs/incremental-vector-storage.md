# Incremental vector storage

An object-store floor can ship vector generations as immutable shared chunks. Enable it with
`MEMORY_STORAGE_INCREMENTAL_VECTORS=true` (Spring property
`memory.server.storage.incremental-vectors`) alongside an existing `s3` or `local-file` storage
configuration. `/api/v1/config` reports `storage.vectorShipping: incremental`; the default reports
`full`. The setting has no effect when object-store storage is disabled.

Use a new empty remote prefix, or reopen a prefix already using incremental shipping. A format
mismatch is refused before opening the local cache. Changing the setting does not migrate an
existing store. Keep one active producer per prefix and use a backend with strongly consistent
object reads and listing. The floor's conditional manifest updates do not turn the vector
publisher into a multi-writer service.

The publisher uploads content-addressed chunks and a complete recipe for each vector generation.
Unchanged chunks can be reused across generations. Local unquantized FLAT/HNSW mutations also
reuse immutable vector and metadata parts, with consolidation at the fixed 32-part limit. Both
shipping modes use those local parts; full shipping still transfers the complete logical generation.
Neither mechanism promises lower request counts, latency or storage-provider cost for every workload.
Existing format-5 stores require the explicit [format-6 upgrade procedure](vector-format-upgrade.md).

## Recovery and retention

### Grouping local vector writes

`MEMORY_STORAGE_GROUP_VECTOR_COMMITS=true` (Spring property
`memory.server.storage.group-vector-commits`) groups locally durable vector writes at the floor's
existing commit boundary. It works with either full or incremental shipping and is off by default.
`/api/v1/config` reports `storage.vectorCommit: grouped` when enabled and `each-write` otherwise.

Between floor commits, ordinary vector writes append to a synced local write log and are immediately
searchable. The first nonempty commit and the existing write-log size threshold can also fold a
generation. A floor commit folds pending writes, waits for a complete vector upload, then publishes
its descriptor. An upload failure leaves that descriptor uncommitted; a later attempt can retry the
same checkpoint without another write. Closing the index before the floor folds the final tail.

Losing the local disk still recovers only the last published floor. A surviving local checkpoint
whose upload was interrupted is uploaded during reopening, before exposing the index to writers.
Disabling grouping replays a surviving write log before returning to per-write generation commits.
Before rolling back to an older Memory version, drain and close the grouped writer successfully.
The remote formats are unchanged. Grouping adds upload waiting to a floor commit; it does not
establish a latency or provider-cost improvement.

### Published snapshots

The floor's committed descriptor names the vector generation that belongs with its record logs.
A cold restore reads that exact generation, verifies its payload, and fails if it is missing or
corrupt. It does not silently substitute the latest vector upload. A crashed producer may have
uploaded newer vector snapshots without committing the corresponding floor descriptor. A restored
producer keeps those uploads out of new descriptors and allocates new vector generation numbers
above both the observed remote head and visible unfinished generation keys.

In both shipping modes, a floor commit waits for its own vector publisher to confirm the upload
before it captures the record logs. A remote `CURRENT` update from an interrupted previous writer
does not confirm the recovered writer's checkpoint, even if it arrives after recovery opens.
A floor opened without a vector index carries forward its committed vector generation. Closing
the index does not discard an unconfirmed target: the floor refuses to commit that snapshot.
Both grouped and per-write shipping retain their latest checkpoint for a later floor commit to
retry without another write. Reopening a surviving local checkpoint also waits for its upload;
an unavailable backend refuses that reopen rather than treating the checkpoint as confirmed.

Generation payloads use conditional creation and `CURRENT` uses a conditional update. An identical
payload can be retried; a conflicting payload or pointer is refused. A surviving local checkpoint
that conflicts with another writer's publication is refused during recovery, without advancing the
floor. These checks protect publication integrity; they do not provide concurrent-writer support.
Stop older writers that use unconditional publication before upgrading a prefix to this version.

Vector retention follows the floor's retained descriptors
(`memory.server.storage.retain-generations`). Uploading several vector generations while a floor
commit lags does not delete the older committed snapshot. After the floor advances its retention
boundary, cleanup deletes retired recipes, then chunks unreferenced by any retained recipe. A
failed cleanup is reported and can be retried; it does not advance the floor to an unverified
snapshot. Point-in-time restores must finish before the application retires the descriptors they
use; there is no cross-process restore lease.

Erasure compaction and the floor's history purge remove retired recipes and unreferenced chunks
from the backend's current object namespace. Provider object versions, replicas and backups have
their own retention policies; this mechanism does not certify their physical erasure.

## Qualification

`IncrementalObjectStoreFloorTest` covers cold recovery with uploads beyond the committed floor,
generation-number reuse prevention, descriptor-controlled retention, purge, and refusal of format
changes. Recovery and purge run against both heap and local-file backends. Server scenario 264
enables the setting, writes and updates records, wipes the local data directory, restores from
the separate backend directory, and resumes writes across another restart.
`IncrementalStorageErasureHttpTest` drives the server's erasure endpoint, checks the purge
certificate against raw local and bucket bytes, and cold-restores the surviving subject.
`S3FloorRestoreTest` exercises both shipping modes against SeaweedFS in CI; the
[S3 test-service guide](s3-test-services.md) records its contract checks and limits. Qualification against a
live provider account remains separate from these deterministic tests. The
[live floor qualification record](../benchmark-results/2026-12-23-live-floor/README.md) retains
successful full and incremental server scenarios on Cloudflare R2, including byte comparison,
historical queries, current-object purge scans, cold restore after purge and verified cleanup.
