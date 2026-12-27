# Upgrading stored vector generations to format 6

The immutable-segment writer changes the Vectors manifest format from 5 to 6. This applies to
contiguous generations too. Memory refuses older manifests on ordinary open; it does not discard
them as corruption or migrate them automatically. Upgrade every reader before publishing format 6.

## Local storage

Stop the writer and readers and retain a consistent backup of the complete Memory data directory.
Use the new Vectors dependency's `ManifestMigration.inspect(<data-dir>/vectors)` to inspect every
generation, then explicitly call `ManifestMigration.migrate` on that collection directory. Check
every result: supported old generations become `MIGRATED`, current ones remain `ALREADY_CURRENT`;
`UNSUPPORTED` or `NEWER_THAN_THIS_BUILD` requires investigation. Do not treat a report-only
inspection as a completed migration.

Migration changes the manifests and saves each original as `manifest.bin.v5.bak`. It preserves
vector and document payloads, embedding recipes and normalization. Reopen Memory with the same
embedder identity and verify its records and searches. This is a format upgrade, not an embedding
model change; changing the model requires the separate [rebuild path](embedding-recipe.md).

## Object-store floors

An offline local migration alone does **not** upgrade a remote checkpoint. Both full and incremental
shipping treat a published generation as immutable. Re-uploading its changed manifest or recipe
under the same generation number is refused.

During a maintenance window:

1. Stop all writers and readers. Commit and close the old writer, retaining its complete working
   directory and a consistent backup of the floor. If only the bucket remains, restore the selected
   floor checkpoint with the old released stack before changing dependencies. Do not combine logs
   from one floor checkpoint with an independently selected vector CURRENT.
2. Inspect and migrate the stopped working directory's `vectors/` collection as above. Keep the
   same bucket, prefix, full/incremental shipping mode and embedder identity.
3. Open that working directory through `ObjectStoreFloor` and its `vectorIndex(embedder)` with the
   upgraded stack. Verify the existing documents, sessions and searches. Call the returned
   `VectorCollectionIndex.compact()`, then `ObjectStoreFloor.commit()`. Compaction allocates fresh
   generation numbers and publishes a format-6 checkpoint; the floor commit binds it to the logs.
4. Before reopening service to clients, open the committed floor in an **empty second working
   directory** with the upgraded stack and verify documents, sessions and vector searches. Close
   this verification reader before restarting the writer. Keep only one active writer.

There is no automatic server startup migration for this sequence. Use the library maintenance
procedure while the server is stopped. `LegacyGenerationUpgradeTest` exercises it against fixtures
actually written by the released Vectors 0.1.50 artifact, in both shipping modes. It also checks that
an unmigrated remote checkpoint refuses a cold restore and that retained remote objects are never
rewritten. Subsequent writes and a second cold restore are covered.

Retained historical floor checkpoints can still refer to format-5 vectors until retention removes
them. Read those with the matching old stack against a separate frozen backup; the new reader does
not convert historical remote checkpoints in place. After new writes, rolling back the software
requires restoring a consistent old backup, not mixing old manifests with new generations.

Memory validates every immutable descriptor and payload part before adopting a recovered
generation. Missing or corrupt content is distinguished from permission and general I/O errors.
An access failure refuses open and never authorizes automatic deletion.
