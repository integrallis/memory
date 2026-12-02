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

import com.integrallis.memory.api.erasure.ErasureCertificate;
import com.integrallis.memory.api.erasure.ErasureLedger;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.store.DocumentStore;
import com.integrallis.memory.api.store.DurableStorage;
import com.integrallis.memory.api.store.VectorIndex;
import com.integrallis.memory.store.embedded.FileDocumentStore;
import com.integrallis.memory.store.embedded.FileErasureLedger;
import com.integrallis.memory.store.embedded.StoreDirectoryLock;
import com.integrallis.vectors.db.storage.FileFormat;
import com.integrallis.vectors.storage.backend.StorageBackend;
import com.integrallis.vectors.storage.manifest.ManifestConflictException;
import com.integrallis.vectors.storage.manifest.ManifestStore;
import com.integrallis.vectors.storage.manifest.StorageManifest;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A memory's stores with an object store as their durable floor (#61): the records, sessions,
 * attachments and erasure ledger as local append-only logs (the working copy), shipped to a {@link
 * StorageBackend} as immutable generations, and the vector index shipped by vectors' own seam into
 * the same bucket. A fresh process with an empty local directory restores the scope from the bucket
 * alone, byte for byte.
 *
 * <h2>Layout under the key prefix</h2>
 *
 * <ul>
 *   <li>{@code MANIFEST}: vectors' {@link StorageManifest}, advanced with {@link
 *       ManifestStore#compareAndPut} (a conditional put on its etag). <b>This is the commit
 *       point</b>: a generation exists when, and only when, the manifest names it.
 *   <li>{@code generations/<20-digit generation>}: the {@link FloorDescriptor} of each retained
 *       generation, written before the manifest names it, never rewritten. The manifest's content
 *       hash is its SHA-256.
 *   <li>{@code segments/<log>/<writer>-<base>/<20-digit offset>}: immutable byte ranges of each
 *       log. A log is append-only between compactions, so each commit ships only the bytes appended
 *       since the last one, and a generation is the list of segments whose concatenation is the
 *       log. A compaction rewrites the log, and the next commit starts a new chain (a new {@code
 *       base}) with the whole rewritten log. The writer's id in the key means two writers can never
 *       overwrite each other's objects, whatever the manifest says.
 *   <li>{@code vectors/}: the vector collection, as vectors' {@code GenerationShippingSubscriber}
 *       ships it ({@code gen-N/*}, then {@code CURRENT}) plus its {@code recipe.json}; each
 *       descriptor records the vectors {@code CURRENT} at its commit.
 * </ul>
 *
 * <h2>Why generations and segments, and not a database of records</h2>
 *
 * <p>The vectors generation model, applied to an append-only log: a generation is an immutable set
 * of objects named by a manifest whose compare-and-swap publishes it, exactly as vectors publishes
 * a collection generation and as object-storage table formats (Iceberg, Delta, Lance) publish
 * snapshots. The log's own record format is kept as the segment format, so the bytes in the bucket
 * are the bytes on disk, a restore is a concatenation, and "byte-identical" is checkable with a
 * hash. Nothing is re-encoded.
 *
 * <h2>When the floor commits</h2>
 *
 * <p>Group commit: every {@link Builder#commitInterval} (one second unless set) a background thread
 * ships whatever the logs appended and commits a generation if anything changed. In addition:
 *
 * <ul>
 *   <li>every {@link ErasureLedger#record} commits before it returns, so the ledger's "durable on
 *       return" holds on the floor too: an erasure the caller was told about is never missing from
 *       a restore;
 *   <li>{@link #purgeHistory()} (every erasure purge pass) commits, then removes history;
 *   <li>{@link #close()} commits last.
 * </ul>
 *
 * <p>A write acknowledged between two commits is on the local disk only: losing the local disk
 * loses at most one commit interval of writes. That is the trade, stated.
 *
 * <h2>Single writer</h2>
 *
 * <p>One process writes a prefix. The local directory is locked ({@link StoreDirectoryLock}); a
 * second writer on another machine is refused at its first commit, when its conditional put of the
 * manifest loses ({@link ManifestConflictException}), and the floor then refuses every later
 * commit: it does not rebase another writer's log onto its own.
 *
 * <h2>Erasure, and what retained generations hold</h2>
 *
 * <p>The floor keeps the last {@link Builder#retainGenerations} generations (two unless set) for
 * point-in-time reads ({@link #restoreAt}). Between purges they share segments, so an erased
 * record's bytes stay in the segments of every retained generation written after it, and in the
 * vectors generations still in the bucket, exactly as they stay in the local log until it is
 * compacted. An erasure purge pass compacts the local logs and the vector collection and then runs
 * {@link #purgeHistory()}, which: commits a generation whose rewritten logs start new chains; waits
 * until the bucket's vectors {@code CURRENT} has reached the compacted collection; deletes every
 * other generation descriptor, every segment the new generation does not reference, and every
 * vectors generation older than the one it records; then lists the prefix and throws if any of them
 * is still there. Only then does the pass certify {@code PURGED}. So after a purge the bucket holds
 * no more than the local stores hold, and point-in-time reads cannot reach behind it. The ledger is
 * never compacted and holds segment keys and request metadata, no memory content.
 *
 * <p>What this does not cover: versions the bucket itself keeps (S3 object versioning, R2 or MinIO
 * retention, backups of the bucket). A deleted object can survive there; a bucket used as a floor
 * should have versioning off, or a lifecycle rule that expires noncurrent versions within the purge
 * window. Crypto-shredding (#328) would close that and is not implemented.
 */
public final class ObjectStoreFloor implements DurableStorage {

  static final String MANIFEST = "MANIFEST";
  static final String GENERATIONS = "generations/";
  static final String SEGMENTS = "segments/";
  static final String VECTORS = "vectors/";
  static final String MARKER = "floor.generation";

  /** The largest object a commit writes; a longer append ships as several segments. */
  static final int MAX_SEGMENT_BYTES = 64 << 20;

  /** How long a purge waits for vectors' shipping to reach the compacted collection. */
  static final Duration VECTORS_WAIT = Duration.ofSeconds(30);

  static final String MEMORIES = "memories";
  static final String SESSIONS = "sessions";
  static final String ATTACHMENTS = "attachments";
  static final String ERASURES = "erasures";

  private static final System.Logger LOG = System.getLogger(ObjectStoreFloor.class.getName());

  private final StorageBackend backend;
  private final String prefix;
  private final Path localCache;
  private final Duration commitInterval;
  private final int retainGenerations;
  private final Duration vectorsWait;
  private final boolean ownsBackend;
  private final String backendName;
  private final String writer = UUID.randomUUID().toString();
  private final ManifestStore manifests;
  private final StoreDirectoryLock lock;

  private final FileDocumentStore memories;
  private final FileDocumentStore sessions;
  private final FileDocumentStore attachments;
  private final FileErasureLedger ledgerLog;
  private final ErasureLedger ledger;
  private final List<Chain> chains;

  private final ArrayDeque<FloorDescriptor> retained = new ArrayDeque<>();
  private final ScheduledExecutorService committer;
  private final AtomicLong commits = new AtomicLong();
  private final AtomicLong commitFailures = new AtomicLong();
  private final AtomicReference<String> lastCommitError = new AtomicReference<>("");
  private final boolean restored;
  private final long restoredGeneration;
  private final long restoreMillis;

  private volatile VectorCollectionIndex vectors;
  private String etag;
  private long generation;
  private long lastVectorsGeneration = -1;
  private boolean orphansCollected;
  private volatile ManifestConflictException conflict;
  private volatile boolean closed;

  /**
   * A floor under {@code keyPrefix} in {@code backend}, its working copy in {@code localCache}.
   *
   * @param backend the object store; the caller keeps ownership unless {@link Builder#ownsBackend}
   * @param keyPrefix the scope's prefix in the backend; no whitespace
   * @param localCache the local working copy's directory, created when absent
   */
  public static Builder builder(StorageBackend backend, String keyPrefix, Path localCache) {
    return new Builder(backend, keyPrefix, localCache);
  }

  /** {@link #builder} with every default. */
  public static ObjectStoreFloor open(StorageBackend backend, String keyPrefix, Path localCache) {
    return builder(backend, keyPrefix, localCache).open();
  }

  /** How an {@link ObjectStoreFloor} is opened. */
  public static final class Builder {
    private final StorageBackend backend;
    private final String keyPrefix;
    private final Path localCache;
    private Duration commitInterval = Duration.ofSeconds(1);
    private int retainGenerations = 2;
    private Path ledgerFile;
    private boolean lockLocalCache = true;
    private boolean ownsBackend;
    private String backendName;

    private Builder(StorageBackend backend, String keyPrefix, Path localCache) {
      this.backend = Objects.requireNonNull(backend, "backend");
      this.keyPrefix = Objects.requireNonNull(keyPrefix, "keyPrefix");
      this.localCache = Objects.requireNonNull(localCache, "localCache");
      if (keyPrefix.chars().anyMatch(Character::isWhitespace)) {
        throw new IllegalArgumentException("the key prefix must not contain whitespace");
      }
    }

    /**
     * How often the background thread ships what the logs appended (group commit); zero or negative
     * for none, leaving commits to the ledger, purges, {@link ObjectStoreFloor#commit} and close.
     */
    public Builder commitInterval(Duration interval) {
      this.commitInterval = Objects.requireNonNull(interval, "interval");
      return this;
    }

    /** How many generations the bucket keeps for point-in-time reads, at least 1. */
    public Builder retainGenerations(int generations) {
      if (generations < 1) {
        throw new IllegalArgumentException("retain at least one generation: " + generations);
      }
      this.retainGenerations = generations;
      return this;
    }

    /** Where the erasure ledger's local log lives; {@code <localCache>/erasures.log} unless set. */
    public Builder ledgerFile(Path file) {
      this.ledgerFile = Objects.requireNonNull(file, "file");
      return this;
    }

    /**
     * Whether opening takes {@code localCache}'s writer lock. On unless the caller already holds a
     * lock on that directory (memory-server's directory lease).
     */
    public Builder lockLocalCache(boolean lock) {
      this.lockLocalCache = lock;
      return this;
    }

    /** Whether closing the floor closes the backend (when it is {@link Closeable}). */
    public Builder ownsBackend(boolean owns) {
      this.ownsBackend = owns;
      return this;
    }

    /** The backend's name in {@link ObjectStoreFloor#describe()}; its class name unless set. */
    public Builder backendName(String name) {
      this.backendName = Objects.requireNonNull(name, "name");
      return this;
    }

    /**
     * Opens the floor: restores the local working copy from the bucket when it is empty, checks it
     * against the bucket when it is not, then opens the logs.
     *
     * @throws IllegalStateException if the local copy and the bucket disagree in a way that cannot
     *     be settled without losing data (see {@link ObjectStoreFloor})
     */
    public ObjectStoreFloor open() {
      return new ObjectStoreFloor(this);
    }
  }

  /** One log's shipping state: the chain of segments the last commit published. */
  private static final class Chain {
    final String name;
    final Path file;
    LogReader reader;
    long base = -1;
    List<FloorDescriptor.Segment> segments = List.of();
    long length;
    MessageDigest digest = sha256();
    long compactions;

    Chain(String name, Path file) {
      this.name = name;
      this.file = file;
    }

    /** What the chain will be if the commit being prepared lands. */
    Chain copy() {
      var copy = new Chain(name, file);
      copy.reader = reader;
      copy.base = base;
      copy.segments = segments;
      copy.length = length;
      copy.digest = cloneDigest(digest);
      copy.compactions = compactions;
      return copy;
    }

    void adopt(Chain next) {
      base = next.base;
      segments = next.segments;
      length = next.length;
      digest = next.digest;
      compactions = next.compactions;
    }

    FloorDescriptor.Store describe() {
      return new FloorDescriptor.Store(name, length, hex(cloneDigest(digest).digest()), segments);
    }
  }

  @FunctionalInterface
  private interface LogReader {
    FileDocumentStore.LogRead read(long from, long compactionsSeen, int maxBytes);
  }

  private ObjectStoreFloor(Builder builder) {
    this.backend = builder.backend;
    this.prefix = VectorCollectionIndex.normalisePrefix(builder.keyPrefix);
    this.localCache = builder.localCache.toAbsolutePath();
    this.commitInterval = builder.commitInterval;
    this.retainGenerations = builder.retainGenerations;
    this.vectorsWait = VECTORS_WAIT;
    this.ownsBackend = builder.ownsBackend;
    this.backendName =
        builder.backendName != null ? builder.backendName : backend.getClass().getSimpleName();
    this.manifests = new ManifestStore(backend, prefix + MANIFEST);
    var ledgerPath =
        builder.ledgerFile != null
            ? builder.ledgerFile.toAbsolutePath()
            : localCache.resolve("erasures.log");
    this.chains =
        List.of(
            new Chain(MEMORIES, localCache.resolve("memories.log")),
            new Chain(SESSIONS, localCache.resolve("sessions.log")),
            new Chain(ATTACHMENTS, localCache.resolve("attachments.log")),
            new Chain(ERASURES, ledgerPath));
    StoreDirectoryLock held = null;
    FileDocumentStore openedMemories = null;
    FileDocumentStore openedSessions = null;
    FileDocumentStore openedAttachments = null;
    FileErasureLedger openedLedger = null;
    try {
      Files.createDirectories(localCache);
      if (builder.lockLocalCache) {
        held = StoreDirectoryLock.acquire(localCache);
      }
      var started = System.nanoTime();
      var loaded = manifests.load();
      var current = loaded.manifest().isEmpty() ? null : descriptorNamedBy(loaded.manifest());
      var marker = readMarker();
      var restoring = current != null && localIsEmpty(marker);
      if (current == null) {
        if (marker.isPresent()) {
          throw new IllegalStateException(
              "the local copy at "
                  + localCache
                  + " committed generation "
                  + marker.getAsLong()
                  + " to an object-store floor under '"
                  + prefix
                  + "', and that prefix now holds no floor: the bucket or prefix changed, or the"
                  + " floor was deleted. Nothing was written. Point the server at the floor it"
                  + " wrote, or move the local copy aside to start a new floor from it.");
        }
        this.generation = -1;
      } else if (restoring) {
        restoreInto(current, chains);
        writeMarker(current.generation());
        this.generation = current.generation();
      } else {
        settle(current, marker);
        this.generation = current.generation();
      }
      this.etag = loaded.etag();
      this.restored = restoring;
      this.restoredGeneration = restoring ? current.generation() : -1;
      this.restoreMillis = restoring ? (System.nanoTime() - started) / 1_000_000 : -1;
      if (current != null) {
        this.lastVectorsGeneration = current.vectorsGeneration();
        loadRetained(current);
      }
      openedMemories = new FileDocumentStore(chains.get(0).file);
      openedSessions = new FileDocumentStore(chains.get(1).file);
      openedAttachments = new FileDocumentStore(chains.get(2).file);
      openedLedger = new FileErasureLedger(chains.get(3).file);
      chains.get(0).reader = openedMemories::readCommitted;
      chains.get(1).reader = openedSessions::readCommitted;
      chains.get(2).reader = openedAttachments::readCommitted;
      chains.get(3).reader = openedLedger::readCommitted;
    } catch (IOException e) {
      closeQuietly(openedMemories, openedSessions, openedAttachments, openedLedger, held);
      throw new UncheckedIOException(
          "cannot open the object-store floor under '" + prefix + "'", e);
    } catch (RuntimeException e) {
      closeQuietly(openedMemories, openedSessions, openedAttachments, openedLedger, held);
      throw e;
    }
    this.lock = held;
    this.memories = openedMemories;
    this.sessions = openedSessions;
    this.attachments = openedAttachments;
    this.ledgerLog = openedLedger;
    this.ledger = new ShippedLedger(openedLedger);
    if (restored) {
      LOG.log(
          System.Logger.Level.INFO,
          "object-store floor: restored generation {0} under ''{1}'' into {2} in {3} ms",
          restoredGeneration,
          prefix,
          localCache,
          restoreMillis);
    }
    if (!commitInterval.isZero() && !commitInterval.isNegative()) {
      committer =
          Executors.newSingleThreadScheduledExecutor(
              r -> {
                var thread = new Thread(r, "memory-object-store-floor");
                thread.setDaemon(true);
                return thread;
              });
      committer.scheduleWithFixedDelay(
          this::commitQuietly,
          commitInterval.toMillis(),
          commitInterval.toMillis(),
          TimeUnit.MILLISECONDS);
    } else {
      committer = null;
    }
  }

  // ------------------------------------------------------------------ DurableStorage

  @Override
  public DocumentStore documentStore() {
    return memories;
  }

  @Override
  public DocumentStore sessionStore() {
    return sessions;
  }

  @Override
  public DocumentStore attachmentStore() {
    return attachments;
  }

  @Override
  public ErasureLedger erasureLedger() {
    return ledger;
  }

  /**
   * The vector collection, in {@code <localCache>/vectors} and shipped to {@code
   * <keyPrefix>vectors/}, bound to the embedder's recipe when it declares its identity ({@link
   * VectorCollectionIndex#persistentIn(StorageBackend, String, Path, EmbeddingRecipe)}).
   *
   * @throws IllegalStateException if called twice
   */
  @Override
  public synchronized Optional<VectorIndex> vectorIndex(Embedder embedder) {
    Objects.requireNonNull(embedder, "embedder");
    if (vectors != null) {
      throw new IllegalStateException("the floor's vector index is already open");
    }
    var dimension = embedder.dimension();
    var root = localCache.resolve("vectors");
    vectors =
        embedder
            .identity()
            .map(
                id ->
                    VectorCollectionIndex.persistentIn(
                        backend, prefix + VECTORS, root, EmbeddingRecipes.of(id, dimension)))
            .orElseGet(
                () ->
                    VectorCollectionIndex.persistentIn(backend, prefix + VECTORS, root, dimension));
    return Optional.of(vectors);
  }

  /**
   * Commits, then removes from the bucket every generation, segment and vectors generation older
   * than the state just committed, and checks by listing that they are gone (#317). Run by every
   * erasure purge pass after the stores were compacted; see {@link ObjectStoreFloor}.
   *
   * @throws IllegalStateException if the vectors shipping does not catch up within {@link
   *     #VECTORS_WAIT}, or anything older is still listed afterwards
   * @throws UncheckedIOException if the bucket cannot be written or listed
   */
  @Override
  public synchronized void purgeHistory() {
    commit();
    var index = vectors;
    if (index != null) {
      awaitVectorsShipped(index.storedGeneration());
    }
    commit();
    var keep = retained.peekLast();
    if (keep == null) {
      return; // nothing was ever committed: nothing in the bucket to purge
    }
    try {
      var referenced = keep.segmentKeys();
      for (var key : backend.list(prefix + SEGMENTS)) {
        if (!referenced.contains(key)) {
          backend.delete(key);
        }
      }
      var keepKey = descriptorKey(keep.generation());
      for (var key : backend.list(prefix + GENERATIONS)) {
        if (!key.equals(keepKey)) {
          backend.delete(key);
        }
      }
      deleteVectorsBelow(keep.vectorsGeneration());
      retained.clear();
      retained.add(keep);
      var left = new ArrayList<String>();
      for (var key : backend.list(prefix + SEGMENTS)) {
        if (!referenced.contains(key)) {
          left.add(key);
        }
      }
      for (var key : backend.list(prefix + GENERATIONS)) {
        if (!key.equals(keepKey)) {
          left.add(key);
        }
      }
      for (var key : backend.list(prefix + VECTORS)) {
        var number = vectorsGenerationOf(key);
        if (number >= 0 && number < keep.vectorsGeneration()) {
          left.add(key);
        }
      }
      if (!left.isEmpty()) {
        throw new IllegalStateException(
            "the object-store floor under '"
                + prefix
                + "' still lists "
                + left.size()
                + " object(s) older than generation "
                + keep.generation()
                + " after the purge deleted them, e.g. "
                + left.getFirst()
                + "; they may hold erased data");
      }
    } catch (IOException e) {
      throw new UncheckedIOException(
          "cannot remove the history of the object-store floor under '" + prefix + "'", e);
    }
  }

  @Override
  public Map<String, String> describe() {
    var out = new LinkedHashMap<String, String>();
    out.put("backend", backendName);
    out.put("prefix", prefix);
    out.put("localCache", localCache.toString());
    out.put("generation", String.valueOf(currentGeneration()));
    out.put("generations", String.join(",", generations().stream().map(String::valueOf).toList()));
    out.put("retainGenerations", String.valueOf(retainGenerations));
    out.put("commitInterval", commitInterval.toString());
    out.put("restoredFromBucket", String.valueOf(restored));
    out.put("restoredGeneration", String.valueOf(restoredGeneration));
    out.put("restoreMillis", String.valueOf(restoreMillis));
    out.put("commits", String.valueOf(commits.get()));
    out.put("commitFailures", String.valueOf(commitFailures.get()));
    out.put("lastCommitError", lastCommitError.get());
    out.put("vectors", vectors == null ? "not on the floor" : "shipped to " + prefix + VECTORS);
    return java.util.Collections.unmodifiableMap(out);
  }

  /**
   * Stops the background commits and commits once more. The memory that holds the stores closes
   * them first ({@link DurableStorage}); this does not close them.
   */
  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    if (committer != null) {
      committer.shutdown();
      try {
        if (!committer.awaitTermination(60, TimeUnit.SECONDS)) {
          committer.shutdownNow();
        }
      } catch (InterruptedException e) {
        committer.shutdownNow();
        Thread.currentThread().interrupt();
      }
    }
    try {
      if (conflict == null) {
        synchronized (this) {
          commitNow();
        }
      }
    } finally {
      if (ownsBackend && backend instanceof Closeable closeable) {
        try {
          closeable.close();
        } catch (IOException e) {
          LOG.log(System.Logger.Level.WARNING, "cannot close the floor's backend", e);
        }
      }
      if (lock != null) {
        lock.close();
      }
    }
  }

  // ------------------------------------------------------------------ commits

  /**
   * Ships what the logs appended since the last commit and publishes it as a new generation; a
   * no-op when nothing changed.
   *
   * @return the generation now current, or -1 when nothing was ever committed
   * @throws UncheckedIOException if the bucket cannot be written; nothing is published and the next
   *     commit retries
   * @throws IllegalStateException if another writer has advanced the manifest (see {@link
   *     ObjectStoreFloor}); every later commit refuses too
   */
  public synchronized long commit() {
    if (closed) {
      throw new IllegalStateException("the object-store floor under '" + prefix + "' is closed");
    }
    return commitNow();
  }

  /** The generation the last commit published, or -1. */
  public synchronized long currentGeneration() {
    return generation;
  }

  /** The generations the bucket retains, oldest first: what {@link #restoreAt} can read. */
  public synchronized List<Long> generations() {
    return retained.stream().map(FloorDescriptor::generation).toList();
  }

  /**
   * The generations the floor under {@code keyPrefix} retains, oldest first, read from the bucket
   * without opening the floor (opening makes the caller its writer): what {@link #restoreAt} can
   * read. Empty when there is no floor.
   */
  public static List<Long> retainedGenerations(StorageBackend backend, String keyPrefix) {
    Objects.requireNonNull(backend, "backend");
    var prefix = VectorCollectionIndex.normalisePrefix(keyPrefix);
    try {
      var loaded = new ManifestStore(backend, prefix + MANIFEST).load();
      if (loaded.manifest().isEmpty()) {
        return List.of();
      }
      var current = loaded.manifest().generation();
      var out = new ArrayList<Long>();
      for (var key : backend.list(prefix + GENERATIONS)) {
        try {
          var number = Long.parseLong(key.substring((prefix + GENERATIONS).length()));
          if (number <= current) {
            out.add(number);
          }
        } catch (NumberFormatException notADescriptor) {
          // not one of ours
        }
      }
      out.sort(null);
      return List.copyOf(out);
    } catch (IOException e) {
      throw new UncheckedIOException("cannot list the floor under '" + prefix + "'", e);
    }
  }

  /** Whether opening restored the local copy from the bucket. */
  public boolean restored() {
    return restored;
  }

  /** How long the restore took, in milliseconds, or -1 when opening restored nothing. */
  public long restoreMillis() {
    return restoreMillis;
  }

  private long commitNow() {
    if (conflict != null) {
      throw new IllegalStateException(conflict.getMessage(), conflict);
    }
    var next = generation + 1;
    var proposed = new ArrayList<Chain>(chains.size());
    var uploads = new LinkedHashMap<String, byte[]>();
    var changed = generation < 0;
    for (var chain : chains) {
      var copy = chain.copy();
      changed |= advance(copy, next, uploads);
      proposed.add(copy);
    }
    var vectorsGeneration = vectorsCurrent();
    if (!changed && vectorsGeneration == lastVectorsGeneration) {
      return generation;
    }
    var descriptor =
        new FloorDescriptor(
            next, writer, vectorsGeneration, proposed.stream().map(Chain::describe).toList());
    try {
      for (var upload : uploads.entrySet()) {
        backend.put(upload.getKey(), upload.getValue());
      }
      var bytes = descriptor.encode();
      backend.put(descriptorKey(next), bytes);
      var entries = new TreeMap<String, Long>();
      for (var store : descriptor.stores()) {
        entries.put(store.name() + ".length", store.length());
      }
      entries.put("vectors", vectorsGeneration);
      var manifest =
          new StorageManifest(
              next, hex(sha256().digest(bytes)), entries, System.currentTimeMillis(), writer);
      var newEtag = manifests.compareAndPut(manifest, etag);
      if (newEtag == null) {
        conflict =
            new ManifestConflictException(
                "another writer advanced the object-store floor under '"
                    + prefix
                    + "' past generation "
                    + generation
                    + "; this one stops committing (one writer per prefix)");
        throw new IllegalStateException(conflict.getMessage(), conflict);
      }
      etag = newEtag;
    } catch (IOException e) {
      throw new UncheckedIOException(
          "cannot commit generation " + next + " of the object-store floor under '" + prefix + "'",
          e);
    }
    generation = next;
    lastVectorsGeneration = vectorsGeneration;
    for (var i = 0; i < chains.size(); i++) {
      chains.get(i).adopt(proposed.get(i));
    }
    commits.incrementAndGet();
    try {
      writeMarker(next);
    } catch (IOException e) {
      // The bucket is right; the marker only settles a later disagreement. Logged, not fatal.
      LOG.log(System.Logger.Level.WARNING, "cannot write the floor's local marker", e);
    }
    retained.addLast(descriptor);
    try {
      pruneRetained();
      if (!orphansCollected) {
        // After the first commit this process won: the manifest was where this writer left it, so
        // anything newer in the bucket was written by a commit that never landed.
        collectOrphans();
        orphansCollected = true;
      }
    } catch (IOException e) {
      LOG.log(System.Logger.Level.WARNING, "cannot prune the object-store floor's history", e);
    }
    return next;
  }

  private synchronized void commitQuietly() {
    try {
      commitNow();
    } catch (RuntimeException e) {
      commitFailures.incrementAndGet();
      lastCommitError.set(String.valueOf(e.getMessage()));
      LOG.log(System.Logger.Level.WARNING, "object-store floor commit failed", e);
    }
  }

  /**
   * Extends {@code chain} with what its log appended, starting a new chain at {@code next} when the
   * log was rewritten (or the chain never began). Records the segments to upload.
   *
   * @return whether the chain changed
   */
  private boolean advance(Chain chain, long next, Map<String, byte[]> uploads) {
    var rebase = chain.base < 0;
    var from = chain.length;
    var seen = chain.compactions;
    var parts = new ArrayList<FileDocumentStore.LogRead>();
    while (true) {
      var read = chain.reader.read(from, seen, MAX_SEGMENT_BYTES);
      if (read.offset() == 0 && from > 0) {
        if (!parts.isEmpty()) {
          // Rewritten between two reads of this commit: start the whole read again.
          parts.clear();
        }
        rebase = true;
      }
      parts.add(read);
      if (!read.truncated()) {
        break;
      }
      from = read.offset() + read.bytes().length;
      seen = read.compactions();
    }
    if (rebase) {
      chain.base = next;
      chain.segments = List.of();
      chain.length = 0;
      chain.digest = sha256();
    }
    var segments = new ArrayList<>(chain.segments);
    var changed = rebase;
    for (var read : parts) {
      chain.compactions = read.compactions();
      var bytes = read.bytes();
      if (bytes.length == 0) {
        continue;
      }
      var key =
          prefix
              + SEGMENTS
              + chain.name
              + "/"
              + writer
              + "-"
              + chain.base
              + "/"
              + String.format("%020d", chain.length);
      uploads.put(key, bytes);
      segments.add(
          new FloorDescriptor.Segment(
              key, chain.length, bytes.length, hex(sha256().digest(bytes))));
      chain.digest.update(bytes);
      chain.length += bytes.length;
      changed = true;
    }
    chain.segments = List.copyOf(segments);
    return changed;
  }

  // ------------------------------------------------------------------ restore and settle

  /**
   * Materialises the logs of retained generation {@code generation} into {@code target}, which must
   * be empty or absent, for a point-in-time read: records, sessions and attachments as they were at
   * that generation, and the erasure ledger as it is <em>now</em> (the newest generation's). The
   * ledger is the restore guard: a memory opened over the result re-erases every segment erased
   * since, so an older generation can never bring an erased subject back. Nothing in the bucket is
   * written.
   *
   * @return the restored generation's descriptor facts: {@code generation}, {@code vectors} (the
   *     vectors generation recorded with it, which the bucket may no longer hold) and {@code
   *     restoreMillis}
   * @throws IllegalArgumentException if the bucket does not retain {@code generation}
   * @throws IllegalStateException if {@code target} is not empty
   */
  public static Map<String, String> restoreAt(
      StorageBackend backend, String keyPrefix, long generation, Path target) {
    Objects.requireNonNull(backend, "backend");
    Objects.requireNonNull(target, "target");
    var prefix = VectorCollectionIndex.normalisePrefix(keyPrefix);
    var started = System.nanoTime();
    try {
      if (Files.isDirectory(target)) {
        try (var entries = Files.list(target)) {
          if (entries.findAny().isPresent()) {
            throw new IllegalStateException(
                target + " is not empty; a point-in-time restore writes only into an empty one");
          }
        }
      }
      Files.createDirectories(target);
      var loaded = new ManifestStore(backend, prefix + MANIFEST).load();
      if (loaded.manifest().isEmpty()) {
        throw new IllegalArgumentException("no object-store floor under '" + prefix + "'");
      }
      var bytes = backend.get(prefix + GENERATIONS + String.format("%020d", generation));
      if (bytes == null) {
        throw new IllegalArgumentException(
            "the floor under '"
                + prefix
                + "' does not retain generation "
                + generation
                + " (an erasure purge or the retention window removed it)");
      }
      var at = FloorDescriptor.decode(bytes);
      var newest = readDescriptor(backend, prefix, loaded.manifest());
      var chains =
          List.of(
              new Chain(MEMORIES, target.resolve("memories.log")),
              new Chain(SESSIONS, target.resolve("sessions.log")),
              new Chain(ATTACHMENTS, target.resolve("attachments.log")));
      restoreInto(backend, at, chains);
      restoreInto(backend, newest, List.of(new Chain(ERASURES, target.resolve("erasures.log"))));
      var out = new LinkedHashMap<String, String>();
      out.put("generation", String.valueOf(at.generation()));
      out.put("vectors", String.valueOf(at.vectorsGeneration()));
      out.put("ledgerGeneration", String.valueOf(newest.generation()));
      out.put("restoreMillis", String.valueOf((System.nanoTime() - started) / 1_000_000));
      return java.util.Collections.unmodifiableMap(out);
    } catch (IOException e) {
      throw new UncheckedIOException("cannot restore generation " + generation, e);
    }
  }

  private void restoreInto(FloorDescriptor descriptor, List<Chain> into) throws IOException {
    restoreInto(backend, descriptor, into);
  }

  /** Writes each chain's log from {@code descriptor}'s segments, verifying every hash. */
  private static void restoreInto(
      StorageBackend backend, FloorDescriptor descriptor, List<Chain> into) throws IOException {
    for (var chain : into) {
      var store = descriptor.store(chain.name);
      if (store == null) {
        throw new IOException(
            "generation " + descriptor.generation() + " has no log named " + chain.name);
      }
      var out = new ByteArrayOutputStream((int) Math.min(store.length(), Integer.MAX_VALUE - 8));
      var whole = sha256();
      for (var segment : store.segments()) {
        var bytes = backend.get(segment.key());
        if (bytes == null) {
          throw new IOException(
              "generation "
                  + descriptor.generation()
                  + " names segment "
                  + segment.key()
                  + ", which the bucket does not hold");
        }
        if (bytes.length != segment.length()
            || !hex(sha256().digest(bytes)).equals(segment.sha256())) {
          throw new IOException("segment " + segment.key() + " does not match its recorded hash");
        }
        whole.update(bytes);
        out.write(bytes);
      }
      if (!hex(cloneDigest(whole).digest()).equals(store.sha256())) {
        throw new IOException(
            "the "
                + chain.name
                + " log of generation "
                + descriptor.generation()
                + " fails its hash");
      }
      var parent = chain.file.toAbsolutePath().getParent();
      if (parent != null) {
        Files.createDirectories(parent);
      }
      var tmp = chain.file.resolveSibling(chain.file.getFileName() + ".restore");
      Files.write(tmp, out.toByteArray());
      try (var channel =
          java.nio.channels.FileChannel.open(tmp, java.nio.file.StandardOpenOption.WRITE)) {
        channel.force(true);
      }
      Files.move(
          tmp, chain.file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
      chain.base = store.segments().isEmpty() ? descriptor.generation() : baseOf(store);
      chain.segments = store.segments();
      chain.length = store.length();
      chain.digest = whole;
      chain.compactions = 0;
    }
  }

  /**
   * Settles a non-empty local copy against the bucket's current generation: each log whose first
   * bytes are exactly the bucket's continues its chain; a log that differs is the newer state when
   * this directory committed the bucket's current generation (it was compacted since, by an erasure
   * purge that did not reach the bucket), and is shipped whole at the next commit. Anything else is
   * refused.
   */
  private void settle(FloorDescriptor current, java.util.OptionalLong marker) throws IOException {
    var diverged = new ArrayList<String>();
    for (var chain : chains) {
      var store = current.store(chain.name);
      if (store == null) {
        diverged.add(chain.name);
        continue;
      }
      var digest = prefixDigest(chain.file, store.length());
      if (digest != null && hex(cloneDigest(digest).digest()).equals(store.sha256())) {
        chain.base = store.segments().isEmpty() ? current.generation() : baseOf(store);
        chain.segments = store.segments();
        chain.length = store.length();
        chain.digest = digest;
        chain.compactions = 0;
      } else {
        diverged.add(chain.name);
      }
    }
    if (diverged.isEmpty()) {
      return;
    }
    if (marker.isPresent() && marker.getAsLong() >= current.generation()) {
      // This directory wrote the bucket's current generation and has moved on since: its logs are
      // the newer state. They start new chains at the next commit (base stays -1).
      LOG.log(
          System.Logger.Level.INFO,
          "object-store floor under ''{0}'': local {1} differ(s) from generation {2}, which this"
              + " directory committed; shipping them whole at the next commit",
          prefix,
          diverged,
          current.generation());
      return;
    }
    throw new IllegalStateException(
        "the local copy at "
            + localCache
            + " and the object-store floor under '"
            + prefix
            + "' (generation "
            + current.generation()
            + ") disagree on "
            + diverged
            + ", and this directory "
            + (marker.isPresent()
                ? "last committed generation " + marker.getAsLong()
                : "never committed to that floor")
            + ". Nothing was written. Move the local copy aside to restore from the floor, or"
            + " point the server at the floor this copy belongs to.");
  }

  /** The digest of {@code file}'s first {@code length} bytes, or {@code null} if it is shorter. */
  private static MessageDigest prefixDigest(Path file, long length) throws IOException {
    var digest = sha256();
    if (length == 0) {
      return digest;
    }
    if (!Files.exists(file) || Files.size(file) < length) {
      return null;
    }
    try (var in = Files.newInputStream(file)) {
      var buffer = new byte[1 << 16];
      var left = length;
      while (left > 0) {
        var read = in.read(buffer, 0, (int) Math.min(buffer.length, left));
        if (read < 0) {
          return null;
        }
        digest.update(buffer, 0, read);
        left -= read;
      }
    }
    return digest;
  }

  /** The chain base a store's segments were written under, read off the first segment's key. */
  private static long baseOf(FloorDescriptor.Store store) {
    var key = store.segments().getFirst().key();
    var parts = key.split("/");
    var chainDir = parts[parts.length - 2];
    return Long.parseLong(chainDir.substring(chainDir.lastIndexOf('-') + 1));
  }

  private boolean localIsEmpty(java.util.OptionalLong marker) throws IOException {
    if (marker.isPresent()) {
      return false;
    }
    for (var chain : chains) {
      if (Files.exists(chain.file) && Files.size(chain.file) > 0) {
        return false;
      }
    }
    return !VectorCollectionIndex.holdsCollection(localCache.resolve("vectors"));
  }

  private FloorDescriptor descriptorNamedBy(StorageManifest manifest) throws IOException {
    return readDescriptor(backend, prefix, manifest);
  }

  private static FloorDescriptor readDescriptor(
      StorageBackend backend, String prefix, StorageManifest manifest) throws IOException {
    var key = prefix + GENERATIONS + String.format("%020d", manifest.generation());
    var bytes = backend.get(key);
    if (bytes == null) {
      throw new IOException(
          "the floor's manifest names generation "
              + manifest.generation()
              + " but "
              + key
              + " is missing");
    }
    if (!hex(sha256().digest(bytes)).equals(manifest.contentHash())) {
      throw new IOException(
          "the descriptor of generation " + manifest.generation() + " does not match the manifest");
    }
    return FloorDescriptor.decode(bytes);
  }

  /** Reads the retained descriptors (up to the window, ending at {@code current}). */
  private void loadRetained(FloorDescriptor current) throws IOException {
    var numbers = new ArrayList<Long>();
    for (var key : backend.list(prefix + GENERATIONS)) {
      var number = descriptorNumber(key);
      if (number >= 0 && number < current.generation()) {
        numbers.add(number);
      }
    }
    numbers.sort(null);
    var from = Math.max(0, numbers.size() - (retainGenerations - 1));
    for (var number : numbers.subList(from, numbers.size())) {
      var bytes = backend.get(descriptorKey(number));
      if (bytes != null) {
        retained.addLast(FloorDescriptor.decode(bytes));
      }
    }
    retained.addLast(current);
  }

  // ------------------------------------------------------------------ pruning

  /** Drops generations beyond the window, deleting what only they referenced. */
  private void pruneRetained() throws IOException {
    var dropped = new ArrayList<FloorDescriptor>();
    while (retained.size() > retainGenerations) {
      dropped.add(retained.removeFirst());
    }
    if (dropped.isEmpty()) {
      return;
    }
    var referenced = new HashSet<String>();
    var oldestVectors = Long.MAX_VALUE;
    for (var kept : retained) {
      referenced.addAll(kept.segmentKeys());
      if (kept.vectorsGeneration() >= 0) {
        oldestVectors = Math.min(oldestVectors, kept.vectorsGeneration());
      }
    }
    for (var drop : dropped) {
      backend.delete(descriptorKey(drop.generation()));
      for (var key : drop.segmentKeys()) {
        if (!referenced.contains(key)) {
          backend.delete(key);
        }
      }
    }
    if (oldestVectors != Long.MAX_VALUE) {
      deleteVectorsBelow(oldestVectors);
    }
  }

  /**
   * Deletes descriptors newer than the current generation and segments no retained generation
   * references: what commits that never landed left behind.
   */
  private void collectOrphans() throws IOException {
    var keep = new HashSet<String>();
    for (var kept : retained) {
      keep.addAll(kept.segmentKeys());
      keep.add(descriptorKey(kept.generation()));
    }
    for (var key : backend.list(prefix + GENERATIONS)) {
      if (!keep.contains(key)) {
        backend.delete(key);
      }
    }
    for (var key : backend.list(prefix + SEGMENTS)) {
      if (!keep.contains(key)) {
        backend.delete(key);
      }
    }
  }

  private void deleteVectorsBelow(long oldest) throws IOException {
    if (oldest <= 0) {
      return;
    }
    for (var key : backend.list(prefix + VECTORS + FileFormat.GENERATION_DIR_PREFIX)) {
      var number = vectorsGenerationOf(key);
      if (number >= 0 && number < oldest) {
        backend.delete(key);
      }
    }
  }

  /** The vectors generation a {@code vectors/gen-N/...} key belongs to, or -1. */
  private long vectorsGenerationOf(String key) {
    var base = prefix + VECTORS;
    if (!key.startsWith(base + FileFormat.GENERATION_DIR_PREFIX)) {
      return -1;
    }
    var rest = key.substring(base.length());
    var slash = rest.indexOf('/');
    if (slash < 0) {
      return -1;
    }
    try {
      return FileFormat.parseGenerationDirName(rest.substring(0, slash));
    } catch (RuntimeException notAGeneration) {
      return -1;
    }
  }

  /** The bucket's vectors {@code CURRENT}, or -1 when nothing has been shipped. */
  private long vectorsCurrent() {
    try {
      var bytes = backend.get(prefix + VECTORS + FileFormat.CURRENT_FILE);
      if (bytes == null || bytes.length < Long.BYTES) {
        return -1;
      }
      return ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getLong();
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read the floor's vectors CURRENT", e);
    }
  }

  private void awaitVectorsShipped(long target) {
    var deadline = System.nanoTime() + vectorsWait.toNanos();
    while (vectorsCurrent() < target) {
      if (System.nanoTime() >= deadline) {
        throw new IllegalStateException(
            "vectors' shipping did not bring generation "
                + target
                + " to the object-store floor under '"
                + prefix
                + "' within "
                + vectorsWait
                + "; older vectors generations there may still hold erased documents");
      }
      try {
        Thread.sleep(50);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("interrupted waiting for vectors' shipping", e);
      }
    }
  }

  // ------------------------------------------------------------------ helpers

  private String descriptorKey(long number) {
    return prefix + GENERATIONS + String.format("%020d", number);
  }

  private long descriptorNumber(String key) {
    var base = prefix + GENERATIONS;
    if (!key.startsWith(base)) {
      return -1;
    }
    try {
      return Long.parseLong(key.substring(base.length()));
    } catch (NumberFormatException notOurs) {
      return -1;
    }
  }

  private java.util.OptionalLong readMarker() throws IOException {
    var file = localCache.resolve(MARKER);
    if (!Files.isRegularFile(file)) {
      return java.util.OptionalLong.empty();
    }
    var text = Files.readString(file, StandardCharsets.UTF_8).trim();
    try {
      return java.util.OptionalLong.of(Long.parseLong(text));
    } catch (NumberFormatException e) {
      throw new IOException("unreadable floor marker " + file + ": '" + text + "'", e);
    }
  }

  private void writeMarker(long number) throws IOException {
    var file = localCache.resolve(MARKER);
    var tmp = localCache.resolve(MARKER + ".tmp");
    Files.writeString(tmp, number + "\n", StandardCharsets.UTF_8);
    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
  }

  private static MessageDigest sha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is required of every Java platform", e);
    }
  }

  private static MessageDigest cloneDigest(MessageDigest digest) {
    try {
      return (MessageDigest) digest.clone();
    } catch (CloneNotSupportedException e) {
      throw new IllegalStateException("SHA-256 digests are cloneable on every JDK", e);
    }
  }

  private static String hex(byte[] bytes) {
    return HexFormat.of().formatHex(bytes);
  }

  private static void closeQuietly(AutoCloseable... resources) {
    for (var resource : resources) {
      if (resource == null) {
        continue;
      }
      try {
        resource.close();
      } catch (Exception ignored) {
        // Already failing to open; the original failure is the one reported.
      }
    }
  }

  /**
   * The ledger, committing the floor on every record so "durable on return" holds in the bucket as
   * well as on the local disk.
   */
  private final class ShippedLedger implements ErasureLedger {
    private final FileErasureLedger local;

    ShippedLedger(FileErasureLedger local) {
      this.local = local;
    }

    @Override
    public void record(ErasureCertificate certificate) {
      local.record(certificate);
      try {
        commit();
      } catch (RuntimeException e) {
        throw new UncheckedIOException(
            new IOException(
                "the erasure was recorded in the local ledger but could not be committed to the"
                    + " object-store floor under '"
                    + prefix
                    + "'",
                e));
      }
    }

    @Override
    public List<ErasureCertificate> entries() {
      return local.entries();
    }

    @Override
    public void close() {
      local.close();
    }
  }

  /** Test seam: the log names a generation holds, in order. */
  static List<String> logNames() {
    return List.of(MEMORIES, SESSIONS, ATTACHMENTS, ERASURES);
  }

  /** Test seam: every key this floor references in its newest generation. */
  synchronized Set<String> referencedKeys() {
    var newest = retained.peekLast();
    return newest == null ? Set.of() : newest.segmentKeys();
  }
}
