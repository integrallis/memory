# Live object-store floor conformance (#61)

Frozen before the first provider run. Baseline: Memory `1f9266f49cfcfa1daa41a9fc50e5671049335f0e`, using released Vectors 0.1.48, Models 0.5.26 and ModelJars 0.1.84. This is functional conformance with synthetic sentinel records, not retrieval-quality or latency benchmarking.

## Workload and acceptance

Run the same server scenario with full and incremental vector shipping against the pinned SeaweedFS fixture, then the existing configured Cloudflare R2 test bucket. Use the real AWS SDK adapter and deterministic in-process test embedder. No external inference or new provider resource is needed.

For each arm:

1. Create a fresh `memory-floor-it/<run-uuid>/<arm>/` prefix; refuse a nonempty prefix. Write one subject's sentinel record over authenticated REST, close the server, and retain the committed floor generation and local file hashes.
2. Restore into an empty directory. Require byte equality for all four record/session/attachment/erasure logs and every file of the restored vector generation. Record `/config` restore time and generation, plus hashes. Search must return the sentinel. Add another subject's record and close.
3. Restore the older floor generation into a separate empty directory and query it through the server without remote writing: the first subject is present and the later subject is absent.
4. Reopen the latest state. Require positive raw-byte controls for both sentinels in the bucket. Erase the first subject through the authenticated administrative route. Verify PENDING while retained history still contains its text; run the purge and require PURGED, no erased sentinel in any object under the run prefix, and the other subject's sentinel still present.
5. Cold-restore again and require the erased subject absent, the other subject searchable, and no pending purge. Delete only objects in this arm's UUID-scoped prefix in `finally`; list it again and require zero remaining objects.

All assertions must pass in both shipping modes. Do not retry assertion failures until green: retain the failed receipt, diagnose, and freeze any corrected protocol separately. Missing live configuration skips ordinary CI; an explicitly requested qualification must require two live results and zero skips.

## Operational bounds

Reuse the existing R2 endpoint/bucket and its scoped credentials from the operator's local configuration. Never use the unrelated AWS account credentials, create a bucket, or alter bucket policy/lifecycle. Write no production data. Limit the run to two small-record arms, at most 20 minutes overall, and stop if the run namespace exceeds 100 MiB or 1,000 objects. Cleanup is restricted to the generated UUID prefix, including on failures.

R2 operation/storage charges and billable-unit rounding are documented at https://developers.cloudflare.com/r2/pricing/ (checked 2026-12-23). Record request/object evidence where observable; do not equate a small prorated usage estimate with an account billing statement. No VM, model service or other billable resource is provisioned.

## Evidence

Retain the exact test-source commit, dependency pins, JDK/OS, redacted command, JUnit results, machine-readable per-arm hashes/restore observations, and verified cleanup. Do not retain credentials, account endpoint or bucket name in committed evidence. Restore times are single-run observations under this workload; do not infer p50/p95, production performance, multipart coverage, provider version deletion or backup erasure.

Existing local tests for interrupted first publication, point-in-time restoration with the newest erasure ledger, and retained-generation purge remain required. A live-provider success supplements them; it does not replace failure injection.
