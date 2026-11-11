# #328 per-segment keys: overhead against the asynchronous purge and against main

Protocol written before any prototype or data exists. **Not runnable yet:** it needs a
per-segment-keys prototype (`docs/proposals/per-segment-keys.md`) on a commit, given to the staged
runner as `KEYS_COMMIT`. The thresholds below are **proposed**; the owner confirms them by
committing `thresholds.json` here with `"confirmed": true` before the first measured run.
Results are added in a separate section after the run and change nothing above it.

**Comparator (owner decision, 2026-11-09).** #325's inline rewrite was replaced by asynchronous
erasure (hide at once, one background purge pass within 24 h). The keys arm's erasure is compared
with that design, the `candidate` arm of `../2026-11-09-erasure-cost/`; ingest and recall overhead
are compared with main (`baseline`).

## Question

Per-segment keys make an erasure cost O(live segments) small-key operations instead of a purge pass
over the whole store, and reach copies no rewrite reaches. They also add a cost to every write (AES-GCM
per value, a key lookup), every read (a decryption), every open (decrypting the whole log to
rebuild in-memory state) and to the store's size (IV, tag, Base64). This run measures both sides
on the same box and the same data as the asynchronous erasure-cost run.

## Arms

| arm | code | erasure |
|---|---|---|
| `baseline` | main where the candidate branched (merge-base, in `MANIFEST`) | deletes, no compaction; the reference for ingest, recall, open time and store size |
| `candidate` | the async-purge branch (`fix/317-erase-async-purge`) plus the bench commits | hides at once; the purge pass (`PURGE_CALL`, `Memory#purgePending`) rewrites the store for all pending segments; the reference for erasure |
| `keys` | the prototype commit (`KEYS_COMMIT`) | deletes, destroys the segment key, rewrites `keys.log`, rotates the store key (design 4.4); a background pass if the prototype has one (`KEYS_PURGE_CALL`) |

The design leaves the vector index open (design section 5, V1 or V2). The prototype implements the
one the owner picks; if both are prototyped they are two `keys` commits run as two separate
`keys-*` runs, each recorded with its commit.

**Composition, frozen here:** the prototype must be switched on by configuration that
`Memory.builder().persistentIn(dir)` reads (a system property naming the keystore file and its
password file), not by different code in the runner. The runners (`ErasureCost.java` and
`PurgeCost.java`, shared with the erasure-cost run) are then byte-identical across all three arms, and `run.sh prepare` copies it into each
arm's tree as it already does for the baseline. If the prototype cannot be composed that way, the
runner change is made and committed here **before** any data, and this paragraph is updated in the
same commit.

## Effect checks (validity gates; a run that fails one is invalid, not a result)

- the `keys` jar contains `com.integrallis.memory.store.embedded.EncryptingDocumentStore` (the
  runner records `encrypting_document_store` from the jar's own classes);
- **the `keys` arm writes no plaintext:** the post-run scan finds zero occurrences of any kept
  segment's markers (`kept_plaintext`) in any file under the data directory, while the `baseline`
  arm finds them. A keys arm with plaintext on disk is not encrypting what it claims to;
- the `keys` arm leaves zero residue of the erased segments' markers (trivially, if it writes no
  plaintext; checked anyway);
- no failed erasure, probe or background operation in any arm; no `aborted` on low disk;
- `open_reembedded == 0` for every run.

## Store construction and load

Exactly as `../2026-11-09-erasure-cost/README.md` ("Store construction", "Pulses"): the same
LongMemEval-S content, sizes, seed, synthetic vectors, probes and background load, run through
`PurgeCost` in pulses. Each pulse erases P segments through `Memory.erase`, with a probe round
50 ms into each call, then calls the arm's background pass if it has one, with probe rounds every
200 ms until it returns. The candidate's pass is `PURGE_CALL`; the baseline has none; the keys arm
has none unless the prototype adds one (`KEYS_PURGE_CALL`). The
`keys` arm cannot open a plaintext fixture, so `run.sh fixtures keys-*` builds a second fixture per
cell with the `keys` jar from the same inputs (`<cell>-keys`); the other two arms share the
plaintext one.

## Grid

| tier | cells | candidate and keys pulses (P:count) | baseline pulses | gate |
|---|---|---|---|---|
| `keys-small` | 10000x100 | 1:5, 10:5, 100:2 | 1:5 | needs the `keys` arm in the bundle |
| `keys-mid` | 100000x10, 100000x100 | 1:5, 10:5, 100:2 | 1:5 | refuses until `summary-keys-small.json` exists |
| `keys-large` | 1000000x100 | 1:2, 10:2 | 1:5 | refuses until `summary-keys-mid.json` exists |

100000x10 is there because the `keys` erasure rotates the store key over every live segment
(10,000 at that cell), so its cost grows with segments, not records.

## Metrics

All from `summarize_purge.py` in `../2026-11-09-erasure-cost/`, the same definitions as the
erasure-cost run:

- **ingest latency:** the write probe's quiet p50 and p95 (one `Memory.remember` through admission),
  and the fixture builder's records phase (bulk direct writes) per record;
- **recall latency:** the recall probe's quiet p50 and p95 (`touch=true`, the server default);
- **erasure, end to end:** per pulse, the erase calls plus the arm's background pass (none for the
  baseline). Its stall is the worst probe latency during either, per P;
- **store size:** the fixture's bytes per file (`memories.log`, `sessions.log`, `vectors/`, total),
  plaintext fixture against keys fixture, and bytes after the run;
- **open time:** `open_ms`, which for the `keys` arm includes decrypting every live value.

## Decision rule (PROPOSED, owner to confirm before data)

Anchor cell **100000x100**, as in the #325 rule.

> **Keys are acceptable** if, against `baseline` (main), the write probe's quiet p95 and the
> recall probe's quiet p95 are each at most **1.25x**, the store is at most **1.6x** the plaintext
> store's bytes, and open time at most **2x**; and, against `candidate` (the async purge), for
> every P measured, the end-to-end erasure time of a pulse (erase calls plus any background pass)
> is at most **0.2x** the candidate's, and the write-probe stall p95 during erasure is no worse
> (at most **1.0x**) than the candidate's during its purge pulse.
> **Otherwise** the prototype fails the overhead rule; the report says which limit, and the owner
> decides between redesign and accepting the cost.

Reasoning: 25% on a write or a recall is a proposal, not a measured noise floor; none has been
measured for this harness yet. The erasure-cost run supplies a first estimate before this one: its
`baseline` and `candidate` arms run the same write and recall code outside erasures, so the gap
between their quiet probes approximates run-to-run noise. If that gap is near or above 25%, the owner should
widen this limit before data. 1.6x on bytes allows
the 28 bytes of IV and tag plus Base64's 4/3 on short records (a 248-byte mean turn) and no more.
Open time doubles at most because decryption is one AES-GCM operation per live value on top of
parsing it. 0.2x on end-to-end erasure is the point of the design: if destroying a key is not at
least five times cheaper than the purge pass that does the same job by rewriting the store, the
complexity is not paying for itself. The stall is held to "no worse" rather than to a ratio,
because the candidate must already meet the confirmed 1 s bound, and a ratio of two sub-second
numbers mostly measures noise.

## What this run cannot test

- **Remanence.** Whether erased data is recoverable from SSD blocks, file-system journals or
  backups is the reason for the design and cannot be measured by a timing run. The effect check
  is that no plaintext reaches any file; the rest is the cryptographic argument in the design note.
- **A key source other than the PKCS12 file.** A KMS adds a network round-trip per store-key
  rotation and per unwrap on open; not measured.
- **Heap residue** of decrypted values and keys (design section 2).
- Everything listed under "What this run cannot test" in the erasure-cost protocol.

## Running it

After the erasure-cost run, on the same box and bundle directory:

```bash
KEYS_COMMIT=<prototype sha> WORK=/tmp/erasure-work ../2026-11-09-erasure-cost/run.sh prepare   # local
export PURGE_CALL=com.integrallis.memory.facade.Memory#purgePending   # candidate's pass
# export KEYS_PURGE_CALL=...                                          # only if the prototype has a pass
../2026-11-09-erasure-cost/run.sh fixtures keys-small && ../2026-11-09-erasure-cost/run.sh runs keys-small && ../2026-11-09-erasure-cost/run.sh summarize keys-small
# then keys-mid, then keys-large, each refusing until the previous summary exists
```

Raw artifacts land beside the erasure-cost run's, under `../2026-11-09-erasure-cost/raw/box/`. Box hours
are projected in `../2026-11-09-erasure-cost/PROJECTION.md` (Part 2).

## Evidence for the design note

`jdk-probe/` holds the JDK API listing (`javap.txt`) and a compiled probe of every primitive the
design uses (`CryptoProbe.java`, `output.txt`): which services `SunJCE` and `SUN` provide in JDK 25,
AES-GCM, AES key wrap and HKDF round trips, HMAC output size, PKCS12 secret-key entries, and that
`SecretKey.destroy()` throws. It ran on the development laptop; it times nothing.
