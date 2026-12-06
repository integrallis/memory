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
