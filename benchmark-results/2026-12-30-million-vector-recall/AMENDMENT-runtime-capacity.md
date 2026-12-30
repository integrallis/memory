# Resource-capacity amendment after the retained deadline failure

The complete second attempt, workflow 52773235325 at source 21a31dc5de176301cc798ad68687f5f359fbbb5e,
is retained in attempt-2 with raw and compressed SHA-256 values. Its 3.8-hour experiment ceiling
expired during the last brute-force fork. The first brute and both HNSW forks completed all
1,000,000 rows and 1,000 queries at both cutoffs. The second brute is incomplete. No full-run
qualification or recall decision is claimed from that attempt.

The observed capacity requirement explains the failure: the first brute took about 51 minutes;
each HNSW build took about 84 minutes. Four complete forks require approximately 270 minutes,
exceeding the original 228-minute experiment budget even without preparation. The last fork was
left only about eight minutes. This is a resource-plan correction, not a search-parameter change.

For one new complete attempt, use a six-hour ceiling on the same standard Ubuntu runner class
and 5.8 hours inside the runner, leaving time to retain artifacts. No larger paid runner, VPS or
hosted inference is introduced. Preserve all prior attempts. Keep the original input bytes,
normalization, all native zero rows, dimensions, all queries, cutoffs, warmups, fork count/order,
JVM flags, index settings and decision thresholds. The new host is recorded independently; do not
splice results from different hosts or reuse completed forks. Do not tune recall or automatically
retry another failed outcome. This amendment and runner changes are committed before launch.
