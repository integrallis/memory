# #328 per-segment keys: overhead against #325's rewrite and against main

Protocol written before any prototype or data exists. **Not runnable yet:** it needs a
per-segment-keys prototype (`docs/proposals/per-segment-keys.md`) on a commit, given to the staged
runner as `KEYS_COMMIT`. The thresholds below are **proposed**; the owner confirms them by
committing `thresholds.json` here with `"confirmed": true` before the first measured run.
Results are added in a separate section after the run and change nothing above it.

## Question

Per-segment keys make an erasure cost O(live segments) small-key operations instead of a rewrite of
the whole store, and reach copies no rewrite reaches. They also add a cost to every write (AES-GCM
per value, a key lookup), every read (a decryption), every open (decrypting the whole log to
rebuild in-memory state) and to the store's size (IV, tag, Base64). This run measures both sides
on the same box and the same data as the #325 erasure-cost run.

## Arms

| arm | code | erasure |
|---|---|---|
| `baseline` | `76e8a92e` (main when #325 branched) | deletes, no compaction |
| `rewrite` | #325 (`b442cee5`) plus the bench commits | deletes, then rewrites `memories.log`, `sessions.log` and the vector collection under the write lock |
| `keys` | the prototype commit (`KEYS_COMMIT`) | deletes, destroys the segment key, rewrites `keys.log`, rotates the store key (design 4.4) |

The design leaves the vector index open (design section 5, V1 or V2). The prototype implements the
one the owner picks; if both are prototyped they are two `keys` commits run as two separate
`keys-*` runs, each recorded with its commit.

**Composition, frozen here:** the prototype must be switched on by configuration that
`Memory.builder().persistentIn(dir)` reads (a system property naming the keystore file and its
password file), not by different code in the runner. The runner (`ErasureCost.java`, shared with
#325's run) is then byte-identical across all three arms, and `run.sh prepare` copies it into each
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

Exactly as `../2026-11-09-erasure-cost/README.md` ("Store construction", "Load during erasure"):
the same LongMemEval-S content, sizes, seed, synthetic vectors, probes and background load. The
`keys` arm cannot open a plaintext fixture, so `run.sh fixtures keys-*` builds a second fixture per
cell with the `keys` jar from the same inputs (`<cell>-keys`); the other two arms share the
plaintext one.

## Grid

| tier | cells | erasures per arm | gate |
|---|---|---|---|
| `keys-small` | 10000x100 | 20 | needs the `keys` arm in the bundle |
| `keys-mid` | 100000x10, 100000x100 | 20 | refuses until `summary-keys-small.json` exists |
| `keys-large` | 1000000x100 | 5 | refuses until `summary-keys-mid.json` exists |

100000x10 is there because the `keys` erasure rotates the store key over every live segment
(10,000 at that cell), so its cost grows with segments, not records.

## Metrics

All from `summarize.py` in `../2026-11-09-erasure-cost/`, the same definitions as the #325 run:

- **ingest latency:** the write probe's quiet p50 and p95 (one `Memory.remember` through admission),
  and the fixture builder's records phase (bulk direct writes) per record;
- **recall latency:** the recall probe's quiet p50 and p95 (`touch=true`, the server default);
- **erasure latency** p50/p95, and the write, session and recall probes during erasure;
- **store size:** the fixture's bytes per file (`memories.log`, `sessions.log`, `vectors/`, total),
  plaintext fixture against keys fixture, and bytes after the run;
- **open time:** `open_ms`, which for the `keys` arm includes decrypting every live value.

## Decision rule (PROPOSED, owner to confirm before data)

Anchor cell **100000x100**, as in the #325 rule.

> **Keys are acceptable** if, against `baseline`, the write probe's quiet p95 and the recall
> probe's quiet p95 are each at most **1.25x**, the store is at most **1.6x** the plaintext
> store's bytes, and open time at most **2x**; and, against `rewrite`, erasure p95 and the
> write-stall probe p95 are each at most **0.2x**.
> **Otherwise** the prototype fails the overhead rule; the report says which limit, and the owner
> decides between redesign and accepting the cost.

Reasoning: 25% on a write or a recall is a proposal, not a measured noise floor; none has been
measured for this harness yet. The #325 run supplies a first estimate before this one: its
`baseline` and `rewrite` arms run the same write and recall code outside erasures, so the gap
between their quiet probes is run-to-run noise. If that gap is near or above 25%, the owner should
widen this limit before data. 1.6x on bytes allows
the 28 bytes of IV and tag plus Base64's 4/3 on short records (a 248-byte mean turn) and no more.
Open time doubles at most because decryption is one AES-GCM operation per live value on top of
parsing it. 0.2x on erasure is the point of the design: if destroying a key is not at least five
times cheaper than rewriting the store at 10^5 records, the complexity is not paying for itself.

## What this run cannot test

- **Remanence.** Whether erased data is recoverable from SSD blocks, file-system journals or
  backups is the reason for the design and cannot be measured by a timing run. The effect check
  is that no plaintext reaches any file; the rest is the cryptographic argument in the design note.
- **A key source other than the PKCS12 file.** A KMS adds a network round-trip per store-key
  rotation and per unwrap on open; not measured.
- **Heap residue** of decrypted values and keys (design section 2).
- Everything listed under "What this run cannot test" in the #325 protocol.

## Running it

After the #325 run, on the same box and bundle directory:

```bash
KEYS_COMMIT=<prototype sha> WORK=/tmp/erasure-work ../2026-11-09-erasure-cost/run.sh prepare   # local
../2026-11-09-erasure-cost/run.sh fixtures keys-small && ../2026-11-09-erasure-cost/run.sh runs keys-small && ../2026-11-09-erasure-cost/run.sh summarize keys-small
# then keys-mid, then keys-large, each refusing until the previous summary exists
```

Raw artifacts land beside the #325 run's, under `../2026-11-09-erasure-cost/raw/box/`. Box hours
are projected in `../2026-11-09-erasure-cost/PROJECTION.md` (Part 2).

## Evidence for the design note

`jdk-probe/` holds the JDK API listing (`javap.txt`) and a compiled probe of every primitive the
design uses (`CryptoProbe.java`, `output.txt`): which services `SunJCE` and `SUN` provide in JDK 25,
AES-GCM, AES key wrap and HKDF round trips, HMAC output size, PKCS12 secret-key entries, and that
`SecretKey.destroy()` throws. It ran on the development laptop; it times nothing.
