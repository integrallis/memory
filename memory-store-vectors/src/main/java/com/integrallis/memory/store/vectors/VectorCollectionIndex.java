/*
 * Copyright 2026 Integrallis Software, LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.integrallis.memory.store.vectors;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.ScoredId;
import com.integrallis.memory.api.store.CommitResult;
import com.integrallis.memory.api.store.VectorIndex;
import com.integrallis.vectors.core.Document;
import com.integrallis.vectors.core.EmbeddingRecipe;
import com.integrallis.vectors.core.SimilarityFunction;
import com.integrallis.vectors.db.SearchRequest;
import com.integrallis.vectors.db.SearchResult;
import com.integrallis.vectors.db.VectorCollection;
import com.integrallis.vectors.db.storage.FileFormat;
import com.integrallis.vectors.db.storage.GenerationDirectory;
import com.integrallis.vectors.db.storage.RecipeStore;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Memory's {@link VectorIndex}, served by the Integrallis vectors library.
 *
 * <p><b>Why this exists.</b> The memory server ran its retrieval on {@code BruteForceVectorIndex} —
 * an exact scan over an in-memory array — while the flagship library in the same tree ships HNSW
 * over memory-mapped storage with Panama SIMD distance kernels. The mandate is that memory rides
 * {@code vectors} and {@code models} rather than reimplementing them, and this is where that
 * starts. See {@code docs/proposals/riding-vectors.md}.
 *
 * <p><b>The progression the mandate names is this class's constructor surface.</b> {@link
 * #inMemory} is embedded and VM-bound; {@link #persistentIn} is the MMAP-style storage vectors
 * already implements; distribution arrives later as an object store handed to the same builder,
 * which is how DartVault is reached — through vectors' own seam rather than a second storage stack
 * memory invents.
 *
 * <p><b>What is not decided here.</b> This binds the <em>vector</em> side only. Memory's system of
 * record is still a {@code DocumentStore} holding the encoded {@code MemoryRecord}, because
 * validity, invalidation claims and verification events are not typed scalars and {@code
 * MetadataValue} is. Whether records also move into vectors' storage is the open half of the
 * mandate, recorded in the proposal and deliberately not answered by writing code first.
 *
 * <p><b>Answers like the exact scan.</b> Brute force is exact; an ANN index trades recall for
 * speed, and the server's default moved here only after that trade was measured (E86). What must
 * not differ is everything else: scores are cosine similarity on the same scale {@code
 * BruteForceVectorIndex} reports, and ties break on identifier the same way, so a threshold or a
 * cut at k means the same on both routes (#200). The conformance suite pins both.
 */
public final class VectorCollectionIndex implements VectorIndex {

  private final VectorCollection collection;
  private final int dimension;

  /**
   * A <em>cache</em> of vectors by id, because the collection has no point lookup.
   *
   * <p>The SPI must hand a vector back by id — {@code MaximalMarginalRelevance} diversifies by
   * taking dot products between stored vectors — and {@link VectorCollection} exposes only {@code
   * documents()}, a full scan. So one is kept here.
   *
   * <p><b>A cache, and nothing more.</b> The first version of this class treated it as the source
   * of truth: {@code size}, {@code contains} and the empty-check in {@code search} all read it
   * instead of the collection. That is invisible until a persistent collection is reopened, at
   * which point the map is empty, every search short-circuits to no results, and a store that has
   * its data on disk reports itself empty. It is exactly the mistake the mandate exists to prevent
   * — keeping a private copy of what the library already holds — and it took a restart test to see
   * it. Authoritative answers now come from the collection; this only accelerates the one question
   * the collection cannot answer cheaply, and is hydrated from it when cold.
   */
  private final ConcurrentHashMap<String, float[]> vectors = new ConcurrentHashMap<>();

  private final AtomicLong generation = new AtomicLong();

  private VectorCollectionIndex(VectorCollection collection, int dimension) {
    this.collection = Objects.requireNonNull(collection, "collection");
    this.dimension = dimension;
    // A pass that failed or crashed between the placeholder's two commits left it in (#317).
    if (collection.contains(PLACEHOLDER_ID)) {
      collection.delete(PLACEHOLDER_ID);
      collection.commit();
    }
  }

  /**
   * The metric memory's scoring already assumes.
   *
   * <p>Not a default worth leaving to the builder: {@code BruteForceVectorIndex} normalises on
   * write and scores a dot product, which is cosine, and every threshold in {@code
   * RetrievalSettings} — the similarity floor, the near-duplicate bound — is calibrated against
   * numbers on that scale. A collection built with a different metric would return plausible scores
   * that silently mean something else.
   */
  private static final SimilarityFunction METRIC = SimilarityFunction.COSINE;

  /** Embedded and VM-bound: nothing on disk, the first rung of the mandate's progression. */
  public static VectorCollectionIndex inMemory(int dimension) {
    return new VectorCollectionIndex(
        VectorCollection.builder().dimension(dimension).metric(METRIC).build(), dimension);
  }

  /**
   * Embedded and VM-bound, bound to {@code recipe}: the collection records which model fills it and
   * requires every document to carry the hash of the text it was embedded from.
   */
  public static VectorCollectionIndex inMemory(EmbeddingRecipe recipe) {
    Objects.requireNonNull(recipe, "recipe");
    return new VectorCollectionIndex(
        VectorCollection.builder()
            .dimension(recipe.dimension())
            .metric(METRIC)
            .embeddingRecipe(recipe)
            .build(),
        recipe.dimension());
  }

  /**
   * Persistent, memory-mapped, under {@code storageRoot} — the second rung — for an embedder that
   * declares no identity.
   *
   * <p>This is the storage vectors already implements and memory does not: {@code
   * FileDocumentStore} is a log with no mapping. Nothing here reimplements it.
   *
   * <p>Refuses a collection that records a recipe. vectors would open it and keep the recipe, and
   * this opener — unable to say which model it is — would then write its vectors into that model's
   * space. Use {@link #persistentIn(Path, EmbeddingRecipe)} with the embedder's recipe instead.
   *
   * @throws EmbeddingSpaceMismatchException if the collection records a recipe
   */
  public static VectorCollectionIndex persistentIn(Path storageRoot, int dimension) {
    Objects.requireNonNull(storageRoot, "storageRoot");
    var collection = openPersistent(storageRoot, dimension, null);
    var stored = collection.config().recipe();
    if (stored.isPresent()) {
      collection.close();
      throw new EmbeddingSpaceMismatchException(
          "the vectors collection at "
              + storageRoot
              + " was built by "
              + EmbeddingRecipes.describe(stored.get())
              + ", and the embedder opening it declares no identity, so nothing shows its vectors"
              + " share that space. Open it with that embedder's recipe, or rebuild the"
              + " collection under the new embedder's recipe (VectorCollectionIndex.rebuildIn).",
          stored.get(),
          null);
    }
    return new VectorCollectionIndex(collection, dimension);
  }

  /**
   * Persistent, memory-mapped, under {@code storageRoot}, bound to {@code recipe} — the form a
   * deployment should use.
   *
   * <p>Opening is a check, not an assumption. The collection on disk is read first and its recorded
   * recipe compared with the requested one by {@link EmbeddingRecipe#recipeHash()}:
   *
   * <ul>
   *   <li>the same recipe — opened, with the recipe still enforced on every write;
   *   <li>a different recipe — refused, naming both; the collection is left untouched;
   *   <li>no recorded recipe and committed vectors — refused, because those vectors were made by a
   *       model nobody wrote down and recording this recipe over them would be untrue;
   *   <li>no recorded recipe and no vectors (a fresh directory) — the recipe is adopted.
   * </ul>
   *
   * <p>The way to change models is {@link #rebuildIn}, which replaces the whole collection; there
   * is no partial re-embed into an existing one.
   *
   * @throws EmbeddingSpaceMismatchException if the collection records another recipe, or holds
   *     vectors and records none
   */
  public static VectorCollectionIndex persistentIn(Path storageRoot, EmbeddingRecipe recipe) {
    Objects.requireNonNull(storageRoot, "storageRoot");
    Objects.requireNonNull(recipe, "recipe");
    var dimension = recipe.dimension();
    // Opened WITHOUT the recipe first, so the comparison and the refusal are ours rather than a
    // message to be pattern-matched: vectors keeps a stored recipe when none is requested, which is
    // exactly the read this needs.
    var probe = openPersistent(storageRoot, dimension, null);
    var stored = probe.config().recipe();
    if (stored.isPresent()) {
      if (stored.get().recipeHash().equals(recipe.recipeHash())) {
        return new VectorCollectionIndex(probe, dimension);
      }
      probe.close();
      throw new EmbeddingSpaceMismatchException(
          "the vectors collection at "
              + storageRoot
              + " was built under a different embedding recipe.\n  stored:    "
              + EmbeddingRecipes.describe(stored.get())
              + "\n  requested: "
              + EmbeddingRecipes.describe(recipe)
              + "\nVectors from two models share a dimension, not a space; mixing them degrades"
              + " retrieval without failing. To change models, rebuild the collection under the new"
              + " recipe (VectorCollectionIndex.rebuildIn) and re-embed every record.",
          stored.get(),
          recipe);
    }
    var holdsVectors = probe.size() > 0;
    probe.close();
    if (holdsVectors) {
      throw new EmbeddingSpaceMismatchException(
          "the vectors collection at "
              + storageRoot
              + " holds vectors under no recorded recipe, so nothing shows they came from "
              + EmbeddingRecipes.describe(recipe)
              + ". Recording that recipe over them would be untrue. Rebuild the collection under"
              + " it (VectorCollectionIndex.rebuildIn) and re-embed every record.",
          null,
          recipe);
    }
    return adopt(storageRoot, recipe);
  }

  /**
   * Replaces the collection under {@code storageRoot} with an empty one bound to {@code recipe} —
   * the explicit, full rebuild that is the only way to change models.
   *
   * <p><b>Full, never partial.</b> Every vector in the old collection is deleted, whatever recipe
   * made it, so not one of them can survive into the new space. The caller then re-embeds every
   * record from its system of record; for memory that is {@code Memory.reindexAll()}, which embeds
   * each record the index does not hold — after this, all of them. A rebuild interrupted part-way
   * leaves a collection bound to the new recipe and holding a subset of records, all made by the
   * new model; the next reindex completes it. The space is never mixed at any point.
   *
   * <p>Only the vector index is touched. Memory's records live in its document store, which this
   * does not know about and does not change.
   *
   * @throws IllegalArgumentException if {@code storageRoot} exists, is not empty and does not look
   *     like a vectors collection — a guard against deleting the wrong directory
   */
  public static VectorCollectionIndex rebuildIn(Path storageRoot, EmbeddingRecipe recipe) {
    Objects.requireNonNull(storageRoot, "storageRoot");
    Objects.requireNonNull(recipe, "recipe");
    if (Files.exists(storageRoot)) {
      if (!looksLikeCollection(storageRoot)) {
        throw new IllegalArgumentException(
            storageRoot
                + " is not empty and does not hold a vectors collection (no "
                + FileFormat.GENERATION_DIR_PREFIX
                + "* generation directory); refusing to delete it");
      }
      deleteRecursively(storageRoot);
    }
    return adopt(storageRoot, recipe);
  }

  /**
   * Opens a collection known to record no recipe and to hold no vectors, binding it to {@code
   * recipe}.
   *
   * <p><b>The sidecar is written before the build, deliberately.</b> vectors 0.1.32 anchors the
   * recipe hash in the manifest when the collection is built but writes {@code recipe.json} only on
   * the first commit that has work. A collection closed or killed in between never reopens: the
   * manifest anchors a file that does not exist ({@code RecipeAnchorTrapTest}). Writing the sidecar
   * first with vectors' own {@link RecipeStore#write} closes that window. Before the build no
   * manifest anchors it, and vectors ignores an unanchored sidecar, so the early write is harmless
   * even if the build then fails; after the build it is exactly the file the anchor names.
   */
  private static VectorCollectionIndex adopt(Path storageRoot, EmbeddingRecipe recipe) {
    try {
      Files.createDirectories(storageRoot);
      RecipeStore.write(storageRoot, recipe);
    } catch (IOException e) {
      throw new UncheckedIOException("cannot write the embedding recipe under " + storageRoot, e);
    }
    return new VectorCollectionIndex(
        openPersistent(storageRoot, recipe.dimension(), recipe), recipe.dimension());
  }

  /**
   * Generation directories kept on disk: the current one and one predecessor, which is vectors'
   * crash-recovery walk-back window (#329). A current generation that fails its checksums on open
   * is skipped for the one before it; with both damaged the collection does not open, and the
   * records are rebuilt from the document store ({@link #rebuildIn} then {@code reindex}).
   */
  static final int RETAINED_GENERATIONS = 2;

  /**
   * How often vectors' pruner deletes generation directories older than the retention window.
   *
   * <p>Every commit with staged work writes a whole new generation, and before this nothing ever
   * deleted one: 304 directories and 1.47 GB at 10^3 records (#339). The pruner is vectors' own
   * ({@code VectorCollectionBuilder.backgroundCompaction}): it never deletes a generation a reader
   * still holds, and on open it also reclaims what earlier processes left. Between ticks a burst of
   * commits can briefly hold more than {@link #RETAINED_GENERATIONS}.
   */
  static final java.time.Duration PRUNE_INTERVAL = java.time.Duration.ofSeconds(1);

  private static VectorCollection openPersistent(
      Path storageRoot, int dimension, EmbeddingRecipe recipe) {
    var builder =
        VectorCollection.builder()
            .dimension(dimension)
            .metric(METRIC)
            .storagePath(storageRoot)
            .backgroundCompaction(PRUNE_INTERVAL)
            .retainGenerations(RETAINED_GENERATIONS);
    if (recipe != null) {
      builder.embeddingRecipe(recipe);
    }
    return builder.build();
  }

  /**
   * Whether {@code storageRoot} holds a vectors collection: a directory with at least one
   * generation in it. A missing or empty directory does not.
   */
  public static boolean holdsCollection(Path storageRoot) {
    Objects.requireNonNull(storageRoot, "storageRoot");
    if (!Files.isDirectory(storageRoot)) {
      return false;
    }
    try (var entries = Files.list(storageRoot)) {
      return entries.anyMatch(
          p -> p.getFileName().toString().startsWith(FileFormat.GENERATION_DIR_PREFIX));
    } catch (IOException e) {
      throw new UncheckedIOException("cannot list " + storageRoot, e);
    }
  }

  /**
   * The recipe the collection under {@code storageRoot} records, read from its sidecar without
   * opening the collection, or empty when there is no sidecar (#199).
   *
   * <p>This is how a caller learns the collection's dimension before it has an embedder to ask: a
   * collection cannot be opened without its dimension, and asking a model for it means loading the
   * model. The read is <em>not</em> a verification. The manifest's anchor is checked only when the
   * collection is opened, so the result is for choosing the dimension and naming the model in a
   * message; {@link #persistentIn(Path, EmbeddingRecipe)} is still what compares recipes and
   * refuses a mismatch.
   *
   * @throws UncheckedIOException if the sidecar exists and cannot be read or decoded
   */
  public static Optional<EmbeddingRecipe> recordedRecipe(Path storageRoot) {
    Objects.requireNonNull(storageRoot, "storageRoot");
    var sidecar = storageRoot.resolve(FileFormat.RECIPE_FILE);
    if (!Files.isRegularFile(sidecar)) {
      return Optional.empty();
    }
    try {
      return Optional.of(
          RecipeStore.codec().decode(Files.readString(sidecar, StandardCharsets.UTF_8)));
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read the embedding recipe " + sidecar, e);
    }
  }

  private static boolean looksLikeCollection(Path storageRoot) {
    try (var entries = Files.list(storageRoot)) {
      var names = entries.map(p -> p.getFileName().toString()).toList();
      return names.isEmpty()
          || names.stream().anyMatch(n -> n.startsWith(FileFormat.GENERATION_DIR_PREFIX));
    } catch (IOException e) {
      throw new UncheckedIOException("cannot list " + storageRoot, e);
    }
  }

  private static void deleteRecursively(Path storageRoot) {
    try (var paths = Files.walk(storageRoot)) {
      for (var path : paths.sorted(Comparator.reverseOrder()).toList()) {
        Files.delete(path);
      }
    } catch (IOException e) {
      throw new UncheckedIOException("cannot delete the collection at " + storageRoot, e);
    }
  }

  /** Wraps a collection a caller configured themselves — quantization, index type, object store. */
  public static VectorCollectionIndex over(VectorCollection collection, int dimension) {
    return new VectorCollectionIndex(collection, dimension);
  }

  /**
   * The recipe this collection records, read off the collection rather than remembered from the
   * call that opened it — after a reopen without one, it is the recipe stored on disk.
   */
  public Optional<EmbeddingRecipe> recipe() {
    return collection.config().recipe();
  }

  /** The recorded recipe as flat strings, or empty when the collection records none. */
  @Override
  public Map<String, String> embeddingSpace() {
    var recipe = recipe().orElse(null);
    if (recipe == null) {
      return Map.of();
    }
    var space = new LinkedHashMap<String, String>();
    space.put("model", recipe.modelId());
    space.put("version", recipe.modelVersion());
    space.put("hash", recipe.recipeHash());
    space.put("attestation", recipe.attestation().name());
    space.put("dimension", String.valueOf(recipe.dimension()));
    space.put("documentPrefix", recipe.documentPrefix().orElse("none"));
    space.put("queryPrefix", recipe.queryPrefix().orElse("none"));
    return Collections.unmodifiableMap(space);
  }

  @Override
  public int dimension() {
    return dimension;
  }

  @Override
  public void upsert(MemoryRecord record, float[] vector) {
    Objects.requireNonNull(record, "record");
    Objects.requireNonNull(vector, "vector");
    refuseReserved(record);
    if (vector.length != dimension) {
      throw new IllegalArgumentException(
          "vector has " + vector.length + " dimensions, index has " + dimension);
    }
    var unit = normalised(vector);
    collection.upsert(
        new Document(record.id(), unit, record.content(), MemoryFilters.metadataOf(record)));
    vectors.put(record.id(), unit);
  }

  /**
   * Refreshes a record's filterable attributes without re-embedding it.
   *
   * <p>The common write on this path is not an ingest: it is an invalidation, a verification or an
   * access-time touch, none of which change the text and so none of which should pay for an
   * embedding. Returns false when the id is unknown rather than inventing a zero vector, because a
   * record with no embedding would be silently unreachable by search.
   */
  @Override
  public boolean upsertRecord(MemoryRecord record) {
    Objects.requireNonNull(record, "record");
    refuseReserved(record);
    var existing = vectorOf(record.id()).orElse(null);
    if (existing == null) {
      return false;
    }
    collection.upsert(
        new Document(record.id(), existing, record.content(), MemoryFilters.metadataOf(record)));
    return true;
  }

  @Override
  public boolean delete(String id) {
    Objects.requireNonNull(id, "id");
    vectors.remove(id);
    return collection.delete(id);
  }

  @Override
  public boolean contains(String id) {
    Objects.requireNonNull(id, "id");
    return collection.contains(id);
  }

  @Override
  public Optional<float[]> vectorOf(String id) {
    Objects.requireNonNull(id, "id");
    var cached = vectors.get(id);
    if (cached != null) {
      return Optional.of(cached.clone());
    }
    if (!collection.contains(id)) {
      return Optional.empty();
    }
    // Present in the collection but not cached: a reopened persistent collection, whose vectors
    // are on disk and whose cache is cold. Pay the one full scan and keep the result.
    hydrate();
    return Optional.ofNullable(vectors.get(id)).map(float[]::clone);
  }

  @Override
  public int size() {
    // The erasure purge's placeholder is not a memory, even for the instant it is live (#317).
    return collection.size() - (collection.contains(PLACEHOLDER_ID) ? 1 : 0);
  }

  /**
   * Fills the cache from the collection, which is the only way to read vectors back by id.
   *
   * <p>{@code documents()} hydrates from the mapping for a persistent collection, so this is a real
   * read of the whole generation. Done once on the first miss rather than eagerly at open, because
   * a store that is only ever searched never needs it — and searching is what a memory server
   * mostly does.
   */
  private void hydrate() {
    for (var document : collection.documents()) {
      var vector = document.vector();
      if (vector != null) {
        vectors.putIfAbsent(document.id(), vector.clone());
      }
    }
  }

  @Override
  public List<ScoredId> search(float[] query, int k, MemoryFilter filter) {
    Objects.requireNonNull(query, "query");
    Objects.requireNonNull(filter, "filter");
    if (k <= 0) {
      throw new IllegalArgumentException("k must be positive: " + k);
    }
    if (query.length != dimension) {
      throw new IllegalArgumentException(
          "query has " + query.length + " dimensions, index has " + dimension);
    }
    if (collection.size() == 0) {
      return List.of();
    }
    // Over-fetch by exactly the tombstone count. A collection keeps superseded versions until it
    // is compacted, and the engine returns them among the top-k before dropping them -- so a
    // single rewritten record made a k=1 search return NOTHING while k=10 was fine. Found by the
    // conformance suite, and it would have been near-invisible in production: results quietly
    // short, worst at the small k that matters most.
    //
    // This is not an incidental detail of the binding. Memory rewrites records constantly --
    // invalidate, verify, supersede, and the access-time write-back on every recall -- so it
    // generates tombstones at a rate a vector database does not usually see.
    var tombstones = Math.max(0, collection.physicalSize() - collection.size());
    var unitQuery = normalised(query);
    var pushedDown = MemoryFilters.toFilter(filter);
    // Widen until the k-th score is strictly above the last one fetched, or everything that could
    // match was fetched. Otherwise a run of tied scores straddling k is cut wherever the engine's
    // traversal stopped, while the exact scan, which breaks ties on identifier, keeps a different
    // member of the tie. Degenerate embedders produce exactly that: a stub that maps texts onto a
    // handful of one-hot directions puts many memories at an identical score (#200).
    // One beyond k (saturating, since callers pass huge k to mean "everything"), so a tie at the
    // k-th score is visible at all.
    var fetch = (int) Math.min((long) k + tombstones + 1, Integer.MAX_VALUE);
    while (true) {
      var request =
          SearchRequest.builder(unitQuery, fetch)
              .filter(pushedDown)
              .includeVector(true)
              .includeText(false)
              .includeMetadata(false)
              .build();
      var hits = collection.search(request).hits();
      var scored = new ArrayList<ScoredId>(hits.size());
      for (var hit : hits) {
        if (PLACEHOLDER_ID.equals(hit.id())) {
          continue; // the erasure purge's placeholder, live for an instant (#317)
        }
        scored.add(new ScoredId(hit.id(), cosine(unitQuery, hit)));
      }
      // The order and tie-break of BruteForceVectorIndex, so the two answer alike wherever the
      // engine's candidates contain the exact answer.
      scored.sort(
          Comparator.comparingDouble(ScoredId::score).reversed().thenComparing(ScoredId::id));
      var exhausted =
          hits.size() + tombstones < fetch || fetch >= Math.max(1, collection.physicalSize());
      var tieStraddlesK =
          scored.size() > k && scored.get(k - 1).score() == scored.getLast().score();
      if (exhausted || !tieStraddlesK) {
        return List.copyOf(scored.subList(0, Math.min(k, scored.size())));
      }
      fetch = (int) Math.min((long) fetch * 2, collection.physicalSize());
    }
  }

  /**
   * The cosine similarity between {@code unitQuery} and the hit's stored vector, computed the way
   * {@code BruteForceVectorIndex} computes it.
   *
   * <p>Not {@code hit.score()}. The engine reports a similarity normalised to {@code [0, 1]}, which
   * for its COSINE metric is {@code (1 + cos) / 2} (vectors-core {@code
   * SimilarityFunction.COSINE}): orthogonal vectors score 0.5 and opposed ones 0. Passing that
   * through ranked correctly -- the map is monotone, which is why the recall@10 comparison that
   * made this the server's default (E86) could not see it -- but every threshold above this SPI is
   * on the cosine scale. At the default similarity floor of 0, every orthogonal and opposed memory
   * became a semantic candidate on this route and was dropped by the exact scan, so the server's
   * default index recalled 4 memories where the exact scan recalled 2 (#200); and a near-duplicate
   * bound of 0.95 meant cosine 0.9.
   *
   * <p>Recomputed from the vector rather than inverted from the score, so the scale does not depend
   * on how the engine encodes a metric, and the arithmetic (double accumulation over unit floats)
   * is the exact scan's, so equal inputs give equal scores on both routes.
   */
  private static float cosine(float[] unitQuery, SearchResult.Hit hit) {
    var stored = hit.document().vector();
    if (stored == null || stored.length != unitQuery.length) {
      throw new IllegalStateException(
          "the vectors engine returned hit " + hit.id() + " without its vector; cannot score it");
    }
    double sum = 0.0;
    for (var i = 0; i < stored.length; i++) {
      sum += (double) unitQuery[i] * stored[i];
    }
    return (float) sum;
  }

  /**
   * Publishes staged writes onto the collection's own generation boundary.
   *
   * <p>The SPI documents writes as staged until this call, "mirroring the generation model of the
   * underlying store" — written before any implementation had one. The vectors collection is that
   * store, so the commit itself is a pass-through rather than an emulation.
   *
   * <p>The <em>number</em> is not passed through. {@link CommitResult} promises a generation
   * "increasing by one per commit", and the collection's own generation advances on its own
   * schedule — segment flushes, compactions — so returning it would satisfy the type and break the
   * contract. A reader using it to tell whether it is behind would be told wrong. Counted here
   * instead, which is exactly what the contract asks for and nothing more.
   */
  @Override
  public CommitResult commit() {
    collection.commit();
    // Over-fetching keeps results correct however many tombstones there are; this keeps their
    // number from growing without bound. At twice the live size the rebuild is amortised -- each
    // compaction at least halves the ratio, so the cost per rewrite stays constant.
    if (collection.physicalSize() > 2 * Math.max(1, collection.size())) {
      collection.compact();
    }
    return new CommitResult(generation.incrementAndGet());
  }

  /**
   * A unit-length copy, so a dot product between two of these is a cosine similarity.
   *
   * <p>Normalised here rather than left to the collection's {@code normalizeCosineVectors}: the SPI
   * contract requires {@code vectorOf} to hand back a unit vector — {@code
   * MaximalMarginalRelevance} diversifies by taking dot products between stored vectors and would
   * otherwise be weighting by magnitude — and what a caller reads back has to be what was scored.
   *
   * <p>A zero vector has no direction and is left alone, scoring zero against everything, which is
   * what brute force does and what the contract expects.
   */
  private static float[] normalised(float[] vector) {
    double sum = 0.0;
    for (var v : vector) {
      sum += (double) v * v;
    }
    if (sum == 0.0) {
      return vector.clone();
    }
    var magnitude = Math.sqrt(sum);
    var unit = new float[vector.length];
    for (var i = 0; i < vector.length; i++) {
      unit[i] = (float) (vector[i] / magnitude);
    }
    return unit;
  }

  /**
   * Removes deleted memories from the disk, not only from search (#317).
   *
   * <p>A deleted document is a tombstone in the current generation until the collection compacts,
   * and every document carries the record's text as well as its vector. Compacting writes a new
   * generation of the live documents only, durably (vectors fsyncs each file, renames the
   * generation directory into place and swaps {@code CURRENT}). But vectors keeps {@link
   * #RETAINED_GENERATIONS} generations for its crash walk-back, so the predecessor of the compacted
   * generation, which still holds the deleted rows, stays on disk.
   *
   * <p>The erasure compaction deletes no generation directory itself: vectors' own pruner does, and
   * it is the one that is safe against a concurrent commit and a reader holding a generation. So
   * after compacting it makes one more commit, which pushes every generation older than the
   * compacted one out of the retention window, and then waits, polling the generation directories
   * and never sleeping blind, until the pruner has deleted all of them. Only then does it return,
   * so the erasure purge certifies {@code PURGED} only over a collection whose every generation is
   * clean. If they are not gone within {@link #pruneWait(java.time.Duration) the wait} (30 seconds
   * unless set), it throws: the purge pass then records nothing purged, and retries.
   *
   * <p>Cost: one extra generation written per pass, and the wait for the pruner (one tick, about a
   * second). The crash walk-back of {@link #RETAINED_GENERATIONS} generations is kept. A collection
   * given to {@link #over} without vectors' pruner is not pruned by this method, so its {@code
   * compact} waits the full time and throws: purge it by other means. An object-store backend's
   * copies are not reached here either.
   */
  @Override
  public void compact() {
    collection.commit();
    collection.compact();
    var root = collection.config().storageRoot();
    if (root == null) {
      return;
    }
    try {
      var clean = GenerationDirectory.readCurrent(root);
      if (clean < 0) {
        return;
      }
      pushOutOfRetention();
      var deadline = System.nanoTime() + pruneWait.toNanos();
      while (oldestGeneration(root) < clean) {
        if (System.nanoTime() >= deadline) {
          throw new IllegalStateException(
              "vectors' pruner did not delete the generations older than "
                  + clean
                  + " under "
                  + root
                  + " within "
                  + pruneWait
                  + "; they may still hold deleted documents");
        }
        Thread.sleep(PRUNE_POLL.toMillis());
      }
    } catch (IOException e) {
      throw new UncheckedIOException("cannot list the generations of the collection at " + root, e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted waiting for vectors' pruner", e);
    }
  }

  /**
   * Commits one more generation, so the generation before the compacted one leaves the retention
   * window: a placeholder carrying no record data is written and committed, then deleted and
   * committed.
   *
   * <p>It never writes a record's document again. A re-upsert of a document read from the
   * collection would race an erasure or a forget landing mid-pass (they take no lock this method
   * could share): the stale copy would undo the deletion or the closing, durably, and the purge
   * would then certify it. vectors' {@code commit()} writes nothing when nothing is staged, so the
   * placeholder is the smallest write that produces a generation. It is never returned by {@link
   * #search}.
   */
  private void pushOutOfRetention() {
    var placeholder = new float[dimension];
    placeholder[0] = 1;
    collection.upsert(new Document(PLACEHOLDER_ID, placeholder, "", Map.of()));
    afterCompaction.run();
    collection.commit();
    collection.delete(PLACEHOLDER_ID);
    collection.commit();
  }

  /** Refuses a memory with the placeholder's id, which the purge would delete. */
  private static void refuseReserved(MemoryRecord record) {
    if (PLACEHOLDER_ID.equals(record.id())) {
      throw new IllegalArgumentException(
          "the id " + PLACEHOLDER_ID + " is reserved by the erasure purge (#317)");
    }
  }

  /** Written and deleted by the erasure purge's extra commit; never a memory, never returned. */
  private static final String PLACEHOLDER_ID = "memory.erasure-purge.placeholder";

  private static final java.time.Duration PRUNE_POLL = java.time.Duration.ofMillis(100);

  /** Test seam; a no-op unless {@link #compactionHooks} set it. */
  private volatile Runnable afterCompaction = () -> {};

  /**
   * Test seam (#317): {@code afterCompaction} runs in {@link #compact()} after the collection has
   * compacted, inside the step that writes the extra generation and before its commit, where an
   * erasure or a forget arriving mid-pass lands. Not for production use.
   */
  public void compactionHooks(Runnable afterCompaction) {
    this.afterCompaction = Objects.requireNonNull(afterCompaction, "afterCompaction");
  }

  private volatile java.time.Duration pruneWait = java.time.Duration.ofSeconds(30);

  /** How long {@link #compact()} waits for vectors' pruner before it gives up. */
  public void pruneWait(java.time.Duration wait) {
    this.pruneWait = Objects.requireNonNull(wait, "wait");
  }

  private static long oldestGeneration(Path root) throws IOException {
    var oldest = Long.MAX_VALUE;
    for (var number : GenerationDirectory.listGenerationDirectories(root)) {
      oldest = Math.min(oldest, number);
    }
    return oldest;
  }

  @Override
  public void clear() {
    // Ids from the collection, not the cache: after a reopen the cache is cold and clearing it
    // would leave the collection full while reporting success.
    for (var document : collection.documents()) {
      collection.delete(document.id());
    }
    vectors.clear();
    collection.commit();
  }

  @Override
  public void close() {
    collection.close();
    vectors.clear();
  }
}
