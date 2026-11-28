# C6 (#265) survival sweep: the sampled run (Amendment 1)

Control record, written before provisioning. Owner approval 2026-11-25 ("Proceed as recommended"):
20 sampled cases, arms extractive / fanin:8 / fanin:32, about EUR 15. Protocol and amendment:
memory `benchmark-results/2026-11-25-c6-summary-survival/README.md` (Amendment 1), box script
`run-sample.sh` beside it; the run starts only after that amendment is on main.

## Inventory before provisioning (2026-11-25T20:38:02Z)

servers=1 (fusion-s1 ) firewalls=1 volumes=0 primary-ips=2 floating-ips=0 snapshots=0

(The fusion S1 box `fusion-s1`, cpx62, is the other box this account runs; it is the shared-vCPU
slot. This run takes the one dedicated slot.)

## Plan

- type: ccx33 (8 dedicated cores, 32 GB, fsn1), EUR 0.2612/h gross: the account's dedicated-core
  limit, and the host class of the one-case pilot whose 77 min/case this run is projected from
- image: ubuntu-24.04; ssh key vectors-bench-v2 (114663461); firewall TCP/22 from <operator-ip>/32 only
- label: delete-by at 56 h after creation; hard teardown by the laptop-side watcher at that time
  whatever the state; budget cap EUR 15 (56 h x 0.2612 = EUR 14.6)
- what runs: memory main at the Amendment 1 commit (rsynced without .git/build/.gradle/.env/raw),
  the pinned LongMemEval-S file (sha256 d6f21ea9...c3a442, verified on the box), heap 24g, the
  server's default summariser through ModelJars (route recorded per result), `run-sample.sh` with
  `20:265` and arms `extractive@600 fanin:8@7200 fanin:32@7200`; every case its own result and
  console; the watcher pulls incrementally and deletes at "all done" or at the deadline
- stop rule of the amendment: if the first two fanin:32 cases both exceed 7,200 s, that arm stops
- teardown: identity-guarded on the id this record names; never 147840357

## Server id and results

- server id **177691523**, name `c6sample`, ccx33 fsn1, created 2026-11-25T21:44:36Z, delete-by=2026-11-28-0544Z
- firewall id **12165817** (`c6sample-fw`), TCP/22 from <operator-ip>/32 only
- teardown guard: delete only id 177691523; never 147840357

## Log

- 2026-11-25T21:44:36Z created; memory main 40383d88 carries Amendment 1 (PR #440 merged before this box existed)
- 2026-11-25T21:47:20Z box ready: JDK <ip>, tree rsynced (40383d88), dataset sha verified, deps warmed
- 2026-11-25T21:47:53Z run-sample.sh launched: sample 20:265, arms extractive@600 fanin:8@7200 fanin:32@7200, heap 24g, one JVM per case per arm
- 2026-11-28T05:45:45Z hard deadline reached with the run still going; artifacts pulled to the session scratchpad; server 177691523 and firewall 12165817 deleted; re-audit: servers=
