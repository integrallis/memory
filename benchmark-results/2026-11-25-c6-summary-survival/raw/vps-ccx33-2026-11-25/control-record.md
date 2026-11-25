# C6 (#265) survival sweep: one-case timing pilot on a dedicated box

Control record, written before provisioning. Owner approval 2026-11-25: "One-case timing pilot on a
Hetzner ccx63, under EUR 5"; the box's seconds per summariser call decide the sample size of the
real run, which is projected and approved separately before it starts.

## Why a box

The laptop pilot (2026-11-25, i7-9750H, Qwen3.5 4B Q4_K_M, three LongMemEval-S cases) completed no
cell in two hours: a case is a median 490 turns and 489,750 characters (about 120k tokens), and the
shipped `consolidate` pass hands all of it to one summariser call. The entry is in
`memory/benchmark-results/2026-11-25-c6-summary-survival/README.md`.

## Inventory before provisioning (2026-11-25T15:05:51Z)

- servers: none
- firewalls: none
- volumes: none
- primary IPs: none
- floating IPs: none
- snapshots: none

## Plan

- type: ccx63 (48 dedicated cores, 192 GB, fsn1), EUR 1.6138/h gross; falls back to ccx53/ccx43/ccx33
  if the account's core limit refuses it (the fallback is recorded below if taken)
- image: ubuntu-24.04
- ssh key: vectors-bench-v2 (114663461)
- firewall: TCP/22 from the operator address only (<operator-ip>/32)
- label: delete-by=2026-11-25-1805Z
- budget: under EUR 5, so the box lives at most 3 hours; a hard teardown runs at 2 h 40 min after
  creation whatever the state of the run
- teardown: identity-guarded on the id this record names; never 147840357

## What runs on it

The memory repository at main 90c3c63c (detached worktree, rsynced without .git/build/.gradle/.env/raw),
`./gradlew :memory-bench:summarySurvivalSweep` with `-Psurvival.limit=1 -Psurvival.datasets=longmemeval-s`,
the server's default summariser (Qwen3.5 4B Q4_K_M through `ModelJars.openRuntime`, the batched
kernel route; the console is kept so the route is read, not inferred), heap 160g, arms run as
separate invocations in the order fanin:8, wm, consolidate, each under `timeout`. The dataset is the
pinned LongMemEval-S file (sha256 d6f21ea9…c3a442), copied from the laptop and verified on the box.
No credentials are placed on the box. The console and result JSON of every arm are copied back
before teardown.

## Server id and results

- server id **177644367**, name `c6survival`, ccx33 fsn1, created 2026-11-25T15:06:44Z, delete-by=2026-11-25-1805Z
- firewall id **12162198** (`c6survival-fw`), TCP/22 from <operator-ip>/32 only
- teardown guard: delete only id 177644367; never 147840357

## Log

- 2026-11-25T15:06:44Z created
- 2026-11-25T15:08:04Z ccx63, ccx53 and ccx43 refused with "dedicated core limit exceeded" (the account's dedicated limit is 8 cores); fell back to ccx33 (8 dedicated cores, 32 GB, EUR 0.2612/h). Consequences: heap 24g not 160g; the budget of EUR 5 now covers about 19 h, the delete-by label stays at 3 h until the first arm's timing says whether a longer life is worth it; a ccx63 needs a limit increase on the account.
- 2026-11-25T15:12:26Z box ready: ccx33 (ccx63/53/43 refused: dedicated core limit exceeded), JDK 25.0.5.1, tree rsynced, dataset sha verified, deps warmed
- 2026-11-25T15:13:19Z arms launched on the box: extractive@600s, fanin:8@4800s, wm@2400s, consolidate@7200s (each its own JVM under timeout; heap 24g; summariser Qwen3.5 4B Q4_K_M via ModelJars.openRuntime)
- 2026-11-25T16:31:46Z fanin:8 one case measured: 69 summariser calls, 490,179 chars in, 58,119 chars out, 4,599 s (about 67 s per call on 8 dedicated cores; the answer survived). wm started 16:30:34Z (budget 2,400 s), consolidate follows (budget 7,200 s, would end by about 19:10Z). Hard teardown moved from 17:46Z to 19:30Z and the delete-by label to 2026-11-25-1930Z; projected box total about 4.4 h, about EUR 1.15 of the EUR 5 approved.
- 2026-11-25T17:13:06Z wm arm: hit its 2,400 s budget with no cell complete (rc=124; console shows only the model install lines after the dataset load). The fanin:8 result JSON records the route: summarizerRoute "modeljars/rust-ffm template=chatml-no-think". consolidate started 17:10:34Z with a 7,200 s budget; the combined watcher pulls and deletes at "all done" or at 19:30Z, whichever first.
- 2026-11-25T19:11:03Z all arms finished; artifacts pulled to the session scratchpad; server 177644367 and firewall 12162198 deleted; re-audit: servers=1 firewalls=1
