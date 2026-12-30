# Embedding-space isolation and the rebuild path (#34)

Two embedding models produce vectors of the same dimension that do not share a space. An index
that knows only the dimension mixes them without error, and retrieval degrades without failing.
A vectors collection built by memory therefore records the recipe of the embedder that filled it
and refuses to be opened by another.

## What is recorded

`Embedder.identity()` (memory-api) names the model as an `EmbedderIdentity`: model, version,
document prefix and query prefix. `ModelJarsEmbedder` and `PooledEmbedder` derive it from the
marker coordinate `group:artifact:version`. Model is `group:artifact` and version is the rest, so
a quantisation suffix such as `3.0.0-q8_0.1` stays part of the version. They report no prefixes
because they apply none. An embedder that declares no identity (a lambda, a test double) returns
empty.

`EmbeddingRecipes.of(identity, dimension)` (memory-store-vectors) turns that into the vectors
library's `EmbeddingRecipe`:

| recipe field | value | source |
|---|---|---|
| `modelId`, `modelVersion` | from the identity | the embedder |
| `documentPrefix`, `queryPrefix` | from the identity | the embedder |
| `dimension` | the embedder's dimension | the embedder |
| `metric`, `normalized` | `COSINE`, `true` | `VectorCollectionIndex` normalises on write and builds a cosine collection |
| `pooling`, `maxInputTokens`, `truncation` | `NONE`, `8192`, `REJECT` | the values vectors' `EmbeddingRecipe.declared` uses; memory does not know them for the model, and they are constants of the translation, not claims about the model |
| `modelDigest` | empty | no weights digest is read, so every recipe is `DECLARED`, not `ATTESTED` |

The recipe's identity is `EmbeddingRecipe.recipeHash()`, a SHA-256 over a canonical rendering of
every field. A change to any field, a prefix included, is a different space.

On a persistent collection vectors writes the recipe to `recipe.json` and anchors its hash in the
CRC-protected manifest.

## Open: same, different, none

`VectorCollectionIndex.persistentIn(root, recipe)` first opens the collection without a recipe.
vectors then reports the stored recipe, if there is one. The index compares hashes:

| collection on disk | opener | outcome |
|---|---|---|
| recipe A | recipe A | opens; vectors keeps enforcing the recipe on every write |
| recipe A | recipe B | `EmbeddingSpaceMismatchException`, naming both (model, version, hash); the collection is untouched |
| recipe A | no identity (`persistentIn(root, dimension)`) | refused, naming A |
| no recipe, holds vectors | recipe A | refused: those vectors were made by a model nobody recorded |
| no recipe, empty or absent | recipe A | recipe adopted |

`EmbeddingSpaceIsolationTest` (memory-store-vectors) has one case per row.

The server refuses to start in any of the refused rows. The boot error carries the vectors
message plus the rebuild instruction below. Collections written before this change record no
recipe, so a server that has a data directory and a ModelJars embedder refuses them until they
are rebuilt once.

Queries are covered by the same check. vectors carry no model identity, so the index cannot
check a query vector itself. The binding is made at open instead: the embedder whose recipe
opened the index is the one that embeds both stored records and queries.

## Rebuilding (changing models)

Re-embedding is a full rebuild. Nothing re-embeds part of an existing collection.

**Server.** Restart once with

```
memory.server.vectors.rebuild=true
```

(for example `-Dmemory.server.vectors.rebuild=true`). At boot `MemoryServerConfig.vectorsIndex`
calls `VectorCollectionIndex.rebuildIn(<data-dir>/vectors, recipe, retainGenerations)`, which:

1. refuses if `<data-dir>/vectors` exists, is not empty, and has no `gen-*` generation directory.
   This guards against deleting the wrong directory;
2. deletes the whole collection, so no vector from the old space survives;
3. creates an empty collection bound to the current embedder's recipe.

The boot-time `Memory.reindexAll()` that already runs with a data directory then re-embeds every
record in the document store, because the new index holds none of them. The boot log prints
`reindexed N restored memories`. Only the derived vector index is deleted. The records stay in
the document store and are not changed.

Remove the property after that boot. Leaving it set rebuilds again on every start. Each such
rebuild is still a full and correct one, but it costs an embedding per record each time.

A rebuild needs an embedder that declares its identity. Without one it is refused, because the
new collection could not record which model filled it. With no data directory the flag does
nothing (it is logged), because an in-memory index starts empty on every boot.

If the process dies partway through a rebuild, the collection is bound to the new recipe and
holds a subset of records, all embedded by the new model. The next boot opens it normally, and
`reindexAll` embeds the records it is missing. The space is never mixed.

**Library.** Call `VectorCollectionIndex.rebuildIn(root, EmbeddingRecipes.of(identity, dim),
VectorCollectionIndex.DEFAULT_RETAIN_GENERATIONS)`,
hand the index to `Memory.builder().vectorIndex(...)`, then call `memory.reindexAll()`.
`EmbeddingRecipeRebuildTest` (memory-server) runs this sequence through `vectorsIndex` and the
facade.

**Cost.** One embedding per record, through the embedder's batch path. The
[qualified rebuild record](../benchmark-results/2026-12-30-recipe-rebuild/README.md) measures the
documented path on a complete native HotpotQA candidate scope in three fresh processes, with
equal-dimension model changes, full vector/ranking parity and zero-embedding reopen checks.
The record separates model readiness from rebuild cost. It describes that CI component workload;
it does not predict a larger deployment's rebuild time.

## Reporting

`GET /api/v1/config` reports the recipe read off the index the engine holds. It does not read
the embedder or the tier property:

- `embeddingRecipe`: `"<model> <version>"`, or `"none"` when the collection records no recipe
  (the `brute` index, or an embedder without an identity);
- `embeddingRecipe.model`, `.version`, `.hash`, `.attestation`, `.dimension`, `.documentPrefix`,
  `.queryPrefix`, present only when a recipe is recorded.

An arm can require `embeddingRecipe.hash` to equal the expected value before it stores anything.

## A vectors 0.1.32 behaviour this works around

A persistent collection built with a recipe anchors the recipe hash in its manifest at build
time. It writes `recipe.json` only on the first commit that has work. A collection closed or
killed before that commit never reopens: the manifest anchors a file that does not exist. This
case does not depend on a crash; a plain `close()` of an empty collection triggers it.
`RecipeAnchorTrapTest` reproduces it against vectors directly.

`VectorCollectionIndex` writes the sidecar with vectors' own `RecipeStore.write` before it builds
any collection bound to a recipe. Before the build no manifest anchors the file, and vectors
ignores an unanchored sidecar. After the build it is exactly the file the anchor names. The
rebuild tests fail when that write is removed. If `RecipeAnchorTrapTest` starts failing after a
vectors upgrade, upstream has changed the ordering, and the pre-write can be reconsidered.

A collection that was already trapped by some other writer still fails to open, with vectors'
message ("recipe.json is missing ... restore the file or rebuild the collection"). The rebuild
above is the way out.

## vectors API used

Line numbers come from the vectors repository's working tree, whose `gradle.properties` reads
`version = 0.1.32`. The release tag itself was not checked out, so the line numbers may drift
slightly from the tag. Every call below is compiled against, and tested on, the 0.1.32 jars this
build resolves:

- `vectors-core/.../core/EmbeddingRecipe.java:60-72` (record components), `:101-121` (validation),
  `:124-126` (`attestation()`), `:136-153` (`recipeHash()`), `:203-218` (`declared`, the source of
  the pooling, token-limit and truncation constants)
- `vectors-db/.../db/VectorCollectionBuilder.java:762-765` (`embeddingRecipe`), `:699-743`
  (`reconcileStoredRecipe`: the four open cases), `:972-979` (where it runs in `build()`)
- `vectors-db/.../db/VectorCollection.java:247` (`config()`), and `VectorCollectionConfig`'s
  `recipe()` component (`VectorCollectionConfig.java:71`)
- `vectors-db/.../db/storage/RecipeStore.java:75-99` (`write`), `:107-150` (`read`, including the
  "recipe.json is missing" failure at `:121-129`)
- `vectors-db/.../db/storage/FileFormat.java:135` (`GENERATION_DIR_PREFIX`), `:205` (`RECIPE_FILE`)
- `vectors-db/.../db/VectorCollectionImpl.java:918` (provenance required on add when a recipe is
  set), `:1226-1241` (the sidecar is written only inside `commitPersistent`), `:1101-1104` (an
  empty commit returns before it)
- `vectors-db/.../db/storage/Manifest.java:367` (the manifest built from a config carries the
  recipe hash)
