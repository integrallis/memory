# Governed long-term memory

Memory combines claim admission, bi-temporal validity and retrieval in an in-process library.
The implementation and its evidence are described in [Where Memory fits](../positioning.md).
This page replaces an early strategy proposal; it is not a product roadmap or a scale claim.

A correction can close an earlier reading while retaining it for historical queries. Admission
can also refuse a write or leave a contradiction for review. See the
[REST contract](../rest-api.md), [journal format](../journal-format.md) and
[profiles](../profiles.md) for the controls available to applications.

The storage choices covered by this repository are the embedded stores and the optional
S3-compatible durable floor. The latter retains a single-writer contract; see
[incremental vector storage](../incremental-vector-storage.md). It does not turn memory into
a multi-writer service.

Published measurements live in the [generated evidence page](../evidence.md), with their exact
protocol and limitations. A successful functional scenario establishes behavior, not reader
accuracy, throughput or a comparison against another system.
