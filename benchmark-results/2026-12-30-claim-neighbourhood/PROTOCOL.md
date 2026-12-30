# Scoped claim lookup (#388)

Frozen before implementing or measuring the indexed assembly. The change must preserve the
full-scan graph's query seeds, query-derived depth, ordered walks, inverse edges, hub limits,
temporal validity, stale-record exclusion and caller readability. An index contains candidate IDs,
never a second authoritative graph. Hydration checks the current record and erasure visibility.
Restart must rebuild the lookup from the durable records; writes and erasure update it.

Functional controls compare full-scan and indexed assembly for cycles, inverses, tied seed
lengths, disconnected predicates named by the query, dense hubs, multiple scopes with the same
record ID, private bridge claims, invalidated claims, metadata rewrites and restart. Counting
document reads must show that a warm sparse-neighbourhood query does not decode unrelated claims.
These constructed fixtures prove correctness and work bounds, not retrieval quality.

Measure with JMH on the same local host: full-scan versus indexed graph preparation and walking,
at 100, 1,000 and 10,000 claims, with a fixed connected six-edge neighbourhood and unrelated
claims filling the population. Use the same stored records, caller predicate, query, depth cap
and returned-walk checksum in both arms. No embeddings or generation in the timed operation.
Build the lookup outside timing. Use three fresh forks, three one-second warm-ups and five
one-second measurements; alternate control/candidate/candidate/control invocations. Keep all
observations and report confidence intervals and allocation. The host may be busy: these are
component measurements, never a server SLA or a dedicated-host latency qualification.

Adopt only if every correctness control passes, unrelated-record decoding is absent after
initialization, and the indexed 10,000-record mean is lower in both paired invocation comparisons.
No speedup threshold is tuned after results. A failed criterion is retained and the change is
not called qualified. Scope-union graph assembly and secure cross-partition traversal remain
separate acceptance work for #388.
