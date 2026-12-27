# Released format-5 fixtures

These full and incremental object-store floors were produced on 2026-12-27 by Memory commit
`74798a542e05471fbf8d6e0144f37b2d15ce81bb`, resolving Vectors **0.1.50 from Maven Central** with
`-PreleasedArtifactsOnly=true`. They contain two synthetic records, unit vectors and one session.
They are functional migration fixtures, not quality or performance datasets.

`receipt.json` records the producer artifact and archive SHA-256 values. Each archive holds both
the stopped writer's `working/` directory and its `bucket/` objects. Original writer identifiers,
timestamps and manifest bytes are retained. Archive entry timestamps are fixed only to make
repacking those retained files deterministic.

`LegacyFloorFixtureTest.java.txt` is the exact producer source, kept as a resource so the current
build cannot accidentally regenerate old-format fixtures with a new writer. To reproduce a new
fixture, check out the producer commit, copy that source into its package under
`memory-store-vectors/src/test/java`, and run:

```sh
./gradlew :memory-store-vectors:test --tests '*LegacyFloorFixtureTest' -PreleasedArtifactsOnly=true
```

The producer requires a fresh `memory-store-vectors/build/legacy-floor-fixtures` directory and
asserts manifest version 5. Its UUIDs and timestamps intentionally differ on another production.
Do not replace these fixtures merely to obtain a passing upgrade test.

The current `LegacyGenerationUpgradeTest` checks explicit local migration, refusal of an unmigrated
cold remote restore, a fresh generation checkpoint, unchanged retained remote generation bytes,
and two successive cold restores with continued writes.
