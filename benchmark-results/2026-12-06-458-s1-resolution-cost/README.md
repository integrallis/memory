# #458 S1: what credential-bound identity costs per request

I wrote and committed this protocol before any run. The result section is added after the run and
changes nothing above it.

## Question

`docs/proposals/credential-identity.md` section 13: "The cost of the per-request membership lookup and
of JWT verification is unmeasured; S1 and S7 each record it against the token-mode baseline before
merging." S1 has no membership lookup (that is S3) and no JWT (that is S7). What S1 adds to a request
is the principals-file resolution (`PrincipalsFile.authenticate`: one SHA-256, one map lookup, and at
most one attribute read of the file per second) and the field narrowing in `RequestIdentity`. This
record measures that against `auth=token` on the same build (PR #586).

## Hypothesis

The S1 path costs too little to separate from run-to-run noise at the request rates one 8-core
box serves. Both modes hash the presented bearer value once. Principals mode adds a map lookup, a
throttled stat and a few set lookups per request. Nothing is expected above the A/A spread.

## Decision rule

Section 13 sets no threshold. It asks for the cost to be recorded against the token-mode baseline.
So this record decides nothing about merging. It reports:

- per workload, the median across forks of requests/s, p50 and p99 latency for each arm, and the
  ratio principals / token;
- the A/A spread: (max - min) / median of the token arm's forks, the A/A pair included, per metric;
- the verdict per workload and metric:
  - **"no cost resolvable at this noise"** when |median(principals) - median(token)| <= the A/A
    spread x median(token);
  - otherwise **"cost measured: X %"**, signed so that a slower principals mode is a positive
    cost. For requests/s, X = (median(token) / median(principals) - 1) x 100. For latency,
    X = (median(principals) / median(token) - 1) x 100.

A null is reported as a null.

**Validity.** The run is void, and published as void with the reason, if any of these happen:
- any measured wrk run reports socket errors or non-2xx responses;
- a server fails to become ready;
- any fork is missing.

## Arms (same bootJar, same box, same JVM flags)

- `token`: `MEMORY_AUTH=token` with a 64-character `MEMORY_TOKEN`. Asserted identity, the default
  mode.
- `principals`: `MEMORY_AUTH=principals` with a principals file of 100 entries (0600), the client
  presenting one user entry's token (`alice`, tenant `acme`). Credential identity.

No data directory (in-memory store) in either arm, the server's other defaults unchanged.

## Workload (fixed, through real HTTP against the bootJar)

Each workload is measured separately, so its number is not a blend:
1. `GET /api/v1/whoami`: the front door alone. The filter and resolver, the `@Caller` argument
   resolver, and a small JSON answer.
2. `GET /api/v1/records?userId=alice&namespace=acme`: a read route. The resolver, then
   `RequestIdentity.tenant` and `principal` narrowing, then the secured store's read of a segment
   (empty: the cost under test is the per-request identity path, which does not depend on the
   segment's size).

Writes and search are not measured. Their per-request time is dominated by embedding, and the
identity code on them is the same calls as on the read route.

Load generator: `wrk` 4.x from the box's Ubuntu packages, 4 threads, 32 connections, `--latency`.

## Box, pinning and forks

- One Hetzner ccx33 (8 dedicated vCPU, 32 GB), fsn1, Ubuntu 24.04, JDK Temurin 25.
- The server is pinned to cores 0-3 (`taskset -c 0-3`), wrk to cores 4-7.
- JVM flags are the container's: `--add-modules=jdk.incubator.vector
  --enable-native-access=ALL-UNNAMED`.
- **A/A first.** Two `token` forks before anything else.
- **Then the arms, interleaved.** token, principals, token, principals, token, principals, token,
  principals. That is 10 server processes in all (6 token, 4 principals).
- **Per fork:**
  1. A fresh server process, ready on its readiness probe.
  2. For each workload in order: 30 s wrk warm-up (kept, not reported), then 60 s measured.
  3. The server is stopped.

## Stop rule and cap

- The bench script stops at 60 minutes of wall time and writes what it has. A missing fork makes
  the run void.
- The box carries `delete-by` 2 hours after creation and is deleted right after the raw files are
  copied back.
- Cost cap: EUR 5, owner approval of 2026-12-06. A ccx33 is 0.2612/h in fsn1 as printed by `hcloud
  server-type describe ccx33`, so the cap is not reachable inside the stop rule.

## Reproduction

- `run.sh <host>` refuses a dirty tree. It records the commit, rsyncs the worktree to the box, runs
  `bench.sh` there and copies `raw/` back.
- `summarize.py` derives every number below from `raw/`.

## Result (added after the run, 2026-12-06)

**A null.** On both workloads and all three metrics, the principals arm is within the A/A spread of
the token arm. No per-request cost of S1's resolution is resolvable at this noise.

- whoami: principals / token is 0.993 on requests/s and 1.005 on p50, against an A/A spread of
  4.2 % and 4.6 %.
- records: 1.010 on requests/s and 0.993 on p50, against 5.5 % and 5.7 %.
- p99 is the noisiest metric. The records spread is 13.0 %, from one token fork (f5).

This record therefore does not show that S1 costs nothing. It shows that whatever S1 costs is
smaller than this box's run-to-run spread, at about 44,000-59,000 requests/s.

**The run.** The commit was `d9dc7e48`; the protocol commit `2c5b65d7` preceded it. The only change
between them is in the harness: `wrk --version` exits 1, which stopped the first attempt under
`set -e` before the build. Nothing above was changed.
- One ccx33 in fsn1, server id 179274117. Created 16:25:44Z, deleted 17:01:22Z after `raw/` was
  copied back. The firewall was deleted too, and the re-audit was empty.
- All 10 forks ran, with no socket errors and no non-2xx responses.
- Before the full run, a 2 s / 3 s smoke of the harness ran on the same box. Its `raw/` was deleted
  and is not part of this record.

After the run, the branch was rebased onto a newer `main`, so the shas above are the pre-rebase ones,
as `raw/run.commit` records them:
- `2c5b65d7` became `f9b2d709`, and on the second rebase `8cc2714e`;
- `d9dc7e48` became `6584a5f0`, and on the second rebase `aef458cf`.

The first rebase left the code under test unchanged. The second did not: it brought in main's newer
routes (explain on search, `/context`, profiles, the projection sync,
the agent-type views, the predicate consolidation review), and the projection sync, the views and
the predicate consolidation routes now resolve their principal through `RequestIdentity` too. The
two routes this record measures (`whoami` and `GET /api/v1/records`) resolve identity as they did, but
the bootJar measured is the pre-rebase one, identified by `raw/bootjar.sha256`, and no run was made
on the rebased code.

`summarize.py` prints:

```
machine: Linux 6.8.0-155-generic x86_64 | CPU(s):                                  8 | Model name:                              AMD EPYC-Milan Processor
bootJar sha256: 0a4d8b216a1ed8c54f3cf96a916e0079f0a81bcacf826465190085e7840d3b0f
commit: d9dc7e48c52404a572e2b00bee89800959d6d701

| workload | fork | arm | requests/s | p50 ms | p99 ms | requests |
|---|---|---|---|---|---|---|
| whoami | aa1 | token | 57092.0 | 0.538 | 1.290 | 3431224 |
| whoami | aa2 | token | 59554.0 | 0.515 | 1.280 | 3579162 |
| whoami | f1 | token | 58958.1 | 0.522 | 1.310 | 3543373 |
| whoami | f2 | principals | 59896.2 | 0.505 | 1.340 | 3599726 |
| whoami | f3 | token | 58203.9 | 0.525 | 1.310 | 3498053 |
| whoami | f4 | principals | 58081.5 | 0.530 | 1.310 | 3490676 |
| whoami | f5 | token | 59556.9 | 0.514 | 1.280 | 3573433 |
| whoami | f6 | principals | 58024.1 | 0.529 | 1.300 | 3487240 |
| whoami | f7 | token | 59212.6 | 0.518 | 1.250 | 3558681 |
| whoami | f8 | principals | 59281.4 | 0.516 | 1.290 | 3562769 |
| records | aa1 | token | 44427.2 | 0.690 | 1.460 | 2670066 |
| records | aa2 | token | 44450.8 | 0.692 | 1.450 | 2671457 |
| records | f1 | token | 45080.8 | 0.679 | 1.470 | 2709328 |
| records | f2 | principals | 45561.9 | 0.674 | 1.450 | 2738267 |
| records | f3 | token | 44404.8 | 0.689 | 1.470 | 2668725 |
| records | f4 | principals | 44624.6 | 0.689 | 1.420 | 2681925 |
| records | f5 | token | 42631.1 | 0.718 | 1.630 | 2562115 |
| records | f6 | principals | 43954.4 | 0.699 | 1.480 | 2641657 |
| records | f7 | token | 44723.3 | 0.686 | 1.440 | 2687864 |
| records | f8 | principals | 45137.8 | 0.680 | 1.420 | 2712783 |

| workload | metric | token median | principals median | principals / token | A/A spread (token forks) | verdict |
|---|---|---|---|---|---|---|
| whoami | rps | 59085.4 | 58681.5 | 0.993 | 4.2 % | no cost resolvable at this noise |
| whoami | p50 | 0.520 | 0.522 | 1.005 | 4.6 % | no cost resolvable at this noise |
| whoami | p99 | 1.285 | 1.305 | 1.016 | 4.7 % | no cost resolvable at this noise |
| records | rps | 44439.0 | 44881.2 | 1.010 | 5.5 % | no cost resolvable at this noise |
| records | p50 | 0.690 | 0.685 | 0.993 | 5.7 % | no cost resolvable at this noise |
| records | p99 | 1.465 | 1.435 | 0.980 | 13.0 % | no cost resolvable at this noise |
```
