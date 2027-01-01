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
import com.integrallis.memory.api.model.MemoryScope;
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
import com.integrallis.vectors.db.storage.Checksums;
import com.integrallis.vectors.db.storage.FileFormat;
import com.integrallis.vectors.db.storage.GenerationDirectory;
import com.integrallis.vectors.db.storage.Manifest;
import com.integrallis.vectors.db.storage.RecipeStore;
import com.integrallis.vectors.storage.backend.StorageBackend;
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

  /**
   * Test seam (#460): runs between a read of the collection (an engine search, a listing) and the
   * filtering of what it returned, where a commit can land. A no-op outside tests.
   */
  private volatile Runnable afterCollectionRead = () -> {};

  /**
   * Which ids each segment holds, by agent ({@code ""} for none), and each id's place (re-review of
   * #487): how a selective filter finds its few candidates without an engine pass over every
   * tenant's records. Filled on write, and once from the collection on the first need after a
   * reopen.
   */
  private final ConcurrentHashMap<String, ConcurrentHashMap<String, java.util.Set<String>>>
      members = new ConcurrentHashMap<>();

  private final ConcurrentHashMap<String, String[]> memberOf = new ConcurrentHashMap<>();
  private volatile boolean membersLoaded;

  /** Guards the one-time fill of {@link #members} after a reopen. */
  private final Object membersLock = new Object();

  /** How many times {@link #loadMembers} read the collection; once per index, at most. */
  private final AtomicLong membershipLoads = new AtomicLong();

  /**
   * The documents a read found with a {@code _claims} value it could not parse in full (#502), by
   * document id: reported by {@link #diagnostics} so corruption is visible rather than silent.
   */
  private final java.util.Set<String> malformedClaims = ConcurrentHashMap.newKeySet();

  /**
   * Documents deleted since the last commit (review of #505). The collection still reports and
   * lists them until the commit, so neither the cold-cache fill nor a lookup may take one for live.
   */
  private final java.util.Set<String> stagedDeletes = ConcurrentHashMap.newKeySet();

  /**
   * Makes staging a delete and committing the collection atomic with respect to {@link
   * #stagedDeletes} (re-review of #505): a delete is staged in the collection and recorded in the
   * set together, and a commit publishes and clears the set together, so a delete staged while
   * another thread commits is neither cleared before it is published nor left recorded after.
   */
  private final Object commitLock = new Object();

  // Guarded by commitLock. The floor closes after the index and still needs its final checkpoint.
  // Publishes closedGeneration to the floor's upload waiter, which does not hold commitLock.
  private volatile boolean closed;
  private long closedGeneration = -1;
  private RuntimeException closeFailure;

  private final AtomicLong engineSearches = new AtomicLong();
  private final AtomicLong recordsScanned = new AtomicLong();

  private final AtomicLong generation = new AtomicLong();

  /** What opening found and did on disk; {@code null} for a collection with no storage root. */
  private final OpenReport opened;

  /** The generation the collection was at when opened, to tell whether this index published. */
  private final long generationAtOpen;

  /**
   * The write log (#339), or {@code null} for a collection with no storage root or an ungrouped
   * object-store index with no surviving WAL. Ungrouped shipped indexes commit each generation.
   */
  private final WriteLog log;

  /** Writes staged since the last {@link #commit()}, in order; guarded by {@link #commitLock}. */
  private final List<WriteLog.Op> unlogged = new ArrayList<>();

  /**
   * Documents written by a logged commit and not yet in a generation, by document id: what search,
   * lookups and {@link #size} read over the collection, which does not report them until the log is
   * folded. Each holds its unit vector.
   */
  private final ConcurrentHashMap<String, Document> logged = new ConcurrentHashMap<>();

  /** Document ids deleted by a logged commit and not yet in a generation. */
  private final java.util.Set<String> loggedDeletes = ConcurrentHashMap.newKeySet();

  /** Bytes of the generation the collection serves, measured when one is written or opened. */
  private volatile long generationBytes;

  /**
   * Set when a staged write or delete replaced a document that carries the record's text, as a
   * build before #379 wrote it (#330): the next {@link #commit} then compacts, so the text leaves
   * every generation on disk rather than staying in the retained ones until an erasure.
   */
  private volatile boolean legacyTextReplaced;

  /**
   * File under the storage root that records {@link #legacyTextReplaced} durably, so a compaction
   * that failed or never ran before a restart runs at the first commit after it (review of #516).
   * Deleted by the compaction that completes.
   */
  static final String LEGACY_TEXT_MARKER = "memory-legacy-text.pending";

  /**
   * Writes and deletes that replaced a document carrying text: a compaction clears {@link
   * #LEGACY_TEXT_MARKER} only when this did not move while it ran.
   */
  private final java.util.concurrent.atomic.AtomicLong legacyTextWrites =
      new java.util.concurrent.atomic.AtomicLong();

  /** Compactions whose rewrite of the collection completed, failed waits after it included. */
  private final java.util.concurrent.atomic.AtomicLong compactionsDone =
      new java.util.concurrent.atomic.AtomicLong();

  /** The log length below which it is never folded; see {@link #FOLD_MINIMUM_BYTES}. */
  private volatile long foldMinimumBytes = FOLD_MINIMUM_BYTES;

  /**
   * The write log is folded into a generation once it holds at least this fraction's reciprocal of
   * the generation's bytes (#339): a quarter. A fold writes the whole collection, about {@code
   * FOLD_DIVISOR} times the log's bytes, once per log of that size, so folding costs at most {@code
   * FOLD_DIVISOR} frames' bytes per logged write on top of the write's own frame, however large the
   * collection. A smaller divisor folds less often and keeps more writes in the log, which search
   * scans exactly and an open replays.
   */
  static final int FOLD_DIVISOR = 4;

  /**
   * The log is not folded below this many bytes, so a small collection does not write a generation
   * every few writes (#339). One MiB is about 500 writes of 384-dimensional records, which an open
   * parses and replays; that cost is not measured here.
   */
  static final long FOLD_MINIMUM_BYTES = 1L << 20;

  /**
   * Generation directories this index keeps on disk, the current one included (#329): vectors'
   * pruner, {@link #pruneClosed} and the erasure compaction all keep this many.
   */
  private final int retainedGenerations;

  private final Shipping shipping;

  private VectorCollectionIndex(VectorCollection collection, int dimension, OpenReport opened) {
    this(collection, dimension, opened, false, RETAINED_GENERATIONS);
  }

  private VectorCollectionIndex(
      VectorCollection collection,
      int dimension,
      OpenReport opened,
      boolean writeLog,
      int retainedGenerations) {
    this(collection, dimension, opened, writeLog, retainedGenerations, null);
  }

  private VectorCollectionIndex(
      VectorCollection collection,
      int dimension,
      OpenReport opened,
      boolean writeLog,
      int retainedGenerations,
      Shipping shipping) {
    this.shipping = shipping;
    this.retainedGenerations = retainedGenerations;
    this.collection = Objects.requireNonNull(collection, "collection");
    this.dimension = dimension;
    this.opened = opened;
    this.generationAtOpen = collection.generationNumber();
    // A pass that failed or crashed between the placeholder's two commits left it in (#317).
    if (collection.contains(PLACEHOLDER_ID)) {
      collection.delete(PLACEHOLDER_ID);
      collection.commit();
    }
    var root = collection.config().storageRoot();
    if (opened != null && root != null && Files.exists(root.resolve(LEGACY_TEXT_MARKER))) {
      legacyTextReplaced = true;
    }
    // A restart may turn grouping off while a durable WAL from the previous process remains.
    // Recover that tail before returning to per-write generation commits.
    if (root != null
        && (writeLog || (shipping != null && Files.exists(root.resolve(WriteLog.FILE))))) {
      WriteLog.Opened opening;
      try {
        opening = WriteLog.open(root, dimension);
      } catch (WriteLog.Damaged damaged) {
        collection.close();
        throw refusal(
            root,
            "its write log " + root.resolve(WriteLog.FILE) + " is damaged: " + damaged.getMessage(),
            damaged);
      }
      this.log = opening.log();
      replay(opening.ops());
      this.generationBytes = currentGenerationBytes();
      if (shipping != null && !shipping.grouped && !opening.ops().isEmpty()) {
        commitCollection();
      }
    } else {
      this.log = null;
    }
    if (shipping != null) {
      try {
        shipping.resumeCheckpoint(collection);
      } catch (RuntimeException e) {
        try (collection;
            log) {
          throw e;
        }
      }
    }
  }

  /**
   * Applies the write log's operations, in order, as the commits that logged them did: staged in
   * the collection and read over it, never written, so an opener that only reads changes nothing.
   */
  private void replay(List<WriteLog.Op> ops) {
    for (var op : ops) {
      switch (op) {
        case WriteLog.Upsert(var document) -> {
          var id = document.id();
          collection.upsert(document);
          stagedDeletes.remove(id);
          loggedDeletes.remove(id);
          logged.put(id, document);
          vectors.put(id, document.vector().clone());
          var metadata = document.metadata();
          if (metadata.get(MemoryFilters.SEGMENT)
                  instanceof com.integrallis.vectors.core.MetadataValue.Str segment
              && metadata.get(MemoryFilters.AGENT)
                  instanceof com.integrallis.vectors.core.MetadataValue.Str agent) {
            addMember(id, segment.value(), agent.value());
          }
        }
        case WriteLog.Delete(var id) -> {
          collection.delete(id);
          logged.remove(id);
          loggedDeletes.add(id);
          stagedDeletes.add(id);
          vectors.remove(id);
          removeMember(id);
        }
      }
    }
  }

  /** The bytes of the generation the collection serves, or 0 when it has none on disk. */
  private long currentGenerationBytes() {
    var root = collection.config().storageRoot();
    var current = collection.generationNumber();
    if (root == null || current < 0) {
      return 0L;
    }
    try (var files = Files.list(generationDirectory(root, current))) {
      var total = 0L;
      for (var file : files.toList()) {
        total += Files.size(file);
      }
      return total;
    } catch (IOException | UncheckedIOException e) {
      return 0L; // pruned or not yet written; the fold threshold then rests on its minimum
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
        VectorCollection.builder().dimension(dimension).metric(METRIC).build(), dimension, null);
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
        recipe.dimension(),
        null);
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
   * <p>Keeps the retention the store records ({@link #RETENTION_FILE}, written by an opener that
   * names one), or {@link #DEFAULT_RETAIN_GENERATIONS} when it records none, and writes nothing.
   *
   * @throws EmbeddingSpaceMismatchException if the collection records a recipe
   */
  public static VectorCollectionIndex persistentIn(Path storageRoot, int dimension) {
    Objects.requireNonNull(storageRoot, "storageRoot");
    return openAt(storageRoot, dimension, null, recordedRetention(storageRoot));
  }

  /**
   * {@link #persistentIn(Path, int)}, keeping {@code retainGenerations} generation directories on
   * disk instead of {@link #RETAINED_GENERATIONS} (#329).
   *
   * @throws IllegalArgumentException if {@code retainGenerations} is below 1
   */
  public static VectorCollectionIndex persistentIn(
      Path storageRoot, int dimension, int retainGenerations) {
    requireRetention(retainGenerations);
    // The record is read before anything opens (review of #525): a corrupt one refuses here,
    // leaving no collection, pruner thread or mapping behind.
    recordedRetention(storageRoot);
    return recorded(openAt(storageRoot, dimension, null, retainGenerations), retainGenerations);
  }

  private static int requireRetention(int retainGenerations) {
    if (retainGenerations < 1 || retainGenerations > MAX_RETAIN_GENERATIONS) {
      throw new IllegalArgumentException(
          "retainGenerations must be at least 1 (the current generation) and at most "
              + MAX_RETAIN_GENERATIONS
              + ": "
              + retainGenerations);
    }
    return retainGenerations;
  }

  /**
   * The most generations a collection may keep (review of #525): every erasure compaction writes
   * one generation, a whole copy of the collection, per retained generation, so the setting is
   * bounded. Sixteen is a bound on cost, not a measured optimum.
   */
  public static final int MAX_RETAIN_GENERATIONS = 16;

  /**
   * File under the storage root recording the retention the last opener that named one asked for
   * (review of #525): an opener that names none (the CLI) keeps it, so it never prunes a store the
   * server keeps at four down to the default.
   */
  static final String RETENTION_FILE = "memory-retention";

  /**
   * Records {@code retain} for {@code index}'s store, closing the index if that fails, so a failed
   * open leaves nothing running.
   */
  private static VectorCollectionIndex recorded(VectorCollectionIndex index, int retain) {
    try {
      recordRetention(index.collection.config().storageRoot(), retain);
      return index;
    } catch (RuntimeException failed) {
      try {
        index.close();
      } catch (RuntimeException closing) {
        failed.addSuppressed(closing);
      }
      throw failed;
    }
  }

  /** The retention {@link #RETENTION_FILE} records, or the default when there is none. */
  static int recordedRetention(Path storageRoot) {
    var file = storageRoot.resolve(RETENTION_FILE);
    if (!Files.isRegularFile(file)) {
      return RETAINED_GENERATIONS;
    }
    String text;
    try {
      text = Files.readString(file).strip();
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read " + file, e);
    }
    try {
      var retain = Integer.parseInt(text);
      if (retain >= 1 && retain <= MAX_RETAIN_GENERATIONS) {
        return retain;
      }
    } catch (NumberFormatException notANumber) {
      // reported below, with what to do
    }
    throw new IllegalStateException(
        file
            + " records the collection's retention, and holds \""
            + text
            + "\", which is not a whole number from 1 to "
            + MAX_RETAIN_GENERATIONS
            + ". Nothing was opened or changed. Write the retention into it (1 to "
            + MAX_RETAIN_GENERATIONS
            + "), or delete it: the next opener that names a retention records its own, and one"
            + " that names none keeps "
            + RETAINED_GENERATIONS
            + ".");
  }

  /**
   * Records {@code retain} as the store's retention, durably, when it differs from what is
   * recorded; the default with nothing recorded writes nothing, so an opener on the default changes
   * no file.
   */
  private static void recordRetention(Path storageRoot, int retain) {
    var file = storageRoot.resolve(RETENTION_FILE);
    if (recordedRetention(storageRoot) == retain
        && (retain == RETAINED_GENERATIONS || Files.isRegularFile(file))) {
      return;
    }
    try {
      var staged = storageRoot.resolve(RETENTION_FILE + ".tmp");
      Files.writeString(staged, String.valueOf(retain));
      try (var channel =
          java.nio.channels.FileChannel.open(staged, java.nio.file.StandardOpenOption.WRITE)) {
        channel.force(true);
      }
      Files.move(
          staged,
          file,
          java.nio.file.StandardCopyOption.REPLACE_EXISTING,
          java.nio.file.StandardCopyOption.ATOMIC_MOVE);
      forceDirectory(storageRoot);
    } catch (IOException e) {
      throw new UncheckedIOException("cannot record the retention in " + file, e);
    }
  }

  private static VectorCollectionIndex openAt(
      Path storageRoot, int dimension, Shipping shipping, int retain) {
    Objects.requireNonNull(storageRoot, "storageRoot");
    var opening = openPersistent(storageRoot, dimension, null, shipping, retain);
    var collection = opening.collection();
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
    return new VectorCollectionIndex(
        collection,
        dimension,
        opening.report(),
        shipping == null || shipping.grouped,
        retain,
        shipping);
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
   * <p>Keeps the retention the store records ({@link #RETENTION_FILE}, written by an opener that
   * names one), or {@link #DEFAULT_RETAIN_GENERATIONS} when it records none, and writes nothing.
   *
   * @throws EmbeddingSpaceMismatchException if the collection records another recipe, or holds
   *     vectors and records none
   */
  public static VectorCollectionIndex persistentIn(Path storageRoot, EmbeddingRecipe recipe) {
    Objects.requireNonNull(storageRoot, "storageRoot");
    return openAt(storageRoot, recipe, null, recordedRetention(storageRoot));
  }

  /**
   * {@link #persistentIn(Path, EmbeddingRecipe)}, keeping {@code retainGenerations} generation
   * directories on disk instead of {@link #RETAINED_GENERATIONS} (#329).
   *
   * @throws IllegalArgumentException if {@code retainGenerations} is below 1
   */
  public static VectorCollectionIndex persistentIn(
      Path storageRoot, EmbeddingRecipe recipe, int retainGenerations) {
    requireRetention(retainGenerations);
    recordedRetention(storageRoot);
    return recorded(openAt(storageRoot, recipe, null, retainGenerations), retainGenerations);
  }

  private static VectorCollectionIndex openAt(
      Path storageRoot, EmbeddingRecipe recipe, Shipping shipping, int retain) {
    Objects.requireNonNull(storageRoot, "storageRoot");
    Objects.requireNonNull(recipe, "recipe");
    var dimension = recipe.dimension();
    // Opened WITHOUT the recipe first, so the comparison and the refusal are ours rather than a
    // message to be pattern-matched: vectors keeps a stored recipe when none is requested, which is
    // exactly the read this needs.
    var opening = openPersistent(storageRoot, dimension, null, shipping, retain);
    var probe = opening.collection();
    var stored = probe.config().recipe();
    if (stored.isPresent()) {
      if (stored.get().recipeHash().equals(recipe.recipeHash())) {
        return new VectorCollectionIndex(
            probe,
            dimension,
            opening.report(),
            shipping == null || shipping.grouped,
            retain,
            shipping);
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
    // Vectors committed to the write log count too (#339): they are as unattested as a
    // generation's.
    var holdsVectors = probe.size() > 0 || WriteLog.holdsFrames(storageRoot);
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
    return adopt(storageRoot, recipe, opening.report(), shipping, retain);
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
   * <p>The new collection keeps {@code retainGenerations} generation directories on disk, the
   * current one included ({@link #DEFAULT_RETAIN_GENERATIONS} is vectors' own walk-back, #329).
   *
   * @throws IllegalArgumentException if {@code retainGenerations} is below 1, or if {@code
   *     storageRoot} exists, is not empty and does not look like a vectors collection — a guard
   *     against deleting the wrong directory
   */
  public static VectorCollectionIndex rebuildIn(
      Path storageRoot, EmbeddingRecipe recipe, int retainGenerations) {
    requireRetention(retainGenerations);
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
    return recorded(
        adopt(storageRoot, recipe, OpenReport.NOTHING, null, retainGenerations), retainGenerations);
  }

  /**
   * Persistent over an object store via the vectors library's object-store seam (#61), for an
   * embedder that declares no identity.
   *
   * <p>The third rung of the mandate's progression (embedded, memory-mapped, object store). The
   * collection is the memory-mapped one of {@link #persistentIn(Path, int)}, kept in {@code
   * localCache}, and every generation it commits is shipped to {@code backend} under {@code
   * keyPrefix} by vectors' own {@code GenerationShippingSubscriber}: each file of {@code gen-N/}
   * first, then {@code CURRENT}, so the bucket only ever names a generation whose payload is all
   * there. Shipping is asynchronous; closing the collection waits for it.
   *
   * <p><b>Restore.</b> When {@code localCache} holds no collection, the generation the bucket's
   * {@code CURRENT} names is pulled into it first ({@code GenerationSync.pull}), together with the
   * bucket's copy of {@code recipe.json}; then it is opened, checked and refused exactly as the
   * file-backed form opens a directory. When {@code localCache} already holds a collection it is
   * the working copy and is not overwritten: the bucket may lag it by the generations still being
   * shipped, never lead it.
   *
   * @param backend the storage backend (S3, MinIO, or a local-file backend for testing)
   * @param keyPrefix a prefix that scopes this collection within the backend; must not conflict
   *     with other collections
   * @param localCache a local directory used as the working copy (must be absolute)
   * @param dimension the embedding dimension
   * @param generation the vectors generation an empty cache is hydrated at: {@link #CURRENT} for
   *     the one the bucket's {@code CURRENT} names, a generation number for that one (an {@link
   *     ObjectStoreFloor} passes the one its descriptor records, so the logs and the vectors come
   *     back at the same commit), or a negative number to hydrate nothing
   * @throws EmbeddingSpaceMismatchException if the collection records a recipe
   */
  public static VectorCollectionIndex persistentIn(
      StorageBackend backend, String keyPrefix, Path localCache, int dimension, long generation) {
    return persistentIn(backend, keyPrefix, localCache, dimension, generation, false);
  }

  static VectorCollectionIndex persistentIn(
      StorageBackend backend,
      String keyPrefix,
      Path localCache,
      int dimension,
      long generation,
      boolean incremental) {
    return persistentIn(backend, keyPrefix, localCache, dimension, generation, incremental, false);
  }

  static VectorCollectionIndex persistentIn(
      StorageBackend backend,
      String keyPrefix,
      Path localCache,
      int dimension,
      long generation,
      boolean incremental,
      boolean grouped) {
    var shipping = Shipping.of(backend, keyPrefix, incremental, grouped);
    Objects.requireNonNull(localCache, "localCache");
    shipping.hydrate(localCache, generation);
    return openAt(localCache, dimension, shipping, RETAINED_GENERATIONS);
  }

  /** Hydrate at the generation the bucket's {@code CURRENT} names. */
  public static final long CURRENT = Long.MIN_VALUE;

  /**
   * Persistent over an object store, bound to an embedding recipe (#61): {@link
   * #persistentIn(StorageBackend, String, Path, int, long)} with the recipe checks of {@link
   * #persistentIn(Path, EmbeddingRecipe)}.
   *
   * <p>The recipe sidecar is written to the bucket ({@code <keyPrefix>recipe.json}) before any
   * generation that anchors it is shipped, the order vectors keeps locally ({@code RecipeStore}),
   * so a collection restored from the bucket alone carries its recipe and a restore after a commit
   * killed part-way still opens ({@code RecipeAnchorTrapTest}, {@code ObjectStoreFloorTest}).
   *
   * @param generation as for {@link #persistentIn(StorageBackend, String, Path, int, long)}
   * @throws EmbeddingSpaceMismatchException if the collection records another recipe, or holds
   *     vectors and records none
   */
  public static VectorCollectionIndex persistentIn(
      StorageBackend backend,
      String keyPrefix,
      Path localCache,
      EmbeddingRecipe recipe,
      long generation) {
    return persistentIn(backend, keyPrefix, localCache, recipe, generation, false);
  }

  static VectorCollectionIndex persistentIn(
      StorageBackend backend,
      String keyPrefix,
      Path localCache,
      EmbeddingRecipe recipe,
      long generation,
      boolean incremental) {
    return persistentIn(backend, keyPrefix, localCache, recipe, generation, incremental, false);
  }

  static VectorCollectionIndex persistentIn(
      StorageBackend backend,
      String keyPrefix,
      Path localCache,
      EmbeddingRecipe recipe,
      long generation,
      boolean incremental,
      boolean grouped) {
    var shipping = Shipping.of(backend, keyPrefix, incremental, grouped);
    Objects.requireNonNull(localCache, "localCache");
    Objects.requireNonNull(recipe, "recipe");
    shipping.hydrate(localCache, generation);
    var index = openAt(localCache, recipe, shipping, RETAINED_GENERATIONS);
    try {
      shipping.putRecipe(localCache);
    } catch (IOException e) {
      index.close();
      throw new UncheckedIOException("cannot ship the embedding recipe under " + keyPrefix, e);
    }
    return index;
  }

  /**
   * Where a collection's generations are shipped, and how a fresh local copy is hydrated from it.
   */
  private static final class Shipping {
    private final StorageBackend backend;
    private final String prefix;
    private final boolean incremental;
    private final boolean grouped;
    private com.integrallis.vectors.db.GenerationShippingSubscriber active;
    private FloorVectorShipping floorShipping;
    private long restoredGeneration = -1;

    private Shipping(StorageBackend backend, String prefix, boolean incremental, boolean grouped) {
      this.backend = backend;
      this.prefix = prefix;
      this.incremental = incremental;
      this.grouped = grouped;
    }

    static Shipping of(
        StorageBackend backend, String keyPrefix, boolean incremental, boolean grouped) {
      Objects.requireNonNull(backend, "backend");
      Objects.requireNonNull(keyPrefix, "keyPrefix");
      verifyShippingMode(backend, keyPrefix, incremental);
      return new Shipping(backend, normalisePrefix(keyPrefix), incremental, grouped);
    }

    com.integrallis.vectors.db.GenerationSubscriber subscriber() {
      active =
          incremental
              ? com.integrallis.vectors.db.GenerationShippingSubscriber
                  .incrementalWithExternalRetention(backend, prefix)
              : new com.integrallis.vectors.db.GenerationShippingSubscriber(backend, prefix);
      floorShipping = new FloorVectorShipping(active);
      return floorShipping;
    }

    /** Include unpublished objects: a timed-out CURRENT can leave a reserved generation behind. */
    long highestObservedGeneration() throws IOException {
      long highest = com.integrallis.vectors.db.GenerationSync.currentGeneration(backend, prefix);
      String base = prefix + (incremental ? "replication-v1/generations/" : "");
      for (String key : backend.list(base + FileFormat.GENERATION_DIR_PREFIX)) {
        String name = key.substring(base.length());
        int slash = name.indexOf('/');
        if (slash >= 0) name = name.substring(0, slash);
        try {
          highest = Math.max(highest, FileFormat.parseGenerationDirName(name));
        } catch (IllegalArgumentException unrelatedKey) {
          // Other objects under this prefix do not reserve generation numbers.
        }
      }
      return highest;
    }

    /**
     * A process can die after folding its WAL but before shipping the new local generation. Opening
     * validates that generation first. Before this index escapes to writers, finish its upload; the
     * collection's current-generation ownership keeps its files alive throughout.
     */
    void resumeCheckpoint(VectorCollection collection) {
      long target = collection.generationNumber();
      if (target <= 0) return;
      try {
        if (target <= restoredGeneration) return;
        var root = collection.config().storageRoot();
        floorShipping.onGenerationCommitted(
            new com.integrallis.vectors.db.GenerationCommitEvent(
                target, generationDirectory(root, target), root));
        long deadline = System.nanoTime() + java.time.Duration.ofSeconds(30).toNanos();
        while (active.lastSuccessfullyShippedGeneration() < target) {
          if (floorShipping.finished(target)
              && active.lastSuccessfullyShippedGeneration() < target) {
            throw new IllegalStateException(
                "cannot resume the local vector checkpoint upload", active.lastShipFailure());
          }
          if (System.nanoTime() >= deadline) {
            throw new IllegalStateException(
                "timed out resuming the local vector checkpoint upload");
          }
          Thread.sleep(50);
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException(
            "interrupted resuming the local vector checkpoint upload", e);
      }
    }

    /**
     * Pulls the bucket's current generation and its recipe sidecar into {@code localCache} when it
     * holds no collection; a local collection is the working copy and is left alone.
     */
    void hydrate(Path localCache, long generation) {
      restoredGeneration = generation;
      if (holdsCollection(localCache)) {
        return;
      }
      try {
        Files.createDirectories(localCache);
        var recipe = backend.get(prefix + FileFormat.RECIPE_FILE);
        if (recipe != null) {
          // Unanchored until a pulled manifest names it; vectors ignores it otherwise.
          Files.write(localCache.resolve(FileFormat.RECIPE_FILE), recipe);
        }
        if (generation == CURRENT) {
          com.integrallis.vectors.db.GenerationSync.pull(backend, prefix, localCache);
        } else if (generation >= 0) {
          pullGeneration(localCache, generation);
        }
      } catch (IOException e) {
        throw new UncheckedIOException(
            "cannot restore the vectors collection from the object store under '" + prefix + "'",
            e);
      }
    }

    /**
     * Downloads {@code gen-N/} as vectors' {@code GenerationSync.pull} downloads the generation
     * {@code CURRENT} names, then publishes the local {@code CURRENT} last, with vectors' own
     * atomic write. Refuses when the bucket no longer holds that generation.
     */
    private void pullGeneration(Path localCache, long generation) throws IOException {
      com.integrallis.vectors.db.GenerationSync.pull(backend, prefix, localCache, generation);
    }

    /** Ships the local recipe sidecar, if any, unless the bucket already holds the same bytes. */
    void putRecipe(Path localCache) throws IOException {
      var local = localCache.resolve(FileFormat.RECIPE_FILE);
      if (!Files.isRegularFile(local)) {
        return;
      }
      var bytes = Files.readAllBytes(local);
      var shipped = backend.get(prefix + FileFormat.RECIPE_FILE);
      if (shipped == null || !java.util.Arrays.equals(shipped, bytes)) {
        backend.put(prefix + FileFormat.RECIPE_FILE, bytes);
      }
    }
  }

  static void verifyShippingMode(StorageBackend backend, String keyPrefix, boolean incremental) {
    String prefix = normalisePrefix(keyPrefix);
    try {
      byte[] current = backend.get(prefix + FileFormat.CURRENT_FILE);
      if (current != null) {
        com.integrallis.vectors.db.GenerationSync.currentGeneration(backend, prefix);
        if (incremental != (current.length != Long.BYTES)) {
          throw new IllegalStateException(
              "vector shipping mode differs from the existing object-store format under '"
                  + prefix
                  + "'; use the original mode or a new empty prefix");
        }
      }
    } catch (IOException e) {
      throw new UncheckedIOException("cannot validate remote vector shipping format", e);
    }
  }

  void pruneRemoteBefore(long oldest) throws IOException {
    if (shipping == null || !shipping.incremental || shipping.active == null) {
      throw new IllegalStateException("no incremental vector shipper for this index");
    }
    shipping.active.pruneBefore(oldest);
  }

  /** {@code ""} or a prefix ending in {@code /}, as vectors' shipper normalises it. */
  static String normalisePrefix(String prefix) {
    if (prefix == null || prefix.isEmpty() || prefix.equals("/")) {
      return "";
    }
    var p = prefix.startsWith("/") ? prefix.substring(1) : prefix;
    return p.endsWith("/") ? p : p + "/";
  }

  /**
   * The number of the generation the collection serves. This local number alone does not confirm an
   * upload, and a bucket's {@code CURRENT} can belong to an interrupted previous writer.
   */
  public long storedGeneration() {
    return collection.generationNumber();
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
  private static VectorCollectionIndex adopt(
      Path storageRoot, EmbeddingRecipe recipe, OpenReport earlier, Shipping shipping, int retain) {
    try {
      Files.createDirectories(storageRoot);
      RecipeStore.write(storageRoot, recipe);
      if (shipping != null) {
        // The bucket's copy of the sidecar, before any generation that anchors it is shipped: the
        // same order, for the same reason, as the local one (#61).
        shipping.putRecipe(storageRoot);
      }
    } catch (IOException e) {
      throw new UncheckedIOException("cannot write the embedding recipe under " + storageRoot, e);
    }
    var opening = openPersistent(storageRoot, recipe.dimension(), recipe, shipping, retain);
    return new VectorCollectionIndex(
        opening.collection(),
        recipe.dimension(),
        earlier.then(opening.report()),
        shipping == null || shipping.grouped,
        retain,
        shipping);
  }

  /**
   * Generation directories kept on disk: the current one and one predecessor, which is vectors'
   * crash-recovery walk-back window (#329). A current generation that fails its checksums on open
   * is skipped for the one before it. Only when every generation fails content validation does
   * opening discard the collection, keeping only a non-content report, and start it empty, and the
   * caller rebuilds it from its system of record ({@link #diagnostics}; memory's server and CLI
   * re-embed every record the index lacks when they open). Anything short of that is refused with
   * nothing deleted ({@link #refusal}).
   */
  static final int RETAINED_GENERATIONS = 2;

  /**
   * The generation directories kept on disk unless an opener or the store says otherwise: the
   * current one and one predecessor, vectors' crash walk-back (#329). Raising it keeps more
   * fallbacks and costs an erasure compaction one extra generation per retained generation (never
   * fewer than two); 1 keeps no fallback; at most {@link #MAX_RETAIN_GENERATIONS}.
   */
  public static final int DEFAULT_RETAIN_GENERATIONS = RETAINED_GENERATIONS;

  /**
   * How often vectors' pruner deletes generation directories older than the retention window.
   *
   * <p>Every commit with staged work writes a whole new generation, and before #339 nothing ever
   * deleted one: after 200 operations at 10^3 records a store held 202 or 203 generation
   * directories, 0.58 to 0.79 GB (E129). The pruner is vectors' own ({@code
   * VectorCollectionBuilder.backgroundCompaction}): it never deletes a generation a reader still
   * holds. Its first tick comes one interval after open and {@code close()} cancels it, so a writer
   * also prunes once as it closes ({@link #pruneClosed}). Between ticks a burst of commits can
   * briefly hold more than {@link #RETAINED_GENERATIONS}.
   */
  static final java.time.Duration PRUNE_INTERVAL = java.time.Duration.ofSeconds(1);

  private static final System.Logger LOG = System.getLogger(VectorCollectionIndex.class.getName());

  /**
   * What opening a persistent collection found and did.
   *
   * @param damageRecoveries how many opens found generations that fail vectors' own validation and
   *     discarded the collection (0 or 1 per open)
   * @param discarded generation directories deleted because of that damage
   * @param damageReport the non-content report written for it, or {@code null}
   * @param unpublishedAdopted readable generations found above {@code CURRENT} (a crash between
   *     vectors' rename and its pointer write) and handed back to vectors' recovery
   */
  record OpenReport(
      int damageRecoveries, int discarded, Path damageReport, int unpublishedAdopted) {

    static final OpenReport NOTHING = new OpenReport(0, 0, null, 0);

    /** This report followed by a later open of the same collection. */
    OpenReport then(OpenReport later) {
      return new OpenReport(
          damageRecoveries + later.damageRecoveries,
          discarded + later.discarded,
          damageReport != null ? damageReport : later.damageReport,
          unpublishedAdopted + later.unpublishedAdopted);
    }

    Map<String, String> asMap() {
      var map = new LinkedHashMap<String, String>();
      map.put("damageRecoveries", String.valueOf(damageRecoveries));
      map.put("generationsDiscarded", String.valueOf(discarded));
      map.put("damageReport", damageReport == null ? "none" : damageReport.toString());
      map.put("unpublishedGenerationsAdopted", String.valueOf(unpublishedAdopted));
      return Collections.unmodifiableMap(map);
    }
  }

  /** A collection opened from disk, with what opening it found and did. */
  private record Opening(VectorCollection collection, OpenReport report) {}

  private static VectorCollection build(
      Path storageRoot, int dimension, EmbeddingRecipe recipe, Shipping shipping, int retain) {
    var builder =
        VectorCollection.builder()
            .dimension(dimension)
            .metric(METRIC)
            .storagePath(storageRoot)
            .backgroundCompaction(PRUNE_INTERVAL)
            .retainGenerations(retain);
    if (recipe != null) {
      builder.embeddingRecipe(recipe);
    }
    if (shipping != null) {
      // vectors' own shipper, closed with the collection; one per collection built.
      builder.replicateTo(shipping.subscriber());
    }
    var built = builder.build();
    try {
      if (shipping != null) {
        built.advanceGenerationPast(shipping.highestObservedGeneration());
      }
      return built;
    } catch (IOException e) {
      built.close();
      throw new UncheckedIOException("cannot reserve remote vector generation numbers", e);
    } catch (RuntimeException e) {
      built.close();
      throw e;
    }
  }

  /**
   * Opens the collection under {@code storageRoot}. It deletes automatically only on proven content
   * corruption, and refuses, loudly and with nothing deleted, everything else.
   *
   * <p>vectors' recovery serves the generation {@code CURRENT} names when that one passes its
   * checksums, otherwise the newest generation that does, and bootstraps an empty {@code gen-0}
   * when none does (vectors-db 0.1.32 {@code GenerationDirectory.recover}, {@code
   * GenerationDirectory.java:563-651}). Each generation is judged on its content by {@link
   * #readable}: a missing or short file, a bad magic or version, a CRC mismatch.
   *
   * <ul>
   *   <li><b>Every generation fails content validation: proven corruption, discarded.</b> vectors
   *       would bootstrap an empty {@code gen-0}: over a damaged {@code gen-0} that throws on every
   *       open, and with {@code gen-0} pruned it opens silently empty. Instead the collection is
   *       discarded ({@link #discard}, no content kept), opened fresh, and memory's server and CLI
   *       re-embed every record from the document store. This is the only automatic deletion.
   *   <li><b>Readable generations above the one served: a crash between steps, adopted.</b> vectors
   *       renames {@code gen-N} into place and only then rewrites {@code CURRENT} ({@code
   *       GenerationDirectory.writeGeneration}, {@code GenerationDirectory.java:384-388}), so a
   *       crash leaves a valid {@code gen-N} above a valid {@code CURRENT}. {@code CURRENT} is
   *       pointed at the newest one with vectors' own atomic {@code
   *       GenerationDirectory.writeCurrentAtomic} and the collection reopened, which deletes
   *       nothing. If vectors cannot load it, {@code CURRENT} is put back and the open refuses.
   *   <li><b>Everything else refuses ({@link #refusal}), deleting nothing:</b> vectors failing to
   *       open the collection for any reason (a checksum-valid generation that will not load, an
   *       unreadable or missing {@code recipe.json}, a transient I/O or mapping error); an
   *       unreadable file ({@link #readable} throws); generations that fail validation above an
   *       intact one (vectors' next commit would collide with them); and a manifest of another
   *       format version ({@link #foreignFormat}). The refusal names the cause and the explicit
   *       opt-in that discards the collection and rebuilds it from the document store. Nothing is
   *       deleted, but {@code CURRENT} can still change: vectors' own recovery may already have
   *       pointed it back at an older valid generation while trying ({@code
   *       GenerationDirectory.java:613-622}); once the cause is fixed, the next open adopts the
   *       newer generation again.
   * </ul>
   */
  private static Opening openPersistent(
      Path storageRoot, int dimension, EmbeddingRecipe recipe, Shipping shipping, int retain) {
    finishInterruptedDiscard(storageRoot);
    var onDisk = generationsOnDisk(storageRoot).stream().sorted().toList();
    if (!onDisk.isEmpty()
        && !foreignFormat(storageRoot, onDisk)
        && onDisk.stream()
            .allMatch(n -> readable(generationDirectory(storageRoot, n), n) != null)) {
      var report = discard(storageRoot, -1, onDisk);
      warnDiscarded(storageRoot, onDisk, report);
      return new Opening(build(storageRoot, dimension, recipe, shipping, retain), report);
    }
    VectorCollection collection;
    try {
      collection = build(storageRoot, dimension, recipe, shipping, retain);
    } catch (RuntimeException failure) {
      throw refusal(storageRoot, "vectors could not open it (" + describe(failure) + ")", failure);
    }
    var current = collection.generationNumber();
    var above = generationsOnDisk(storageRoot).stream().filter(n -> n > current).sorted().toList();
    if (above.isEmpty()) {
      return new Opening(collection, OpenReport.NOTHING);
    }
    collection.close();
    var unreadable =
        above.stream()
            .filter(n -> readable(generationDirectory(storageRoot, n), n) != null)
            .toList();
    if (!unreadable.isEmpty()) {
      throw refusal(
          storageRoot,
          "generation(s) "
              + unreadable
              + " fail content validation above generation "
              + current
              + ", which is intact; vectors' next commit would collide with them",
          null);
    }
    var newest = above.getLast();
    writeCurrent(storageRoot, newest);
    try {
      var adopted = build(storageRoot, dimension, recipe, shipping, retain);
      if (adopted.generationNumber() != newest) {
        long actual = adopted.generationNumber();
        adopted.close();
        throw new IllegalStateException(
            "vectors recovered generation "
                + actual
                + " instead of requested generation "
                + newest);
      }
      LOG.log(
          System.Logger.Level.INFO,
          "vectors collection at "
              + storageRoot
              + ": generation(s) "
              + above
              + " were written but never published (CURRENT named "
              + current
              + "); CURRENT now names "
              + newest);
      return new Opening(adopted, new OpenReport(0, 0, null, above.size()));
    } catch (RuntimeException failure) {
      writeCurrent(storageRoot, current);
      throw refusal(
          storageRoot,
          "unpublished generation "
              + newest
              + " passes its checksums but vectors could not load it ("
              + describe(failure)
              + "); CURRENT was put back to generation "
              + current,
          failure);
    }
  }

  /**
   * The error every non-destructive refusal raises: the cause, that nothing was deleted, and the
   * explicit opt-ins that discard the collection and rebuild it from the document store. Those are
   * the only paths that delete in these cases: memory-server's {@code
   * memory.server.vectors.rebuild=true} ({@code MemoryServerConfig.vectorsIndex}, which calls
   * {@link #rebuildIn}); {@link #rebuildIn} itself, in code; and, for the CLI, which has no such
   * flag, moving the store's {@code vectors} directory aside.
   */
  static IllegalStateException refusal(Path storageRoot, String cause, Throwable failure) {
    return new IllegalStateException(
        "the vectors collection at "
            + storageRoot
            + " cannot be opened: "
            + cause
            + ". Nothing was deleted (vectors' own recovery may have pointed CURRENT back at an older"
            + " valid generation while trying; once the cause is fixed, the next open adopts the"
            + " newer one again). Fix the cause if it can be fixed (restore or repair the file,"
            + " its permissions, or open it with the vectors version that wrote it) and open it"
            + " again. To discard the collection instead and rebuild it from the document store:"
            + " on memory-server, restart once with memory.server.vectors.rebuild=true (it needs an"
            + " embedder that declares its identity); in code, open it with"
            + " VectorCollectionIndex.rebuildIn(path, recipe, retainGenerations); with the CLI, move the store's"
            + " vectors directory aside, and the next command that searches or admits re-embeds"
            + " the records it needs.",
        failure);
  }

  private static String describe(Throwable failure) {
    var message = failure.getMessage();
    return failure.getClass().getSimpleName() + (message == null ? "" : ": " + message);
  }

  private static Path generationDirectory(Path storageRoot, long number) {
    return storageRoot.resolve(FileFormat.generationDirName(number));
  }

  private static void writeCurrent(Path storageRoot, long number) {
    try {
      com.integrallis.vectors.db.storage.GenerationDirectory.writeCurrentAtomic(
          storageRoot, number);
    } catch (IOException e) {
      throw new UncheckedIOException("cannot point CURRENT at generation " + number, e);
    }
  }

  private static void warnDiscarded(Path storageRoot, List<Long> damaged, OpenReport report) {
    LOG.log(
        System.Logger.Level.WARNING,
        "vectors collection at "
            + storageRoot
            + ": every generation "
            + damaged
            + " fails content validation. "
            + report.discarded()
            + " generation directories were deleted, nothing with content kept; whatever they held"
            + " is re-embedded from the document store. Non-content report: "
            + report.damageReport());
  }

  /** Versions above this are taken for a corrupted version word, not a newer vectors build. */
  private static final int MAX_PLAUSIBLE_MANIFEST_VERSION = 64;

  /**
   * Whether any generation's manifest carries vectors' magic and a plausible version other than
   * this build's: a collection another vectors build wrote, which is refused and never discarded,
   * whatever its layout.
   *
   * <p>No layout is assumed: a newer build may change the header entirely, so only the magic and
   * the version word, the first eight bytes vectors' own {@code
   * GenerationDirectory.peekManifestVersion} reads (vectors-db 0.1.32 {@code
   * GenerationDirectory.java:741-763}), are consulted. "Plausible" (1 to {@value
   * #MAX_PLAUSIBLE_MANIFEST_VERSION}) only separates a version from a corrupted word: a flip in a
   * high byte gives an absurd version and is content damage, judged by {@link #readable}; a flip
   * that happens to give a plausible version is refused, which is the safe side.
   *
   * @throws UncheckedIOException if a manifest exists but cannot be read
   */
  static boolean foreignFormat(Path storageRoot, List<Long> generations) {
    for (var number : generations) {
      var bytes =
          readExisting(generationDirectory(storageRoot, number).resolve(FileFormat.MANIFEST_FILE));
      if (bytes == null || bytes.length < 8) {
        continue;
      }
      var buffer = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN);
      var version = buffer.getInt(4);
      if (buffer.getInt(0) == FileFormat.MAGIC_MANIFEST
          && version != FileFormat.VERSION_MANIFEST
          && version >= 1
          && version <= MAX_PLAUSIBLE_MANIFEST_VERSION) {
        return true;
      }
    }
    return false;
  }

  /**
   * The bytes of {@code file}, or {@code null} when it does not exist. Any other failure to read it
   * (a permission, an I/O error) is not damage and propagates, naming the file.
   */
  private static byte[] readExisting(Path file) {
    try {
      return Files.readAllBytes(file);
    } catch (java.nio.file.NoSuchFileException missing) {
      return null;
    } catch (IOException e) {
      throw new UncheckedIOException(
          "cannot read "
              + file
              + " ("
              + e.getClass().getSimpleName()
              + "); the vectors collection is not treated as damaged and nothing was deleted."
              + " Fix the file's access and reopen.",
          e);
    }
  }

  /**
   * Why the generation in {@code directory} would fail vectors' recovery on its content, or {@code
   * null} when it would pass.
   *
   * <p>The same checks as vectors' {@code GenerationDirectory.tryReadManifest} and {@code
   * tryVerifyPayloadCrcs}, which are package-private there: the manifest parses and passes its
   * self-checksum ({@link Manifest#fromBytes}), names this generation, and every payload file the
   * manifest declares has the declared length and CRC-32 over that prefix. Segmented payload
   * descriptors and parts are immutable: their complete length, CRC and descriptor shape must
   * match.
   *
   * <p><b>Only content counts.</b> A missing file, a short file, a bad magic or version, or a CRC
   * mismatch is damage. "Missing" means a read that fails with {@link
   * java.nio.file.NoSuchFileException} and nothing else: no boolean existence check is used,
   * because {@code Files.exists} also answers false when the stat itself fails (EACCES, EIO,
   * ESTALE). A file that cannot be read or stat'ed for any other reason is not damage: that throws,
   * naming the file, so a permission or I/O problem fails the open loudly instead of discarding the
   * collection.
   *
   * @throws UncheckedIOException if a file exists but cannot be read
   */
  static String readable(Path directory, long number) {
    var bytes = readExisting(directory.resolve(FileFormat.MANIFEST_FILE));
    if (bytes == null) {
      return "manifest missing";
    }
    Manifest manifest;
    try {
      manifest = Manifest.fromBytes(bytes);
    } catch (IOException | RuntimeException e) {
      return "manifest invalid: " + e.getClass().getSimpleName();
    }
    if (manifest.generationNumber() != number) {
      return "manifest names generation " + manifest.generationNumber();
    }
    if (manifest.segmentedPayloads()) {
      var damage = SegmentedPayloadValidation.readable(directory, manifest);
      if (damage != null) {
        return damage;
      }
    }
    long[][] payloads = {
      {manifest.vectorsBinLength(), manifest.vectorsBinCrc32()},
      {manifest.idmapBinLength(), manifest.idmapBinCrc32()},
      {manifest.metadataBinLength(), manifest.metadataBinCrc32()},
      {manifest.graphBinLength(), manifest.graphBinCrc32()},
      {manifest.quantizedBinLength(), manifest.quantizedBinCrc32()},
      {manifest.tombstonesBinLength(), manifest.tombstonesBinCrc32()}
    };
    String[] files = {
      FileFormat.VECTORS_FILE,
      FileFormat.IDMAP_FILE,
      FileFormat.METADATA_FILE,
      FileFormat.GRAPH_FILE,
      FileFormat.QUANTIZED_FILE,
      FileFormat.TOMBSTONES_FILE
    };
    for (var i = 0; i < files.length; i++) {
      if (manifest.segmentedPayloads() && (i == 0 || i == 2)) {
        continue; // complete descriptors and their parts were checked above
      }
      var length = payloads[i][0];
      if (length == 0L) {
        continue; // not materialised, as vectors' own check treats it
      }
      var file = directory.resolve(files[i]);
      Checksums.FileChecksum actual;
      try {
        actual = Checksums.ofFilePrefix(file, length);
      } catch (java.nio.file.NoSuchFileException missing) {
        // Only this is "missing". A boolean existence check would also report false on a stat
        // failure (EACCES, EIO, ESTALE) and turn it into proven corruption.
        return files[i] + " missing";
      } catch (IOException e) {
        throw new UncheckedIOException(
            "cannot read "
                + file
                + " ("
                + e.getClass().getSimpleName()
                + "); the vectors collection is not treated as damaged and nothing was deleted."
                + " Fix the file's access and reopen.",
            e);
      }
      if (actual.length() != length) {
        return files[i] + " truncated: " + actual.length() + " of " + length + " bytes";
      }
      if (actual.crc32() != payloads[i][1]) {
        return files[i] + " CRC mismatch";
      }
    }
    return null;
  }

  /**
   * Directory names under {@code <root>-damage/}: the reports, and the staging area while deleting.
   */
  private static Path damageDirectory(Path storageRoot) {
    return storageRoot.resolveSibling(storageRoot.getFileName() + "-damage");
  }

  private static final String DISCARDING = "discarding";

  /**
   * Discards {@code generations} (every generation under {@code storageRoot}) and {@code CURRENT},
   * keeping no content.
   *
   * <p><b>Nothing with content survives.</b> {@code metadata.bin} carries every document's text and
   * segment key, so keeping damaged directories "for diagnosis" would leave record text that no
   * erasure reaches. What is kept is a JSON report under {@code <root>-damage/} with, per
   * generation: its number, why it fails validation, the manifest's numeric fields when the
   * manifest is readable (dimension, live count, tombstone count, payload lengths and CRC-32s,
   * creation time) and each file's size. No text, id or metadata value.
   *
   * <p><b>Crash-safe.</b> The report is written first (temp file, then atomic rename). The
   * directories and {@code CURRENT} are then moved out of the collection into {@code
   * <root>-damage/discarding/} (a rename each, same file system) and that directory is deleted. A
   * crash at any point leaves either the collection untouched or the staging directory, which
   * {@link #finishInterruptedDiscard} deletes at the next open, before vectors reads anything.
   */
  private static OpenReport discard(Path storageRoot, long served, List<Long> generations) {
    var all = generations;
    var damage = damageDirectory(storageRoot);
    var stamp =
        java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'")
            .withZone(java.time.ZoneOffset.UTC)
            .format(java.time.Instant.now());
    var report = damage.resolve("report-" + stamp + ".json");
    for (var n = 1; Files.exists(report); n++) {
      report = damage.resolve("report-" + stamp + "-" + n + ".json");
    }
    var json = new StringBuilder();
    json.append("{\n  \"collection\": \"")
        .append(jsonEscape(storageRoot.toString()))
        .append("\",\n  \"servedGeneration\": ")
        .append(served)
        .append(",\n  \"generationsDiscarded\": ")
        .append(generations)
        .append(",\n  \"generations\": [");
    for (var i = 0; i < all.size(); i++) {
      var number = all.get(i);
      var directory = storageRoot.resolve(FileFormat.generationDirName(number));
      var why = readable(directory, number);
      json.append(i == 0 ? "\n" : ",\n")
          .append("    {\"generation\": ")
          .append(number)
          .append(", \"valid\": ")
          .append(why == null)
          .append(", \"problem\": ")
          .append(why == null ? "null" : "\"" + jsonEscape(why) + "\"");
      try {
        var manifest = Manifest.readFrom(directory.resolve(FileFormat.MANIFEST_FILE));
        json.append(", \"manifest\": {\"dimension\": ")
            .append(manifest.dimension())
            .append(", \"createdEpochMillis\": ")
            .append(manifest.createdEpochMillis())
            .append(", \"liveCount\": ")
            .append(manifest.liveCount())
            .append(", \"tombstoneCount\": ")
            .append(manifest.tombstoneCount())
            .append(", \"vectorsBin\": [")
            .append(manifest.vectorsBinLength())
            .append(", ")
            .append(manifest.vectorsBinCrc32())
            .append("], \"metadataBin\": [")
            .append(manifest.metadataBinLength())
            .append(", ")
            .append(manifest.metadataBinCrc32())
            .append("], \"idmapBin\": [")
            .append(manifest.idmapBinLength())
            .append(", ")
            .append(manifest.idmapBinCrc32())
            .append("]}");
      } catch (IOException | RuntimeException e) {
        json.append(", \"manifest\": null");
      }
      json.append(", \"fileSizes\": {");
      try (var files = Files.list(directory)) {
        var first = true;
        for (var file : files.sorted().toList()) {
          json.append(first ? "" : ", ")
              .append('"')
              .append(jsonEscape(String.valueOf(file.getFileName())))
              .append("\": ")
              .append(Files.size(file));
          first = false;
        }
      } catch (IOException e) {
        // sizes are best-effort diagnostics
      }
      json.append("}}");
    }
    json.append("\n  ]\n}\n");
    var staging = damage.resolve(DISCARDING);
    var discarded = 0;
    try {
      Files.createDirectories(damage);
      var temp = damage.resolve(report.getFileName() + ".tmp");
      Files.writeString(temp, json, StandardCharsets.UTF_8);
      Files.move(temp, report, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
      Files.createDirectories(staging);
      for (var number : all) {
        var name = FileFormat.generationDirName(number);
        Files.move(storageRoot.resolve(name), staging.resolve(name));
        discarded++;
      }
      var pointer = storageRoot.resolve(FileFormat.CURRENT_FILE);
      if (Files.exists(pointer)) {
        Files.move(pointer, staging.resolve(FileFormat.CURRENT_FILE));
      }
      // The write log too (#339): the rebuild re-embeds every record from the document store, and
      // nothing written over the discarded generations is replayed onto the empty collection.
      var writeLog = storageRoot.resolve(WriteLog.FILE);
      if (Files.exists(writeLog)) {
        Files.move(writeLog, staging.resolve(WriteLog.FILE));
      }
      deleteRecursively(staging);
    } catch (IOException e) {
      throw new UncheckedIOException("cannot discard the damaged collection at " + storageRoot, e);
    }
    return new OpenReport(1, discarded, report, 0);
  }

  /**
   * Deletes what a crash left in {@code <root>-damage/discarding/} and throws if anything remains
   * (#317): staged generations hold record text, so an erasure purge must not certify over them.
   */
  private void requireNoDiscardStaging() {
    var root = collection.config().storageRoot();
    if (root == null) {
      return;
    }
    finishInterruptedDiscard(root);
    var staging = damageDirectory(root).resolve(DISCARDING);
    if (Files.exists(staging)) {
      throw new IllegalStateException(
          "the discard staging area "
              + staging
              + " could not be deleted; it may hold record text, so the erasure purge cannot"
              + " certify this collection (#317)");
    }
  }

  /** Deletes a staging directory a crash left behind mid-{@link #discard}, before vectors opens. */
  private static void finishInterruptedDiscard(Path storageRoot) {
    var staging = damageDirectory(storageRoot).resolve(DISCARDING);
    if (Files.exists(staging)) {
      deleteRecursively(staging);
    }
  }

  private static String jsonEscape(String text) {
    return text.replace("\\", "\\\\").replace("\"", "\\\"");
  }

  /**
   * Deletes the generation directories numbered at or below {@code current - RETAINED_GENERATIONS},
   * once, after this index closed a collection it published to.
   *
   * <p><b>Why.</b> vectors' pruner first runs one {@link #PRUNE_INTERVAL} after open, and {@code
   * close()} cancels it, so a process that opens, commits and closes inside that interval (a CLI
   * command) never pruned: 20 such commands left 21 directories.
   *
   * <p><b>Why at close, and only after a write.</b> Not at open: a CLI recall without {@code
   * --touch} promises to leave every file in the store byte-identical ({@code StoreLock}, {@code
   * MemoryVerbsTest}), and an opener that only reads must not delete anything. A process that
   * published a generation has changed the store anyway, and once its collection is closed it holds
   * no reader on any generation.
   *
   * <p><b>The same rule as vectors' pruner</b> ({@code
   * VectorCollectionImpl.pruneRetiredGenerations}, vectors-db 0.1.32 {@code
   * VectorCollectionImpl.java:1529-1589}): only directories numbered at or below the current
   * generation minus the retention window; never an in-flight {@code .gen-*.tmp} (vectors' {@code
   * GenerationDirectory.listGenerationDirectories}, which this uses, lists only {@code gen-} names,
   * {@code GenerationDirectory.java:666-686}); and none a reader holds, which is so because this
   * process's collection is already closed. Deletion is vectors' own {@code
   * GenerationDirectory.deleteRecursively}. vectors exposes no public synchronous or on-close prune
   * to call instead (integrallis/vectors#120 asks for one); it is meant to go when that exists. The
   * only other place memory deletes generation directories is {@link #discard}, on proven
   * corruption.
   *
   * <p><b>Precondition: no other process has the collection open.</b> Another process's readers are
   * invisible here. Memory's two openers guarantee it: memory-server is the only process on its
   * data directory, and the CLI opens a collection only while it holds the store's exclusive {@code
   * StoreLock} ({@code EmbeddedBackend.open}).
   *
   * @return how many directories were deleted
   */
  static int pruneClosed(Path storageRoot, long current, int retain) {
    if (current < 0) {
      return 0;
    }
    var threshold = current - retain;
    var pruned = 0;
    for (var number : generationsOnDisk(storageRoot)) {
      if (number > threshold) {
        continue;
      }
      var directory = storageRoot.resolve(FileFormat.generationDirName(number));
      try {
        com.integrallis.vectors.db.storage.GenerationDirectory.deleteRecursively(directory);
        pruned++;
      } catch (IOException e) {
        LOG.log(System.Logger.Level.WARNING, "could not prune generation " + directory, e);
      }
    }
    return pruned;
  }

  private static List<Long> generationsOnDisk(Path storageRoot) {
    try {
      return com.integrallis.vectors.db.storage.GenerationDirectory.listGenerationDirectories(
          storageRoot);
    } catch (java.nio.file.NoSuchFileException notYet) {
      return List.of(); // a store vectors has not created yet; any other failure propagates
    } catch (IOException e) {
      throw new UncheckedIOException("cannot list generations under " + storageRoot, e);
    }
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
    return new VectorCollectionIndex(collection, dimension, null);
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

  /**
   * What opening this collection found and did (#339): {@code damageRecoveries}, {@code
   * generationsDiscarded}, {@code damageReport} (the path of the non-content report, or {@code
   * none}) and {@code unpublishedGenerationsAdopted}. Empty for a collection with nothing on disk.
   */
  @Override
  public Map<String, String> diagnostics() {
    var malformed = malformedClaims.size();
    if (opened == null && malformed == 0) {
      return Map.of();
    }
    var out = new LinkedHashMap<String, String>(opened == null ? Map.of() : opened.asMap());
    var root = collection.config().storageRoot();
    if (opened != null && root != null) {
      // The retention this index keeps, and what is on disk now (#329).
      out.put("retainGenerations", String.valueOf(retainedGenerations));
      out.put("generationsOnDisk", String.valueOf(generationsOnDisk(root).size()));
    }
    // Documents whose _claims a known-time read could not parse, and so read as holding fewer
    // claims (#502); the store's reindex rewrites them from their records.
    out.put("malformedClaims", String.valueOf(malformed));
    return Collections.unmodifiableMap(out);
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
    write(record, normalised(vector));
  }

  /**
   * Writes {@code record}'s document under its segment-qualified id (#500), and removes the
   * document an older build wrote for the same segment and id under the bare id, in the same staged
   * batch, so the two are never searchable together.
   */
  private void write(MemoryRecord record, float[] unit) {
    var segmentKey = record.scope().segmentKey();
    var documentId = documentId(segmentKey, record.id());
    var document =
        Document.withHash(documentId, unit, record.contentHash(), MemoryFilters.metadataOf(record));
    var legacy = holdsLegacy(segmentKey, record.id());
    synchronized (commitLock) {
      // Before anything changes (review of #516): a marker that cannot be written refuses the
      // write whole, the bare-id document it would drop included.
      noteLegacyText(documentId);
      if (legacy) {
        noteLegacyText(record.id());
      }
      collection.upsert(document);
      if (log != null) {
        unlogged.add(new WriteLog.Upsert(document));
      }
    }
    stagedDeletes.remove(documentId);
    // Rewritten in the current encoding: whatever was unreadable before is gone (review of #505).
    malformedClaims.remove(documentId);
    vectors.put(documentId, unit);
    addMember(documentId, segmentKey, record.scope().agentId().orElse(""));
    if (legacy) {
      dropDocument(record.id());
    }
  }

  /**
   * Refreshes a record's filterable attributes without re-embedding it.
   *
   * <p>The common write on this path is not an ingest: it is an invalidation, a verification or a
   * supersession, none of which change the text and so none of which should pay for an embedding.
   * An access-time touch does not come here at all (#339): it changes nothing this collection
   * stores. Returns false when the id is unknown rather than inventing a zero vector, because a
   * record with no embedding would be silently unreachable by search. A document an older build
   * wrote under the bare id is rewritten under the segment-qualified one.
   */
  @Override
  public boolean upsertRecord(MemoryRecord record) {
    Objects.requireNonNull(record, "record");
    refuseReserved(record);
    var existing = vectorOf(record.scope(), record.id()).orElse(null);
    if (existing == null) {
      return false;
    }
    write(record, existing);
    return true;
  }

  /**
   * True for a document an older build wrote: under the bare id (before #500), with the record's
   * text (before #379, #330), without a {@code _claims} column (before #486, #501), or with one in
   * the floored encoding or unreadable (#494, #502). Rewriting it with {@link #upsertRecord} gives
   * it the current id and encoding.
   */
  @Override
  public boolean needsRefresh(MemoryRecord record) {
    Objects.requireNonNull(record, "record");
    var segmentKey = record.scope().segmentKey();
    var documentId = documentId(segmentKey, record.id());
    var document = live(documentId) ? document(documentId) : null;
    if (document == null) {
      return holdsLegacy(segmentKey, record.id());
    }
    // A document a build before #379 wrote carries the record's text, which no read uses and
    // erasure would have to reach (#330): rewriting it drops the text and keeps the vector.
    return document.text() != null || !MemoryFilters.claimsCurrent(document.metadata());
  }

  /**
   * True for a record this index holds only under the bare id an older build wrote (before #500):
   * that document's vector may be another segment's, because one segment's upsert replaced the
   * other's and a later attribute refresh kept the replaced vector (review of #505).
   */
  @Override
  public boolean needsReembedding(MemoryRecord record) {
    Objects.requireNonNull(record, "record");
    var segmentKey = record.scope().segmentKey();
    return !live(documentId(segmentKey, record.id())) && holdsLegacy(segmentKey, record.id());
  }

  /** Whether the document is live: written, and not deleted since the last commit. */
  private boolean live(String documentId) {
    return !stagedDeletes.contains(documentId)
        && (vectors.containsKey(documentId) || collection.contains(documentId));
  }

  @Override
  public boolean delete(MemoryScope segment, String id) {
    Objects.requireNonNull(segment, "segment");
    Objects.requireNonNull(id, "id");
    var segmentKey = segment.segmentKey();
    var legacy = holdsLegacy(segmentKey, id);
    var removed = dropDocument(documentId(segmentKey, id));
    if (legacy) {
      removed |= dropDocument(id);
    }
    return removed;
  }

  private boolean dropDocument(String documentId) {
    synchronized (commitLock) {
      // Before anything changes (review of #516): a marker that cannot be written refuses the
      // delete whole.
      noteLegacyText(documentId);
    }
    vectors.remove(documentId);
    removeMember(documentId);
    malformedClaims.remove(documentId);
    synchronized (commitLock) {
      stagedDeletes.add(documentId);
      if (log != null) {
        unlogged.add(new WriteLog.Delete(documentId));
      }
      var inLog = logged.containsKey(documentId);
      return collection.delete(documentId) || inLog;
    }
  }

  /**
   * Records that the document about to be replaced or deleted carries the record's text (#330). The
   * write log never holds text, so only a document in the collection's generation can.
   */
  private void noteLegacyText(String documentId) {
    if (logged.containsKey(documentId)
        || stagedDeletes.contains(documentId)
        || !collection.contains(documentId)) {
      return;
    }
    var replaced = collection.get(documentId);
    if (replaced != null && replaced.text() != null) {
      if (!legacyTextReplaced) {
        var root = collection.config().storageRoot();
        if (opened != null && root != null) {
          // The marker first, the flag only once it is on disk (review of #516): a flag set
          // without its marker would skip the marker at every later write and lose it at a
          // restart.
          writeLegacyTextMarker(root);
        }
        legacyTextReplaced = true;
      }
      // Counted every time, so a compaction clears the marker only when no such write landed
      // after it began (review of #516).
      legacyTextWrites.incrementAndGet();
    }
  }

  /** Writes {@link #LEGACY_TEXT_MARKER} durably, its directory entry included. */
  private static void writeLegacyTextMarker(Path root) {
    var marker = root.resolve(LEGACY_TEXT_MARKER);
    try (var channel =
        java.nio.channels.FileChannel.open(
            marker,
            java.nio.file.StandardOpenOption.CREATE,
            java.nio.file.StandardOpenOption.WRITE)) {
      channel.force(true);
      forceDirectory(root);
    } catch (IOException e) {
      throw new UncheckedIOException("cannot write " + marker, e);
    }
  }

  /**
   * Clears {@link #LEGACY_TEXT_MARKER} and {@link #legacyTextReplaced} after a compaction, only if
   * no write replaced a document carrying text since it began ({@code covered}).
   */
  private void clearLegacyTextIfCovered(Path root, long covered) {
    synchronized (commitLock) {
      if (legacyTextWrites.get() == covered) {
        clearLegacyTextMarker(root);
        legacyTextReplaced = false;
      }
    }
  }

  /** Deletes {@link #LEGACY_TEXT_MARKER} durably once a compaction has removed the text. */
  private static void clearLegacyTextMarker(Path root) {
    try {
      if (Files.deleteIfExists(root.resolve(LEGACY_TEXT_MARKER))) {
        forceDirectory(root);
      }
    } catch (IOException e) {
      throw new UncheckedIOException("cannot delete " + root.resolve(LEGACY_TEXT_MARKER), e);
    }
  }

  /** Syncs {@code directory} itself; Windows cannot open one as a channel and journals it. */
  private static void forceDirectory(Path directory) throws IOException {
    try (var channel =
        java.nio.channels.FileChannel.open(directory, java.nio.file.StandardOpenOption.READ)) {
      channel.force(true);
    } catch (java.nio.file.AccessDeniedException unsupported) {
      // Windows refuses to open a directory as a channel; NTFS journals the change itself.
    }
  }

  /**
   * The document stored under {@code documentId}, as a search sees it: the version a logged commit
   * wrote, or else the collection's, or null for one deleted since the last generation.
   */
  private Document document(String documentId) {
    var inLog = logged.get(documentId);
    if (inLog != null) {
      return inLog;
    }
    if (stagedDeletes.contains(documentId)) {
      return null;
    }
    return collection.get(documentId);
  }

  /**
   * Commits the collection and ends the staging window: every commit of the collection goes through
   * here, {@link #compact} and its retention push included, so no delete stays recorded as staged
   * after it was published (re-review of #505).
   */
  private void commitCollection() {
    synchronized (commitLock) {
      collection.commit();
      // Every staged write, logged or not, is in the generation now: the log has nothing left to
      // replay, and nothing need be read over the collection. The log first, the staged deletes
      // last (#460): a search running meanwhile must never see a deleted record's logged version
      // without also seeing its delete.
      unlogged.clear();
      logged.clear();
      loggedDeletes.clear();
      stagedDeletes.clear();
      if (log != null) {
        log.delete();
        generationBytes = currentGenerationBytes();
      }
    }
  }

  /**
   * Appends the writes staged since the last commit to the write log, durably, and makes them
   * visible to search (#339). Folds the log into a generation once it reaches {@link
   * #FOLD_DIVISOR}'s share of the generation's bytes, and not below {@link #FOLD_MINIMUM_BYTES}.
   */
  private void commitLogged() {
    synchronized (commitLock) {
      log.append(unlogged);
      for (var op : unlogged) {
        switch (op) {
          case WriteLog.Upsert(var document) -> {
            logged.put(document.id(), document);
            loggedDeletes.remove(document.id());
          }
          case WriteLog.Delete(var id) -> {
            logged.remove(id);
            loggedDeletes.add(id);
          }
        }
      }
      unlogged.clear();
      // A collection with no document in any generation folds at once: its first generation with
      // work is what records the embedding recipe on disk (vectors writes recipe.json and the
      // manifest's anchor then), so the recipe checks at open see it. It costs that commit's
      // documents only.
      if (collection.physicalSize() == 0
          || foldMinimumBytes <= 0
          || log.length() >= Math.max(foldMinimumBytes, generationBytes / FOLD_DIVISOR)) {
        commitCollection();
      }
    }
  }

  /** Test seam (#460): what runs between a read of the collection and filtering it. */
  void afterCollectionRead(Runnable hook) {
    this.afterCollectionRead = java.util.Objects.requireNonNull(hook, "hook");
  }

  /** Test seam (review of #516): how many times the write log synced its directory. */
  int writeLogDirectorySyncs() {
    return log == null ? 0 : log.directorySyncs();
  }

  /**
   * Test seam (#339): the log length below which it is never folded; 0 or less folds it at every
   * commit, a generation per commit as before the log existed, for tests of generation handling.
   */
  void foldMinimumBytes(long bytes) {
    this.foldMinimumBytes = bytes;
  }

  @Override
  public boolean contains(MemoryScope segment, String id) {
    return resolve(segment, id) != null;
  }

  @Override
  public Optional<float[]> vectorOf(MemoryScope segment, String id) {
    var documentId = resolve(segment, id);
    return documentId == null ? Optional.empty() : vectorOfDocument(documentId);
  }

  private Optional<float[]> vectorOfDocument(String documentId) {
    var cached = vectors.get(documentId);
    if (cached != null) {
      return Optional.of(cached.clone());
    }
    if (stagedDeletes.contains(documentId) || !collection.contains(documentId)) {
      return Optional.empty();
    }
    // Present in the collection but not cached: a reopened persistent collection, whose vectors
    // are on disk and whose cache is cold. Pay the one full scan and keep the result.
    hydrate();
    return Optional.ofNullable(vectors.get(documentId)).map(float[]::clone);
  }

  /**
   * The id of the document holding {@code id} in {@code segment}'s segment, or null: the
   * segment-qualified document, or else one an older build wrote under the bare id for this
   * segment.
   */
  private String resolve(MemoryScope segment, String id) {
    Objects.requireNonNull(segment, "segment");
    Objects.requireNonNull(id, "id");
    var segmentKey = segment.segmentKey();
    var qualified = documentId(segmentKey, id);
    // live() reads the cache first: it holds a write staged since the last commit, which the
    // collection does not report yet, so a refresh right after an upsert finds its vector.
    if (live(qualified)) {
      return qualified;
    }
    return holdsLegacy(segmentKey, id) ? id : null;
  }

  /**
   * Whether the collection holds a document an older build wrote under the bare {@code id} for this
   * segment (before #500). Read compatibly so a collection written then keeps working before the
   * store's reindex rewrites its documents; its {@code _segment} column says whose it is, so
   * another segment's bare document under the same id is never taken for this one's.
   */
  private boolean holdsLegacy(String segmentKey, String id) {
    if (id.indexOf(SEPARATOR) >= 0 || stagedDeletes.contains(id) || !collection.contains(id)) {
      return false;
    }
    var document = collection.get(id);
    return document != null
        && document.metadata().get(MemoryFilters.SEGMENT)
            instanceof com.integrallis.vectors.core.MetadataValue.Str segment
        && segment.value().equals(segmentKey);
  }

  /**
   * The separator between a document id's segment key and record id: the one {@link
   * MemoryScope#segmentKey()} already joins tenant and scope with. No part of a segment key, and no
   * record id the index accepts, may contain it, so the record id is what follows the last one.
   */
  static final char SEPARATOR = '\u001F';

  /** The document id of record {@code id} in the segment {@code segmentKey} (#500). */
  static String documentId(String segmentKey, String id) {
    return segmentKey + SEPARATOR + id;
  }

  /**
   * The record id a document id names: what follows its last separator, or the whole id for a
   * document an older build wrote under the bare record id.
   */
  static String recordIdOf(String documentId) {
    return documentId.substring(documentId.lastIndexOf(SEPARATOR) + 1);
  }

  @Override
  public int size() {
    // The erasure purge's placeholder is not a memory, even for the instant it is live (#317).
    var size = collection.size() - (collection.contains(PLACEHOLDER_ID) ? 1 : 0);
    // Writes a logged commit published, which the collection does not count until the log folds.
    for (var id : logged.keySet()) {
      if (!collection.contains(id)) {
        size++;
      }
    }
    for (var id : loggedDeletes) {
      if (collection.contains(id)) {
        size--;
      }
    }
    return size;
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
    var deletedBefore = java.util.Set.copyOf(stagedDeletes);
    var listed = collection.documents();
    afterCollectionRead.run();
    for (var document : listed) {
      var vector = document.vector();
      // A document deleted since the last commit is still listed until the commit (review of
      // #505); filling it back would make a staged delete readable again. Nor may one whose
      // delete a commit published after the listing was read (#460): it was staged when the
      // listing began, or the collection no longer holds it.
      if (vector != null
          && !deletedBefore.contains(document.id())
          && !stagedDeletes.contains(document.id())
          && collection.contains(document.id())) {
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
    if (collection.size() == 0 && logged.isEmpty()) {
      return List.of();
    }
    // Over-fetch by exactly the tombstone count. A collection keeps superseded versions until it
    // is compacted, and the engine returns them among the top-k before dropping them -- so a
    // single rewritten record made a k=1 search return NOTHING while k=10 was fine. Found by the
    // conformance suite, and it would have been near-invisible in production: results quietly
    // short, worst at the small k that matters most.
    //
    // This is not an incidental detail of the binding. Memory rewrites records often -- invalidate,
    // verify, supersede -- so it generates tombstones at a rate a vector database does not usually
    // see. (Recall's access-time touch used to add one per returned record; since #339 it does not
    // write to this collection.)
    var tombstones = Math.max(0, collection.physicalSize() - collection.size());
    // Documents the engine still holds that a logged commit replaced or deleted (#339): the engine
    // returns them and they are dropped below, so they are over-fetched like tombstones.
    tombstones += logged.size() + stagedDeletes.size();
    var unitQuery = normalised(query);
    // The deletes staged when the search began (#460): a commit landing after the engine has read
    // a generation clears the staged set before the hits are filtered, so a delete that returned
    // before this search began is filtered against this snapshot as well as the live set.
    var deletedBefore = java.util.Set.copyOf(stagedDeletes);
    var candidates = selectiveCandidates(filter, k);
    if (candidates != null) {
      return exactScan(unitQuery, k, filter, candidates);
    }
    if (collection.size() == 0) {
      // Everything is in the write log: no engine pass to make.
      return exactScan(unitQuery, k, filter, filterCandidates(filter));
    }
    // The documents a logged commit wrote, scored exactly: the engine does not see them until the
    // log is folded into a generation (#339).
    var fromLog = scoreLogged(unitQuery, filter, deletedBefore);
    var pushedDown = MemoryFilters.toFilter(filter);
    // Widen until the k-th score is strictly above the last one fetched, or everything that could
    // match was fetched. Otherwise a run of tied scores straddling k is cut wherever the engine's
    // traversal stopped, while the exact scan, which breaks ties on identifier, keeps a different
    // member of the tie. Degenerate embedders produce exactly that: a stub that maps texts onto a
    // handful of one-hot directions puts many memories at an identical score (#200).
    // One beyond k (saturating, since callers pass huge k to mean "everything"), so a tie at the
    // k-th score is visible at all.
    var fetch = (int) Math.min((long) k + tombstones + 1, Integer.MAX_VALUE);
    // With a known-time the pushdown cannot bound validTo (the column counts claims recorded
    // later), so the engine's candidates are a superset: each is checked exactly here, before the
    // cut to k, or closed records would take the slots of ones that held (#293 re-review).
    var exactAfter = filter.validAt().isPresent() && filter.knownAt().isPresent();
    java.util.Collection<String> pool = null;
    var widened = false;
    while (true) {
      engineSearches.incrementAndGet();
      var request =
          SearchRequest.builder(unitQuery, fetch)
              .filter(pushedDown)
              .includeVector(true)
              .includeText(false)
              .includeMetadata(exactAfter)
              .build();
      var hits = collection.search(request).hits();
      afterCollectionRead.run();
      var scored = new ArrayList<ScoredId>(hits.size());
      for (var hit : hits) {
        if (PLACEHOLDER_ID.equals(hit.id())) {
          continue; // the erasure purge's placeholder, live for an instant (#317)
        }
        var documentId = hit.id();
        if (deletedBefore.contains(documentId) || stagedDeletes.contains(documentId)) {
          continue; // deleted since the last commit (review of #505), or before this search began
        }
        if (logged.containsKey(documentId)) {
          continue; // replaced by a logged commit, whose version fromLog scored (#339)
        }
        if (exactAfter
            && !MemoryFilters.matches(
                filter, hit.document().metadata(), () -> malformedClaims.add(documentId))) {
          continue;
        }
        scored.add(new ScoredId(recordIdOf(documentId), cosine(unitQuery, hit)));
      }
      scored.addAll(fromLog);
      // The order and tie-break of BruteForceVectorIndex, so the two answer alike wherever the
      // engine's candidates contain the exact answer.
      scored.sort(
          Comparator.comparingDouble(ScoredId::score).reversed().thenComparing(ScoredId::id));
      var physical = Math.max(1, collection.physicalSize() + logged.size());
      if (scored.size() < k && scored.size() < size()) {
        // Short of k: the one rule for every filter path (#494). A short answer is never read as
        // "nothing more matches". The engine's filtered traversal skips non-matching and deleted
        // documents, and when those crowd the query it can come back with few matches or none
        // while more exist further out: measured in #494 on 20,000 records, 90% closed and nearest
        // the query, a search for 18,011 returned 0 of the 2,000 that held. Nor do tombstones or
        // the exact check's drops say anything about what lies beyond the fetch. So the engine is
        // given one widening, to twice the fetch, and after that, or at once when the widened
        // fetch would reach the filter's candidates or half the collection, the candidates are
        // scanned exactly. The scan reads every candidate, so it costs in proportion to the
        // segment, not to k; it is bounded and it is the only answer that proves nothing was
        // missed. Doubling until a pass read half the collection instead took about
        // log2(physical / k) passes for a filter matching none (11 in the review of #495).
        if (pool == null) {
          pool = filterCandidates(filter);
        }
        var next = (long) fetch * 2;
        if (widened || next >= pool.size() || next * 2 >= physical) {
          return exactScan(unitQuery, k, filter, pool);
        }
        widened = true;
        fetch = (int) next;
        continue;
      }
      var tieStraddlesK =
          scored.size() > k && scored.get(k - 1).score() == scored.getLast().score();
      if (!tieStraddlesK || fetch >= physical) {
        return List.copyOf(scored.subList(0, Math.min(k, scored.size())));
      }
      fetch = (int) Math.min((long) fetch * 2, physical);
    }
  }

  /**
   * The documents a logged commit wrote that match {@code filter}, scored as the engine's hits are
   * ({@link #cosine}, the exact scan's arithmetic), so a ranking does not depend on whether a
   * document is still in the log or already in a generation (#339).
   */
  private List<ScoredId> scoreLogged(
      float[] unitQuery, MemoryFilter filter, java.util.Set<String> deletedBefore) {
    if (logged.isEmpty()) {
      return List.of();
    }
    var out = new ArrayList<ScoredId>();
    for (var entry : logged.entrySet()) {
      var id = entry.getKey();
      var document = entry.getValue();
      // live(): a delete the collection has already published is not served from the log, even in
      // the instant commitCollection has published it and not yet dropped the log (#460).
      if (deletedBefore.contains(id)
          || stagedDeletes.contains(id)
          || !live(id)
          || !MemoryFilters.matches(filter, document.metadata(), () -> malformedClaims.add(id))) {
        continue;
      }
      out.add(new ScoredId(recordIdOf(id), dot(unitQuery, document.vector())));
    }
    return out;
  }

  private static float dot(float[] unitQuery, float[] stored) {
    double sum = 0.0;
    for (var i = 0; i < stored.length; i++) {
      sum += (double) unitQuery[i] * stored[i];
    }
    return (float) sum;
  }

  private void addMember(String id, String segment, String agent) {
    // A rewrite may move the record to another agent of its segment: its old place goes first, or
    // the document is a candidate under both agents and a scan returns it twice (review of #505).
    removeMember(id);
    members
        .computeIfAbsent(segment, unused -> new ConcurrentHashMap<>())
        .computeIfAbsent(agent, unused -> ConcurrentHashMap.newKeySet())
        .add(id);
    memberOf.put(id, new String[] {segment, agent});
  }

  private void removeMember(String id) {
    var place = memberOf.remove(id);
    if (place != null) {
      var bySegment = members.get(place[0]);
      if (bySegment != null) {
        var ids = bySegment.get(place[1]);
        if (ids != null) {
          ids.remove(id);
        }
      }
    }
  }

  /** Reads every document's segment and agent once, after a reopen left the membership cold. */
  private void loadMembers() {
    if (membersLoaded) {
      return;
    }
    synchronized (membersLock) {
      if (membersLoaded) {
        return;
      }
      membershipLoads.incrementAndGet();
      var deletedBefore = java.util.Set.copyOf(stagedDeletes);
      var listed = collection.documents();
      afterCollectionRead.run();
      for (var document : listed) {
        if (PLACEHOLDER_ID.equals(document.id())
            || memberOf.containsKey(document.id())
            || deletedBefore.contains(document.id())
            || stagedDeletes.contains(document.id())
            || !collection.contains(document.id())) {
          continue; // deleted, staged or published since the listing began (#460)
        }
        var metadata = document.metadata();
        if (metadata.get(MemoryFilters.SEGMENT)
                instanceof com.integrallis.vectors.core.MetadataValue.Str segment
            && metadata.get(MemoryFilters.AGENT)
                instanceof com.integrallis.vectors.core.MetadataValue.Str agent) {
          addMember(document.id(), segment.value(), agent.value());
        }
      }
      membersLoaded = true;
    }
  }

  /**
   * The ids a selective filter can match, or null to use the engine (re-review of #487). A filter
   * naming a segment narrows to that segment's ids, and to the agents it allows (its scope's agent,
   * or {@link MemoryFilter#ownerAgents}). When those are at most an eighth of the collection, or no
   * more than four times what was asked for, scanning them exactly costs less than the engine pass
   * a short filtered answer needs, which grows with every tenant's records: measured in the
   * re-review on a 60k collection, a 6-record segment cost 102.7 ms through the widened engine pool
   * and 4.8 ms by exact scan, where main returned 0 of the 6.
   */
  private java.util.Collection<String> selectiveCandidates(MemoryFilter filter, int k) {
    if (filter.scope().isEmpty()) {
      return null;
    }
    var out = filterCandidates(filter);
    var physical = Math.max(1, collection.physicalSize());
    return (long) out.size() * 8 <= physical || out.size() <= 4L * k ? out : null;
  }

  /**
   * Every id {@code filter} can match by its scope: the segment's ids, narrowed to the agents it
   * allows, or every id when it names no scope. A superset; {@link #exactScan} applies the filter.
   */
  private java.util.Collection<String> filterCandidates(MemoryFilter filter) {
    loadMembers();
    if (filter.scope().isEmpty()) {
      return List.copyOf(memberOf.keySet());
    }
    var scope = filter.scope().get();
    var bySegment = members.getOrDefault(scope.segmentKey(), new ConcurrentHashMap<>());
    var out = new ArrayList<String>();
    for (var entry : bySegment.entrySet()) {
      var agent = entry.getKey();
      if (scope.agentId().isPresent() && !scope.agentId().get().equals(agent)) {
        continue;
      }
      if (!filter.ownerAgents().isEmpty() && !filter.ownerAgents().contains(agent)) {
        continue;
      }
      out.addAll(entry.getValue());
    }
    return out;
  }

  /** The exact answer over {@code candidates}: the filter, cosine, and the exact scan's order. */
  private List<ScoredId> exactScan(
      float[] unitQuery, int k, MemoryFilter filter, java.util.Collection<String> candidates) {
    var scored = new ArrayList<ScoredId>(candidates.size());
    for (var id : candidates) {
      recordsScanned.incrementAndGet();
      var document = document(id);
      if (document == null
          || !MemoryFilters.matches(filter, document.metadata(), () -> malformedClaims.add(id))) {
        continue;
      }
      var stored =
          document.vector() != null ? document.vector() : vectorOfDocument(id).orElse(null);
      if (stored == null || stored.length != unitQuery.length) {
        continue;
      }
      // Stored unit-normalised at upsert, and scored as cosine(unitQuery, hit) scores an engine
      // hit.
      double sum = 0.0;
      for (var i = 0; i < stored.length; i++) {
        sum += (double) unitQuery[i] * stored[i];
      }
      scored.add(new ScoredId(recordIdOf(id), (float) sum));
    }
    scored.sort(Comparator.comparingDouble(ScoredId::score).reversed().thenComparing(ScoredId::id));
    return List.copyOf(scored.subList(0, Math.min(k, scored.size())));
  }

  /**
   * Engine passes since {@link #resetSearchWork}, each widening counted (#494); for tests that
   * bound a search's work.
   */
  long engineSearches() {
    return engineSearches.get();
  }

  /** Records the exact scan examined since {@link #resetSearchWork}. */
  long recordsScanned() {
    return recordsScanned.get();
  }

  /** How many deletes are staged since the last commit of the collection; for tests. */
  int stagedDeleteCount() {
    return stagedDeletes.size();
  }

  /** Whether the collection holds a document under exactly this document id; for tests. */
  boolean holdsDocument(String documentId) {
    return collection.contains(documentId);
  }

  /** How many times the segment membership was filled from the collection; for tests. */
  long membershipLoads() {
    return membershipLoads.get();
  }

  /** Zeroes {@link #engineSearches} and {@link #recordsScanned}. */
  void resetSearchWork() {
    engineSearches.set(0);
    recordsScanned.set(0);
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
    synchronized (commitLock) {
      if (log == null || (shipping != null && !shipping.grouped)) {
        commitCollection();
      } else {
        commitLogged();
      }
      // Over-fetching keeps results correct however many tombstones there are; this keeps their
      // number from growing without bound. At twice the live size the rebuild is amortised -- each
      // compaction at least halves the ratio, so the cost per rewrite stays constant. Only with
      // nothing in the log: vectors' compaction publishes staged writes, which would leave the
      // log's writes in a generation and in the log at once.
      if (logged.isEmpty()
          && loggedDeletes.isEmpty()
          && collection.physicalSize() > 2 * Math.max(1, collection.size())) {
        collection.compact();
        if (log != null) {
          generationBytes = currentGenerationBytes();
        }
      }
    }
    if (legacyTextReplaced && opened != null && collection.config().storageRoot() != null) {
      // A document that carried the record's text was rewritten or deleted (#330): its text is
      // still in the retained generations until a compaction pushes them out, so compact now, once
      // per migration. The commit itself is already durable, so a compaction that fails is logged,
      // not reported as a failed commit. One that failed before rewriting the collection is
      // retried at the next commit; one that rewrote it and then failed waiting for the pruner is
      // not repeated at every commit (review of #516): its marker stays on disk, so it runs again
      // at the first commit after the next open. Each commit that rewrites such documents runs
      // one compaction; the store's reindex rewrites them all and commits once.
      var before = compactionsDone.get();
      try {
        compact();
      } catch (RuntimeException failed) {
        var rewrote = compactionsDone.get() > before;
        if (rewrote) {
          legacyTextReplaced = false;
        }
        LOG.log(
            System.Logger.Level.WARNING,
            "vectors collection at "
                + collection.config().storageRoot()
                + ": documents carrying record text were rewritten, but the compaction that removes"
                + " the text from disk failed; "
                + (rewrote
                    ? "it rewrote the collection, and runs again at the first commit after the next"
                        + " open"
                    : "it is retried at the next commit"),
            failed);
      }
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
   * generation directory into place and swaps {@code CURRENT}). But vectors keeps the retention's
   * generations ({@link #DEFAULT_RETAIN_GENERATIONS} unless the opener set it, #329) for its crash
   * walk-back, so the predecessor of the compacted generation, which still holds the deleted rows,
   * stays on disk.
   *
   * <p>The erasure compaction deletes no generation directory inline: vectors' own pruner does, and
   * it is the one that is safe against a concurrent commit and a reader holding a generation. (This
   * index does delete generations elsewhere: {@link #pruneClosed} when a writer closes, and {@link
   * #discard} on proven corruption, staged through {@code <root>-damage/discarding/}.) So after
   * compacting it commits until every generation older than the compacted one is out of the
   * retention window, and then waits, polling the generation directories and never sleeping blind,
   * until the pruner has deleted all of them. Only then is the erasure done, so the erasure purge
   * certifies {@code PURGED} only over a collection whose every generation is clean. If they are
   * not gone within {@link #pruneWait(java.time.Duration) the wait} (30 seconds unless set), it
   * throws: the purge pass then records nothing purged, and retries. It then waits, within the same
   * time, for the retention bound itself (#481), the compacted generation pruned once the window
   * has moved past it; a lag there is logged, not thrown, since the compacted generation holds no
   * deleted document.
   *
   * <p>The discard staging area is erasure surface too: generations a crash left in {@code
   * <root>-damage/discarding/} mid-{@link #discard} hold record text. The open that follows a crash
   * deletes it before vectors opens; this deletes it again and throws if it cannot, so {@code
   * PURGED} is never certified while it holds anything.
   *
   * <p>Cost: as many extra generations per pass as the retention keeps, never fewer than two, all
   * under the pass's deadline, and the wait for the pruner (one tick, about a second). The crash
   * walk-back of the retained generations is kept. A collection given to {@link #over} without
   * vectors' pruner is not pruned by this method, so its {@code compact} waits the full time and
   * throws: purge it by other means. An object-store backend's copies are not reached here; {@link
   * ObjectStoreFloor#purgeHistory()} removes them (#61).
   */
  @Override
  public void compact() {
    requireNoDiscardStaging();
    // A write that replaces a document carrying text after this point is not covered by this pass.
    var legacyWritesCovered = legacyTextWrites.get();
    var deadline = System.nanoTime() + pruneWait.toNanos();
    commitCollection();
    collection.compact();
    compactionsDone.incrementAndGet();
    var root = collection.config().storageRoot();
    if (root == null) {
      return;
    }
    try {
      var clean = GenerationDirectory.readCurrent(root);
      if (clean < 0) {
        clearLegacyTextIfCovered(root, legacyWritesCovered);
        return;
      }
      pushOutOfRetention(deadline);
      // The erasure guarantee: every generation older than the compacted one, the only ones that
      // can hold a deleted document, is gone. Failing it fails the pass, and the erasure stays
      // pending.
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
      // Every generation older than the compacted one is gone, so no document's text is left on
      // disk either (#330), unless a write replaced one after this pass began.
      clearLegacyTextIfCovered(root, legacyWritesCovered);
      // Then the retention bound (#481): a pruner tick between the extra commits deletes exactly
      // the generations older than the compacted one while the compacted one is still inside the
      // window of that moment, so it can stay on disk beside its successors. It holds no deleted
      // document, so a lag here is logged, not failed.
      var bound = GenerationDirectory.readCurrent(root) - retainedGenerations + 1;
      while (oldestGeneration(root) < bound) {
        if (System.nanoTime() >= deadline) {
          LOG.log(
              System.Logger.Level.WARNING,
              "vectors collection at "
                  + root
                  + ": the erasure compaction is complete (no generation older than the compacted "
                  + clean
                  + " is left), but generations older than "
                  + bound
                  + " were not yet pruned to the retention of "
                  + retainedGenerations
                  + " within "
                  + pruneWait);
          break;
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
   * Commits the generations that push every one older than the compacted one out of the retention
   * window: a placeholder carrying no record data is written and committed, as many times as the
   * retention keeps less one (never fewer than once), then deleted and committed. Exactly the R
   * generations written after the compacted one are then inside a window of R. Stops at {@code
   * deadline}, taking the placeholder out, and throws.
   *
   * <p>It never writes a record's document again. A re-upsert of a document read from the
   * collection would race an erasure or a forget landing mid-pass (they take no lock this method
   * could share): the stale copy would undo the deletion or the closing, durably, and the purge
   * would then certify it. vectors' {@code commit()} writes nothing when nothing is staged, so the
   * placeholder is the smallest write that produces a generation. It is never returned by {@link
   * #search}.
   */
  private void pushOutOfRetention(long deadline) {
    // As many commits as the retention keeps, never fewer than two (the placeholder is written,
    // then deleted): with a retention of R, exactly the R generations written after the compacted
    // one are left inside the window, for every R, odd or even (review of #525). Each commit but
    // the last writes the placeholder (a different vector each time, so each one is a change),
    // the last deletes it.
    var commits = Math.max(2, retainedGenerations);
    var placeholder = new float[dimension];
    placeholder[0] = 1;
    var staged = false;
    for (var i = 1; i <= commits; i++) {
      if (System.nanoTime() >= deadline) {
        // Out of the pass's time (review of #525): stop writing generations, take the placeholder
        // out, and fail, so the erasure stays pending.
        if (staged) {
          collection.delete(PLACEHOLDER_ID);
          commitCollection();
        }
        throw new IllegalStateException(
            "the erasure compaction ran out of time after "
                + (i - 1)
                + " of its "
                + commits
                + " extra commits; the erasure stays pending");
      }
      if (i < commits) {
        if (dimension > 1) {
          placeholder[1] = i;
        }
        collection.upsert(new Document(PLACEHOLDER_ID, placeholder.clone(), "", Map.of()));
        staged = true;
        if (i == 1) {
          afterCompaction.run();
        }
      } else {
        collection.delete(PLACEHOLDER_ID);
        staged = false;
      }
      commitCollection();
    }
  }

  /** Refuses a memory with the placeholder's id, which the purge would delete. */
  private static void refuseReserved(MemoryRecord record) {
    if (PLACEHOLDER_ID.equals(record.id())) {
      throw new IllegalArgumentException(
          "the id " + PLACEHOLDER_ID + " is reserved by the erasure purge (#317)");
    }
    if (record.id().indexOf(SEPARATOR) >= 0) {
      // A document id is <segment key><separator><id>; a separator in the id would read back as a
      // different record id (#500).
      throw new IllegalArgumentException(
          "a memory id may not contain U+001F, the separator of the index's document ids");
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
  void compactionHooks(Runnable afterCompaction) {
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
    synchronized (commitLock) {
      for (var document : collection.documents()) {
        collection.delete(document.id());
      }
      // Written by a logged commit: staged in the collection, not listed by it (#339).
      for (var id : logged.keySet()) {
        collection.delete(id);
      }
    }
    vectors.clear();
    members.clear();
    memberOf.clear();
    malformedClaims.clear();
    commitCollection();
  }

  @Override
  public void close() {
    synchronized (commitLock) {
      if (closed) return;
      var root = collection.config().storageRoot();
      try (collection;
          log) {
        if (shipping != null && shipping.grouped) {
          closedGeneration = checkpointForFloor();
        } else {
          closedGeneration = collection.generationNumber();
        }
      } catch (RuntimeException e) {
        closeFailure = e;
        throw e;
      } finally {
        closed = true;
        vectors.clear();
      }
      // A local-only index retains its WAL for replay. A grouped floor must fold before its
      // shipper closes, since the floor's final descriptor is committed after index.close().
      if (opened != null && root != null && closedGeneration > generationAtOpen) {
        pruneClosed(root, closedGeneration, retainedGenerations);
      }
    }
  }

  /** Capture the committed target, folding a grouped WAL before the floor captures its logs. */
  long checkpointForFloor() {
    synchronized (commitLock) {
      if (closeFailure != null) {
        throw new IllegalStateException("vector checkpoint failed during close", closeFailure);
      }
      if (closed) return closedGeneration;
      if (shipping != null && shipping.grouped) commitCollection();
      long current = collection.generationNumber();
      if (shipping != null && current > confirmedShippedGeneration()) {
        shipping.floorShipping.retry(current);
      }
      // Bootstrap gen-0 has never been shipped; an empty floor must not wait for it.
      return current == 0 && collection.physicalSize() == 0 ? -1 : current;
    }
  }

  /** Only this producer's completed uploads, plus the explicitly restored snapshot. */
  long confirmedShippedGeneration() {
    if (shipping == null || shipping.active == null) return -1;
    return Math.max(
        shipping.restoredGeneration, shipping.active.lastSuccessfullyShippedGeneration());
  }

  boolean checkpointUploadFinished(long target) {
    if (closed && target <= closedGeneration) return true;
    return shipping != null
        && shipping.floorShipping != null
        && shipping.floorShipping.finished(target);
  }
}
