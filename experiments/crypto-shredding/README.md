# Experiment: Per-segment encryption keys destroyed on erasure (#328)

## Hypothesis

Encrypting each segment's values with a per-segment data key makes erasure
O(1) in store size: destroy the segment key and every copy (file, backup,
SSD remanence) becomes unreadable. This beats the #325 rewrite approach
which is O(store size) and cannot reach below the file layer.

## Protocol (frozen before data)

### Design

- Each segment gets a **data key** generated on first write, wrapped by a
  **store key** kept in a key table.
- Values (content text, vector embeddings, BM25 entries) are encrypted at rest;
  keys and ids stay plaintext so indexing still works.
- Erasure destroys the data key; the EXCISED journal line stays plaintext.
- Backup/restore: the operator must back up the key table separately, or accept
  that restored segments are unreadable without their data keys.

### Arms

- **0:** #325 rewrite approach (baseline)
- **1:** per-segment AES-256-GCM encryption with data key destroyed on erasure

### Metrics

- Ingest latency per record (encrypt vs plain)
- Recall latency (decrypt vs plain)
- Erasure latency (key deletion vs full rewrite)
- Store size overhead (ciphertext + key table)
- Pilot: n=1000 records, project full scale before spending

### Decision rule

Adopt crypto-shredding if arm 1's erasure latency is < 10% of arm 0's at
matched scale, and ingest/recall overhead is < 5%.

### Kill criteria

- Erasure latency reduction < 10%
- Ingest or recall overhead > 5%
- Startup time to derive store key exceeds 100 ms

## Notes

Use JDK javax.crypto (Cipher, KeyGenerator, SecretKey) only — permissively
licensed, no external dependencies. AES-256-GCM with 12-byte IV, 128-bit tag.
Store key derived from a password via PBKDF2 (100k iterations, SHA-256) or
scrypt if available. Data keys are random 256-bit AES keys, wrapped with the
store key and stored in the key table.
