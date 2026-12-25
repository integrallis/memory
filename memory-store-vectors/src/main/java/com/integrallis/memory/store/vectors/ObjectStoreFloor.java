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
 *       point</b>: a generation exists when, and only when, the manifest names it. The manifest's
 *       {@code writer} is the commit <em>attempt</em> that wrote it (the writer's id and the
 *       attempt's number) and its content hash is the SHA-256 of that attempt's descriptor.
 *   <li>{@code generations/<20-digit generation>-<attempt>}: the {@link FloorDescriptor} of an
 *       attempt, written before the conditional put. Unique per attempt, so nothing written before
 *       a conditional put is ever overwritten, by a retry or by another writer. Restore follows the
 *       manifest's attempt to its descriptor, and each descriptor names the one before it ({@code
 *       previous}), so older generations are found by following the chain, never by listing.
 *   <li>{@code segments/<log>/<attempt>/<20-digit offset>}: immutable byte ranges of each log, also
 *       unique per attempt. A log is append-only between compactions, so each commit ships only the
 *       bytes appended since the last one, and a generation is the list of segments whose
 *       concatenation is the log. A compaction rewrites the log, and the next commit starts a new
 *       chain with the whole rewritten log.
 *   <li>{@code vectors/}: the vector collection, as vectors' {@code GenerationShippingSubscriber}
 *       ships it ({@code gen-N/*}, then {@code CURRENT}) plus its {@code recipe.json}; each
 *       descriptor records the vectors {@code CURRENT} at its commit, a restore hydrates exactly
 *       that generation, and pruning keeps it while a retained descriptor names it.
 * </ul>
 *
 * <h2>The outcome of a conditional put</h2>
 *
 * <p>A put that succeeds is committed. A put that fails, throws (a timeout, possibly after the
 * store applied it), answers 412 to a retry of a put it had already applied, or is applied late (a
 * request the client gave up on), is resolved by reading the manifest back. The writer's id is kept
 * in the local marker, so it survives a restart, and every attempt key starts with it: a manifest
 * naming <em>any</em> attempt by this writer is this writer's own commit, and the floor re-reads
 * that generation's descriptor and continues from it; an unchanged manifest means nothing landed,
 * and the next attempt uses new keys; only an attempt by another writer fences. An attempt's
 * objects are collected only after a later conditional put of this writer has succeeded, when the
 * attempt's own put (expecting an older etag) can no longer land.
 *
 * <h2>Opening over a local copy</h2>
 *
 * <p>Every compaction writes the log's next <em>incarnation</em> number and a random id as its
 * first record ({@code FileDocumentStore.incarnation}), so within one incarnation a log only ever
 * grows, and a compacted log is never a prefix of the log it replaced. Each local log is compared
 * with the bucket's current generation by incarnation first: the same incarnation and longer,
 * continue; the same incarnation and a strict prefix (a wiped directory, a tail a power cut never
 * wrote), the missing bytes come back from the bucket; a later local incarnation (a compaction not
 * shipped yet), shipped whole; an earlier local incarnation (the local copy is older than the
 * bucket), replaced by the bucket's; the same incarnation with different bytes, refused, with
 * nothing written. No local bookkeeping decides any of this, so a crash at any point of a
 * compaction (before or after its rename, before its directory sync) cannot make a compacted-away
 * record look like a lost tail.
 *
 * <p>Restored bytes can still hold a record an erasure removed after they were committed (an
 * erasure whose deletion never reached the bucket). The erasure ledger is forced on every write and
 * never restored over a newer local copy, and the memory built over these stores re-applies it
 * before it serves a read (memory-facade's restore guard, run by {@code Memory} on build and by
 * memory-server before it accepts a request), so such a record is never served.
 *
 * <h2>When the floor commits, and how far behind it may be</h2>
 *
 * <p>Group commit every {@link Builder#commitInterval} (one second unless set) on the floor's
 * commit thread; with no interval, a failed commit is retried there with backoff (one second,
 * doubling to thirty) so the floor catches up without being asked. {@link #commit()}, {@link
 * #purgeHistory()} and {@link #close()} commit on the caller's thread; every commit holds the
 * floor's lock. Every {@link ErasureLedger#record} asks the commit thread to commit and waits for
 * it at most {@link Builder#ledgerCommitWait} (five seconds unless set), never on the lock
 * directly: the erasure is forced locally at once and is in the bucket when the call returns unless
 * the bucket is down or an upload is ahead of it, which {@link #describe()} reports as {@code
 * erasureLedger=pending}. {@link #lag()} is the age of the oldest write the bucket does not hold
 * yet; every failing commit logs it at WARNING, and memory-server turns a lag beyond {@code
 * memory.server.storage.max-lag} into readiness DOWN.
 *
 * <h2>Single writer</h2>
 *
 * <p>One process writes a prefix. The local directory is locked ({@link StoreDirectoryLock}); a
 * second writer on another machine is refused at its first commit, when the manifest it reads back
 * names another writer's attempt ({@link ManifestConflictException}), and the floor then refuses
 * every later commit. A losing writer's objects carry its own attempt ids and are never read.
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
  private final Duration ledgerCommitWait;
  private final int retainGenerations;
  private final boolean incrementalVectors;
  private final boolean groupVectorCommits;
  private final Duration vectorsWait;
  private final boolean ownsBackend;
  private final String backendName;

  /** This directory's writer id, kept in the marker across restarts. */
  private final String writer;

  /** Unique per open, so attempt keys never repeat across restarts of one writer. */
  private final String session = UUID.randomUUID().toString();

  private final AtomicLong attempts = new AtomicLong();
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
  private final long vectorsGenerationAtOpen;
  private final long vectorsPublishedAtOpen;

  private final Object markerLock = new Object();

  private volatile VectorCollectionIndex vectors;
  private String etag;
  private volatile long generation;

  /** The retained generations, published for readers that must not wait on a commit. */
  private volatile List<Long> retainedSnapshot = List.of();

  private String currentDescriptorKey = "";
  private long lastVectorsGeneration = -1;

  /** The attempt the bucket's manifest named when this directory last saw it (open or commit). */
  private volatile String head = "";

  /**
   * Every attempt this process made whose outcome is not settled, in the marker until a commit of
   * this process lands: any of them may still land late (#455 review 4: keeping only the latest
   * forgot an earlier one, whose late landing then looked like another writer's).
   */
  private final Set<String> unresolved =
      java.util.Collections.synchronizedSet(new java.util.LinkedHashSet<>());

  /**
   * An attempt a previous process of this directory had in flight when it stopped (from the
   * marker), which may still land late; it counts as this process's own until a commit of this
   * process lands, after which its put (expecting an older etag) can no longer.
   */
  private volatile Set<String> inheritedAttempts = Set.of();

  /** Whether attempts since the last collection may have left objects behind. */
  private boolean orphansPossible = true;

  private volatile ManifestConflictException conflict;
  private volatile boolean closed;

  /** When the oldest write no commit has taken up yet was appended; 0 when there is none. */
  private volatile long unshippedSince;

  /** When the oldest write the commit in flight carries was appended; 0 when none is in flight. */
  private volatile long inFlightSince;

  private long retryDelayMillis = 1_000;
  private final boolean retryWithBackoff;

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
    private Duration ledgerCommitWait = Duration.ofSeconds(5);
    private int retainGenerations = 2;
    private boolean incrementalVectors;
    private boolean groupVectorCommits;
    private Path ledgerFile;
    private boolean lockLocalCache = true;
    private boolean ownsBackend;
    private String backendName;
    private boolean retryWithBackoff = true;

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

    /**
     * How long an erasure-ledger write waits for its commit to reach the bucket before it returns
     * with the commit still pending (five seconds unless set).
     */
    public Builder ledgerCommitWait(Duration wait) {
      this.ledgerCommitWait = Objects.requireNonNull(wait, "wait");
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

    /**
     * Reuse immutable vector chunks, retaining generations according to this floor's descriptors.
     * Off by default. Requires a new empty prefix or an existing incremental store; it does not
     * migrate a legacy store. Local generation rewriting is unchanged.
     */
    public Builder incrementalVectors(boolean enabled) {
      this.incrementalVectors = enabled;
      return this;
    }

    /**
     * Group locally durable vector writes at this floor's commit boundary; off by default. Search
     * sees the local log immediately; a floor descriptor is published only after its checkpoint
     * ships. The initial nonempty commit and the log size threshold can also fold a generation.
     * Works with either shipping format and does not change the remote recovery format.
     */
    public Builder groupVectorCommits(boolean enabled) {
      this.groupVectorCommits = enabled;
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

    /** Whether closing the floor or failing to open closes a {@link Closeable} backend. */
    public Builder ownsBackend(boolean owns) {
      this.ownsBackend = owns;
      return this;
    }

    /** Test seam: whether a failed commit is retried with backoff when there is no interval. */
    Builder retryWithBackoff(boolean retry) {
      this.retryWithBackoff = retry;
      return this;
    }

    /** The backend's name in {@link ObjectStoreFloor#describe()}; its class name unless set. */
    public Builder backendName(String name) {
      this.backendName = Objects.requireNonNull(name, "name");
      return this;
    }

    /**
     * Opens the floor: settles every local log against the bucket (see {@link ObjectStoreFloor}),
     * then opens the logs.
     *
     * @throws IllegalStateException if the local copy and the bucket disagree in a way that cannot
     *     be settled without losing data
     */
    public ObjectStoreFloor open() {
      try {
        return new ObjectStoreFloor(this);
      } catch (RuntimeException | Error failure) {
        if (ownsBackend && backend instanceof Closeable closeable) {
          try {
            closeable.close();
          } catch (Exception cleanupFailure) {
            failure.addSuppressed(cleanupFailure);
          }
        }
        throw failure;
      }
    }
  }

  /** One log's shipping state: the chain of segments the last commit published. */
  private static final class Chain {
    final String name;
    final Path file;
    LogReader reader;
    boolean started;
    List<FloorDescriptor.Segment> segments = List.of();
    long length;
    MessageDigest digest = sha256();
    long compactions;
    long incarnation;
    java.util.function.LongSupplier liveIncarnation = () -> 0;

    Chain(String name, Path file) {
      this.name = name;
      this.file = file;
    }

    /** What the chain will be if the commit being prepared lands. */
    Chain copy() {
      var copy = new Chain(name, file);
      copy.reader = reader;
      copy.started = started;
      copy.segments = segments;
      copy.length = length;
      copy.digest = cloneDigest(digest);
      copy.compactions = compactions;
      copy.incarnation = incarnation;
      copy.liveIncarnation = liveIncarnation;
      return copy;
    }

    void adopt(Chain next) {
      started = next.started;
      segments = next.segments;
      length = next.length;
      digest = next.digest;
      compactions = next.compactions;
      incarnation = next.incarnation;
    }

    void continueFrom(FloorDescriptor.Store store, MessageDigest digestOfLog, long compactions) {
      started = true;
      segments = store.segments();
      length = store.length();
      digest = digestOfLog;
      this.compactions = compactions;
      incarnation = store.incarnation();
    }

    /** Ships the whole log at the next commit, as a new chain. */
    void restart() {
      started = false;
      segments = List.of();
      length = 0;
      digest = sha256();
    }

    FloorDescriptor.Store describe() {
      return new FloorDescriptor.Store(
          name, length, hex(cloneDigest(digest).digest()), segments, incarnation);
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
    this.ledgerCommitWait = builder.ledgerCommitWait;
    this.retryWithBackoff = builder.retryWithBackoff;
    this.retainGenerations = builder.retainGenerations;
    this.incrementalVectors = builder.incrementalVectors;
    this.groupVectorCommits = builder.groupVectorCommits;
    VectorCollectionIndex.verifyShippingMode(backend, prefix + VECTORS, incrementalVectors);
    this.vectorsWait = VECTORS_WAIT;
    this.ownsBackend = builder.ownsBackend;
    this.backendName =
        builder.backendName != null ? builder.backendName : backend.getClass().getSimpleName();
    this.manifests = new ManifestStore(backend, prefix + MANIFEST);
    String writerId;
    try {
      Files.createDirectories(localCache);
      writerId = readMarker(localCache).writer();
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read the floor's marker in " + localCache, e);
    }
    this.writer = writerId != null ? writerId : UUID.randomUUID().toString();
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
      var marker = readMarker(localCache);
      var restoredLogs = false;
      if (current == null) {
        if (marker.generation() >= 0) {
          throw new IllegalStateException(
              "the local copy at "
                  + localCache
                  + " committed generation "
                  + marker.generation()
                  + " to an object-store floor under '"
                  + prefix
                  + "', and that prefix now holds no floor: the bucket or prefix changed, or the"
                  + " floor was deleted. Nothing was written. Point the server at the floor it"
                  + " wrote, or move the local copy aside to start a new floor from it.");
        }
        this.generation = -1;
        // An attempt a previous process had in flight against an empty bucket may still land.
        var inherited = new java.util.TreeSet<>(marker.inherited());
        inherited.addAll(marker.pending());
        this.inheritedAttempts = Set.copyOf(inherited);
        writeMarker(-1);
      } else {
        restoredLogs = settle(current, marker);
        this.generation = current.generation();
        this.head = current.writer();
        var inherited = new java.util.TreeSet<>(marker.inherited());
        inherited.addAll(marker.pending());
        if (!inherited.contains(current.writer())) {
          this.inheritedAttempts = Set.copyOf(inherited);
        }
        this.currentDescriptorKey = descriptorKey(current);
        writeMarker(current.generation());
      }
      this.etag = loaded.etag();
      this.restored = restoredLogs;
      this.restoredGeneration = restoredLogs ? current.generation() : -1;
      this.restoreMillis = restoredLogs ? (System.nanoTime() - started) / 1_000_000 : -1;
      this.vectorsGenerationAtOpen = current == null ? -1 : current.vectorsGeneration();
      this.vectorsPublishedAtOpen =
          com.integrallis.vectors.db.GenerationSync.currentGeneration(backend, prefix + VECTORS);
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
      chains.get(0).liveIncarnation = openedMemories::incarnation;
      chains.get(1).liveIncarnation = openedSessions::incarnation;
      chains.get(2).liveIncarnation = openedAttachments::incarnation;
      openedMemories.onAppend(this::appended);
      openedSessions.onAppend(this::appended);
      openedAttachments.onAppend(this::appended);
      openedLedger.onAppend(this::appended);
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
    committer =
        Executors.newSingleThreadScheduledExecutor(
            r -> {
              var thread = new Thread(r, "memory-object-store-floor");
              thread.setDaemon(true);
              return thread;
            });
    if (!commitInterval.isZero() && !commitInterval.isNegative()) {
      committer.scheduleWithFixedDelay(
          this::commitQuietly,
          commitInterval.toMillis(),
          commitInterval.toMillis(),
          TimeUnit.MILLISECONDS);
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
   * VectorCollectionIndex#persistentIn(StorageBackend, String, Path, EmbeddingRecipe, long)}). An
   * empty local collection is hydrated at the vectors generation the floor's current descriptor
   * records, so the vectors come back at the same commit as the logs.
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
    var at = vectorsGenerationAtOpen;
    vectors =
        embedder
            .identity()
            .map(
                id -> {
                  var recipe = EmbeddingRecipes.of(id, dimension);
                  if (!incrementalVectors && !groupVectorCommits) {
                    return VectorCollectionIndex.persistentIn(
                        backend, prefix + VECTORS, root, recipe, at);
                  }
                  return VectorCollectionIndex.persistentIn(
                      backend,
                      prefix + VECTORS,
                      root,
                      recipe,
                      at,
                      incrementalVectors,
                      groupVectorCommits);
                })
            .orElseGet(
                () -> {
                  if (!incrementalVectors && !groupVectorCommits) {
                    return VectorCollectionIndex.persistentIn(
                        backend, prefix + VECTORS, root, dimension, at);
                  }
                  return VectorCollectionIndex.persistentIn(
                      backend,
                      prefix + VECTORS,
                      root,
                      dimension,
                      at,
                      incrementalVectors,
                      groupVectorCommits);
                });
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
      var keepKey = descriptorKey(keep);
      for (var key : backend.list(prefix + SEGMENTS)) {
        if (!referenced.contains(key)) {
          backend.delete(key);
        }
      }
      for (var key : backend.list(prefix + GENERATIONS)) {
        if (!key.equals(keepKey)) {
          backend.delete(key);
        }
      }
      deleteVectorsBelow(keep.vectorsGeneration());
      retained.clear();
      retained.add(keep);
      publishRetained();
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
    out.put("vectorShipping", incrementalVectors ? "incremental" : "full");
    out.put("vectorCommit", groupVectorCommits ? "grouped" : "each-write");
    out.put("commitInterval", commitInterval.toString());
    out.put("restoredFromBucket", String.valueOf(restored));
    out.put("restoredGeneration", String.valueOf(restoredGeneration));
    out.put("restoreMillis", String.valueOf(restoreMillis));
    out.put("commits", String.valueOf(commits.get()));
    out.put("commitFailures", String.valueOf(commitFailures.get()));
    out.put("lastCommitError", lastCommitError.get());
    out.put("lagMillis", String.valueOf(lag().toMillis()));
    out.put("lagBytes", String.valueOf(lagBytes()));
    out.put("erasureLedger", ledgerPending() ? "pending" : "committed");
    out.put("vectors", vectors == null ? "not on the floor" : "shipped to " + prefix + VECTORS);
    return java.util.Collections.unmodifiableMap(out);
  }

  /**
   * How far the bucket is behind the local logs: the age of the oldest write no commit has
   * published yet, zero when there is none. Idle time with nothing to ship is never lag.
   */
  public Duration lag() {
    var oldest = 0L;
    for (var since : new long[] {unshippedSince, inFlightSince}) {
      if (since != 0 && (oldest == 0 || since < oldest)) {
        oldest = since;
      }
    }
    return oldest == 0 ? Duration.ZERO : Duration.ofNanos(System.nanoTime() - oldest);
  }

  /** How many bytes of the local logs the bucket's current generation does not hold. */
  public long lagBytes() {
    var behind = 0L;
    for (var chain : chains) {
      if (chain.reader == null) {
        continue;
      }
      var end = chain.reader.read(0, 0, 1).end();
      behind +=
          chain.started && chain.incarnation == chain.liveIncarnation.getAsLong()
              ? Math.max(0, end - chain.length)
              : end;
    }
    return behind;
  }

  /** A store appended a record: the bucket is behind from now unless it already was. */
  private void appended() {
    if (unshippedSince == 0) {
      unshippedSince = System.nanoTime();
    }
  }

  /** Whether the local erasure ledger holds entries the bucket's current generation does not. */
  public boolean ledgerPending() {
    var chain = chains.get(3);
    var seen = ledgerLog.readCommitted(0, 0, 1).end();
    return seen > chain.length;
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
    committer.shutdown();
    try {
      if (!committer.awaitTermination(60, TimeUnit.SECONDS)) {
        committer.shutdownNow();
      }
    } catch (InterruptedException e) {
      committer.shutdownNow();
      Thread.currentThread().interrupt();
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
   *     commit retries with new keys
   * @throws IllegalStateException if another writer has advanced the manifest (see {@link
   *     ObjectStoreFloor}); every later commit refuses too
   */
  public synchronized long commit() {
    if (closed) {
      throw new IllegalStateException("the object-store floor under '" + prefix + "' is closed");
    }
    try {
      return commitNow();
    } catch (RuntimeException e) {
      scheduleRetry();
      throw e;
    }
  }

  /** The generation the last commit published, or -1. Never waits on a commit in progress. */
  public long currentGeneration() {
    return generation;
  }

  /**
   * The generations the bucket retains, oldest first: what {@link #restoreAt} can read. Never waits
   * on a commit in progress.
   */
  public List<Long> generations() {
    return List.copyOf(retainedSnapshot);
  }

  private void publishRetained() {
    retainedSnapshot = retained.stream().map(FloorDescriptor::generation).toList();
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
      var out = new ArrayList<Long>();
      for (var descriptor : chainFrom(backend, prefix, loaded.manifest(), Integer.MAX_VALUE)) {
        out.add(descriptor.generation());
      }
      out.sort(null);
      return List.copyOf(out);
    } catch (IOException e) {
      throw new UncheckedIOException("cannot list the floor under '" + prefix + "'", e);
    }
  }

  /** Whether opening restored any local log, in whole or in part, from the bucket. */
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
    var attempt = writer + "." + session + "." + attempts.incrementAndGet();
    // Read before the logs: a vectors generation shipped before the logs are read holds no record
    // the logs do not, so a restore never brings vectors back ahead of their records.
    var vectorsGeneration = vectorsCurrent();
    if (groupVectorCommits && vectors != null) {
      // Use this producer's checkpoint, never a newer orphan CURRENT from an interrupted floor.
      vectorsGeneration = vectors.checkpointForFloor();
      awaitVectorsShipped(vectorsGeneration);
      // A concurrent write can fold and ship a newer complete snapshot while we wait. Name that
      // completed snapshot, not an earlier upload that may have failed before it caught up.
      vectorsGeneration = vectorsCurrent();
    }
    if ((incrementalVectors || groupVectorCommits)
        && vectorsGeneration > vectorsGenerationAtOpen
        && vectorsGeneration <= vectorsPublishedAtOpen) {
      // Uploads beyond the restored descriptor can belong to an interrupted floor commit.
      // Keep naming the committed snapshot until this producer publishes a fresh generation
      // beyond the observed remote range; never adopt those orphan snapshots into new logs.
      vectorsGeneration = vectorsGenerationAtOpen;
    }
    // The writes this attempt carries are those appended before it reads the logs.
    var carried = unshippedSince;
    unshippedSince = 0;
    if (carried != 0 && (inFlightSince == 0 || carried < inFlightSince)) {
      inFlightSince = carried;
    }
    var proposed = new ArrayList<Chain>(chains.size());
    var uploads = new LinkedHashMap<String, byte[]>();
    var changed = generation < 0;
    try {
      for (var chain : chains) {
        var copy = chain.copy();
        changed |= advance(copy, attempt, uploads);
        proposed.add(copy);
      }
      if (!changed && vectorsGeneration == lastVectorsGeneration) {
        inFlightSince = 0;
        return generation;
      }
      var descriptor =
          new FloorDescriptor(
              next,
              attempt,
              currentDescriptorKey,
              vectorsGeneration,
              proposed.stream().map(Chain::describe).toList());
      var key = descriptorKey(descriptor);
      var bytes = descriptor.encode();
      var entries = new TreeMap<String, Long>();
      for (var store : descriptor.stores()) {
        entries.put(store.name() + ".length", store.length());
      }
      entries.put("vectors", vectorsGeneration);
      var manifest =
          new StorageManifest(
              next, hex(sha256().digest(bytes)), entries, System.currentTimeMillis(), attempt);
      orphansPossible = true;
      try {
        for (var upload : uploads.entrySet()) {
          backend.put(upload.getKey(), upload.getValue());
        }
        backend.put(key, bytes);
      } catch (IOException e) {
        throw new UncheckedIOException(
            "cannot write generation " + next + " of the object-store floor under '" + prefix + "'",
            e);
      }
      try {
        unresolved.add(attempt);
        writeMarker(generation); // the attempt is on disk before its put can land
      } catch (IOException e) {
        throw new UncheckedIOException("cannot record a commit attempt in the floor's marker", e);
      }
      String newEtag;
      try {
        newEtag = manifests.compareAndPut(manifest, etag);
      } catch (IOException e) {
        readBack(e); // a timeout, possibly after the store applied it
        return afterResync();
      }
      if (newEtag == null) {
        readBack(null); // lost, or a retry answering 412 to a put already applied
        return afterResync();
      }
      adopt(descriptor, key, proposed, newEtag);
      return generation;
    } finally {
      // Whatever this attempt did not publish is still unshipped, from the time it was written.
      var stillCarried = inFlightSince;
      inFlightSince = 0;
      if (stillCarried != 0 && (unshippedSince == 0 || stillCarried < unshippedSince)) {
        unshippedSince = stillCarried;
      }
    }
  }

  /**
   * After continuing from this writer's own landed generation: commit again, so that a commit that
   * returns has shipped every write made before it was called (the landed attempt may be an older
   * one that did not carry them).
   */
  private long afterResync() {
    var saved = inFlightSince;
    inFlightSince = 0;
    if (saved != 0 && (unshippedSince == 0 || saved < unshippedSince)) {
      unshippedSince = saved;
    }
    return commitNow();
  }

  /**
   * Resolves an attempt whose conditional put did not plainly succeed, by reading the manifest
   * back: an unchanged manifest means nothing landed (thrown, so the caller retries later under new
   * keys); one naming any attempt by this writer is this writer's own commit, possibly an earlier
   * attempt applied late, and the floor continues from it; one naming another writer fences.
   */
  private void readBack(IOException cause) {
    ManifestStore.Loaded loaded;
    try {
      loaded = manifests.load();
    } catch (IOException readBackFailed) {
      if (cause != null) {
        readBackFailed.addSuppressed(cause);
      }
      throw new UncheckedIOException(
          "a commit's outcome is unknown and the manifest cannot be read back; the next commit"
              + " resolves it",
          readBackFailed);
    }
    if (Objects.equals(loaded.etag(), etag)) {
      throw new UncheckedIOException(
          "the commit did not land (the manifest is unchanged); the next one retries under new keys",
          cause != null ? cause : new IOException("conditional put refused, manifest unchanged"));
    }
    var found = loaded.manifest();
    if (found.isEmpty()
        || !(found.writer().startsWith(writer + "." + session + ".")
            || inheritedAttempts.contains(found.writer()))) {
      // Not an attempt this process made in this session: another process, even one with this
      // directory's writer id (a copied directory, a restored marker), has committed. Fence.
      throw fence(found);
    }
    try {
      resync(readDescriptor(backend, prefix, found), loaded.etag());
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read this writer's own committed generation", e);
    }
  }

  private IllegalStateException fence(StorageManifest found) {
    conflict =
        new ManifestConflictException(
            "another writer advanced the object-store floor under '"
                + prefix
                + "' past generation "
                + generation
                + " (the manifest names attempt "
                + (found.isEmpty() ? "none" : found.writer())
                + " at generation "
                + (found.isEmpty() ? "-" : String.valueOf(found.generation()))
                + "); this one stops committing (one writer per prefix)");
    return new IllegalStateException(conflict.getMessage(), conflict);
  }

  /** Makes this floor's own successful attempt its committed state. */
  private void adopt(FloorDescriptor descriptor, String key, List<Chain> proposed, String newEtag) {
    etag = newEtag;
    generation = descriptor.generation();
    currentDescriptorKey = key;
    lastVectorsGeneration = descriptor.vectorsGeneration();
    for (var i = 0; i < chains.size(); i++) {
      chains.get(i).adopt(proposed.get(i));
    }
    inFlightSince = 0;
    retained.addLast(descriptor);
    committed(descriptor);
  }

  /**
   * Continues from a generation this writer committed but did not see land (a put applied late or
   * whose answer was lost): each chain takes the descriptor's log when the local log is the same
   * incarnation and starts with exactly those bytes, and is shipped whole at the next commit when
   * the local log has been compacted since. Writes the attempt did not carry stay unshipped.
   */
  private void resync(FloorDescriptor descriptor, String newEtag) throws IOException {
    etag = newEtag;
    generation = descriptor.generation();
    currentDescriptorKey = descriptorKey(descriptor);
    lastVectorsGeneration = descriptor.vectorsGeneration();
    for (var chain : chains) {
      var store = descriptor.store(chain.name);
      var read = chain.reader.read(0, 0, 1);
      if (store != null && read.incarnation() == store.incarnation()) {
        var digest = prefixDigest(chain.file, store.length());
        if (digest != null && hex(cloneDigest(digest).digest()).equals(store.sha256())) {
          chain.continueFrom(store, digest, read.compactions());
          continue;
        }
      }
      chain.restart();
      chain.compactions = read.compactions();
    }
    if (inFlightSince != 0 && (unshippedSince == 0 || inFlightSince < unshippedSince)) {
      unshippedSince = inFlightSince; // conservatively: what the landed attempt held is shipped,
      // but whether it held every carried write is not known without comparing, so keep the age
    }
    inFlightSince = 0;
    retained.clear();
    try {
      loadRetained(descriptor);
    } catch (IOException e) {
      retained.addLast(descriptor);
      LOG.log(System.Logger.Level.WARNING, "cannot read the floor's retained generations", e);
    }
    committed(descriptor);
  }

  /** Bookkeeping after a generation became this floor's current one. */
  private void committed(FloorDescriptor descriptor) {
    head = descriptor.writer();
    unresolved.clear();
    inheritedAttempts = Set.of();
    commits.incrementAndGet();
    retryDelayMillis = 1_000;
    try {
      writeMarker(generation);
    } catch (IOException e) {
      // The bucket is right; the marker keeps the writer's id and the generation. Logged.
      LOG.log(System.Logger.Level.WARNING, "cannot write the floor's local marker", e);
    }
    try {
      pruneRetained();
      if (orphansPossible) {
        // A conditional put of this writer just landed, so every earlier attempt's put (expecting
        // an older etag) can no longer land: whatever the retained chain does not reference is an
        // abandoned attempt's.
        collectOrphans();
        orphansPossible = false;
      }
    } catch (IOException e) {
      LOG.log(System.Logger.Level.WARNING, "cannot prune the object-store floor's history", e);
    }
    publishRetained();
  }

  private synchronized void commitQuietly() {
    try {
      commitNow();
    } catch (RuntimeException e) {
      commitFailures.incrementAndGet();
      lastCommitError.set(String.valueOf(e.getMessage()));
      LOG.log(
          System.Logger.Level.WARNING,
          "object-store floor commit failed under ''"
              + prefix
              + "''; the bucket is "
              + lag().toMillis()
              + " ms behind the local logs",
          e);
      scheduleRetry();
    }
  }

  /**
   * With no commit interval to catch up on, a failed commit is retried on the commit thread with
   * backoff (one second, doubling to thirty), so the lag clears without anyone asking.
   */
  private void scheduleRetry() {
    if ((commitInterval.isZero() || commitInterval.isNegative())
        && retryWithBackoff
        && conflict == null
        && !closed
        && !committer.isShutdown()) {
      var delay = retryDelayMillis;
      retryDelayMillis = Math.min(30_000, retryDelayMillis * 2);
      try {
        committer.schedule(this::commitQuietly, delay, TimeUnit.MILLISECONDS);
      } catch (java.util.concurrent.RejectedExecutionException closing) {
        // closing: the final commit takes over
      }
    }
  }

  /**
   * Extends {@code chain} with what its log appended, starting a new chain when the log was
   * rewritten (or the chain never began). Records the segments to upload, under {@code attempt}'s
   * keys.
   *
   * @return whether the chain changed
   */
  private boolean advance(Chain chain, String attempt, Map<String, byte[]> uploads) {
    var rebase = !chain.started;
    var from = chain.length;
    var seen = chain.compactions;
    var parts = new ArrayList<FileDocumentStore.LogRead>();
    while (true) {
      var read = chain.reader.read(from, seen, MAX_SEGMENT_BYTES);
      if (read.offset() == 0 && (from > 0 || read.compactions() != seen)) {
        // Rewritten (compacted) since the chain was read: a new chain, from the start. Starting
        // again also covers a rewrite between two reads of this commit.
        parts.clear();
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
      chain.restart();
      chain.started = true;
    }
    chain.incarnation = parts.getLast().incarnation();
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
              + attempt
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
      var loaded = new ManifestStore(backend, prefix + MANIFEST).load();
      if (loaded.manifest().isEmpty()) {
        throw new IllegalArgumentException("no object-store floor under '" + prefix + "'");
      }
      FloorDescriptor at = null;
      FloorDescriptor newest = null;
      for (var descriptor : chainFrom(backend, prefix, loaded.manifest(), Integer.MAX_VALUE)) {
        if (newest == null) {
          newest = descriptor;
        }
        if (descriptor.generation() == generation) {
          at = descriptor;
        }
      }
      if (at == null) {
        throw new IllegalArgumentException(
            "the floor under '"
                + prefix
                + "' does not retain generation "
                + generation
                + " (an erasure purge or the retention window removed it)");
      }
      Files.createDirectories(target);
      for (var name : List.of(MEMORIES, SESSIONS, ATTACHMENTS)) {
        writeLog(target.resolve(name + ".log"), downloadLog(backend, at, name).bytes());
      }
      writeLog(target.resolve("erasures.log"), downloadLog(backend, newest, ERASURES).bytes());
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

  /** A log as a generation holds it, with the digest of its bytes. */
  private record Downloaded(byte[] bytes, MessageDigest digest) {}

  /** Reads {@code name}'s log of {@code descriptor} from its segments, verifying every hash. */
  private static Downloaded downloadLog(
      StorageBackend backend, FloorDescriptor descriptor, String name) throws IOException {
    var store = descriptor.store(name);
    if (store == null) {
      throw new IOException("generation " + descriptor.generation() + " has no log named " + name);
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
          "the " + name + " log of generation " + descriptor.generation() + " fails its hash");
    }
    return new Downloaded(out.toByteArray(), whole);
  }

  /** Replaces {@code file} with {@code bytes}, forced, by write-then-rename. */
  private static void writeLog(Path file, byte[] bytes) throws IOException {
    var parent = file.toAbsolutePath().getParent();
    if (parent != null) {
      Files.createDirectories(parent);
    }
    var tmp = file.resolveSibling(file.getFileName() + ".restore");
    Files.write(tmp, bytes);
    try (var channel =
        java.nio.channels.FileChannel.open(tmp, java.nio.file.StandardOpenOption.WRITE)) {
      channel.force(true);
    }
    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
  }

  /**
   * Settles every local log against the bucket's current generation (see {@link ObjectStoreFloor}).
   *
   * @return whether any log was restored, in whole or in part, from the bucket
   */
  private boolean settle(FloorDescriptor current, Marker marker) throws IOException {
    // Only when the bucket still names the generation this directory last saw (the head it opened
    // on or committed, or the attempt it had in flight) is local state the bucket lacks this
    // directory's own, built on the bucket's head. Otherwise another writer has committed since,
    // and local writes the bucket does not hold are from before that: refused, never shipped.
    var ours =
        !current.writer().isEmpty()
            && (current.writer().equals(marker.head())
                || marker.pending().contains(current.writer())
                || marker.inherited().contains(current.writer()));
    var refused = new ArrayList<String>();
    var restoredAny = false;
    for (var chain : chains) {
      var store = current.store(chain.name);
      if (store == null) {
        refused.add(chain.name + " (the generation has no such log)");
        continue;
      }
      var localIncarnation = FileDocumentStore.incarnationOf(chain.file);
      var localLength = Files.exists(chain.file) ? Files.size(chain.file) : 0L;
      if (localLength == 0 || localIncarnation < store.incarnation()) {
        // Nothing here, or an older copy than the bucket's (a compaction the bucket has and this
        // directory does not): the bucket's log is the newer state.
        var bucket = downloadLog(backend, current, chain.name);
        writeLog(chain.file, bucket.bytes());
        chain.continueFrom(store, bucket.digest(), 0);
        restoredAny = restoredAny || store.length() > 0;
        continue;
      }
      if (localIncarnation > store.incarnation()) {
        if (!ours) {
          throw stale(current, marker, chain.name, "an unshipped compaction");
        }
        // A compaction this directory made and has not shipped: the next commit ships it whole.
        LOG.log(
            System.Logger.Level.INFO,
            "object-store floor under ''{0}'': the local {1} log is incarnation {2}, the bucket''s"
                + " {3}; shipping it whole at the next commit",
            prefix,
            chain.name,
            localIncarnation,
            store.incarnation());
        chain.restart();
        continue;
      }
      // The same incarnation: within one, a log only grows.
      if (localLength >= store.length()) {
        var digest = prefixDigest(chain.file, store.length());
        if (digest != null && hex(cloneDigest(digest).digest()).equals(store.sha256())) {
          if (localLength > store.length() && !ours) {
            throw stale(current, marker, chain.name, "unshipped writes");
          }
          chain.continueFrom(store, digest, 0);
          continue;
        }
      } else {
        var bucket = downloadLog(backend, current, chain.name);
        var local = Files.readAllBytes(chain.file);
        if (java.util.Arrays.equals(local, 0, local.length, bucket.bytes(), 0, local.length)) {
          // A tail a power cut never wrote: the bucket holds what was committed.
          writeLog(chain.file, bucket.bytes());
          chain.continueFrom(store, bucket.digest(), 0);
          restoredAny = true;
          continue;
        }
      }
      refused.add(chain.name);
    }
    if (!refused.isEmpty()) {
      throw new IllegalStateException(
          "the local copy at "
              + localCache
              + " and the object-store floor under '"
              + prefix
              + "' (generation "
              + current.generation()
              + ") disagree on "
              + refused
              + ": the same incarnation of the log holds different bytes. Nothing was written. Move"
              + " the local log aside to restore it from the floor, or point the server at the floor"
              + " this copy belongs to.");
    }
    return restoredAny;
  }

  /** The refusal for local state the bucket lacks when another writer has committed since. */
  private IllegalStateException stale(
      FloorDescriptor current, Marker marker, String log, String what) {
    return new IllegalStateException(
        "this directory's "
            + what
            + " in the "
            + log
            + " log are from generation "
            + marker.generation()
            + "; the bucket is at "
            + current.generation()
            + " by writer "
            + current.writer()
            + ". Another writer has committed since this directory last saw the floor, so shipping"
            + " them would overwrite its commits. Nothing was written. Move "
            + localCache
            + " aside to restore from the floor.");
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

  private FloorDescriptor descriptorNamedBy(StorageManifest manifest) throws IOException {
    return readDescriptor(backend, prefix, manifest);
  }

  /** The descriptor the manifest names: its generation and attempt, checked against its hash. */
  private static FloorDescriptor readDescriptor(
      StorageBackend backend, String prefix, StorageManifest manifest) throws IOException {
    var key = descriptorKey(prefix, manifest.generation(), manifest.writer());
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
    var descriptor = FloorDescriptor.decode(bytes);
    if (descriptor.generation() != manifest.generation()
        || !descriptor.writer().equals(manifest.writer())) {
      throw new IOException(key + " does not describe the attempt the manifest names");
    }
    return descriptor;
  }

  /**
   * The descriptors on the manifest's chain, newest first, at most {@code limit}: the current one,
   * then each one's {@code previous} while the bucket still holds it.
   */
  private static List<FloorDescriptor> chainFrom(
      StorageBackend backend, String prefix, StorageManifest manifest, int limit)
      throws IOException {
    var out = new ArrayList<FloorDescriptor>();
    var descriptor = readDescriptor(backend, prefix, manifest);
    out.add(descriptor);
    while (out.size() < limit && !descriptor.previous().isEmpty()) {
      var bytes = backend.get(descriptor.previous());
      if (bytes == null) {
        break; // pruned or purged: the chain ends here
      }
      descriptor = FloorDescriptor.decode(bytes);
      out.add(descriptor);
    }
    return out;
  }

  /** Reads the retained descriptors (up to the window, ending at {@code current}). */
  private void loadRetained(FloorDescriptor current) throws IOException {
    var loaded = manifests.load();
    var chain = chainFrom(backend, prefix, loaded.manifest(), retainGenerations);
    for (var i = chain.size() - 1; i >= 0; i--) {
      retained.addLast(chain.get(i));
    }
    if (retained.isEmpty() || retained.peekLast().generation() != current.generation()) {
      retained.clear();
      retained.addLast(current);
    }
    publishRetained();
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
    publishRetained();
    var referenced = new HashSet<String>();
    var oldestVectors = Long.MAX_VALUE;
    for (var kept : retained) {
      referenced.addAll(kept.segmentKeys());
      if (kept.vectorsGeneration() >= 0) {
        oldestVectors = Math.min(oldestVectors, kept.vectorsGeneration());
      }
    }
    for (var drop : dropped) {
      backend.delete(descriptorKey(drop));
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
   * Deletes descriptors and segments no retained generation references: what attempts that never
   * landed left behind.
   */
  private void collectOrphans() throws IOException {
    var keep = new HashSet<String>();
    for (var kept : retained) {
      keep.addAll(kept.segmentKeys());
      keep.add(descriptorKey(kept));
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
    if (oldest < 0) {
      return;
    }
    if (incrementalVectors) {
      if (vectors != null) {
        vectors.pruneRemoteBefore(oldest);
      } else {
        try (var maintenance =
            com.integrallis.vectors.db.GenerationShippingSubscriber
                .incrementalWithExternalRetention(backend, prefix + VECTORS)) {
          maintenance.pruneBefore(oldest);
        }
      }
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
      return com.integrallis.vectors.db.GenerationSync.currentGeneration(backend, prefix + VECTORS);
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read the floor's vectors CURRENT", e);
    }
  }

  private void awaitVectorsShipped(long target) {
    var deadline = System.nanoTime() + vectorsWait.toNanos();
    while (vectorsCurrent() < target) {
      if (groupVectorCommits
          && vectors != null
          && vectors.checkpointUploadFinished(target)
          && vectorsCurrent() < target) {
        throw new IllegalStateException(
            "vector checkpoint "
                + target
                + " failed to upload; the floor remains uncommitted and a later commit can retry");
      }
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

  private String descriptorKey(FloorDescriptor descriptor) {
    return descriptorKey(prefix, descriptor.generation(), descriptor.writer());
  }

  private static String descriptorKey(String prefix, long generation, String attempt) {
    return prefix + GENERATIONS + String.format("%020d", generation) + "-" + attempt;
  }

  /**
   * The local marker: the generation last committed here, this directory's writer id, the attempt
   * the bucket named when this directory last saw it ({@code head}), the attempts of its last
   * process not yet settled ({@code pending}), and those it inherited from earlier ones.
   */
  private record Marker(
      long generation, String writer, String head, Set<String> pending, Set<String> inherited) {}

  private static Marker readMarker(Path localCache) throws IOException {
    var file = localCache.resolve(MARKER);
    if (!Files.isRegularFile(file)) {
      return new Marker(-1, null, "", Set.of(), Set.of());
    }
    var generation = -1L;
    String writer = null;
    var head = "";
    var pending = new java.util.TreeSet<String>();
    var inherited = new java.util.TreeSet<String>();
    for (var line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
      var parts = line.trim().split(" ");
      try {
        if (parts.length == 2 && parts[0].equals("generation")) {
          generation = Long.parseLong(parts[1]);
        } else if (parts.length == 2 && parts[0].equals("writer")) {
          writer = parts[1];
        } else if (parts.length == 2 && parts[0].equals("head")) {
          head = parts[1];
        } else if (parts.length == 2 && parts[0].equals("pending")) {
          pending.add(parts[1]);
        } else if (parts.length == 2 && parts[0].equals("inherited")) {
          inherited.add(parts[1]);
        } else if (!line.isBlank()) {
          throw new NumberFormatException("unknown line");
        }
      } catch (NumberFormatException e) {
        throw new IOException("unreadable floor marker " + file + ": '" + line + "'", e);
      }
    }
    return new Marker(generation, writer, head, Set.copyOf(pending), Set.copyOf(inherited));
  }

  /** Writes the marker, forced, renamed into place, and the directory forced after the rename. */
  private void writeMarker(long number) throws IOException {
    synchronized (markerLock) {
      var file = localCache.resolve(MARKER);
      var out = new StringBuilder();
      if (number >= 0) {
        out.append("generation ").append(number).append('\n');
      }
      out.append("writer ").append(writer).append('\n');
      if (!head.isEmpty()) {
        out.append("head ").append(head).append('\n');
      }
      synchronized (unresolved) {
        for (var attempt : unresolved) {
          out.append("pending ").append(attempt).append('\n');
        }
      }
      for (var attempt : inheritedAttempts) {
        out.append("inherited ").append(attempt).append('\n');
      }
      var tmp = localCache.resolve(MARKER + ".tmp");
      Files.writeString(tmp, out.toString(), StandardCharsets.UTF_8);
      try (var channel =
          java.nio.channels.FileChannel.open(tmp, java.nio.file.StandardOpenOption.WRITE)) {
        channel.force(true);
      }
      Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
      try (var directory =
          java.nio.channels.FileChannel.open(localCache, java.nio.file.StandardOpenOption.READ)) {
        directory.force(true);
      } catch (IOException | UnsupportedOperationException unsupported) {
        // Some platforms cannot open a directory for a sync; the rename stands.
      }
    }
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
   * The ledger: every entry is durable on the local disk when {@link #record} returns (the file
   * ledger forces each write), and the floor's commit thread is asked to ship it; the call waits
   * for that commit up to {@link Builder#ledgerCommitWait}, never for the floor's lock, and never
   * throws because the bucket is down. {@link ObjectStoreFloor#ledgerPending()} says whether the
   * bucket has it yet.
   */
  private final class ShippedLedger implements ErasureLedger {
    private final FileErasureLedger local;

    ShippedLedger(FileErasureLedger local) {
      this.local = local;
    }

    @Override
    public void record(ErasureCertificate certificate) {
      local.record(certificate);
      if (closed || committer.isShutdown()) {
        return; // the closing commit ships it
      }
      try {
        committer
            .submit(ObjectStoreFloor.this::commitQuietly)
            .get(ledgerCommitWait.toMillis(), TimeUnit.MILLISECONDS);
      } catch (java.util.concurrent.TimeoutException slow) {
        LOG.log(
            System.Logger.Level.WARNING,
            "erasure {0} is recorded locally; its commit to the object-store floor under ''{1}''"
                + " did not finish within {2} and continues in the background",
            certificate.requestId(),
            prefix,
            ledgerCommitWait);
      } catch (java.util.concurrent.ExecutionException
          | java.util.concurrent.RejectedExecutionException e) {
        LOG.log(System.Logger.Level.WARNING, "cannot ask the floor to commit an erasure", e);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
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

  /**
   * Test seam: the process dies here. The commit thread stops without a final commit, the stores'
   * files are released (what the OS already holds stays, as after a crash), and the lock goes.
   */
  void abandon() {
    closed = true;
    committer.shutdownNow();
    try {
      committer.awaitTermination(10, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    closeQuietly(memories, sessions, attachments, ledgerLog);
    if (lock != null) {
      lock.close();
    }
    var index = vectors;
    if (index != null) {
      index.close();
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
