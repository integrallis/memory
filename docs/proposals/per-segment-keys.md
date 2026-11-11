# Per-segment keys destroyed on erasure (crypto-shredding)

Design note for #328. Nothing here is built. No number in this note is a measurement of the design;
the overhead protocol that will measure it is
`benchmark-results/2026-11-09-per-segment-keys-overhead/README.md`, and the erasure-cost baseline
it is compared against is `benchmark-results/2026-11-09-erasure-cost/`.

Every JDK API named below was checked against JDK 25 with `javap -public`
(`benchmark-results/2026-11-09-per-segment-keys-overhead/jdk-probe/javap.txt`) and exercised by a
compiled probe (`jdk-probe/CryptoProbe.java`, output in `jdk-probe/output.txt`). Only the JDK's
own providers (`SunJCE`, `SUN`) are used, so the design adds no dependency and no licence.

## 1. What is on disk today (read from the code)

With `memory.server.data-dir` set and `memory.server.index=vectors`, a store writes:

| file | what it holds | how erasure reaches it on #325 |
|---|---|---|
| `memories.log` | one line per write: key `memory:` + tenant + `0x1F` + scope + `0x1F` + id (`MemoryStore.java:77, 4192-4201`), value = the record encoded by `MemoryRecordCodec` (content, metadata, timelines) | whole-file rewrite under the store write lock |
| `sessions.log` | working-memory sessions, re-encoded whole on every append | whole-file rewrite |
| `structured.log`, `attachments.log` | structured snapshots; attachments | #309 for structured; attachments carry no memory text |
| `vectors/gen-*/` | per generation: `vectors.bin`, `idmap.bin`, `metadata.bin` (each record's segment key, scope, type, timelines and **every metadata entry of the record**, `MemoryFilters.java:122-138`), the record's **text** (`VectorCollectionIndex.java:409-410`), `manifest.bin` | collection compaction plus deletion of every older generation |
| audit journal (optional) | admission decisions, with subject and predicate | redaction rewrite; one `EXCISED` line remains, carrying the segment key, request id and issuer (`MemoryStore.java:3959-3979`) |

Two facts from the #325 erasure-cost pilot change how this design should be weighed (byte counts
from `benchmark-results/2026-11-09-erasure-cost/raw/smoke-laptop-draft1/`, not timings):

- memory opens its vector collection as `FLAT`, the vectors-db 0.1.32 default (`javap -c` on
  `VectorCollectionBuilder.<init>`), and every commit writes a **whole new generation**. Every
  write and every touching recall commits. So on `main` the vector collection is already rewritten
  in full on every write, and old generations are never deleted;
- the BM25 text index is in memory only (`Bm25TextIndex`, a `ConcurrentHashMap`), rebuilt from the
  document store on open. It writes nothing to disk.

## 2. What crypto-shredding buys, and what it does not

Encrypt each segment's values under a key that only that segment uses, keep that key only in
wrapped form, and erase the segment by destroying its key. Then every remaining copy of the
segment's ciphertext — the append-only log's dead lines, the file system's journal, SSD blocks the
rewrite never reached, snapshots, backups — becomes unreadable at once, with no rewrite of the
store. That is what #325's rewrite cannot reach, and what makes the erasure cost independent of
store size.

It does not reach:

- **plaintext that was never encrypted.** If any copy of a segment's content is stored outside the
  encrypted envelope (today: the vector collection's text, metadata and vectors), destroying the key
  does nothing to it. Section 5 is about this, and it is the hard part.
- **process memory.** The JVM holds decrypted values, keys and the in-memory BM25 index. In JDK 25
  `SecretKeySpec.destroy()` and the key `KeyGenerator` returns both throw
  `DestroyFailedException` (`jdk-probe/output.txt`; `Destroyable.destroy` is a default method that
  throws, `javap.txt`). Key bytes therefore have to live in arrays the store owns and zeroes itself
  (`Arrays.fill`), and transient `SecretKeySpec` copies made per operation stay on the heap until
  collected. Swap and core dumps are the operator's to control.
- **the key-encryption key's own copies.** If the store key and the wrapped segment keys sit on
  the same disk, file-system remanence of the key file defeats the scheme. Section 4.4 handles this
  with key-encryption-key rotation; it only works if old store keys are really destroyed.

## 3. Key hierarchy

```
store key (KEK, AES-256)            held outside the data directory, versioned: kek-1, kek-2, ...
  └─ wraps, with AES key wrap (RFC 3394)
       segment key (DEK, AES-256)    one per segment, in keys.log as {name, kek version, wrapped DEK}
         └─ encrypts, with AES-GCM
              every value the segment writes: records, sessions, structured snapshots, staged memories
  └─ derives, with HKDF-SHA256
       name key                       keys segment names (4.3)
```

- **Segment key:** `KeyGenerator.getInstance("AES")`, `init(256, SecureRandom)`, `generateKey()`
  (`javap.txt` lines 59-72), created on a segment's first write.
- **Wrapping:** `Cipher.getInstance("AES/KW/NoPadding")`, `init(Cipher.WRAP_MODE, kek)`,
  `wrap(dek)`; unwrap with `UNWRAP_MODE` and `unwrap(bytes, "AES", Cipher.SECRET_KEY)`. A 32-byte
  key wraps to 40 bytes (probe). `AES/KWP/NoPadding` (RFC 5649) is also in `SunJCE` if a
  non-multiple-of-8 key is ever wrapped.
- **Store key source:** an SPI with one JDK implementation: a PKCS12 keystore file outside the data
  directory, holding `KeyStore.SecretKeyEntry` entries `kek-<n>` (probe: PKCS12 stores a secret-key
  entry), its password from the environment or a file, as the API token is today. A cloud KMS or an
  HSM (`SunPKCS11`) is a second implementation of the same SPI, not part of this proposal.
- **`keys.log`:** a `FileDocumentStore` with `syncEveryWrite(true)`, in the data directory. One
  entry per segment: the keyed name (4.3), the store-key version, the wrapped segment key, and the
  segment key itself (tenant and scope) encrypted under the segment key, so that
  `MemoryStore.segments()` can still discover segments on open, and the identifier goes when the key
  goes.

## 4. Mechanics

### 4.1 Value encryption

`Cipher.getInstance("AES/GCM/NoPadding")`, a fresh 96-bit IV from `SecureRandom` per value,
`GCMParameterSpec(128, iv)`, and `updateAAD(<document key bytes>)` so a ciphertext cannot be moved
to another key or record (probe round-trips this). Stored value: version byte, IV, ciphertext and
tag, Base64 because the log is text. Size overhead per value: 12 bytes IV + 16 bytes tag (probe)
before Base64's 4/3. On a 248-byte mean user turn (`2026-11-09-erasure-cost` README, Store
construction) that is a large relative growth; the overhead protocol measures it on the real
encoded records rather than predicting it.

Random 96-bit IVs bound how many values one key may encrypt (a figure from the GCM standard,
NIST SP 800-38D, read there, not derived here). A segment writes far fewer values than that bound,
but the implementation counts encryptions per segment key and rotates the segment key (4.5) well
before it.

### 4.2 Where encryption sits

A `DocumentStore` decorator, `EncryptingDocumentStore`, between `MemoryStore` /
`WorkingMemorySessions` and `FileDocumentStore`. It maps each document key to its segment, fetches
the segment key, and encrypts on `put` and decrypts on `get`. Keys that belong to no segment (the
dream schedule key, `MemoryStore.java:91`) stay plaintext and carry no memory content.
Decrypting the whole log on open costs one AES-GCM operation per live value; the overhead protocol
measures open time.

### 4.3 Document keys must stop naming the subject

Today every persisted key embeds the segment key in plaintext. Without compaction, a deleted
record's key stays in the log's dead lines, and the subject's identifier with it. So under this
design persisted keys replace the segment key with a keyed name:
`HMAC-SHA256(nameKey, segmentKey)`, truncated and Base32-encoded (`Mac.getInstance("HmacSHA256")`,
probe: 32-byte output). `nameKey` is derived from the store key with
`KDF.getInstance("HKDF-SHA256")` and `HKDFParameterSpec.ofExtract().addIKM(kek).addSalt(storeId)
.thenExpand(info, 32)` (`javap.txt` lines 85-115; the probe compiles this without
`--enable-preview` on JDK 25). Prefix scans (`DocumentStore.keysWithPrefix`, which erasure uses)
keep working, because the prefix is still a deterministic function of the segment.

A keyed name is pseudonymous, not anonymous: anyone holding the name key can test a guessed
segment key against it. It is rotated with the store key (4.4), which re-keys every name: that is a
rewrite of every key in `memories.log` and `sessions.log`, so it is done by background compaction
(4.6), not on the erasure path.

### 4.4 Erasure

Under the store's write lock, as today:

1. delete the segment's keys (appended deletion lines, no rewrite) and drop it from the in-memory
   indexes and lookups, exactly as `MemoryStore.erase` does now;
2. remove the segment's entry from `keys.log` and rewrite `keys.log` with the write-temp, `force`,
   atomic rename, force-directory sequence #325 uses (`FileChannel.force(boolean)`,
   `StandardCopyOption.ATOMIC_MOVE`, `javap.txt`). This file is small: one entry per live segment;
3. zero the in-memory copy of the segment key.

Then, to defeat remanence of the old `keys.log` blocks, which still hold the erased segment key
wrapped under the current store key:

4. **rotate the store key**: create `kek-(n+1)`, unwrap and re-wrap every remaining segment key
   under it (one AES key unwrap and one wrap per live segment), rewrite `keys.log`, then delete
   `kek-n` from the key source.

Steps 2 and 4 cost O(live segments) AES key-wrap operations and one small-file rewrite each. Nothing
scales with the number or size of records. Step 4 can be batched: an offboarding that erases a
thousand segments rotates once, at the end, and until then the erased keys are recoverable by
someone holding both an old block of `keys.log` and `kek-n`. The certificate should say whether the
rotation has happened (`ErasureMethod.CRYPTO_SHRED`, with the rotation pending or complete), the
way it already says whether the journal was redacted.

### 4.5 Rotation

- **Store key:** on every erasure (or erasure batch), and on a schedule. Old versions must be
  destroyed in the key source; a key source that cannot delete (an append-only secret manager)
  cannot give this guarantee and must say so at startup.
- **Segment key:** only when its encryption count nears the GCM bound, or on operator request.
  It re-encrypts the segment's values: O(segment), not O(store).

### 4.6 Compaction without the lock

The logs still grow with dead lines. They no longer have to be compacted to make an erasure true,
so compaction moves off the erasure path into a maintenance task whose cost and timing do not stall
writers on erasure, and whose output is only a space saving. #325's crash-safe rewrite is reused
as is.

## 5. The vector index

This is where the design is incomplete without a decision.

Today each vector generation holds, in plaintext, the record's text, its metadata (including
subject and predicate when the record is a claim) and its vector. Search over a memory-mapped
`FLAT` collection reads plaintext floats, so the collection cannot simply be encrypted in place.
Vectors are themselves derived from the text; published work on embedding inversion (recalled here,
not re-read or reproduced in this session: Morris et al., 2023, "Text Embeddings Reveal (Almost)
As Much As Text") reports reconstructing much of an input from its embedding. They should be
treated as personal data.

Options:

| option | erasure of vectors | other effects | change needed |
|---|---|---|---|
| **V0** keep one plaintext collection, compact on erasure (#325) | O(collection) rewrite under the lock, as now | none new | none |
| **V1** V0, minus text and metadata: store no text (searches already pass `includeText(false)`, `VectorCollectionIndex.java:524`) and only the keyed segment name as an attribute | still O(collection) for the vectors | smaller generations; every write's full-generation commit gets cheaper | memory-store-vectors only |
| **V2** one collection per segment, files encrypted with the segment key, loaded and decrypted into the heap on first recall of the segment, searched by exact scan | destroying the key covers the vectors too; deleting the segment's directory reclaims space | a commit writes the segment's vectors, not the whole store's: this removes the per-write full-collection copy as well; more open files, an LRU of decrypted segments in heap | a new `VectorIndex` in memory-store-embedded, or a vectors-db feature |

Every vector search in memory-core is filtered to one segment
(`MemoryStore.java:1364, 3268, 3383`, `Compaction.java:180-185`), which is what makes V2 possible
without changing recall. V2 is the only option under which crypto-shredding is complete. It also
ends `FLAT`'s rewrite of every segment on every write, which the erasure-cost pilot showed is the
dominant write cost at scale on `main` already. Its risk is heap: the decrypted segments a node
serves at once must fit, and a segment much larger than the median makes one recall expensive.

**Recommendation:** V2, prototyped behind the existing `VectorIndex` SPI, measured by the overhead
protocol against the asynchronous purge (V0's compaction run as a background pass). If V2 is not taken, V1 is still worth doing alone, and the certificate
must not claim crypto-shredding for vectors.

## 6. The text index

`Bm25TextIndex` holds tokens in memory only; it never writes them to disk, so there is nothing to
shred. Rebuilding it on open needs every value decrypted, which the open-time measurement includes.
Erasure already removes the segment's entries (`textIndex.delete`).

## 7. What stays plaintext, by decision

- record ids, timestamps the log framing writes (expiry), and every value's length within the
  Base64 padding: ciphertext reveals how long a memory is, and when it was written;
- keyed segment names (4.3);
- the `EXCISED` journal line. Today it carries the segment key, the request id and the issuer. The
  design keeps the line, since the fact of an erasure has to stay auditable, and proposes writing the
  keyed name instead of the segment key. With the name key rotated after the erasure, the line can no
  longer be linked to the subject by anyone without the old name key. **Owner decision:** whether the
  audit trail must be able to name the erased subject.
- dreaming's schedule key and other store-level keys with no memory content.

## 8. Backup and restore

- A backup of the data directory is ciphertext plus `keys.log`. It is readable only with the
  store-key version that was current when it was taken. **Erasure reaches a backup when that
  store-key version is destroyed.** So the operator's backup retention and store-key retention are
  the same decision: a store key kept for 30 days to make 30-day-old backups restorable means an
  erasure is complete in backups after 30 days, not immediately.
- **Restore must not resurrect.** Restoring a backup taken before an erasure brings back the erased
  segment's wrapped key if the matching store key still exists. The store therefore keeps an
  erasure ledger (keyed names and erasure times, in its own small log, not in the backup set) and
  re-applies it after any restore before serving. Without this, a restore undoes erasures silently.
- **What an operator must do with backups**, to be written into the operator docs with this
  feature: keep the store key outside every backup of the data directory; set store-key retention
  to the backup retention and destroy old versions on schedule; never restore without the erasure
  ledger; treat the key source's own backups (a keystore file copied somewhere) as copies of every
  store key they contain.

## 9. Alternative: per-segment files

One `memories.log`, `sessions.log` and vector collection per segment; erasure deletes the files.
It bounds the cost the same way (O(segment)), needs no key management, and makes compaction local.
It does not reach file-system or SSD remanence, snapshots or backups, which is the second reason
#328 exists; it multiplies open files by the number of segments; and a deletion is only as durable
as the directory sync after it. It is V2's layout without V2's encryption, so V2 includes it.

## 10. Decisions for the owner

1. V2 (per-segment encrypted vector files) versus V1 (strip text and metadata, keep one collection
   and #325's vector compaction).
2. Whether an erasure is certified before or after the store-key rotation (4.4), and how long a
   batch may defer it.
3. Whether the `EXCISED` line keeps naming the subject (7).
4. Store-key retention policy against backup retention (8), which sets when an erasure is complete
   in backups.
5. Whether the key-source SPI ships with only the PKCS12 implementation.

## 11. What will be measured before anything is decided

`benchmark-results/2026-11-09-per-segment-keys-overhead/README.md`: ingest, recall and erasure
latency, store bytes and open time, for `main`, the asynchronous purge (owner decision 2026-11-09: the erasure comparator), and the per-segment-keys prototype,
on the same box and fixtures as the erasure-cost run. Until that runs, every cost statement above
is a code reading, not a measurement.
