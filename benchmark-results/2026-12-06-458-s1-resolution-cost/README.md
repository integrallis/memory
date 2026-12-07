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

## Re-run on head 4466198d (2026-12-07)

**Superseded:** the PR was rebased again and re-measured; see the last section. The first run (`raw/`, above) measured the
pre-rebase bootJar. The PR was then rebased onto a newer `main`, which added routes that now
resolve through `RequestIdentity`, and the review added test-only guards. So the same frozen
protocol was run again on the PR head `4466198d`.
- Box: one ccx33 in fsn1, server id 179337663, created 04:42:58Z and deleted 05:17:18Z.
- Its raw files are in `raw-4466198d/`.
- The only change between the protocol and this run is in the harness: `run.sh` takes an out-dir
  and `summarize.py` takes a raw-dir. Nothing above was changed.

An earlier attempt was aborted after fork f2, when guard fixes were requested before the
measurement. That was server 179336360, on head `003be087`. None of its raw files were copied
back, and it is not part of this record.

**Again a null.** On both workloads and all three metrics, the principals arm is within the A/A
spread of the token arm:
- whoami: principals / token is 0.970 on requests/s and 1.035 on p50, against 5.6 % and 7.1 %.
- records: 1.001 and 1.005, against 5.9 % and 5.9 %.

Requests/s is higher than in the first run on both arms. That is the newer code and a different box
instance, not a comparison this record makes; each run's arms are compared only with each other.

`summarize.py raw-4466198d` prints:

```
machine: Linux 6.8.0-155-generic x86_64 | CPU(s):                                  8 | Model name:                              AMD EPYC-Milan Processor
bootJar sha256: cb438e719c33fbf414c7f4a440da703f1e8d278fd36c69d4b6387c9c34a0cd3f
commit: 4466198d4e06d675af19645f8be2eb7226780996

| workload | fork | arm | requests/s | p50 ms | p99 ms | requests |
|---|---|---|---|---|---|---|
| whoami | aa1 | token | 75272.6 | 0.395 | 1.780 | 4523855 |
| whoami | aa2 | token | 75819.1 | 0.392 | 1.730 | 4549167 |
| whoami | f1 | token | 73993.5 | 0.402 | 1.650 | 4446998 |
| whoami | f2 | principals | 71241.2 | 0.419 | 1.420 | 4281539 |
| whoami | f3 | token | 75060.4 | 0.396 | 1.490 | 4511078 |
| whoami | f4 | principals | 70260.1 | 0.425 | 1.460 | 4222620 |
| whoami | f5 | token | 71613.0 | 0.420 | 1.290 | 4303922 |
| whoami | f6 | principals | 74597.7 | 0.400 | 1.820 | 4483282 |
| whoami | f7 | token | 75548.2 | 0.392 | 1.560 | 4540388 |
| whoami | f8 | principals | 74903.3 | 0.397 | 1.630 | 4501655 |
| records | aa1 | token | 51968.2 | 0.592 | 1.590 | 3123289 |
| records | aa2 | token | 54402.8 | 0.564 | 1.620 | 3269574 |
| records | f1 | token | 53097.6 | 0.577 | 1.580 | 3191146 |
| records | f2 | principals | 52039.2 | 0.592 | 1.490 | 3127556 |
| records | f3 | token | 54976.7 | 0.561 | 1.340 | 3304086 |
| records | f4 | principals | 52455.8 | 0.590 | 1.580 | 3152578 |
| records | f5 | token | 51862.8 | 0.595 | 1.260 | 3116940 |
| records | f6 | principals | 53451.4 | 0.577 | 1.520 | 3212430 |
| records | f7 | token | 52674.7 | 0.584 | 1.370 | 3165741 |
| records | f8 | principals | 53438.9 | 0.576 | 1.570 | 3211662 |

| workload | metric | token median | principals median | principals / token | A/A spread (token forks) | verdict |
|---|---|---|---|---|---|---|
| whoami | rps | 75166.5 | 72919.5 | 0.970 | 5.6 % | no cost resolvable at this noise |
| whoami | p50 | 0.396 | 0.409 | 1.035 | 7.1 % | no cost resolvable at this noise |
| whoami | p99 | 1.605 | 1.545 | 0.963 | 30.5 % | no cost resolvable at this noise |
| records | rps | 52886.1 | 52947.4 | 1.001 | 5.9 % | no cost resolvable at this noise |
| records | p50 | 0.581 | 0.583 | 1.005 | 5.9 % | no cost resolvable at this noise |
| records | p99 | 1.475 | 1.545 | 1.047 | 24.4 % | no cost resolvable at this noise |
```

## Re-run on head 2e8cc5f5 (2026-12-07): the result for PR #586

**This is the result for the code PR #586 merges.** The PR was rebased onto `main` twice more.
`MemoryTools` conflicted with main's read-write-back switch; both were kept. The same frozen
protocol was then run on the rebased head `2e8cc5f5`.
- Box: one ccx33 in fsn1, server id 179425928, created 16:30:52Z and deleted 17:05:15Z.
- Raw files are in `raw-2e8cc5f5/`.

**Again a null.** On both workloads and all three metrics, the principals arm is within the A/A
spread of the token arm.

| workload | requests/s | p50 | p99 |
|---|---|---|---|
| whoami, principals / token | 0.960 | 1.046 | 1.080 |
| whoami, A/A spread | 6.2 % | 7.4 % | 13.8 % |
| records, principals / token | 0.973 | 1.028 | 1.065 |
| records, A/A spread | 4.8 % | 3.9 % | 16.3 % |

On this run every ratio leans the same way: principals is slower, by 2.7 % to 8 %. Each lean is
inside its metric's spread, so under the frozen rule none is a measured cost. The two earlier runs
leaned both ways.

Absolute requests/s differs from the earlier runs on both arms. That is newer code on `main` and a
different box instance; each run's arms are compared only with each other.

`summarize.py raw-2e8cc5f5` prints:

```
machine: Linux 6.8.0-155-generic x86_64 | CPU(s):                                  8 | Model name:                              AMD EPYC-Milan Processor
bootJar sha256: 9a3473f3fde64bdb3e3dc333db9d0a4e6947ea21fc76cb1a05d5c6f8fd239dd3
commit: 2e8cc5f5eff70e456ad966d6e47c2e13a5aef1c8

| workload | fork | arm | requests/s | p50 ms | p99 ms | requests |
|---|---|---|---|---|---|---|
| whoami | aa1 | token | 52264.2 | 0.594 | 1.910 | 3141060 |
| whoami | aa2 | token | 49812.9 | 0.632 | 1.770 | 2993735 |
| whoami | f1 | token | 52712.1 | 0.591 | 1.680 | 3167970 |
| whoami | f2 | principals | 49057.9 | 0.638 | 2.010 | 2948342 |
| whoami | f3 | token | 50571.5 | 0.618 | 1.860 | 3039325 |
| whoami | f4 | principals | 52101.1 | 0.599 | 1.820 | 3131269 |
| whoami | f5 | token | 49971.2 | 0.628 | 1.660 | 3003268 |
| whoami | f6 | principals | 49631.4 | 0.633 | 1.910 | 2982844 |
| whoami | f7 | token | 53010.8 | 0.587 | 1.900 | 3185917 |
| whoami | f8 | principals | 49049.3 | 0.635 | 2.230 | 2947823 |
| records | aa1 | token | 38467.0 | 0.809 | 1.540 | 2311881 |
| records | aa2 | token | 37199.2 | 0.841 | 1.530 | 2235665 |
| records | f1 | token | 38346.8 | 0.820 | 1.450 | 2304637 |
| records | f2 | principals | 36984.8 | 0.848 | 1.620 | 2222789 |
| records | f3 | token | 39035.7 | 0.809 | 1.400 | 2346048 |
| records | f4 | principals | 38879.8 | 0.804 | 1.460 | 2336654 |
| records | f5 | token | 37859.1 | 0.824 | 1.530 | 2275323 |
| records | f6 | principals | 37716.9 | 0.832 | 1.660 | 2266788 |
| records | f7 | token | 38491.4 | 0.814 | 1.650 | 2313286 |
| records | f8 | principals | 36274.7 | 0.860 | 1.640 | 2180082 |

| workload | metric | token median | principals median | principals / token | A/A spread (token forks) | verdict |
|---|---|---|---|---|---|---|
| whoami | rps | 51417.8 | 49344.7 | 0.960 | 6.2 % | no cost resolvable at this noise |
| whoami | p50 | 0.606 | 0.634 | 1.046 | 7.4 % | no cost resolvable at this noise |
| whoami | p99 | 1.815 | 1.960 | 1.080 | 13.8 % | no cost resolvable at this noise |
| records | rps | 38406.9 | 37350.8 | 0.973 | 4.8 % | no cost resolvable at this noise |
| records | p50 | 0.817 | 0.840 | 1.028 | 3.9 % | no cost resolvable at this noise |
| records | p99 | 1.530 | 1.630 | 1.065 | 16.3 % | no cost resolvable at this noise |
```
