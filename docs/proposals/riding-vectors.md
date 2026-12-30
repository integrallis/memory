# Memory uses vectors and models

Memory keeps framework-neutral storage and inference interfaces in `memory-api`. The concrete
bindings live in adapter modules; the core does not depend on a storage client or a framework.
This page replaces the early integration proposal with references to the shipped paths.

- `memory-store-vectors` implements the vector-index interface with `VectorCollectionIndex`,
  adapting vectors' `VectorCollection`. Its filtering and similarity contract are checked by
  the shared vector-index contract tests.
- `memory-store-embedded` supplies document, text and brute-force vector stores. Documents remain
  the source records; vector and text indexes are derived retrieval structures.
- `memory-inference` opens models through ModelJars and the Models runtime. Local inference runs
  in-process; hosted inference is an explicit stage configuration.

Persistent collections record an [embedding recipe](../embedding-recipe.md); incompatible
recipes are refused rather than mixed. The [format-upgrade guide](../vector-format-upgrade.md)
explains the rebuild boundary.

The optional [object-store durable floor](../incremental-vector-storage.md) persists immutable
vector generations alongside the document and session state. Its reader and writer roles do not
remove the single-writer restriction. [S3 test services](../s3-test-services.md) describes the
functional storage qualification and its limits.

Dependencies are pinned together in the repository's `gradle.properties`. Retrieval quality and
cost claims require the corresponding [measurement record](../evidence.md), not an inference
from the choice of underlying library.
