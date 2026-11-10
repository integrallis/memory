# LongMemEval-S embedding job — pilot on a bench box (#289 confirmation, C5 #266)

Control record, written before provisioning (`hetzner-bench-boxes` routine). It lives here rather
than in `memory-research/research/` because this run's worktree is isolated from that checkout.
Owner approval 2026-11-09: pilot only, project the full job, report back before any full run.

```
Purpose:                       Measure gemma-300m (ggml-org.embeddinggemma-300m-gguf.q8_0:3.0.0-q8_0.1)
                               embedding throughput on the job manifest, choose the parallelism, and
                               project the full job; bring back the pilot vectors and check byte identity
                               against the laptop caches and the laptop embedder.
Job:                           #289 confirmation (LongMemEval-S q125-499, E130 route, prefixes none) +
                               C5 LongMemEval-S fact leg (raw, only/fused/expand/merge:userfact + queries).
                               Manifest: 205,220 texts to embed (289: 128,985; c5: 76,235; none shared).
Code:                          bench/longmemeval-embed-job @ 21618f8c (EmbedJob, embed-job.sh,
                               embed-pilot-remote.sh); payload.tgz sha256
                               318da2e061ea446065fa46a165e1897bf578a6d2d305c694f1ebd0678971b6f2.
Data on the box:               longmemeval-s.json (MIT) sha d6f21ea9...a3c442; derived longmemeval-s.jsonl
                               sha df66d262...0421f59; manifest (digests + locators, no texts).
Box:                           one cpx62 (16 shared vCPU, 32 GB), fsn1, ubuntu-24.04; USD 0.2452/h net
                               (pricing-2026-11-09.json, bench/317-async-purge-timing-r3).
Budget / stop condition:       pilot = 4 splits x 3.5 min timed + setup; stop and delete at 75 min of box
                               time, or on any failure. Expected spend: 1-2 billed hours, < USD 0.50.
Secrets on the box:            none (no API key needed).
Identity guard:                delete only the server id recorded below, never 147840357, never another
                               session's server.
Evidence:                      this directory (timing, logs, summaries); vectors stay outside git.
```

## Log
- 2026-11-10T04:18:21Z inventory before creation: 1 server (175404190 vecwidth-2026-11-10, cpx62,
  purpose=vector-width-bisect, another session's, delete-by 2026-11-10-2359Z), 1 firewall (12014092,
  its own), 0 volumes, 2 primary IPs (that server's), 0 floating IPs, 0 snapshots. Not touched.
- 2026-11-10T04:19:16Z create refused before any server existed: firewall 12014418 was created, then
  `hcloud server create` cpx62 fsn1 failed with "shared core limit exceeded (resource_limit_exceeded)":
  the account's 16 shared vCPU are held by 175404190. Firewall 12014418 deleted at once; inventory back
  to the 04:18 state. No spend. Waiting for the shared slot rather than substituting another type.
- 2026-11-10T04:20Z-05:18Z waited about an hour for the shared slot (polled each minute); 175404190
  still running. Pilot not run. Re-audit 05:18:23Z: the same inventory as 04:18 (only the other
  session's server, firewall and its two primary IPs). Nothing of this run exists on the account.
  Spend: none. Stopped to report back: the approved box type cannot be created while that server lives.
- Done before stopping, laptop only: manifest built (205,220 texts to embed); the laptop's current
  build re-embedded 64 sampled cached texts and all 64 are byte-identical to E130's LongMemEval-S
  cache (q184 gemma-300m file, sha 6341ebe3...).

## Amendment, before provisioning: ccx33 instead of cpx62 (coordinator, within the owner's approval)

```
Box:                           one ccx33 (8 dedicated vCPU, 32 GB), fsn1, ubuntu-24.04; USD 0.2612/h net
                               (pricing-2026-11-09.json). The cpx62 slot is held by 175404190.
Pilot:                         splits 8x1, 4x2, 2x4 (workers x threads), 5 min timed each (15 min total);
                               held-text identity check after each split, plus 4x2 with -Dvectors.maxBits=256.
Budget / stop condition:       delete at 75 min of box time or on any failure; expected < USD 0.55.
Everything else:               as the control record above.
```
- 2026-11-10T05:19:56Z inventory: only 175404190 (cpx62, other session), its firewall 12014092 and its
  two primary IPs. Dedicated-core slot free.
