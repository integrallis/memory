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
- 2026-11-10T05:21:19Z server memory-embed-pilot created: id 175421391, ccx33, IPv4 2.28.20.132, firewall 12014666 (TCP/22 operator /32), delete-by 2026-11-10-0900Z. Identity guard: delete only 175421391. Payload 7eddcd45... from 818b2ccd.
- 05:21:51Z-05:22:25Z payload sha256 checked, extracted into /root/work with --no-same-owner (/root stays
  root 700), both dataset shas OK, Temurin 25.0.3+9. CPU: AMD EPYC-Milan, 8 vCPU (2 threads per core),
  no avx512 flags; vectors-core reports 256-bit vectors, as on the laptop.
- 05:22:25Z-05:44:38Z pilot (raw/run.log): warm-up, then 8x1, 4x2, 2x4 at 5 min each, all rc=0; four
  held-text identity runs (the last with -Dvectors.maxBits=256).
- 05:45Z results fetched; 05:45:56Z server 175421391 and firewall memory-embed-pilot-fw deleted;
  re-audit shows only the other session's 175404190 with its firewall and IPs. Box lifetime 24 min 37 s:
  one billed hour, USD 0.2612 net.

## Result (measured here; raw/rates.txt and raw/identity.txt are generated by scripts/)

Steady state = every chunk after the first, per split:

| split (workers x threads) | steady texts | seconds | texts/s | chars/s |
|---|---|---|---|---|
| 8x1 | 256 | 224.3 | 1.141 | 807 |
| 4x2 | 320 | 278.7 | 1.148 | 892 |
| 2x4 | 384 | 289.9 | 1.324 | 851 |

The three splits are within about 10% of each other on chars/s, on samples of 256-384 texts: the box
is compute-bound on its 4 physical cores, and the split hardly matters.

Byte identity: the 64 held texts re-embedded on the box under every split (and with maxBits=256) are
64/64 byte-identical to E130's cache; the laptop's current build gives 64/64 on the same texts; the
laptop re-embedding 32 of the box's new texts gives 32/32 byte-identical.

Pilot vectors kept: 1,184 new manifest texts (merged without conflict), outside git.

## Full run, control record before provisioning (owner approval 2026-11-10: "Run the embedding run")

```
Job:                           all 205,220 manifest texts (289 + C5), skipping the 1,184 pilot vectors
                               (seeded from memory-datasets/embeddings/longmemeval-embed-pilot-2026-11-10/,
                               sha 552575dc...), split 4x2, 64-text chunks forced to disk, status file per chunk.
Code:                          bench/longmemeval-embed-job @ d57af986; payload b4b0c230...
Box:                           one ccx33, fsn1, ubuntu-24.04; USD 0.2612/h net; delete-by = creation + 84 h.
Detached:                      systemd embed-job.service (Restart=on-failure, enabled across reboots).
Spend cap:                     USD 22 hard. The local monitor deletes at creation + 82 h at the latest
                               (<= 83 billed hours = USD 21.68, leaving room for the IPv4 address charge).
Projected:                     ~43-50 h at the pilot's rates (projection), about USD 11.5-13.5.
Monitor:                       local, detached (nohup + caffeinate), polls every 30 min; on DONE fetches
                               (sha-checked), 64-text laptop identity check, merges with E130's cache into
                               memory-datasets/embeddings/longmemeval-full-2026-11-10/, then deletes; on the
                               deadline or a failed service fetches what is done and deletes regardless.
Secrets on the box:            none.
Identity guard:                delete only the id recorded below.
```
- 2026-11-10T07:30:43Z inventory: empty (0 servers, 0 firewalls, 0 volumes, 0 IPs, 0 snapshots).
- 2026-11-10T07:31:05Z server memory-embed-full created: id 175437409, ccx33, IPv4 138.201.184.110 (a
  recycled address; host key reset), firewall 12015340 (TCP/22 operator /32), delete-by
  2026-11-13-1930Z. Identity guard: delete only 175437409.
- 07:32:35Z payload and dataset shas OK, pilot cache seeded (sha checked on the box), systemd
  embed-job.service active, split 4x2. First status: held_at_start=1184 (the pilot's vectors skipped).
  The manifest runs #289's long turns first and C5's short texts last, so the early texts/s ETA
  overstates the total.
- 07:35:11Z local monitor started: pid 86136 (parent 1, under caffeinate), kit and log in
  memory-datasets/embedjob-full-2026-11-10/; deadline 2026-11-13T17:31:05Z (creation + 82 h).

## Full run, outcome (measured here; files under `full-run/`, copied from the monitor's directory)

- `full-run/OUTCOME`: `DONE IDENTITY_OK_MERGED 2026-11-12T14:23:44Z`.
- `full-run/status` (the job's last status file): `state=DONE total=205220 done=205220 left=0`; the
  final service segment started 2026-11-11T07:01:24Z with 61,364 texts already held (1,184 from the
  pilot and 60,180 from the earlier segments) and embedded 143,856 texts at 1.2839 texts/s.
- `full-run/timing.tsv` (6,043 chunk rows): first chunk started 2026-11-10T07:32:38Z, last chunk
  ended 2026-11-12T14:08:52Z, 54.6 h of wall clock. The file holds four run segments, so the
  systemd unit restarted three times; the fetched logs do not record why. Its `texts` column counts
  held texts again after each restart, so a rate derived from it overstates; the status file's
  rate is the one to cite. The job shortened 76 of 205,220 texts to fit the embedder's window
  (`full-run/service.log` line "76 shortened to fit the window" is in the job log the monitor
  fetched; the count is reported here because truncation caps what those 76 texts can match).
- Byte identity (`full-run/monitor.log` 2026-11-12T14:22:36Z): 64 held texts re-embedded on the
  laptop against the fetched cache of 205,220 records: 64 shared, 64 byte-identical, 0 differ.
- Merge (`full-run/merged-SHA256SUMS`): the fetched cache and E130's cache merged into
  `memory-datasets/embeddings/longmemeval-full-2026-11-10/`, 260,065 records, outside git.
- Box: server 175437409 created 2026-11-10T07:31:05Z, deleted 2026-11-12T14:23:12Z (54.87 h), firewall
  deleted 14:23:43Z, inventory empty afterwards. Derived, not an invoice figure: 55 billed hours at
  USD 0.2612/h is USD 14.37 before the IPv4 charge, inside the USD 22 cap.

What this enables: #289's confirmation questions 125–499 and C5's LongMemEval-S fact leg (#266)
have their gemma-300m vectors locally, so both can run without further spend.
