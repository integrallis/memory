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
package com.integrallis.memory.core;

import com.integrallis.memory.api.admission.AdmissionDecision;
import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.admission.StaleWriteException;
import com.integrallis.memory.api.erasure.ErasureCertificate;
import com.integrallis.memory.api.erasure.ErasureMethod;
import com.integrallis.memory.api.inference.PredicateEquivalence;
import com.integrallis.memory.api.inference.PredicateResolver;
import com.integrallis.memory.api.inference.PredicateVocabulary;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.Construction;
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.provenance.Verification;
import com.integrallis.memory.api.query.Fusion;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.query.ScoredId;
import com.integrallis.memory.api.recency.RecencyModel;
import com.integrallis.memory.api.store.DocumentStore;
import com.integrallis.memory.api.store.TextIndex;
import com.integrallis.memory.api.store.VectorIndex;
import com.integrallis.memory.api.temporal.InvalidationClaim;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.core.codec.MemoryRecordCodec;
import com.integrallis.memory.core.retrieval.AdaptiveFusion;
import com.integrallis.memory.core.retrieval.AdditiveNormalisedFusion;
import com.integrallis.memory.core.retrieval.MaximalMarginalRelevance;
import com.integrallis.memory.core.retrieval.ReciprocalRankFusion;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * The memory engine: writes a memory and its embedding, retrieves memories semantically under a
 * filter, and keeps the access accounting that drives retention.
 *
 * <p>Two stores are composed deliberately. The {@link DocumentStore} is the <em>system of
 * record</em> — the full memory, encoded. The {@link VectorIndex} holds the embedding alongside a
 * copy of the record so it can evaluate a {@link MemoryFilter} in its own engine rather than
 * over-fetching and filtering here; that denormalisation is what allows a point-in-time query to
 * prune at the storage layer. Both are written together, so the index never filters on stale
 * attributes.
 *
 * <p>No wall clock is read: every operation that needs "now" takes it as a parameter, which keeps
 * retrieval and retention deterministic and reproducible.
 *
 * <p>This class assumes a single writer, as the memory core does throughout: reads and writes are
 * not serialised against each other here.
 */
// Concurrency: readers (get, recall, records) run lock-free on the concurrent backing stores;
// every mutator serializes on writeLock, so concurrent callers — a pooled server, parallel
// harness stores — get sequentially-consistent decisions. Every write of a record goes through
// write() or writeWithExistingEmbedding(), and both refuse to run without writeLock (#338).
// Recall ranks unlocked and takes the lock only for its access-time write-back, which rewrites the
// version still stored and skips a record that is gone: unlocked, that write-back put back records
// an overlapping erase had removed, after the erasure certificate.
public final class MemoryStore implements AutoCloseable {

  private static final String RECORD_KEY_PREFIX = "memory:";

  /** Review items (#84) live beside the records under their own prefix, never under "memory:". */
  private static final String REVIEW_KEY_PREFIX = "review:";

  /** Metadata a candidate carries while its review item is open: recall skips it (#84). */
  public static final String REVIEW_KEY = "review";

  private static final char KEY_SEPARATOR = (char) 0x1F;

  /**
   * When dreaming's schedule is next due (#230): one instant per store, under its own key, never
   * "memory:".
   */
  private static final String DREAM_SCHEDULE_KEY = "dreaming:schedule:next-due";

  /** Construction revisions (#55), one key per revision under their own prefix, never "memory:". */
  private static final String CONSTRUCTION_KEY_PREFIX = "construction:";

  /**
   * Each segment's erasure epoch (#317), one key per segment under its own prefix, never "memory:"
   * or "review:", so an erasure of the segment does not delete it.
   */
  private static final String EPOCH_KEY_PREFIX = "erasure-epoch:";

  /**
   * Whether {@code key} is one of this store's own document keys, for a session store that shares
   * the document store with it (#460: session-side erasure coverage skips them; records, reviews
   * and their erasure have their own selection).
   */
  static boolean ownsDocumentKey(String key) {
    return key.startsWith(RECORD_KEY_PREFIX)
        || key.startsWith(REVIEW_KEY_PREFIX)
        || key.equals(DREAM_SCHEDULE_KEY)
        || key.startsWith(CONSTRUCTION_KEY_PREFIX)
        || key.startsWith(EPOCH_KEY_PREFIX);
  }

  /** Marks a stored value carrying the erasure epoch it was written under: {@code ~<epoch>~}. */
  private static final char STAMP = '~';

  /** The erasure epoch of each segment read or written so far, by segment key. */
  private final java.util.concurrent.ConcurrentHashMap<String, Long> epochs =
      new java.util.concurrent.ConcurrentHashMap<>();

  /**
   * Serializes mutation. Ordinary readers use the concurrent stores; graph neighbourhood assembly
   * also takes this lock to keep its lookup and hydrated record view in step. Writers — admission,
   * invalidation, forgetting, erasure — are check-then-act sequences whose interleaving would
   * corrupt decisions (two concurrent identical admits would both pass dedup), so they take this
   * lock. Embedding happens before any store call reaches here, which is what makes the lock cheap:
   * it covers index bookkeeping, never model inference.
   */
  private final Object writeLock = new Object();

  /**
   * What admission needs to look up, kept as an index instead of re-derived by scanning.
   *
   * <p>{@code decide()} asks two questions of the segment — has this exact content been seen, and
   * is there a claim on this {@code (subject, predicate)} — and both were answered by decoding
   * every record in the segment. That is O(n) per admission and O(n^2) to ingest one document:
   * measured 4.1x cost per doubling of claims, where linear is 2x. It was harmless while a document
   * became a few chunks, and fatal once fact extraction turned one chunk into ~70 claims, timing
   * out a benchmark arm that admitted 3,300 trunks into a 20,000-record segment.
   *
   * <p>Keyed by segment so one tenant's content can never answer another's lookup, which is the
   * same reason {@code contentHash} folds the segment key in.
   */
  private final java.util.Map<String, java.util.Set<String>> idsByContentHash =
      new java.util.concurrent.ConcurrentHashMap<>();

  private final com.integrallis.memory.api.store.ClaimIndex claimIndex =
      new com.integrallis.memory.core.graph.InMemoryClaimIndex();
  // Protected by writeLock, as are record writes and neighbourhood assembly.
  private final java.util.Set<String> loadedClaimSegments = new java.util.HashSet<>();

  private final java.util.Map<String, java.util.Set<String>> idsByClaimKey =
      new java.util.concurrent.ConcurrentHashMap<>();

  /**
   * Segment-qualified record id to the agent that owns it ({@code ""} for none), filled beside the
   * lookups: a record's scope never changes across its versions. Lets {@link #knownPredicates}
   * leave another agent's claims out without reading them (#489 re-review).
   */
  private final java.util.Map<String, String> ownerById =
      new java.util.concurrent.ConcurrentHashMap<>();

  /**
   * Record id to the keys of the segments holding a record under it: filled once from the document
   * store's keys on first need, kept current beside the lookups, and emptied by erasure, the only
   * path that deletes records. Ids are unique within a segment only (#500), so this is how {@link
   * #requireDerivationWithinSegment} tells a source held in another segment from one held nowhere,
   * now that the indexes key entries by segment and id.
   */
  private final java.util.Map<String, java.util.Set<String>> segmentsById =
      new java.util.concurrent.ConcurrentHashMap<>();

  /** Whether {@link #segmentsById} has been filled from the document store's keys. */
  private boolean segmentsByIdLoaded;

  /**
   * Segment key to the stored ids in it that hold {@link #LINK_SEPARATOR} (#696): records stored
   * before such ids were refused, and versions derived from them ({@link #inheritsSeparator}). A
   * link naming one must read it as one id ({@link #linkedIds}). Filled from the document store's
   * keys on first use, then kept by every write and erasure.
   */
  private final java.util.Map<String, java.util.Set<String>> separatorIdsBySegment =
      new java.util.concurrent.ConcurrentHashMap<>();

  /** Whether {@link #separatorIdsBySegment} has been filled from the document store's keys. */
  private volatile boolean separatorIdsLoaded;

  /**
   * Source id to the ids of the records whose {@code derivedFrom} names it (#267), keyed by segment
   * like the lookups above, so a retirement finds what was derived from it without a scan. Additive
   * like them: a stale entry is checked against the decoded record.
   */
  private final java.util.Map<String, java.util.Set<String>> idsByDerivedSource =
      new java.util.concurrent.ConcurrentHashMap<>();

  /**
   * Survivor id to the ids of the copies a duplicate merge retired in its favour ({@link
   * #MERGED_INTO_KEY}, #532), keyed by segment like {@link #idsByDerivedSource} and additive like
   * it: an entry is checked against the decoded copy.
   */
  private final java.util.Map<String, java.util.Set<String>> idsByMergeSurvivor =
      new java.util.concurrent.ConcurrentHashMap<>();

  /**
   * Id to the ids of the versions a task revert wrote to reinstate it ({@link
   * TaskRevertPlan#REINSTATES_KEY}, #554), keyed by segment like {@link #idsByDerivedSource} and
   * additive like it: an entry is checked against the decoded version.
   */
  private final java.util.Map<String, java.util.Set<String>> idsByRevertReinstated =
      new java.util.concurrent.ConcurrentHashMap<>();

  /**
   * Id to the ids of the records that name it as their replacement under {@link
   * #SUPERSEDED_BY_KEY}: what finds the versions a summary was edited from (#554). Keyed by segment
   * like {@link #idsByDerivedSource} and additive like it: an entry is checked against the decoded
   * record.
   */
  private final java.util.Map<String, java.util.Set<String>> idsBySuccessor =
      new java.util.concurrent.ConcurrentHashMap<>();

  /** Sources closed since the last cascade ran (#267), in the order they closed. */
  private final java.util.concurrent.ConcurrentLinkedQueue<MemoryRecord> retiredSources =
      new java.util.concurrent.ConcurrentLinkedQueue<>();

  /** Whether a cascade is running on this store; read and written under {@link #writeLock}. */
  private boolean cascading;

  /** Collects the derived ids a cascade touches for {@link #collectingDerived}, per thread. */
  private final ThreadLocal<java.util.LinkedHashSet<String>> cascadeSink = new ThreadLocal<>();

  /**
   * The documents as every read sees them (#317): a record or review item stamped below its
   * segment's current erasure epoch is not there. Once an erasure's epoch has opened, the content
   * it erases is unreadable everywhere in this store, so nothing can be read, recalled, superseded,
   * consolidated or dreamed from it; deleting it is cleanup.
   */
  private final DocumentStore documents;

  /** The documents as stored, for the erasure's own deletions and for stamping. */
  private final DocumentStore rawDocuments;

  private final VectorIndex index;
  private final Optional<TextIndex> textIndex;
  private final Fusion fusion;

  /** How many recalls adaptive fusion fused, zeroed a channel in, or found flat (#12). */
  private final com.integrallis.memory.core.retrieval.AdaptiveGateLog adaptiveGates =
      new com.integrallis.memory.core.retrieval.AdaptiveGateLog();

  private final RecencyModel recency = RecencyModel.defaults();
  private final RetrievalSettings settings;

  /**
   * How far below its place a record may stand by relevance and still take it (#699): place n of a
   * recall is the best-scored (recency and importance blended) of the first {@code n +
   * RECENCY_LOOKAHEAD} hits not already placed. Place n depends only on those, so the result for
   * fewer records is a prefix of the result for more, and pages cut from recalls of {@code offset +
   * limit} partition one order. Recall used to sort its first k hits by the blend, so a recent hit
   * just below k jumped to the top of a larger window and pages repeated and skipped records. Nine
   * is the reach the first place had in a recall of ten, the server's default page.
   */
  public static final int RECENCY_LOOKAHEAD = 9;

  /**
   * The system property that replaces {@link #RECENCY_LOOKAHEAD} for the stores built while it is
   * set, so the benchmark of #723 runs lookahead arms without recompiling. A measurement seam, not
   * a setting: no surface sets it, and unset the constant applies.
   */
  static final String RECENCY_LOOKAHEAD_PROPERTY = "memory.bench.recencyLookahead";

  /**
   * The fused-score re-rank's default window (#844), {@link
   * RetrievalSettings#DEFAULT_FUSED_RERANK_WINDOW}; the window a store uses is its settings' {@link
   * RetrievalSettings#fusedRerankWindow()}. With no recency or importance blend, place n takes the
   * best fused score among the first {@code n + window} positions not yet placed: {@code
   * fuseByPlace} gives place n the score summed over only the first {@code n x perPlace} entries of
   * each ranking, so a later place can carry a higher fused score than an earlier one, and this
   * step puts it first. It was a side effect of the recency lookahead until #844, and is kept as
   * its own switchable step because #723's record measured it to help MRR on LongMemEval-S and
   * LoCoMo. A single channel's scores fall with position, so there it changes nothing. With a
   * blend, the blend's own placement (within {@link #RECENCY_LOOKAHEAD}) already orders by fused
   * relevance and this step is not applied separately.
   */
  public static final int FUSED_RERANK_WINDOW = RetrievalSettings.DEFAULT_FUSED_RERANK_WINDOW;

  /**
   * The lookahead this store places with and fetches for: {@link #RECENCY_LOOKAHEAD}, or {@link
   * #RECENCY_LOOKAHEAD_PROPERTY} when it was set as this store was built. One value for every path
   * that uses the lookahead, so an arm of the measurement changes placement and depth together.
   */
  private final int recencyLookahead =
      recencyLookahead(System.getProperty(RECENCY_LOOKAHEAD_PROPERTY));

  private static int recencyLookahead(String configured) {
    if (configured == null) {
      return RECENCY_LOOKAHEAD;
    }
    int value;
    try {
      value = Integer.parseInt(configured.strip());
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException(
          RECENCY_LOOKAHEAD_PROPERTY + " must be a non-negative integer, was '" + configured + "'",
          e);
    }
    if (value < 0) {
      throw new IllegalArgumentException(
          RECENCY_LOOKAHEAD_PROPERTY + " must be a non-negative integer, was " + value);
    }
    return value;
  }

  /**
   * Which relations may stand in for one another when looking for a claim to correct.
   *
   * <p>{@link PredicateEquivalence#none()} by default, so admission behaves exactly as it did
   * before this seam existed. A deployment installs one by declaring a vocabulary — which is also
   * the i18n path, since the equivalence is over canonical terms and nothing about it is English.
   */
  private volatile PredicateEquivalence equivalence = PredicateEquivalence.none();

  private volatile AdmissionJournal journal;

  /** Where erasures are recorded until, and after, their bytes leave the disk (#317). */
  private volatile com.integrallis.memory.api.erasure.ErasureLedger erasureLedger =
      com.integrallis.memory.api.erasure.ErasureLedger.inMemory();

  /** How long after an erasure its bytes may stay on primary storage (#317). */
  private volatile java.time.Duration purgeWindow = DEFAULT_PURGE_WINDOW;

  /** The purge window unless one is set: 24 hours (owner decision, 2026-11-09). */
  public static final java.time.Duration DEFAULT_PURGE_WINDOW = java.time.Duration.ofHours(24);

  /** The longest purge window allowed: well inside the one-month GDPR Art. 12(3) clock. */
  public static final java.time.Duration MAX_PURGE_WINDOW = java.time.Duration.ofDays(30);

  private volatile com.integrallis.memory.api.model.DerivedSourcePolicy derivedSourcePolicy =
      com.integrallis.memory.api.model.DerivedSourcePolicy.OFF;

  /** The construction in force (#55), or null for none; see {@link #construction(Construction)}. */
  private volatile Construction construction;

  /** Segments whose stored construction was compared with the one in force since it was set. */
  private final java.util.Set<String> constructionChecked =
      java.util.concurrent.ConcurrentHashMap.newKeySet();

  /**
   * Who may admit and who may supersede, per scope (#22). Permissive by default: every authority
   * may do everything, which is the configuration every measurement in {@code EVIDENCE.md} used.
   */
  private volatile com.integrallis.memory.api.admission.WritePolicies writePolicies =
      com.integrallis.memory.api.admission.WritePolicies.permissive();

  /** Admission quota: a last-line defence against a compromised writer flooding the store (#56). */
  private volatile com.integrallis.memory.api.admission.AdmissionQuota quota =
      com.integrallis.memory.api.admission.AdmissionQuota.none();

  /** See {@link #lastWriteWins(boolean)} — the unconditional revoke-under-key arm. */
  private volatile boolean lastWriteWins;

  /**
   * A monotonic position per scope, so the journal is a log rather than a pile of lines.
   *
   * <p>Per scope rather than global: a tenant must be able to replay its own history from position
   * N without reading anyone else's, and a global counter would leak the write rate of other
   * tenants through the gaps in its own sequence.
   */
  private final java.util.Map<String, java.util.concurrent.atomic.AtomicLong> sequences =
      new java.util.concurrent.ConcurrentHashMap<>();

  /**
   * The declared relation schema. Empty by default, so cardinality falls back to what the extractor
   * wrote and behaviour is unchanged until a deployment declares a vocabulary.
   */
  private volatile PredicateResolver predicates =
      PredicateResolver.using(PredicateVocabulary.none());

  private final Optional<com.integrallis.memory.api.inference.Reranker> reranker;
  private final int rerankOverFetch;

  /**
   * Predicate that tests whether a type participates in claim supersession (#39). Null means all
   * types are conflict-bearing for backward compatibility.
   */
  private volatile java.util.function.Predicate<String> typeConflictBearing;

  /**
   * Typed decision gate (#69). When set, replaces (subject, predicate) supersession with a
   * model-based classification (duplicate / contradicts / new).
   */
  private volatile com.integrallis.memory.api.admission.TypedDecisionGate typedDecisionGate;

  /** The gate's confidence at or above which DUPLICATE and NEW act (#69); 0.7 is Graphiti's. */
  private volatile double gateDuplicateAt = DEFAULT_GATE_DUPLICATE_AT;

  /** The gate's confidence at or above which CONTRADICTS proceeds to supersession (#69). */
  private volatile double gateContradictsAt = DEFAULT_GATE_CONTRADICTS_AT;

  /** How long one classification may take before the (subject, predicate) rule decides (#69). */
  private volatile java.time.Duration gateTimeout = DEFAULT_GATE_TIMEOUT;

  /** {@code memory.server.admission.decision-gate.timeout} unless set: ten seconds. */
  public static final java.time.Duration DEFAULT_GATE_TIMEOUT = java.time.Duration.ofSeconds(10);

  /** Classifications that threw, timed out or answered nothing usable (#69, #456 review). */
  private final java.util.concurrent.atomic.AtomicLong gateFailures =
      new java.util.concurrent.atomic.AtomicLong();

  /**
   * Gate answers asked outside the write lock for an admission that runs under it (#456 review D5),
   * by candidate: {@link #gated} puts one here before it takes the lock, and the admission inside
   * reads it. An admission under the lock that finds none never asks the gate there.
   */
  private final ThreadLocal<java.util.Map<String, GateAnswer>> preparedGate =
      ThreadLocal.withInitial(java.util.HashMap::new);

  /**
   * How many times an admission asks the typed decision gate before giving up on it (#69). The gate
   * is asked outside the write lock; its answer is applied only if the incumbent it was asked about
   * is still the one admission would ask about, with the same content. Each time it is not, the
   * gate is asked again about the new incumbent; after this many stale answers the admission is
   * decided by the (subject, predicate) rule alone, and counted in {@link #gateFallbacks()}.
   */
  public static final int MAX_GATE_ATTEMPTS = 3;

  /** Gate answers found stale under the lock and asked again (#69). */
  private final java.util.concurrent.atomic.AtomicLong gateReRuns =
      new java.util.concurrent.atomic.AtomicLong();

  /** Admissions decided without the gate after {@link #MAX_GATE_ATTEMPTS} stale answers (#69). */
  private final java.util.concurrent.atomic.AtomicLong gateStaleFallbacks =
      new java.util.concurrent.atomic.AtomicLong();

  /**
   * Admissions that ran under a write lock their caller held, with no answer prepared, so the rule
   * decided rather than a model being called under the lock (#475 review).
   */
  private final java.util.concurrent.atomic.AtomicLong gateUnderLockFallbacks =
      new java.util.concurrent.atomic.AtomicLong();

  /** Gate answers an admission applied (#475 review): what {@code decisionGateCalls} reports. */
  private final java.util.concurrent.atomic.AtomicLong gateAnswersUsed =
      new java.util.concurrent.atomic.AtomicLong();

  /** Gate answers thrown away: stale under the lock, or arriving after the timeout (#475). */
  private final java.util.concurrent.atomic.AtomicLong gateAnswersDiscarded =
      new java.util.concurrent.atomic.AtomicLong();

  /**
   * Whose reach one write acts with (#469, #475 reviews): which stored records its admission may
   * compare the candidate with, close, re-verify or name. Every engine entry point that admits,
   * supersedes or acts on existing records takes one, so no such call compiles without saying.
   *
   * <p>A caller's write passes the secured store's view of the acting principal ({@code
   * SecuredMemoryStore.viewOf}: write permission, which includes clearance and visibility, and
   * agent ownership while agent memories are private). The system's own writes (consolidation over
   * the raw engine, benchmarks, tests of the engine itself) pass {@link #system}, naming why.
   *
   * <p>Identity is the {@code id}, a value: two views with one id are the same view. The id keys a
   * prepared gate answer for the length of one gated call only, so an answer asked under one view
   * is never applied under another; no registry of ids is kept. A caller builds the id from
   * everything its rule depends on (the secured store: the principal and the isolation policy in
   * force).
   *
   * @param id what this view is, as a value
   * @param admits whether the write may compare with, close or name a stored record
   * @param system whether this is the system's own write ({@link #system}) rather than a caller's
   */
  public record CandidateAccess(
      String id,
      java.util.function.Predicate<MemoryRecord> admits,
      boolean system,
      java.util.function.UnaryOperator<MemoryRecord> shown) {

    /** Every record: the engine's own writes, and the default nowhere a caller can reach. */
    static final CandidateAccess ALL = new CandidateAccess("system: all", record -> true, true);

    public CandidateAccess {
      java.util.Objects.requireNonNull(id, "id");
      java.util.Objects.requireNonNull(admits, "admits");
      java.util.Objects.requireNonNull(shown, "shown");
    }

    /** A view that shows records as they are stored. */
    public CandidateAccess(
        String id, java.util.function.Predicate<MemoryRecord> admits, boolean system) {
      this(id, admits, system, java.util.function.UnaryOperator.identity());
    }

    /**
     * This view, for a caller shown each record as {@code shown} renders it (#493: without the ids
     * of records it may not read). A conditional write then matches the hash of the record as shown
     * as well as the stored one, and a conflict reports the shown hash.
     */
    public CandidateAccess showing(java.util.function.UnaryOperator<MemoryRecord> shown) {
      return new CandidateAccess(id, admits, system, shown);
    }

    /** A caller's view, {@code id} naming what its rule depends on. */
    public static CandidateAccess of(String id, java.util.function.Predicate<MemoryRecord> admits) {
      return new CandidateAccess(id, admits, false);
    }

    /**
     * The whole segment, for a write the system makes on its own behalf; {@code why} names it.
     * Never for a write a principal asked for.
     */
    public static CandidateAccess system(String why) {
      java.util.Objects.requireNonNull(why, "why");
      return new CandidateAccess("system: " + why, record -> true, true);
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof CandidateAccess that && id.equals(that.id);
    }

    @Override
    public int hashCode() {
      return id.hashCode();
    }
  }

  /** The admission lookups {@link #candidates} reads, named so admission code holds no index. */
  enum Lookup {
    /** Records by content hash. */
    CONTENT_HASH,
    /** Records by claim key (subject, predicate). */
    CLAIM
  }

  /**
   * A record a locked sequence will admit, named before the lock so the typed decision gate can be
   * asked about it outside the lock (#456, #475 review): the record exactly as admission will store
   * it, after every rewrite admission applies (a PII policy's redaction, stamping), and the version
   * it closes when it replaces one, which the gate is never asked about.
   *
   * @param record the record as admission will store it
   * @param closes the id of the version the admission closes, or {@code null}
   */
  public record GateCandidate(MemoryRecord record, String closes) {

    public GateCandidate {
      Objects.requireNonNull(record, "record");
    }

    /** A record admitted on its own. */
    public static GateCandidate of(MemoryRecord record) {
      return new GateCandidate(record, null);
    }

    /** A record that replaces the version {@code closes}, as an update or a SUPERSEDE does. */
    public static GateCandidate replacing(MemoryRecord record, String closes) {
      return new GateCandidate(record, Objects.requireNonNull(closes, "closes"));
    }
  }

  /**
   * What the gate answered about one incumbent, asked outside the write lock. {@link #NONE}: there
   * was no incumbent to ask about, and the answer holds only while there still is none. {@link
   * #RULE}: decide by the (subject, predicate) rule alone (the gate failed, or its answers kept
   * going stale), whatever the incumbent is now.
   */
  private record GateAnswer(
      String incumbentId,
      String incumbentHash,
      com.integrallis.memory.api.temporal.TemporalValidity incumbentValidity,
      com.integrallis.memory.api.admission.TypedDecisionGate.Result result) {

    static final GateAnswer NONE = new GateAnswer(null, null, null, null);
    static final GateAnswer RULE = new GateAnswer(null, null, null, null);
  }

  /** Graphiti's duplicate threshold, the first setting #69 names. */
  public static final double DEFAULT_GATE_DUPLICATE_AT = 0.7;

  /**
   * The default most invalidation claims one record may hold (#503). A record is normally closed
   * once, by one claim; more come only from independent invalidations merged by union, and from a
   * caller retracting a retired memory again. 64 leaves that room many times over, and bounds the
   * worst case, where every claim is retroactive and the vectors index keeps each one, at a 1,793
   * byte {@code _claims} column (ClaimsColumnAtTheLimitTest), against about 280 KB measured at
   * 10,000 claims when #503 was filed.
   */
  public static final int DEFAULT_MAX_CLAIMS_PER_RECORD = 64;

  /** Graphiti's contradiction threshold, the first setting #69 names. */
  public static final double DEFAULT_GATE_CONTRADICTS_AT = 0.8;

  /**
   * Intent classifier (#391). When set, classifies recall queries by intent; temporal and
   * contradiction queries skip rerank. It changes nothing else: expansion depth stays the
   * configured graphHops. When null (the default), every query is treated as GENERAL.
   */
  private volatile com.integrallis.memory.api.inference.IntentClassifier intentClassifier;

  // What the precision stage did since start (#289, #391): reranked, or skipped by the difficulty
  // gate or the intent gate. Counted so a deployment reports whether a gate fired, not only that
  // it is configured; recalls with no reranker or one candidate are counted in none of them.
  private final java.util.concurrent.atomic.AtomicLong rerankRuns =
      new java.util.concurrent.atomic.AtomicLong();

  /** The #478 deepening's cap, as a multiple of a recall's first depth; 1 never deepens. */
  private volatile int recallDeepening = 16;

  /** Whether recall applies an authored stale_after at read time (#58); off by default. */
  private volatile boolean excludeStale;

  /** Whether a secured recall appends the current version of a historical record (#520). */
  private volatile boolean appendCurrentVersion;

  /** The most invalidation claims one record may hold (#503); see {@link #maxClaimsPerRecord}. */
  private volatile int maxClaimsPerRecord = DEFAULT_MAX_CLAIMS_PER_RECORD;

  /** Claims refused because their record was at {@link #maxClaimsPerRecord} (#503). */
  private final java.util.concurrent.atomic.AtomicLong claimLimitRefusals =
      new java.util.concurrent.atomic.AtomicLong();

  /** Whether admission counts exact repetitions on the memory they repeat (#85); off by default. */
  private volatile boolean repetitionCounter;

  /** Recalls whose window was still short when the deepening reached its cap (#478). */
  private final java.util.concurrent.atomic.AtomicLong recallDeepeningCapped =
      new java.util.concurrent.atomic.AtomicLong();

  private final java.util.concurrent.atomic.AtomicLong rerankSkippedByGate =
      new java.util.concurrent.atomic.AtomicLong();
  private final java.util.concurrent.atomic.AtomicLong rerankSkippedByIntent =
      new java.util.concurrent.atomic.AtomicLong();

  /** Composes a memory store with semantic retrieval only. */
  public MemoryStore(DocumentStore documents, VectorIndex index) {
    this(documents, index, null);
  }

  /**
   * Composes a memory store with both semantic and lexical retrieval, so recall can fuse the two.
   *
   * @param textIndex the lexical index, or {@code null} for semantic-only retrieval
   */
  public MemoryStore(DocumentStore documents, VectorIndex index, TextIndex textIndex) {
    this(documents, index, textIndex, RetrievalSettings.defaults());
  }

  /** Composes a memory store with explicit retrieval settings, for tuning and measurement. */
  public MemoryStore(
      DocumentStore documents, VectorIndex index, TextIndex textIndex, RetrievalSettings settings) {
    this(documents, index, textIndex, settings, null, 3);
  }

  /**
   * Composes a memory store whose hybrid recall runs a reranking stage: fusion over-fetches {@code
   * rerankOverFetch * k} candidates and the reranker orders what survives validity filtering.
   * Config is part of the evidence — callers that record {@link RetrievalSettings#describe()} must
   * record the reranker beside it, because a switch that isn't recorded poisons ablation.
   *
   * @param reranker the precision stage, or {@code null} for none
   * @param rerankOverFetch candidates fetched per requested result when reranking (the reference
   *     system used 3)
   */
  public MemoryStore(
      DocumentStore documents,
      VectorIndex index,
      TextIndex textIndex,
      RetrievalSettings settings,
      com.integrallis.memory.api.inference.Reranker reranker,
      int rerankOverFetch) {
    this.rawDocuments = Objects.requireNonNull(documents, "documents");
    this.documents = new BelowEpochHidden(documents);
    this.index = Objects.requireNonNull(index, "index");
    this.textIndex = Optional.ofNullable(textIndex);
    this.settings = Objects.requireNonNull(settings, "settings");
    this.fusion =
        switch (settings.fusionType()) {
          case ADDITIVE -> new AdditiveNormalisedFusion();
          case ADAPTIVE -> new AdaptiveFusion();
          case RRF -> new ReciprocalRankFusion(settings.fusionSmoothing());
        };
    this.reranker = Optional.ofNullable(reranker);
    if (rerankOverFetch < 1) {
      throw new IllegalArgumentException("rerankOverFetch must be at least 1");
    }
    this.rerankOverFetch = rerankOverFetch;
  }

  /**
   * Adaptive fusion's gate as recalls have exercised it (#12), for {@code /api/v1/config}: the
   * rule, how many recalls were fused, and how many zeroed a channel or found every channel flat,
   * counted since this store was opened. Only counts: no score, candidate count or weight from any
   * recall, since those belong to whoever recalled and {@code /config} is store-global (review of
   * #600). Only {@code gate = off (fusion=<type>)} under any other fusion.
   */
  public java.util.Map<String, String> fusionGate() {
    if (!(fusion instanceof AdaptiveFusion)) {
      return java.util.Map.of(
          "gate",
          "off (fusion=" + settings.fusionType().name().toLowerCase(java.util.Locale.ROOT) + ")");
    }
    return adaptiveGates.describe();
  }

  /**
   * Installs the relation equivalence used when widening a claim lookup.
   *
   * <p>Settable rather than constructor-injected because it is a policy a deployment may reload — a
   * vocabulary is a file an administrator edits, not a property of the store's construction.
   */
  public void predicateEquivalence(PredicateEquivalence value) {
    this.equivalence = value == null ? PredicateEquivalence.none() : value;
  }

  /**
   * Installs the type-scoped conflict-bearing predicate (#39). A type whose identifier fails this
   * predicate is admitted beside an incumbent with the same subject and predicate rather than
   * superseding it. When null or unset, every type is treated as conflict-bearing for backward
   * compatibility.
   *
   * @param predicate tests a {@link com.integrallis.memory.api.model.MemoryRecord#typeId()}; may be
   *     {@code null} to restore the default
   */
  public void typeConflictBearing(java.util.function.Predicate<String> predicate) {
    this.typeConflictBearing = predicate;
  }

  /**
   * Installs a typed decision gate (#69) that classifies admission candidates against incumbents as
   * DUPLICATE, CONTRADICTS, or NEW. When set and confident, this replaces the legacy (subject,
   * predicate) supersession check.
   *
   * @param gate the decision model, or {@code null} to remove
   */
  public void typedDecisionGate(com.integrallis.memory.api.admission.TypedDecisionGate gate) {
    typedDecisionGate(gate, DEFAULT_GATE_DUPLICATE_AT, DEFAULT_GATE_CONTRADICTS_AT);
  }

  /**
   * Installs a typed decision gate (#69) with its two thresholds. A DUPLICATE or NEW answer acts at
   * or above {@code duplicateAt}; a CONTRADICTS answer proceeds to supersession at or above {@code
   * contradictsAt}. Any answer below its threshold leaves the decision to the (subject, predicate)
   * rule, exactly as with no gate installed.
   *
   * @param gate the decision model, or {@code null} to remove
   * @param duplicateAt confidence in {@code [0, 1]} at which DUPLICATE and NEW act
   * @param contradictsAt confidence in {@code [0, 1]} at which CONTRADICTS acts
   */
  public void typedDecisionGate(
      com.integrallis.memory.api.admission.TypedDecisionGate gate,
      double duplicateAt,
      double contradictsAt) {
    typedDecisionGate(gate, duplicateAt, contradictsAt, DEFAULT_GATE_TIMEOUT);
  }

  /**
   * As {@link #typedDecisionGate(com.integrallis.memory.api.admission.TypedDecisionGate, double,
   * double)}, with how long one classification may take. A classification that takes longer, throws
   * or answers nothing usable is a failure: the (subject, predicate) rule decides that admission,
   * and the failure is counted in {@link #gateFailures()}. A failing gate never fails an admission.
   *
   * @param timeout positive; the longest one classification may take
   */
  public void typedDecisionGate(
      com.integrallis.memory.api.admission.TypedDecisionGate gate,
      double duplicateAt,
      double contradictsAt,
      java.time.Duration timeout) {
    Objects.requireNonNull(timeout, "timeout");
    if (timeout.isZero() || timeout.isNegative()) {
      throw new IllegalArgumentException("gate timeout must be positive: " + timeout);
    }
    if (!(duplicateAt >= 0.0 && duplicateAt <= 1.0)
        || !(contradictsAt >= 0.0 && contradictsAt <= 1.0)) {
      throw new IllegalArgumentException(
          "gate thresholds must be in [0, 1]: duplicate="
              + duplicateAt
              + " contradicts="
              + contradictsAt);
    }
    synchronized (writeLock) {
      this.gateDuplicateAt = duplicateAt;
      this.gateContradictsAt = contradictsAt;
      this.gateTimeout = timeout;
      this.typedDecisionGate = gate;
    }
  }

  /** How long one classification may take before the (subject, predicate) rule decides (#69). */
  public java.time.Duration gateTimeout() {
    return gateTimeout;
  }

  /** Classifications that threw, timed out or answered nothing usable since start (#69). */
  public long gateFailures() {
    return gateFailures.get();
  }

  /** Gate answers found stale under the write lock and asked again since start (#69). */
  public long gateReRuns() {
    return gateReRuns.get();
  }

  /**
   * Admissions the (subject, predicate) rule decided although a gate was installed: stale, under a
   * held lock, or a failed classification, summed (#69, #475 review).
   */
  public long gateFallbacks() {
    return gateStaleFallbacks.get() + gateUnderLockFallbacks.get() + gateFailures.get();
  }

  /** Admissions decided by the rule after {@link #MAX_GATE_ATTEMPTS} stale answers (#69). */
  public long gateStaleFallbacks() {
    return gateStaleFallbacks.get();
  }

  /** Admissions under a held write lock with no prepared answer, decided by the rule (#475). */
  public long gateUnderLockFallbacks() {
    return gateUnderLockFallbacks.get();
  }

  /** Gate answers an admission applied since start (#475 review). */
  public long gateAnswersUsed() {
    return gateAnswersUsed.get();
  }

  /** Gate answers thrown away since start: stale under the lock, or late after the timeout. */
  public long gateAnswersDiscarded() {
    return gateAnswersDiscarded.get();
  }

  /**
   * Which rule decides whether a claim on an incumbent's (subject, predicate) supersedes it, for
   * {@code /config}: {@code subject-predicate} with no gate installed, otherwise {@code
   * typed-decision-gate} with its thresholds, the (subject, predicate) rule being the fallback
   * below them.
   */
  public String describeSupersessionPath() {
    var gate = typedDecisionGate;
    return gate == null
        ? "subject-predicate"
        : "typed-decision-gate duplicate>="
            + gateDuplicateAt
            + " new>="
            + gateDuplicateAt
            + " contradicts>="
            + gateContradictsAt
            + " timeout="
            + gateTimeout
            + " fallback=subject-predicate";
  }

  /**
   * Installs an intent classifier (#391) that routes recall queries to the appropriate strategy.
   *
   * @param classifier the classifier, or {@code null} to remove
   */
  public void intentClassifier(com.integrallis.memory.api.inference.IntentClassifier classifier) {
    this.intentClassifier = classifier;
  }

  /**
   * The installed intent classifier (#391), so a deployment can report whether the gate is on;
   * empty when none is installed, which is the default.
   */
  public Optional<com.integrallis.memory.api.inference.IntentClassifier> intentClassifier() {
    return Optional.ofNullable(intentClassifier);
  }

  /** Recalls whose candidates the reranker ordered, since start (#289). */
  public long rerankRuns() {
    return rerankRuns.get();
  }

  /**
   * Applies an authored {@code stale_after} at read time (#58, owner decision "read-time + one
   * setting"): when on, a recall leaves out every memory whose {@code stale_after} has come by the
   * recall's valid-time instant ({@link com.integrallis.memory.api.temporal.StaleAfter#isStaleAt}),
   * the same instant a STALE claim from {@link LifecycleMaintenance} would close it at. Nothing is
   * written: the record stays open until maintenance journals the closure, and a recall as of an
   * earlier instant still serves it. Off by default, which is the behaviour before the setting
   * existed: a passed date takes effect only when maintenance runs.
   */
  public void excludeStale(boolean on) {
    this.excludeStale = on;
  }

  /** Whether recall applies an authored {@code stale_after} at read time (#58). */
  public boolean excludeStale() {
    return excludeStale;
  }

  /**
   * Couples a historical record to its current version at recall (#520, owner decision 2026-12-08):
   * when on, a secured recall that serves a historical record also serves, after the ranked
   * results, each current record {@link #currentVersionsOf} finds for it, and marks both ({@link
   * #CURRENT_VERSION_KEY}, {@link #CURRENT_VERSION_OF_KEY}). Off by default: whether the coupling
   * improves answers on knowledge updates is unmeasured.
   */
  public void appendCurrentVersion(boolean on) {
    this.appendCurrentVersion = on;
  }

  /** Whether a secured recall appends the current version of a historical record (#520). */
  public boolean appendCurrentVersion() {
    return appendCurrentVersion;
  }

  /**
   * The current records {@code served} has been replaced by (#520): for a record that is not
   * current, the current record at the end of its {@link #SUPERSEDED_BY_KEY} chain; for a derived
   * record marked {@link com.integrallis.memory.api.model.Derivation#STALE_SOURCE_KEY}, the current
   * record at the end of each retired source's chain. A source that was forgotten or erased, rather
   * than superseded or corrected, names no successor and brings nothing.
   *
   * <p>The chain is followed only through records {@code through} admits, the retired source
   * included, so a caller's read rule decides every hop: a chain that passes through a record the
   * caller may not read ends there and brings nothing. The record found must be current, not
   * pending review, not stale at {@code now} under {@link #excludeStale}, and, when the recall
   * names a known-at instant, held as known then ({@code knownAt}: a record recorded after it is
   * not served by a recall as of what the store knew then); the first current record of a chain
   * that fails one of these ends that chain. A chain longer than 64 hops, or one that loops, brings
   * nothing.
   *
   * <p>The recall's other narrowing (types, metadata equality, minimum importance, owner agents) is
   * not applied: the record found is not a match for the query but the current version of a record
   * that was, so it comes whatever its type or importance. Access is applied, by {@code through}
   * and by the caller's own checks on what is served.
   *
   * @param knownAt the recall's known-at instant, empty for what the store knows now
   * @return the current records found, in the order found, each with the retired source it was
   *     found through (none for the served record's own chain); empty when there is none
   */
  public List<CurrentVersion> currentVersionsOf(
      MemoryRecord served,
      java.util.function.Predicate<MemoryRecord> through,
      Instant now,
      Optional<Instant> knownAt) {
    Objects.requireNonNull(served, "served");
    Objects.requireNonNull(through, "through");
    Objects.requireNonNull(now, "now");
    Objects.requireNonNull(knownAt, "knownAt");
    var found = new ArrayList<CurrentVersion>();
    if (!isCurrent(served)) {
      headOf(served, through, now, knownAt)
          .filter(head -> !head.id().equals(served.id()))
          .ifPresent(head -> found.add(new CurrentVersion(head, Optional.empty())));
    }
    for (var sourceId :
        com.integrallis.memory.api.model.Derivation.sourceIdsOf(
            served.metadata().get(com.integrallis.memory.api.model.Derivation.STALE_SOURCE_KEY))) {
      get(served.scope(), sourceId)
          .filter(through)
          .filter(source -> !isCurrent(source))
          .flatMap(source -> headOf(source, through, now, knownAt))
          .filter(head -> !head.id().equals(served.id()))
          .ifPresent(head -> found.add(new CurrentVersion(head, Optional.of(sourceId))));
    }
    return List.copyOf(found);
  }

  /** The servable current record at the end of {@code closed}'s supersededBy chain (#520). */
  private Optional<MemoryRecord> headOf(
      MemoryRecord closed,
      java.util.function.Predicate<MemoryRecord> through,
      Instant now,
      Optional<Instant> knownAt) {
    var seen = new java.util.HashSet<String>(List.of(closed.id()));
    var cursor = closed;
    for (var hop = 0; hop < 64; hop++) {
      var next = cursor.metadata().get(SUPERSEDED_BY_KEY);
      if (next == null || next.isBlank() || !seen.add(next)) {
        return Optional.empty();
      }
      var record = get(cursor.scope(), next).filter(through);
      if (record.isEmpty()) {
        return Optional.empty();
      }
      if (isCurrent(record.get())) {
        return Optional.of(record.get())
            .filter(head -> !"pending".equals(head.metadata().get(REVIEW_KEY)))
            .filter(head -> !staleAtRead(head, now))
            .filter(head -> holdsAt(head, now, knownAt));
      }
      cursor = record.get();
    }
    return Optional.empty();
  }

  /**
   * "Strengthen on repetition" as an admission counter (#85, owner decision "all three"). When on,
   * an admission that is an exact duplicate of a stored memory counts the repetition on that memory
   * ({@link com.integrallis.memory.api.model.Repetitions}: the count and when it was last repeated,
   * both outside content identity), so the repeat is still not a new memory. Lifecycle maintenance
   * reads the count as strength: a decaying type's half-life is multiplied by one plus the count,
   * from the later of the last access and the last repetition. Off by default, the behaviour before
   * the counter existed: a duplicate writes nothing. Unmeasured: neither dataset here records
   * repeated statements with gold, so whether it helps is no data, not no effect.
   */
  public void repetitionCounter(boolean on) {
    this.repetitionCounter = on;
  }

  /** Whether admission counts exact repetitions (#85). */
  public boolean repetitionCounter() {
    return repetitionCounter;
  }

  /**
   * Caps how deep a secured recall fetches when records the caller is not served fill a retriever's
   * window (#478, review of #487): at most {@code factor} times the first depth ({@code k ×
   * overFetch}), doubling from it. Another agent's private records never count against it, since
   * they are excluded inside the index; it bounds what cannot be, such as records held for
   * clearance. 1 never fetches deeper. Default 16.
   *
   * @throws IllegalArgumentException if {@code factor} is below 1
   */
  public void recallDeepening(int factor) {
    if (factor < 1) {
      throw new IllegalArgumentException("recall deepening must be 1 or more: " + factor);
    }
    this.recallDeepening = factor;
  }

  /** The #478 deepening's cap, as a multiple of a recall's first depth. */
  public int recallDeepening() {
    return recallDeepening;
  }

  /** Secured recalls that stopped at the deepening cap with fewer results than asked (#478). */
  public long recallDeepeningCapped() {
    return recallDeepeningCapped.get();
  }

  /**
   * Bounds how many invalidation claims one record holds (#503; owner decision: refuse the next
   * claim). A write that would leave a stored record holding more claims than this, and more than
   * it held before, is refused with {@link ClaimLimitException} and counted ({@link
   * #claimLimitRefusals}); nothing is written. The check sits where every path rewrites a stored
   * record, so a REST retraction, an event, a lifecycle expiry and a library caller's own claim all
   * meet it. A record already holding the claim is not refused, since the claims are a set. Default
   * {@value #DEFAULT_MAX_CLAIMS_PER_RECORD}.
   *
   * @throws IllegalArgumentException if {@code limit} is below 1
   */
  public void maxClaimsPerRecord(int limit) {
    if (limit < 1) {
      throw new IllegalArgumentException("the claim limit per record must be 1 or more: " + limit);
    }
    this.maxClaimsPerRecord = limit;
  }

  /** The most invalidation claims one record may hold (#503). */
  public int maxClaimsPerRecord() {
    return maxClaimsPerRecord;
  }

  /** Claims refused since start because their record was at the claim limit (#503). */
  public long claimLimitRefusals() {
    return claimLimitRefusals.get();
  }

  /** A claim refused because its record already holds the most claims allowed (#503). */
  public static final class ClaimLimitException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    ClaimLimitException(String id, int limit) {
      super(
          "memory "
              + id
              + " is at its claim limit of "
              + limit
              + " invalidation claims; the claim was refused and nothing changed"
              + " (memory.server.claims.max-per-record)");
    }
  }

  /**
   * Refuses a rewrite that grows {@code record}'s claims past {@link #maxClaimsPerRecord} (#503).
   * Decodes the stored version only when the new one is over the limit, so an ordinary rewrite pays
   * one size check.
   */
  private void requireWithinClaimLimit(MemoryRecord record, String stored) {
    var limit = maxClaimsPerRecord;
    var claims = record.validity().invalidations().size();
    if (claims <= limit) {
      return;
    }
    if (claims > decodeStored(stored).validity().invalidations().size()) {
      claimLimitRefusals.incrementAndGet();
      throw new ClaimLimitException(record.id(), limit);
    }
  }

  /** Recalls whose rerank the difficulty gate skipped as already confident, since start (#289). */
  public long rerankSkippedByGate() {
    return rerankSkippedByGate.get();
  }

  /** Recalls whose rerank the intent gate skipped (temporal, contradiction), since start (#391). */
  public long rerankSkippedByIntent() {
    return rerankSkippedByIntent.get();
  }

  /**
   * Which optional seams a deployment actually installed, for {@code /config} and for tests.
   *
   * <p>Exists because an audit on 2026-09-07 found {@link PredicateEquivalence} tested, documented
   * and installed nowhere: the field stayed {@code none()} in every deployment, so a declared
   * vocabulary bought cardinality and no cross-name correction. Nothing could see that. The seams
   * are settable rather than constructor-injected, so "was one set" is genuinely runtime state, and
   * the only honest way to answer it is to ask the store.
   *
   * <p>Reports identity, never configuration: an equivalence or a schema may be built from a
   * customer's vocabulary file, and this string goes to an operator endpoint.
   */
  public String describeSeams() {
    return "equivalence="
        + (equivalence == PredicateEquivalence.none() ? "none" : "installed")
        + " schema="
        + predicates.describe()
        + " journal="
        + (journal == null ? "none" : "installed")
        // The index by its class, because which one served a result decides whether that result
        // is exact. Brute force and ANN return almost the same answers, so a run that believed it
        // was on one while running the other would produce entirely plausible numbers.
        + " index="
        + index.getClass().getSimpleName()
        + " textIndex="
        + textIndex.map(t -> t.getClass().getSimpleName()).orElse("none");
  }

  /**
   * The embedding space the installed vector index is bound to, read off the index itself.
   *
   * <p>Asked of the index rather than of the embedder or a property, because the index is what
   * holds the vectors: an embedder can report one model while the collection on disk was filled by
   * another, and that disagreement is exactly what this exists to expose.
   */
  public java.util.Map<String, String> embeddingSpace() {
    return index.embeddingSpace();
  }

  /**
   * What the installed vector index found and did on its storage (#339), read off the index itself:
   * for the persistent vectors collection, damage recoveries, generations discarded, the damage
   * report's path and unpublished generations adopted. Empty for an index with nothing on disk.
   */
  public java.util.Map<String, String> indexDiagnostics() {
    return index.diagnostics();
  }

  /**
   * Installs the construction in force (#55): what every scope admitted to from now on is built
   * under. Null, the default, records nothing, so a store nobody configured behaves exactly as it
   * did before construction records existed.
   *
   * <p>Installing one is itself a configuration change, so every scope is checked again at its next
   * admission. Within one installation each scope is checked once: the comparison against the
   * stored construction is a key scan, and it belongs at a scope's first write after a change, not
   * on the hot path of every write.
   */
  public void construction(Construction value) {
    this.construction = value;
    constructionChecked.clear();
  }

  /** The construction in force, or empty when none was installed. */
  public Optional<Construction> construction() {
    return Optional.ofNullable(construction);
  }

  /**
   * The construction the scope's segment was last built under, or empty when it has none — a scope
   * never written to, or written only while no construction was installed.
   */
  public Optional<Construction.Revision> constructionOf(MemoryScope scope) {
    var history = constructionHistory(scope);
    return history.isEmpty() ? Optional.empty() : Optional.of(history.getLast());
  }

  /**
   * Every construction the scope's segment was built under, oldest first (#55). Answerable with the
   * journal off: the revisions live in the document store beside the records, one key each, and are
   * never rewritten. A revision this build cannot read is left out rather than guessed at.
   */
  public List<Construction.Revision> constructionHistory(MemoryScope scope) {
    Objects.requireNonNull(scope, "scope");
    var out = new java.util.ArrayList<Construction.Revision>();
    for (var key : documents.keysWithPrefix(constructionPrefixOf(scope.segmentKey()))) {
      documents.get(key).flatMap(MemoryStore::readRevision).ifPresent(out::add);
    }
    out.sort(java.util.Comparator.comparingInt(Construction.Revision::number));
    return List.copyOf(out);
  }

  /**
   * How many segments were last built under each construction, by fingerprint (#55) — so "were all
   * of these scopes built the same way" is one look. A segment whose latest revision this build
   * cannot read is counted under {@code unreadable}.
   */
  public java.util.Map<String, Integer> constructionCensus() {
    var latest = new java.util.HashMap<String, String>();
    var numbers = new java.util.HashMap<String, Integer>();
    for (var key : documents.keysWithPrefix(CONSTRUCTION_KEY_PREFIX)) {
      var rest = key.substring(CONSTRUCTION_KEY_PREFIX.length());
      var cut = rest.lastIndexOf(KEY_SEPARATOR);
      if (cut < 0) {
        continue;
      }
      var segment = rest.substring(0, cut);
      var number = revisionNumberOf(rest.substring(cut + 1));
      if (number > numbers.getOrDefault(segment, 0)) {
        numbers.put(segment, number);
        latest.put(segment, key);
      }
    }
    var census = new java.util.TreeMap<String, Integer>();
    for (var key : latest.values()) {
      var fingerprint =
          documents
              .get(key)
              .flatMap(MemoryStore::readRevision)
              .map(r -> r.construction().fingerprint())
              .orElse("unreadable");
      census.merge(fingerprint, 1, Integer::sum);
    }
    return java.util.Collections.unmodifiableMap(census);
  }

  /**
   * Records the construction in force for the scope's segment, when it differs from the one stored
   * — at a scope's first admission, and at its first admission after any change, a restart with
   * different settings being the realistic one. The journal line goes out under the write lock,
   * ahead of the admission that caused it, so the trail reads "built under X, then admitted".
   */
  private void recordConstruction(MemoryScope scope, Instant now) {
    var segment = scope.segmentKey();
    if (construction == null || constructionChecked.contains(segment)) {
      return;
    }
    synchronized (writeLock) {
      var current = construction;
      if (current == null || !constructionChecked.add(segment)) {
        return;
      }
      var prefix = constructionPrefixOf(segment);
      var highest = 0;
      String highestKey = null;
      for (var key : documents.keysWithPrefix(prefix)) {
        var number = revisionNumberOf(key.substring(prefix.length()));
        if (number > highest) {
          highest = number;
          highestKey = key;
        }
      }
      var previous =
          highestKey == null
              ? Optional.<Construction.Revision>empty()
              : documents.get(highestKey).flatMap(MemoryStore::readRevision);
      if (previous.isPresent() && previous.get().construction().equals(current)) {
        return;
      }
      var revision = new Construction.Revision(highest + 1, now, current);
      documents.put(
          prefix + String.format(java.util.Locale.ROOT, "%010d", revision.number()),
          revision.encode());
      var journalling = journal;
      if (journalling != null) {
        String changed;
        if (highestKey == null) {
          changed = "first admission";
        } else if (previous.isEmpty()) {
          changed = "previous revision unreadable";
        } else {
          changed =
              "changed: " + String.join(", ", previous.get().construction().differences(current));
        }
        journalling.record(
            new AdmissionJournal.Entry(
                    nextSequence(scope),
                    now,
                    segment,
                    CONSTRUCTION_LINE,
                    AdmissionJournal.Outcome.CONSTRUCTED,
                    Optional.empty(),
                    Optional.empty(),
                    Optional.empty(),
                    "revision "
                        + revision.number()
                        + " construction "
                        + current.fingerprint().substring(0, 12)
                        + "; "
                        + changed)
                .naming(List.of()));
      }
    }
  }

  private static String constructionPrefixOf(String segmentKey) {
    return CONSTRUCTION_KEY_PREFIX + segmentKey + KEY_SEPARATOR;
  }

  private static int revisionNumberOf(String suffix) {
    try {
      return Integer.parseInt(suffix);
    } catch (NumberFormatException e) {
      return 0;
    }
  }

  private static Optional<Construction.Revision> readRevision(String encoded) {
    try {
      return Optional.of(Construction.Revision.decode(encoded));
    } catch (IllegalArgumentException e) {
      return Optional.empty();
    }
  }

  /**
   * Writes one admission decision to the journal, if a deployment installed one.
   *
   * <p>Recorded here rather than at the call sites so that every branch of {@code decide} is
   * covered by construction: a decision that was added later and forgotten here would leave a gap
   * in an audit trail, which is worse than having no trail at all because the gap is invisible.
   */
  private void journalOf(AdmissionDecision decision, Instant now) {
    journalOf(decision, now, null);
  }

  /**
   * As {@link #journalOf(AdmissionDecision, Instant)}, naming the closed reading a stored candidate
   * reasserts (#125), when there is one.
   */
  private void journalOf(AdmissionDecision decision, Instant now, String reasserted) {
    var current = journal;
    if (current == null) {
      return;
    }
    var entry =
        switch (decision) {
          case AdmissionDecision.Admitted a ->
              entryFor(
                  a.candidate(), AdmissionJournal.Outcome.ADMITTED, null, "stored", now, List.of());
          case AdmissionDecision.ExactDuplicate d ->
              entryFor(
                  d.candidate(),
                  AdmissionJournal.Outcome.EXACT_DUPLICATE,
                  d.existingId(),
                  "identical content already stored",
                  now,
                  List.of());
          case AdmissionDecision.NearDuplicate d ->
              entryFor(
                  d.candidate(),
                  AdmissionJournal.Outcome.NEAR_DUPLICATE,
                  d.existingId(),
                  "similarity " + String.format("%.3f", d.similarity()),
                  now,
                  List.of());
          case AdmissionDecision.Contradicts c ->
              entryFor(
                  c.candidate(),
                  AdmissionJournal.Outcome.SUPERSEDED,
                  c.invalidatedId(),
                  "later claim bounded the earlier one",
                  now,
                  List.of());
          case AdmissionDecision.ContradictsUntrusted c ->
              entryFor(
                  c.candidate(),
                  AdmissionJournal.Outcome.SUPERSESSION_REFUSED,
                  c.unseatedId(),
                  "candidate less trusted than the incumbent",
                  now,
                  List.of());
          case AdmissionDecision.SupersessionDenied d ->
              entryFor(
                  d.candidate(),
                  AdmissionJournal.Outcome.SUPERSESSION_REFUSED,
                  d.unseatedId(),
                  "authority " + d.deniedAuthority() + " may not supersede in this scope",
                  now,
                  List.of());
          case AdmissionDecision.SpeakerPrecedenceHeld h ->
              entryFor(
                  h.candidate(),
                  AdmissionJournal.Outcome.SUPERSESSION_REFUSED,
                  h.unseatedId(),
                  "speaker-precedence: an assistant claim may not override a user claim",
                  now,
                  List.of());
          case AdmissionDecision.RoleOutranked r ->
              entryFor(
                  r.candidate(),
                  AdmissionJournal.Outcome.SUPERSESSION_REFUSED,
                  r.incumbentId(),
                  "role-precedence: candidate rank "
                      + r.candidateRank()
                      + ", incumbent rank "
                      + r.incumbentRank()
                      + " (zero is highest)",
                  now,
                  List.of());
          case AdmissionDecision.PossibleUpdate p ->
              entryFor(
                  p.candidate(),
                  AdmissionJournal.Outcome.POSSIBLE_UPDATE,
                  p.incumbentId(),
                  "possible update (similarity="
                      + String.format("%.3f", p.similarity())
                      + "): "
                      + p.reason(),
                  now,
                  List.of());
          case AdmissionDecision.Refused r ->
              entryFor(
                  r.candidate(),
                  AdmissionJournal.Outcome.REFUSED,
                  r.otherId().orElse(null),
                  r.reason(),
                  now,
                  // A refusal's reason may repeat the record it names (a near duplicate's
                  // original).
                  r.otherId().map(List::of).orElse(List.of()));
        };
    if (reasserted != null) {
      entry =
          new AdmissionJournal.Entry(
                  entry.sequence(),
                  entry.at(),
                  entry.scope(),
                  entry.recordId(),
                  entry.outcome(),
                  entry.subject(),
                  entry.predicate(),
                  entry.otherId(),
                  entry.detail() + "; reasserts closed reading " + reasserted,
                  entry.authority(),
                  entry.agent(),
                  entry.epoch())
              .naming(union(entry.namedIds().orElse(List.of()), List.of(reasserted)));
    }
    current.record(entry);
  }

  /**
   * A line about {@code record}. {@code named} is every other record id the detail names (#686):
   * each writer states it, so a journal read checks ids, never the text.
   */
  private AdmissionJournal.Entry entryFor(
      MemoryRecord record,
      AdmissionJournal.Outcome outcome,
      String otherId,
      String detail,
      Instant now,
      List<String> named) {
    return new AdmissionJournal.Entry(
            nextSequence(record.scope()),
            now,
            record.scope().segmentKey(),
            record.id(),
            outcome,
            java.util.Optional.ofNullable(record.metadata().get("subject")),
            java.util.Optional.ofNullable(record.metadata().get("predicate")),
            java.util.Optional.ofNullable(otherId),
            detail,
            authorityOf(record),
            record.scope().agentId())
        .naming(named);
  }

  /**
   * The record's declared authority; a malformed one is journalled as unspecified, never thrown
   * here.
   */
  private static java.util.Optional<com.integrallis.memory.api.provenance.WriteAuthority>
      authorityOf(MemoryRecord record) {
    try {
      return com.integrallis.memory.api.provenance.WriteAuthority.of(record.metadata());
    } catch (IllegalArgumentException e) {
      return java.util.Optional.empty();
    }
  }

  private long nextSequence(MemoryScope scope) {
    return sequences
        .computeIfAbsent(scope.segmentKey(), k -> new java.util.concurrent.atomic.AtomicLong())
        .getAndIncrement();
  }

  /**
   * How many bytes of a torn final line opening the admission journal cut off (#234), 0 when it was
   * intact or no journal is installed.
   */
  public long journalTornBytesDropped() {
    var current = journal;
    return current == null ? 0 : current.tornBytesDropped();
  }

  /**
   * Where admission decisions are recorded, or null for nowhere.
   *
   * <p>Null rather than {@link AdmissionJournal#none()} so the hot path skips the call entirely
   * when no deployment asked for a journal, which is the configuration every measurement in {@code
   * EVIDENCE.md} was taken under.
   */
  public void admissionJournal(AdmissionJournal value) {
    admissionJournalLocked(value);
  }

  /**
   * Whether this process holds the store as its writer (#317), so attaching a journal may rewrite
   * it: a journal attached after an erasure was certified has the erasure re-applied to it, and
   * only a writer removes the lines from the file (a reader hides them). True unless the host says
   * otherwise; set before the journal.
   */
  public void writer(boolean writer) {
    this.writer = writer;
  }

  private volatile boolean writer = true;

  /**
   * Re-applies every recorded erasure to a journal being attached (#317): its lines below each
   * erasure's epoch are hidden at once and, by a writer, removed from the file, before the journal
   * serves a read. So a journal attached late, after an erasure was certified PURGED while it was
   * not attached, never keeps that erasure's lines, whatever the wiring order.
   */
  private void reapplyErasures(
      AdmissionJournal installed, java.util.Map<String, Long> lowestEpoch) {
    var ledger = erasureLedger;
    if (ledger == null) {
      return;
    }
    var hiddenBy = new java.util.LinkedHashMap<ErasureCertificate, Integer>();
    for (var entry : ledger.entries()) {
      var segmentKey = entry.segment().segmentKey();
      // Only a segment with a line below the erasure's epoch is redacted: the one read of the
      // journal made on attach (lowestEpoch) skips the rest, and each segment that does need it
      // costs one more read of the journal, in redactBelow. Not one read per ledger entry, which
      // the ledger keeps for good.
      var lowest = lowestEpoch.get(segmentKey);
      if (entry.selection().isEmpty() && (lowest == null || lowest >= entry.segmentEpoch())) {
        continue;
      }
      var hidden =
          entry.selection().isPresent()
              ? installed.redactRecords(segmentKey, entry.selection().get().allRecordIds())
              : installed.redactBelow(segmentKey, entry.segmentEpoch());
      if (entry.selection().isPresent() && hidden.isEmpty()) {
        throw new IllegalStateException("journal cannot reapply selected-record erasure");
      }
      if (hidden.isPresent() && hidden.getAsInt() > 0) {
        hiddenBy.put(entry, hidden.getAsInt());
      }
    }
    if (hiddenBy.isEmpty()) {
      return;
    }
    if (!writer) {
      // A reader hides the lines but may not rewrite the file or the ledger. Said once, and counted
      // (journalLinesAwaitingWriter): the next writer command or server start removes them.
      var purged = 0;
      for (var hidden : hiddenBy.entrySet()) {
        if (hidden.getKey().purgeStatus()
            == com.integrallis.memory.api.erasure.PurgeStatus.PURGED) {
          purged += hidden.getValue();
        }
      }
      if (purged > 0) {
        awaitingWriter.addAndGet(purged);
        if (warnedAwaitingWriter.compareAndSet(false, true)) {
          System.getLogger(MemoryStore.class.getName())
              .log(
                  System.Logger.Level.WARNING,
                  "the admission journal holds {0} lines of erasures already certified PURGED"
                      + " (a journal restored or attached late); they are hidden from every read,"
                      + " and the next writer command or server start removes them from disk",
                  purged);
        }
      }
      return;
    }
    if (installed.purgeRedactions().isEmpty()) {
      return; // still hidden; the next pass or writer start removes them
    }
    // Removed now: counted toward each erasure's journalEntriesRedacted (#317), on the certificate
    // if it is already PURGED, else by the pass that certifies it.
    for (var hidden : hiddenBy.entrySet()) {
      var entry = hidden.getKey();
      if (entry.purgeStatus() == com.integrallis.memory.api.erasure.PurgeStatus.PURGED) {
        ledger.record(withJournalRedacted(entry, hidden.getValue()));
      } else {
        removedAtAttach.merge(
            com.integrallis.memory.api.erasure.ErasureLedger.identityOf(entry),
            hidden.getValue(),
            Integer::sum);
      }
    }
  }

  /** {@code entry} with {@code more} journal lines added to its count. */
  private static ErasureCertificate withJournalRedacted(ErasureCertificate entry, int more) {
    return new ErasureCertificate(
        entry.segment(),
        entry.requestId(),
        entry.erasedAt(),
        entry.recordsErased(),
        entry.method(),
        entry.issuedBy(),
        java.util.OptionalInt.of(entry.journalEntriesRedacted().orElse(0) + more),
        entry.purgeStatus(),
        entry.purgeDeadline(),
        entry.purgedAt(),
        entry.segmentEpoch(),
        entry.journalRedactable(),
        entry.selection());
  }

  /** Journal lines removed on attach for erasures not yet purged, by identity, for the pass. */
  private final java.util.concurrent.ConcurrentHashMap<String, Integer> removedAtAttach =
      new java.util.concurrent.ConcurrentHashMap<>();

  private final java.util.concurrent.atomic.AtomicLong awaitingWriter =
      new java.util.concurrent.atomic.AtomicLong();

  private final java.util.concurrent.atomic.AtomicBoolean warnedAwaitingWriter =
      new java.util.concurrent.atomic.AtomicBoolean();

  /**
   * Journal lines of erasures already certified PURGED that a reader's attach found on disk and
   * could only hide (#317): a journal restored or attached late. The next writer removes them.
   */
  public long journalLinesAwaitingWriter() {
    return awaitingWriter.get();
  }

  /**
   * Removes from the journal file the lines erasures hid there (#317): for a writer's start, when
   * the journal was attached by a process that may not rewrite it.
   */
  public void purgeJournalRedactions() {
    var current = journal;
    if (current != null && current.purgeRedactions().isPresent()) {
      awaitingWriter.set(0);
    }
  }

  private void admissionJournalLocked(AdmissionJournal value) {
    // Every line is stamped with its segment's erasure epoch as it is recorded (#317), so what an
    // erasure removes from the journal is decided per line by epoch, as for records and sessions.
    this.journal =
        value == null
            ? null
            : AdmissionJournal.quiet(
                AdmissionJournal.stamping(value, this::journalStampOf, this::epochOf));
    if (journal != null) {
      journalEpochs.clear();
      var lowestEpoch = new java.util.HashMap<String, Long>();
      value
          .read()
          .ifPresent(
              entries ->
                  entries.forEach(
                      entry -> {
                        journalEpochs.merge(entry.scope(), entry.epoch(), Math::max);
                        if (entry.outcome() != AdmissionJournal.Outcome.EXCISED) {
                          lowestEpoch.merge(entry.scope(), entry.epoch(), Math::min);
                        }
                      }));
      epochs.clear();
      reapplyErasures(journal, lowestEpoch);
    }
    // Monotonic across a restart (#50): continue each scope's sequence after what the journal
    // already holds, or "replay from N" would meet the same N twice.
    if (journal != null) {
      journal
          .read()
          .ifPresent(
              entries ->
                  entries.forEach(
                      e ->
                          sequences
                              .computeIfAbsent(
                                  e.scope(), k -> new java.util.concurrent.atomic.AtomicLong())
                              .accumulateAndGet(e.sequence() + 1, Math::max)));
    }
  }

  /**
   * Installs the ledger erasures are recorded in (#317); an in-memory one unless given. Set it
   * before the journal, so the journal's pending redactions are re-applied from it.
   */
  public void erasureLedger(com.integrallis.memory.api.erasure.ErasureLedger value) {
    this.erasureLedger = Objects.requireNonNull(value, "value");
    epochs.clear();
    erasedRecordIds.clear();
    erasedSourceTurns.clear();
    value.entries().forEach(this::installSelection);
  }

  private final java.util.concurrent.ConcurrentHashMap<String, java.util.Set<String>>
      erasedRecordIds = new java.util.concurrent.ConcurrentHashMap<>();

  private final java.util.concurrent.ConcurrentHashMap<
          String, java.util.Set<ErasureCertificate.SourceTurn>>
      erasedSourceTurns = new java.util.concurrent.ConcurrentHashMap<>();

  java.util.Set<ErasureCertificate.SourceTurn> selectedSourceTurns(MemoryScope scope) {
    return erasedSourceTurns.getOrDefault(scope.segmentKey(), java.util.Set.of());
  }

  /** Counts frozen nonempty selections; restored copy discovery does not change this boundary. */
  long selectedErasureGeneration(MemoryScope scope) {
    return erasureLedger.entries().stream()
        .filter(entry -> entry.segment().equals(scope.segment()))
        .filter(
            entry ->
                entry
                    .selection()
                    .filter(selection -> !selection.allRecordIds().isEmpty())
                    .isPresent())
        .count();
  }

  /** The request ids of the selected erasures of {@code author} in {@code scope}'s partition. */
  java.util.Set<String> selectedErasuresOf(MemoryScope scope, String author) {
    var ids = new java.util.HashSet<String>();
    for (var entry : erasureLedger.entries()) {
      if (entry.segment().equals(scope.segment())
          && entry.selection().filter(selection -> selection.author().equals(author)).isPresent())
        ids.add(entry.requestId());
    }
    return java.util.Set.copyOf(ids);
  }

  /** Reopens the purge of every selected erasure of {@code author}: a restored copy was seen. */
  void reopenSelectionsOf(MemoryScope scope, String author) {
    synchronized (writeLock) {
      for (var entry : erasureLedger.entries()) {
        if (!entry.segment().equals(scope.segment())
            || entry.selection().filter(selection -> selection.author().equals(author)).isEmpty())
          continue;
        installSelection(
            erasureLedger.observeCopies(scope.tenantId(), entry.requestId(), java.util.Set.of()));
        erasureCopyListener.run();
      }
    }
  }

  /** Unknown restored state may contain any selected record; certify none until it is covered. */
  void rememberUnattributedRestoredState(MemoryScope scope) {
    synchronized (writeLock) {
      for (var entry : erasureLedger.entries()) {
        if (!entry.segment().equals(scope.segment())
            || entry.selection().filter(selection -> !selection.allRecordIds().isEmpty()).isEmpty())
          continue;
        installSelection(
            erasureLedger.observeCopies(scope.tenantId(), entry.requestId(), java.util.Set.of()));
        erasureCopyListener.run();
      }
    }
  }

  void rememberErasedSourceTurns(
      MemoryScope scope, java.util.Set<ErasureCertificate.SourceTurn> observed) {
    if (observed.isEmpty()) return;
    synchronized (writeLock) {
      for (var entry : erasureLedger.entries()) {
        if (!entry.segment().equals(scope.segment())
            || entry.selection().isEmpty()
            || java.util.Collections.disjoint(
                entry.selection().orElseThrow().sourceTurns(), observed)) continue;
        installSelection(
            erasureLedger.observeCopies(scope.tenantId(), entry.requestId(), java.util.Set.of()));
        erasureCopyListener.run();
      }
    }
  }

  private void installSelection(ErasureCertificate entry) {
    entry
        .selection()
        .ifPresent(
            selection ->
                erasedSourceTurns.compute(
                    entry.segment().segmentKey(),
                    (key, previous) -> {
                      var turns = new java.util.HashSet<ErasureCertificate.SourceTurn>();
                      if (previous != null) turns.addAll(previous);
                      turns.addAll(selection.sourceTurns());
                      return java.util.Set.copyOf(turns);
                    }));
    entry
        .selection()
        .ifPresent(
            selection ->
                erasedRecordIds.compute(
                    entry.segment().segmentKey(),
                    (key, previous) -> {
                      var ids =
                          new java.util.HashSet<>(
                              previous == null ? java.util.Set.<String>of() : previous);
                      ids.addAll(selection.allRecordIds());
                      return java.util.Set.copyOf(ids);
                    }));
  }

  private volatile Runnable erasureCopyListener = () -> {};

  /**
   * Notifies the host after discovered copy obligations have been recorded durably.
   *
   * @param listener a non-blocking notification, used by the facade to schedule their purge
   */
  public void onErasureCopiesDiscovered(Runnable listener) {
    erasureCopyListener = Objects.requireNonNull(listener, "listener");
  }

  /** Monotonic in-process selection revision; does not change the segment's storage epoch. */
  public long recordErasureRevision(MemoryScope scope) {
    return erasedRecordIds.getOrDefault(scope.segmentKey(), java.util.Set.of()).size();
  }

  /** The ledger erasures are recorded in. */
  public com.integrallis.memory.api.erasure.ErasureLedger erasureLedger() {
    return erasureLedger;
  }

  /**
   * How long after an erasure its bytes may stay on primary storage: every certificate's {@code
   * purgeDeadline} is its {@code erasedAt} plus this (#317).
   *
   * @throws IllegalArgumentException unless positive and at most {@link #MAX_PURGE_WINDOW}
   */
  public void purgeWindow(java.time.Duration value) {
    Objects.requireNonNull(value, "value");
    if (value.isZero() || value.isNegative() || value.compareTo(MAX_PURGE_WINDOW) > 0) {
      throw new IllegalArgumentException(
          "the purge window must be positive and at most " + MAX_PURGE_WINDOW + ": " + value);
    }
    this.purgeWindow = value;
  }

  /** The purge window in force. */
  public java.time.Duration purgeWindow() {
    return purgeWindow;
  }

  /**
   * The segment's erasure epoch (#317): 0 until its first erasure, and one more with each erasure.
   *
   * <p>Durable, monotonic, and assigned by the store alone. Every record and review item written to
   * the segment is stamped with the epoch current at the write, so a record stamped below an
   * erasure's epoch was written before that erasure, whatever its own timestamps say — which is
   * what lets the restore guard tell a restored record from a backdated new one without trusting a
   * clock or a client-supplied time.
   *
   * <p>A derivation (#340) reads it before it reads its sources and passes it to {@link
   * #requireEpoch} under the write lock before it writes: if an erasure ran in between, the
   * derivation was computed from erased data and is refused.
   */
  public long erasureEpoch(MemoryScope scope) {
    Objects.requireNonNull(scope, "scope");
    return epochOf(scope.segment().segmentKey());
  }

  /**
   * The segment's epoch: the highest of every durable source (#317), because any one of them can be
   * rolled back or missing on its own: the document store's own key (raised at each erasure's
   * write-ahead step), the ledger's erasures of the segment other than BEGUN ones (whose epoch the
   * key already carries once raised), and the highest epoch the journal stamped on a line of it. A
   * journal that outlived its store (persistence off, or a store restored from an older backup)
   * must never see an epoch handed out twice.
   */
  private long epochOf(String segmentKey) {
    return epochs.computeIfAbsent(
        segmentKey,
        k -> {
          var stored = documents.get(EPOCH_KEY_PREFIX + k).map(Long::parseLong).orElse(0L);
          var ledger = 0L;
          for (var entry : erasureLedger.entries()) {
            // A BEGUN entry's epoch is only planned: the store opens it in the erasure's own step.
            if (entry.segment().segmentKey().equals(k)
                && entry.purgeStatus() != com.integrallis.memory.api.erasure.PurgeStatus.BEGUN) {
              ledger = Math.max(ledger, entry.segmentEpoch());
            }
          }
          return Math.max(stored, Math.max(ledger, journalEpochs.getOrDefault(k, 0L)));
        });
  }

  /** The highest epoch the installed journal stamped on a line of each segment, read on install. */
  private final java.util.concurrent.ConcurrentHashMap<String, Long> journalEpochs =
      new java.util.concurrent.ConcurrentHashMap<>();

  /**
   * Refuses a write computed under an earlier erasure epoch (#340): throws when {@code scope}'s
   * epoch is no longer {@code expected}. Call it under the write lock, immediately before the write
   * it guards.
   *
   * @throws StaleErasureEpochException when the segment was erased since {@code expected} was read
   */
  public void requireEpoch(MemoryScope scope, long expected) {
    var current = erasureEpoch(scope);
    if (current != expected) {
      throw new StaleErasureEpochException(scope, expected, current);
    }
  }

  /** A write computed before an erasure of its segment, refused after it (#317, #340). */
  public static final class StaleErasureEpochException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    StaleErasureEpochException(MemoryScope scope, long expected, long current) {
      super(
          "segment "
              + scope.tenantId()
              + "/"
              + scope.scopeId()
              + " was erased since this write read it (erasure epoch "
              + expected
              + ", now "
              + current
              + ")");
    }
  }

  /** Moves the segment's epoch to {@code epoch}, durably; never backwards. Under the write lock. */
  private void raiseEpoch(String segmentKey, long epoch) {
    requireWriteLock();
    if (epochOf(segmentKey) < epoch) {
      documents.put(EPOCH_KEY_PREFIX + segmentKey, Long.toString(epoch));
      epochs.put(segmentKey, epoch);
    }
  }

  /**
   * The segment key at the front of {@code rest} ({@code <tenant>SEP<scope>SEP<id>}): up to the
   * second separator, parsed from the front so nothing in the id can move it (#317). Null when
   * there is no id part.
   */
  static String segmentKeyOf(String rest) {
    var first = rest.indexOf(KEY_SEPARATOR);
    var second = first < 0 ? -1 : rest.indexOf(KEY_SEPARATOR, first + 1);
    return second < 0 ? null : rest.substring(0, second);
  }

  /** {@code ~<epoch>~<value>}: the value with the epoch of the segment it is written to. */
  private String stamped(String segmentKey, String value) {
    return stamp(epochOf(segmentKey), value);
  }

  /** {@code ~<epoch>~<value>}, for the stores beside this one that stamp what they write. */
  static String stamp(long epoch, String value) {
    return STAMP + Long.toString(epoch) + STAMP + value;
  }

  /** The value without its stamp; a value written before stamps existed is returned as it is. */
  static String unstamped(String stored) {
    if (stored.isEmpty() || stored.charAt(0) != STAMP) {
      return stored;
    }
    return stored.substring(stored.indexOf(STAMP, 1) + 1);
  }

  /** The epoch a value was written under; 0 for one written before stamps existed. */
  static long stampOf(String stored) {
    if (stored.isEmpty() || stored.charAt(0) != STAMP) {
      return 0L;
    }
    return Long.parseLong(stored, 1, stored.indexOf(STAMP, 1), 10);
  }

  /** Decodes a stored long-term record, stamp or none: for tools that read the store directly. */
  public static MemoryRecord decodeStored(String stored) {
    return MemoryRecordCodec.decode(unstamped(Objects.requireNonNull(stored, "stored")));
  }

  private void putRecord(String key, MemoryRecord record) {
    requireSelectedSourcesLive(record);
    rawDocuments.put(key, stamp(provenanceEpoch(record), MemoryRecordCodec.encode(record)));
  }

  /**
   * The epoch a new record is stamped with (#317): its segment's current epoch, or, for a record
   * derived from others, the lowest epoch among its sources, so anything derived from content below
   * an erasure's epoch is itself below it, however late it is written. A source not stored counts
   * as the current epoch: an external id is a legitimate source, and a derivation that read a
   * source an erasure then removed is refused at write time by its read epoch.
   */
  private long provenanceEpoch(MemoryRecord record) {
    var segmentKey = record.scope().segmentKey();
    var epoch = epochOf(segmentKey);
    var prefix = keyPrefixOf(record.scope().segment());
    var sources =
        new ArrayList<String>(com.integrallis.memory.api.model.Derivation.sourceIdsOf(record));
    var rekeyedFrom =
        record
            .metadata()
            .get(com.integrallis.memory.core.consolidation.PredicateConsolidation.REKEYED_FROM_KEY);
    if (rekeyedFrom != null && !rekeyedFrom.isBlank()) {
      sources.add(rekeyedFrom);
    }
    for (var sourceId : sources) {
      var source = rawDocuments.get(prefix + sourceId).orElse(null);
      // A source not stored is not evidence of erasure (#317): an id from outside the store (a
      // ticket, a document) is a valid source, and a derivation that straddled an erasure is
      // refused at write time by its read epoch. So it counts as the current epoch.
      if (source != null) {
        epoch = Math.min(epoch, stampOf(source));
      }
    }
    return epoch;
  }

  /**
   * Rewrites a stored record keeping the epoch it was first written under (#317): a touch or a
   * closing changes the record, not when it was written, so a rewrite racing an erasure cannot lift
   * an erased record above the erasure's epoch and out of its reach.
   */
  private void rewriteRecord(String key, MemoryRecord record, String stored) {
    requireSelectedSourcesLive(record);
    rawDocuments.put(key, stamp(stampOf(stored), MemoryRecordCodec.encode(record)));
  }

  private static java.util.Set<String> erasureSources(MemoryRecord record) {
    var sources =
        new java.util.HashSet<>(com.integrallis.memory.api.model.Derivation.sourceIdsOf(record));
    for (var key :
        List.of(
            com.integrallis.memory.core.consolidation.PredicateConsolidation.REKEYED_FROM_KEY,
            TaskRevertPlan.REINSTATES_KEY)) {
      var id = record.metadata().get(key);
      if (id != null && !id.isBlank()) {
        sources.add(id);
      }
    }
    return sources;
  }

  private void requireSelectedSourcesLive(MemoryRecord record) {
    if (!selectedSourcesLive(record)) {
      throw new SelectedSourceErasedException();
    }
  }

  /** A derived write refers to a permanently erased record or source turn. */
  public static final class SelectedSourceErasedException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    private SelectedSourceErasedException() {
      this("record or its source was physically erased");
    }

    SelectedSourceErasedException(String message) {
      super(message);
    }
  }

  /** Whether a selected erasure permanently reserved this ID in the given partition. */
  public boolean isRecordIdErased(MemoryScope scope, String id) {
    return erasedRecordIds.getOrDefault(scope.segmentKey(), java.util.Set.of()).contains(id);
  }

  /** The same permanent-ID check for long-term records and session staging. */
  boolean selectedSourcesLive(MemoryRecord record) {
    return selectedSourcesLive(record, erasedRecordIds.get(record.scope().segmentKey()))
        && !usesSelectedTurns(record, selectedSourceTurns(record.scope()));
  }

  private static boolean usesSelectedTurns(
      MemoryRecord record, java.util.Set<ErasureCertificate.SourceTurn> turns) {
    if (turns.isEmpty()
        || (!record.metadata().containsKey(WorkingMemorySessions.SOURCE_TURNS)
            && !record.metadata().containsKey(WorkingMemorySessions.SOURCE_TURN_REFS)))
      return false;
    return !java.util.Collections.disjoint(turns, SelectedSourceTurns.of(record));
  }

  private static java.util.Set<String> rootsIncludingSourceTurns(
      java.util.Set<String> roots,
      java.util.Set<ErasureCertificate.SourceTurn> turns,
      List<MemoryRecord> candidates) {
    var all = new java.util.HashSet<>(roots);
    for (var record : candidates) {
      if (usesSelectedTurns(record, turns)) all.add(record.id());
    }
    return all;
  }

  static boolean selectedSourcesLive(MemoryRecord record, java.util.Set<String> erased) {
    return erased == null
        || (!erased.contains(record.id())
            && erasureSources(record).stream().noneMatch(erased::contains));
  }

  /** Descendants of the permanent IDs, including copies spread across restored sessions. */
  java.util.Set<String> selectedCopyIds(MemoryScope scope, List<MemoryRecord> staged) {
    var roots = erasedRecordIds.getOrDefault(scope.segmentKey(), java.util.Set.of());
    if (roots.isEmpty()) return java.util.Set.of();
    var candidates = erasureCandidates(scope, staged);
    // A concurrent purge persists copy IDs before deleting their provenance. Read the monotonic
    // tombstones after the graph snapshot, so a disappearing edge remains covered by its ID.
    return selectedClosure(
        rootsIncludingSourceTurns(
            erasedRecordIds.getOrDefault(scope.segmentKey(), java.util.Set.of()),
            selectedSourceTurns(scope),
            candidates),
        candidates);
  }

  private List<MemoryRecord> erasureCandidates(MemoryScope scope, List<MemoryRecord> staged) {
    var records = new ArrayList<>(staged);
    for (var key : rawDocuments.keysWithPrefix(keyPrefixOf(scope.segment()))) {
      rawDocuments.get(key).map(MemoryStore::decodeStored).ifPresent(records::add);
    }
    return records;
  }

  /** Linear graph walk, independent of record order, with cycles visited once. */
  static java.util.Set<String> selectedClosure(
      java.util.Set<String> roots, List<MemoryRecord> records) {
    var dependents = new java.util.HashMap<String, java.util.Set<String>>();
    for (var record : records) {
      for (var source : erasureSources(record)) {
        dependents.computeIfAbsent(source, ignored -> new java.util.HashSet<>()).add(record.id());
      }
    }
    var erased = new java.util.HashSet<>(roots);
    var pending = new java.util.ArrayDeque<>(roots);
    while (!pending.isEmpty()) {
      for (var id : dependents.getOrDefault(pending.removeFirst(), java.util.Set.of())) {
        if (erased.add(id)) pending.addLast(id);
      }
    }
    return java.util.Set.copyOf(erased);
  }

  /** Persist discovered copy identities before removing the provenance that identifies them. */
  void rememberErasedCopies(MemoryScope scope, List<MemoryRecord> staged) {
    synchronized (writeLock) {
      if (!erasedRecordIds.containsKey(scope.segmentKey())) return;
      var candidates = erasureCandidates(scope, staged);
      for (var entry : erasureLedger.entries()) {
        if (entry.selection().isEmpty() || !entry.segment().equals(scope.segment())) continue;
        var selected = entry.selection().orElseThrow();
        var ids =
            rootsIncludingSourceTurns(selected.allRecordIds(), selected.sourceTurns(), candidates);
        if (candidates.stream().allMatch(record -> selectedSourcesLive(record, ids))) continue;
        var copies = selectedClosure(ids, candidates);
        var updated = erasureLedger.observeCopies(scope.tenantId(), entry.requestId(), copies);
        installSelection(updated);
        erasureCopyListener.run();
      }
    }
  }

  /** Holds the selected-ID write barrier through a session mutation, including its side effects. */
  void withSelectedSourcesLive(List<MemoryRecord> records, Runnable write) {
    synchronized (writeLock) {
      records.forEach(this::requireSelectedSourcesLive);
      write.run();
    }
  }

  private static boolean reviewNames(
      com.integrallis.memory.api.review.ReviewItem item, java.util.Set<String> ids) {
    return ids.contains(item.candidateId())
        || item.incumbentId().filter(ids::contains).isPresent()
        || item.derivedFrom().stream().anyMatch(ids::contains)
        || item.namedIds().stream().flatMap(List::stream).anyMatch(ids::contains);
  }

  private void requireReviewSourcesLive(String encoded) {
    if (erasedRecordIds.isEmpty()) {
      return;
    }
    var item = ReviewItemCodec.decode(encoded);
    var ids = erasedRecordIds.get(item.segment().segmentKey());
    if (ids != null && !ids.isEmpty() && (item.namedIds().isEmpty() || reviewNames(item, ids))) {
      throw new IllegalStateException("review provenance is unknown or names an erased record");
    }
  }

  /** Review keys are {@code review:<segment key><separator><item id>}. */
  private void putReview(String key, String encoded) {
    requireReviewSourcesLive(encoded);
    // A rewrite (resolving, closing) keeps the item's first stamp, so it cannot lift an item
    // written before an erasure above the erasure's epoch (#317).
    var existing = rawDocuments.get(key).orElse(null);
    if (existing != null) {
      rawDocuments.put(key, stamp(stampOf(existing), encoded));
      return;
    }
    var segmentKey = segmentKeyOf(key.substring(REVIEW_KEY_PREFIX.length()));
    rawDocuments.put(key, stamped(segmentKey, encoded));
  }

  /** A new review item stamped with {@code epoch}: a dream run's, captured before it read. */
  private void putReviewAt(String key, String encoded, long epoch) {
    requireReviewSourcesLive(encoded);
    rawDocuments.put(key, stamp(epoch, encoded));
  }

  /**
   * Physically removes what erasures left in this store's durable media (#317): compacts the
   * document store and the vector index, then rewrites the journal without the redacted segments.
   * Each call rewrites each store once, however many erasures are pending. The caller (the facade's
   * purge pass) records the ledger entries purged only after every store succeeded.
   *
   * <p>Not under this store's write lock, so remembering and recalling continue during the pass:
   * the document log and the journal compact copy-on-write and take their own locks only to
   * snapshot and to swap, and a write landing mid-pass is carried into the rewritten file. The
   * vector collection's compaction holds the collection's own writer lock while it rebuilds, so a
   * vector write waits for that part (vectors' design; not sliced here).
   *
   * @throws java.io.UncheckedIOException if a store could not be rewritten; each store's rewrite is
   *     crash-safe, so it is left whole, old or new, and the purge can be run again
   */
  public void purgeErasedBytes() {
    // Each store is attempted even when another fails: its rewrite is independent, and a failure
    // in one must not leave the others holding erased bytes until it recovers.
    var failures = new ArrayList<RuntimeException>();
    attemptPurge(documents::compact, failures);
    attemptPurge(index::compact, failures);
    var current = journal;
    if (current != null) {
      attemptPurge(
          () -> {
            if (current.purgeRedactions().isEmpty()) {
              throw new java.io.UncheckedIOException(
                  new java.io.IOException(
                      "the admission journal could not be rewritten without the erased segments"));
            }
          },
          failures);
    }
    if (!failures.isEmpty()) {
      var first = failures.getFirst();
      failures.subList(1, failures.size()).forEach(first::addSuppressed);
      throw first;
    }
  }

  private static void attemptPurge(Runnable rewrite, List<RuntimeException> failures) {
    try {
      rewrite.run();
    } catch (RuntimeException failure) {
      failures.add(failure);
    }
  }

  /**
   * The restore guard (#317): deletes from {@code scope}'s segment every record and review item
   * stamped with an erasure epoch below {@code epoch}, which only a restored backup (or a crash
   * between an erasure's write-ahead and its deletions) can hold, and raises the segment's epoch to
   * at least {@code epoch}, since a restored store rolls its epoch back too. Decided by the stamps
   * the store assigned, never by a record's own timestamps, so a backdated record written after the
   * erasure is kept and a clock stepped backwards changes nothing.
   *
   * @return the number of records and review items deleted
   */
  public int eraseRestored(MemoryScope scope, long epoch) {
    Objects.requireNonNull(scope, "scope");
    return deleteBelowCounting(scope.segment(), epoch, true);
  }

  /**
   * Deletes the segment's records stamped below {@code epoch}, with their index entries and
   * lookups, and its review items stamped below it: an erasure's own deletion, filtered by stamp,
   * never a blanket delete of the segment, so nothing written at or above the epoch is touched.
   *
   * @return the number of records deleted
   */
  private long deleteBelow(MemoryScope segment, long epoch) {
    return deleteBelowCounting(segment, epoch, false);
  }

  private int deleteBelowCounting(MemoryScope segment, long epoch, boolean countReviews) {
    return deleteCounting(segment, epoch, countReviews, Optional.empty());
  }

  private int deleteCounting(
      MemoryScope segment,
      long epoch,
      boolean countReviews,
      Optional<ErasureCertificate.Selection> selection) {
    var segmentKey = segment.segmentKey();
    var prefix = keyPrefixOf(segment);
    var removed = new java.util.HashSet<String>();
    var reviews = 0;
    var selectedIds =
        selection.map(ErasureCertificate.Selection::allRecordIds).orElse(java.util.Set.of());
    synchronized (writeLock) {
      if (selection.isEmpty()) {
        raiseEpoch(segmentKey, epoch);
      }
      for (var key : rawDocuments.keysWithPrefix(prefix)) {
        var stored = rawDocuments.get(key).orElse(null);
        if (stored != null
            && (selection.isPresent()
                ? selectedIds.contains(key.substring(prefix.length()))
                : stampOf(stored) < epoch)) {
          var id = key.substring(prefix.length());
          if (rawDocuments.delete(key)) {
            index.delete(segment, id);
            textIndex.ifPresent(text -> text.delete(segment, id));
            removed.add(id);
          }
        }
      }
      // A crash can remove the document before either index. The frozen IDs must also clean
      // orphaned index payloads; scanning only surviving documents would certify those bytes.
      if (selection.isPresent()) {
        for (var id : selectedIds) {
          var indexed = index.delete(segment, id);
          var lexical = textIndex.map(text -> text.delete(segment, id)).orElse(false);
          if (indexed || lexical) {
            removed.add(id);
          }
        }
      }
      for (var key : rawDocuments.keysWithPrefix(REVIEW_KEY_PREFIX + segmentKey + KEY_SEPARATOR)) {
        var stored = rawDocuments.get(key).orElse(null);
        if (stored != null
            && (selection.isPresent()
                ? reviewNames(ReviewItemCodec.decode(unstamped(stored)), selectedIds)
                : stampOf(stored) < epoch)
            && rawDocuments.delete(key)) {
          reviews++;
        }
      }
      // Plans queued for review (#54) restate the segment's subjects and relations, and were read
      // under an epoch this raise makes stale: they go with the segment's review items.
      queuedPlans.values().removeIf(plan -> plan.scope().segmentKey().equals(segmentKey));
      queuedPlanOrder.keySet().retainAll(queuedPlans.keySet());
      // A failed commit may already have removed every live key. Retry the frozen selection's
      // lookup cleanup and index publication even when this attempt deleted nothing new.
      var cleanupIds = selection.map(ErasureCertificate.Selection::allRecordIds).orElse(removed);
      claimIndex.remove(segment, cleanupIds);
      if (selection.isEmpty()) {
        // A crash may have removed documents before cleaning their lookup entries. Rebuilding
        // also drops those orphaned names while preserving records written in the new epoch.
        claimIndex.clear(segment);
        loadedClaimSegments.remove(segmentKey);
        for (var record : segmentRecords(segment)) claimIndex.index(record);
        loadedClaimSegments.add(segmentKey);
      }
      if (!cleanupIds.isEmpty()) {
        // Only this segment's entries (#496): record ids are unique within a segment, not across
        // them, so another tenant may hold the same bare id and must keep its lookups. No part of a
        // segment key may hold the separator, so the prefix names exactly this segment.
        var segmentPrefix = segmentKey + KEY_SEPARATOR;
        for (var lookup :
            List.of(
                idsByClaimKey,
                idsByContentHash,
                idsByDerivedSource,
                idsByMergeSurvivor,
                idsByRevertReinstated,
                idsBySuccessor)) {
          lookup
              .entrySet()
              .removeIf(
                  entry -> {
                    if (!entry.getKey().startsWith(segmentPrefix)) {
                      return false;
                    }
                    entry.getValue().removeAll(cleanupIds);
                    return entry.getValue().isEmpty();
                  });
        }
        cleanupIds.forEach(id -> ownerById.remove(segmentKey + KEY_SEPARATOR + id));
        separatorIdsBySegment.computeIfPresent(
            segmentKey,
            (unused, ids) -> {
              ids.removeAll(cleanupIds);
              return ids.isEmpty() ? null : ids;
            });
        cleanupIds.forEach(
            id ->
                segmentsById.computeIfPresent(
                    id,
                    (unused, segments) -> {
                      segments.remove(segmentKey);
                      return segments.isEmpty() ? null : segments;
                    }));
        commitIndexes();
      }
    }
    return removed.size() + (countReviews ? reviews : 0);
  }

  /**
   * The restore guard's journal half (#317): hides every journal line of the erased segment written
   * under an erasure epoch below the erasure's, other than {@code EXCISED} lines, and says how many
   * there are; the next purge pass removes them. Decided per line by the epoch it was stamped with,
   * never by where an {@code EXCISED} line stands, so a journal restored from before a second
   * erasure, or a crash between an erasure's write-ahead entry and its deletions, is handled like
   * any other case. Lines written before epochs existed read as epoch 0.
   *
   * @return how many journal lines the next purge pass removes, 0 when there are none, or empty
   *     when the journal could not redact
   */
  public java.util.OptionalInt reRedactJournal(ErasureCertificate erasure) {
    Objects.requireNonNull(erasure, "erasure");
    var current = journal;
    if (current == null) {
      return java.util.OptionalInt.of(0);
    }
    return erasure.selection().isPresent()
        ? current.redactRecords(
            erasure.segment().segmentKey(), erasure.selection().get().allRecordIds())
        : current.redactBelow(erasure.segment().segmentKey(), erasure.segmentEpoch());
  }

  /**
   * What the purge pass records as {@code erasure}'s journal count (#317): the lines {@link
   * #reRedactJournal} marks for this pass, plus those a writer's journal attach already removed for
   * it. Separate from {@link #reRedactJournal}, which the restore guard also calls to decide
   * whether anything was restored, and which must not count the attach's lines as restored.
   */
  public java.util.OptionalInt journalRedactedFor(ErasureCertificate erasure) {
    var counted = reRedactJournal(erasure);
    var atAttach =
        removedAtAttach.remove(
            com.integrallis.memory.api.erasure.ErasureLedger.identityOf(erasure));
    return atAttach == null || counted.isEmpty()
        ? counted
        : java.util.OptionalInt.of(counted.getAsInt() + atAttach);
  }

  /**
   * What happens to a derived memory when one of its sources is retired (#267). {@code OFF} unless
   * a deployment chooses otherwise, which is the behaviour every measurement before #267 ran under.
   * It decides only what the store does to the derived record; a consolidation tier over the facade
   * re-derives its summaries on a correction, an update, a deletion or a forget under every value.
   */
  public void derivedSourcePolicy(com.integrallis.memory.api.model.DerivedSourcePolicy value) {
    this.derivedSourcePolicy = Objects.requireNonNull(value, "value");
  }

  /** The derived-source policy in force (#267). */
  public com.integrallis.memory.api.model.DerivedSourcePolicy derivedSourcePolicy() {
    return derivedSourcePolicy;
  }

  /**
   * The current derived memories a retirement of {@code sourceIds} would flag or retire under the
   * policy in force (#267), following derivation upward (a section, then the arc built from it);
   * empty under {@code OFF}. Read from the source-to-derived index, not a scan. What a forget's dry
   * run lists so that the preview is the whole effect.
   */
  public List<String> derivedAffectedBy(MemoryScope scope, java.util.Collection<String> sourceIds) {
    Objects.requireNonNull(scope, "scope");
    Objects.requireNonNull(sourceIds, "sourceIds");
    if (derivedSourcePolicy == com.integrallis.memory.api.model.DerivedSourcePolicy.OFF) {
      return List.of();
    }
    var affected = new java.util.LinkedHashSet<String>();
    var assumedRetired = new java.util.HashSet<String>(sourceIds);
    var frontier = new java.util.ArrayDeque<String>(sourceIds);
    while (!frontier.isEmpty()) {
      var next = frontier.poll();
      var reach = new ArrayList<>(currentDerivedOf(scope, next));
      // A copy merged into this record, or the belief a task revert reinstated as this record,
      // stands in for it (#532, #554): what was derived from it is reached as if it cited this one.
      var record = get(scope, next).orElse(null);
      if (record != null) {
        for (var standIn : standingFor(record, assumedRetired)) {
          reach.addAll(currentDerivedOf(scope, standIn.id()));
        }
      }
      for (var derived : reach) {
        if (affected.add(derived.id())) {
          frontier.add(derived.id());
        }
      }
    }
    return List.copyOf(affected);
  }

  /**
   * Runs {@code work} and answers with it and the ids of the derived memories it flagged or retired
   * (#267), for a caller that certifies what an operation did, such as a scoped forget.
   */
  public <T> Cascaded<T> collectingDerived(java.util.function.Supplier<T> work) {
    Objects.requireNonNull(work, "work");
    var outer = cascadeSink.get();
    var sink = outer != null ? outer : new java.util.LinkedHashSet<String>();
    cascadeSink.set(sink);
    try {
      var result = work.get();
      cascadeRetiredSources();
      return new Cascaded<>(result, List.copyOf(sink));
    } finally {
      if (outer == null) {
        cascadeSink.remove();
      }
    }
  }

  /**
   * The derived-source cascade (#267) under {@code policy}, as {@code /config} reports it: the
   * policy, which retirements trigger the cascade, which do not, and what erasure does. Under
   * {@code off} no derived record reacts to a retirement, and only erasure's deletion is named
   * (#554).
   */
  public static String describeDerivedCascade(
      com.integrallis.memory.api.model.DerivedSourcePolicy policy) {
    Objects.requireNonNull(policy, "policy");
    var erasure = " erasure=deletes-derived-under-every-policy";
    if (policy == com.integrallis.memory.api.model.DerivedSourcePolicy.OFF) {
      return "policy=off triggers=none" + erasure;
    }
    return "policy="
        + policy.configName()
        + " triggers="
        + CASCADING_REASONS.stream().map(Enum::name).sorted().collect(Collectors.joining(","))
        + " ignores=EXPIRED,STALE,re-key,folded-into-this-summary,duplicate-merge"
        + " mergedCopy=stands-in-for-survivor revertReinstated=believed"
        + " turnForgotten=unfolds-compaction-summary retireAuthority=CONSOLIDATION"
        + erasure;
  }

  /**
   * The retirements that make a derived memory restate something the store no longer believes
   * (#267). Expiry and authored staleness are left out: a consolidation exists to outlive the
   * episodes it condensed, and decaying them must not decay it.
   */
  private static final java.util.Set<InvalidationReason> CASCADING_REASONS =
      java.util.Collections.unmodifiableSet(
          java.util.EnumSet.of(
              InvalidationReason.SUPERSEDED,
              InvalidationReason.CONTRADICTED,
              InvalidationReason.RETRACTED,
              InvalidationReason.CORRECTED,
              InvalidationReason.ERASED,
              InvalidationReason.FORGOTTEN,
              InvalidationReason.SOURCE_RETIRED));

  /** The writer named on a claim the derived-source cascade lands (#267). */
  public static final String DERIVATION_WRITER = "derivation";

  private static boolean isCurrent(MemoryRecord record) {
    return record.validity().isOpenValidity() && record.validity().isCurrentRecord();
  }

  /**
   * Every record in the segment whose {@code derivedFrom} names {@code sourceId}, any state, read
   * from the source-to-derived index rather than a scan. What a removal walks to close the
   * consolidation summaries over a record when no live tier covers it (#657).
   */
  public List<MemoryRecord> derivedOf(MemoryScope scope, String sourceId) {
    var ids = idsByDerivedSource.get(scope.segmentKey() + KEY_SEPARATOR + sourceId);
    if (ids == null || ids.isEmpty()) {
      return List.of();
    }
    var out = new ArrayList<MemoryRecord>(ids.size());
    for (var id : ids) {
      get(scope, id)
          .filter(
              record ->
                  com.integrallis.memory.api.model.Derivation.sourceIdsOf(record)
                      .contains(sourceId))
          .filter(record -> liveCitation(record, sourceId))
          .ifPresent(out::add);
    }
    out.sort(Comparator.comparing(MemoryRecord::id));
    return out;
  }

  /**
   * Whether a record's citation of another is followed by the derived-source cascade (#685). A
   * caller may cite a record it may not read; that citation must be inert, exactly as one of an id
   * nothing holds, or the cascade (a stale mark, a review item, a retirement, or a record kept
   * current) would tell the caller the hidden record exists. The secured store installs the rule; a
   * store with none follows every citation.
   */
  @FunctionalInterface
  public interface CitationReach {
    /** Whether {@code citing}'s citation of {@code cited}, a stored record, is live. */
    boolean live(MemoryRecord citing, MemoryRecord cited);
  }

  private volatile CitationReach citationReach = (citing, cited) -> true;

  /** Installs the rule deciding which citations the derived-source cascade follows (#685). */
  public void citationReach(CitationReach reach) {
    this.citationReach = Objects.requireNonNull(reach, "reach");
  }

  /**
   * The record {@code citing} cites as {@code citedId}, as a reader of the citation may follow it
   * (#685): the stored record in {@code citing}'s scope when the citation is live ({@link
   * CitationReach}), empty when nothing holds the id or the citation is inert, alike. What a
   * validator re-reading a fact's source looks the source up with.
   */
  public Optional<MemoryRecord> cited(MemoryRecord citing, String citedId) {
    return get(citing.scope(), citedId).filter(cited -> citationReach.live(citing, cited));
  }

  /** Whether {@code citing}'s citation of {@code citedId} is live; one naming nothing stored is. */
  private boolean liveCitation(MemoryRecord citing, String citedId) {
    var cited = get(citing.scope(), citedId);
    return cited.isEmpty() || citationReach.live(citing, cited.get());
  }

  /**
   * The current records of the segment whose {@code derivedFrom} names {@code sourceId}, read from
   * the source-to-derived index rather than a scan, whatever the derived-source policy. What a
   * removal looks up to retire the trunks built over a claim (E127).
   */
  public List<MemoryRecord> currentDerivedOf(MemoryScope scope, String sourceId) {
    return derivedOf(scope, sourceId).stream().filter(MemoryStore::isCurrent).toList();
  }

  /**
   * Runs the derived-source cascade (#267) for every source closed since it last ran. Called at the
   * end of each operation that closes records, after that operation's own journal lines, so a
   * derived record's line follows its source's. Re-entrant calls return at once: the running loop
   * picks up whatever the cascade itself closes (a section retired, then the arc built only from
   * it).
   */
  private void cascadeRetiredSources() {
    if (retiredSources.isEmpty()) {
      return;
    }
    synchronized (writeLock) {
      if (cascading) {
        return;
      }
      cascading = true;
      try {
        MemoryRecord source;
        while ((source = retiredSources.poll()) != null) {
          cascadeFrom(source);
        }
      } finally {
        cascading = false;
      }
    }
  }

  private void cascadeFrom(MemoryRecord closed) {
    var policy = derivedSourcePolicy;
    if (policy == com.integrallis.memory.api.model.DerivedSourcePolicy.OFF) {
      return;
    }
    // Re-read: the queued version may predate a claim landed by the same operation.
    var source = get(closed.scope(), closed.id()).orElse(closed);
    if (isCurrent(source)
        || source
            .metadata()
            .containsKey(
                com.integrallis.memory.core.consolidation.PredicateConsolidation.REKEYED_TO_KEY)) {
      // A re-key moves the same content to a new version: nothing it supported changed.
      return;
    }
    if (believed(source, new java.util.HashSet<>())) {
      // A duplicate merge (#532): the survivor holds the same content, so nothing derived from the
      // copy stopped being believed. The copy stands in for the survivor instead (below, when the
      // survivor itself is retired).
      return;
    }
    var triggering =
        source.validity().invalidations().stream()
            .filter(claim -> CASCADING_REASONS.contains(claim.reason()))
            .toList();
    if (triggering.isEmpty()) {
      return;
    }
    var at =
        triggering.stream()
            .map(InvalidationClaim::recordedAt)
            .max(Comparator.naturalOrder())
            .orElseThrow();
    var reasons =
        triggering.stream()
            .map(claim -> claim.reason().name())
            .distinct()
            .sorted()
            .collect(Collectors.joining(","));
    // What cites the retired record, then what cites a record standing in for it: a copy merged
    // into it (#532), or the belief a task revert reinstated as it (#554), unless that is believed
    // on its own. Each is named by the record it actually cites.
    var cited = new ArrayList<MemoryRecord>();
    cited.add(source);
    cited.addAll(standingFor(source, java.util.Set.of()));
    for (var named : cited) {
      for (var derived : currentDerivedOf(named.scope(), named.id())) {
        // A source folded INTO this record (compaction retires what it summarises, naming the
        // summary as the cause) is not a retirement the summary should react to.
        // Decided by the fold's own record of the summary (#528), not only its current hash.
        if (foldedInto(named, derived)) {
          continue;
        }
        if (policy == com.integrallis.memory.api.model.DerivedSourcePolicy.RETIRE_EXCLUSIVE
            && allSourcesRetired(derived)) {
          var refusal =
              retirementRefusal(
                  Optional.of(com.integrallis.memory.api.provenance.WriteAuthority.CONSOLIDATION),
                  writePolicies.forScope(derived.scope()),
                  "retire derived memories");
          if (refusal == null) {
            retireDerived(derived, named, reasons, at);
            continue;
          }
          journalConsolidation(
              derived,
              AdmissionJournal.Outcome.REFUSED,
              named.id(),
              "derived memory kept current although every source is retired: " + refusal,
              com.integrallis.memory.api.provenance.WriteAuthority.CONSOLIDATION,
              at,
              List.of());
        }
        flagDerived(derived, named.id(), reasons, at, new java.util.HashSet<>());
      }
    }
  }

  private boolean allSourcesRetired(MemoryRecord derived) {
    for (var sourceId : com.integrallis.memory.api.model.Derivation.sourceIdsOf(derived)) {
      var source = get(derived.scope(), sourceId);
      // An inert citation (#685) is a source that is not there, as an id nothing holds is.
      if (source.isPresent()
          && citationReach.live(derived, source.get())
          && believed(source.get(), new java.util.HashSet<>())) {
        return false;
      }
    }
    return true;
  }

  /**
   * Whether {@code record}'s content is still believed (#532): it is current, or it is a copy a
   * duplicate merge retired ({@link #MERGED_INTO_KEY}) and its survivor is still believed, or a
   * task revert reinstated it as a version that is still believed (#554).
   */
  private boolean believed(MemoryRecord record, java.util.Set<String> visited) {
    return believed(record, visited, java.util.Set.of());
  }

  /**
   * {@link #believed(MemoryRecord, java.util.Set)} as it would be with the records named in {@code
   * assumedRetired} retired: what a dry run asks before anything is.
   */
  private boolean believed(
      MemoryRecord record, java.util.Set<String> visited, java.util.Set<String> assumedRetired) {
    if (isCurrent(record) && !assumedRetired.contains(record.id())) {
      return true;
    }
    if (!visited.add(record.id())) {
      return false;
    }
    for (var version : revertReinstatementsOf(record)) {
      if (believed(version, visited, assumedRetired)) {
        return true;
      }
    }
    var survivorId = mergeSurvivorOf(record);
    if (survivorId == null) {
      return false;
    }
    var survivor = get(record.scope(), survivorId).orElse(null);
    return survivor != null && believed(survivor, visited, assumedRetired);
  }

  /**
   * The versions a task revert wrote to reinstate {@code record} (#554): each names it under {@link
   * TaskRevertPlan#REINSTATES_KEY}, carries {@link TaskRevertPlan#TASK_REVERT_KEY} and holds its
   * content. Read from the reinstatement index, each checked against its decoded version.
   */
  private List<MemoryRecord> revertReinstatementsOf(MemoryRecord record) {
    var ids = idsByRevertReinstated.get(record.scope().segmentKey() + KEY_SEPARATOR + record.id());
    if (ids == null || ids.isEmpty()) {
      return List.of();
    }
    var out = new ArrayList<MemoryRecord>();
    for (var id : new java.util.TreeSet<>(ids)) {
      get(record.scope(), id)
          .filter(version -> record.id().equals(revertOriginIdOf(version)))
          .filter(version -> version.content().equals(record.content()))
          .ifPresent(out::add);
    }
    return out;
  }

  /** The id of the belief a task revert reinstated as {@code version}, or null. */
  private static String revertOriginIdOf(MemoryRecord version) {
    return version.metadata().containsKey(TaskRevertPlan.TASK_REVERT_KEY)
        ? version.metadata().get(TaskRevertPlan.REINSTATES_KEY)
        : null;
  }

  /**
   * The records that stand in for the record {@code id} when what was derived from them is reached
   * (#532, #554), as the derived-source cascade reads them: the copies duplicate merges retired in
   * its favour (and the belief a task revert reinstated as it), each only when it is not believed
   * on its own with the records in {@code assumedRetired} retired. Empty when no record holds
   * {@code id}. What a removal no live tier was told of follows to close the consolidation
   * summaries over a merged copy of what it removed (review of #657).
   */
  public List<MemoryRecord> standInsOf(
      MemoryScope scope, String id, java.util.Collection<String> assumedRetired) {
    return get(scope, id)
        .map(record -> standingFor(record, new java.util.HashSet<>(assumedRetired)))
        .orElse(List.of());
  }

  /**
   * The records that stand in for {@code source} when what was derived from them is reached (#532,
   * #554): the copies duplicate merges retired in its favour, and, when {@code source} is a version
   * a task revert wrote, the belief it reinstated and the copies merged into that; each only when
   * it is not believed on its own, with the records in {@code assumedRetired} retired.
   */
  private List<MemoryRecord> standingFor(
      MemoryRecord source, java.util.Set<String> assumedRetired) {
    var assumed = new java.util.HashSet<String>(assumedRetired);
    assumed.add(source.id());
    var roots = new ArrayList<String>();
    roots.add(source.id());
    var out = new ArrayList<MemoryRecord>();
    var originId = revertOriginIdOf(source);
    if (originId != null) {
      var origin = get(source.scope(), originId).orElse(null);
      if (origin != null
          && origin.content().equals(source.content())
          && !believed(origin, new java.util.HashSet<>(), assumed)) {
        out.add(origin);
        roots.add(origin.id());
      }
    }
    for (var root : roots) {
      for (var copy : standInsFor(source.scope(), root)) {
        if (!believed(copy, new java.util.HashSet<>(), assumed)) {
          out.add(copy);
        }
      }
    }
    return out;
  }

  /**
   * The survivor a duplicate merge retired {@code record} in favour of, or null: the record is
   * closed, carries {@link #MERGED_INTO_KEY}, and its {@link #SUPERSEDED_BY_KEY} names the same
   * survivor. Read by a consolidation tier (#567) as the derived-source cascade reads it: a merged
   * copy whose survivor is current changes nothing derived.
   */
  public static String mergeSurvivorOf(MemoryRecord record) {
    var survivor = record.metadata().get(MERGED_INTO_KEY);
    return survivor != null
            && !isCurrent(record)
            && survivor.equals(record.metadata().get(SUPERSEDED_BY_KEY))
        ? survivor
        : null;
  }

  /**
   * The copies duplicate merges retired in favour of {@code survivorId}, and those merged into them
   * in turn (#532): the records that stand in for it when what was derived from them is reached.
   * Read from the merge index, each checked against its decoded record.
   */
  private List<MemoryRecord> standInsFor(MemoryScope scope, String survivorId) {
    var out = new ArrayList<MemoryRecord>();
    var seen = new java.util.HashSet<String>(List.of(survivorId));
    var frontier = new java.util.ArrayDeque<String>(List.of(survivorId));
    while (!frontier.isEmpty()) {
      var next = frontier.poll();
      var ids = idsByMergeSurvivor.get(scope.segmentKey() + KEY_SEPARATOR + next);
      if (ids == null) {
        continue;
      }
      var sorted = new java.util.TreeSet<>(ids);
      for (var id : sorted) {
        var copy = get(scope, id).orElse(null);
        if (copy != null && next.equals(mergeSurvivorOf(copy)) && seen.add(id)) {
          out.add(copy);
          frontier.add(id);
        }
      }
    }
    return out;
  }

  /**
   * What forgetting one session turn did to the long-term memories promoted from it (#278).
   *
   * @param retired retired under {@code retire-exclusive}: promoted from the turn, or a summary
   *     that folded what was, with no supporting turn left
   * @param flagged marked {@code staleSource}
   * @param untouched left as they are under {@code off}
   * @param downstreamRetired what the usual cascade (#267) then retired because it was derived from
   *     a memory retired here
   * @param downstreamFlagged what the usual cascade then marked {@code staleSource}
   * @param reinstated the new versions written for the episodes an un-folded compaction summary had
   *     folded and that carry no forgotten turn (#530)
   * @param unfolded the compaction summaries un-folded, a summary folded into another included, and
   *     every version folded into them: what a consolidation tier that condensed any of them must
   *     drop (#553)
   */
  public record TurnCascade(
      List<String> retired,
      List<String> flagged,
      List<String> untouched,
      List<String> downstreamRetired,
      List<String> downstreamFlagged,
      List<String> reinstated,
      List<String> unfolded) {
    public TurnCascade {
      retired = List.copyOf(retired);
      flagged = List.copyOf(flagged);
      untouched = List.copyOf(untouched);
      downstreamRetired = List.copyOf(downstreamRetired);
      downstreamFlagged = List.copyOf(downstreamFlagged);
      reinstated = List.copyOf(reinstated);
      unfolded = List.copyOf(unfolded);
    }
  }

  /**
   * Whether any memory of {@code owner}'s segment, in any state, was promoted from the turn {@code
   * turnId} of this incarnation of the session (#278): what lets a turn compaction already folded
   * out of the transcript still be forgotten.
   *
   * @param owner the session's scope as it was opened, naming its owning agent if any
   * @param incarnation the session's incarnation ({@code WorkingMemorySessions.INCARNATION_KEY});
   *     null for a session that has none, which reaches nothing
   */
  public boolean sessionTurnNamed(
      MemoryScope owner, Optional<String> callerAgent, String incarnation, String turnId) {
    Objects.requireNonNull(owner, "owner");
    Objects.requireNonNull(callerAgent, "callerAgent");
    Objects.requireNonNull(turnId, "turnId");
    for (var record : segmentRecords(owner)) {
      if (namesTurn(record, owner, callerAgent, incarnation, turnId)) {
        return true;
      }
    }
    return false;
  }

  /**
   * The derived-source cascade (#267) for a forgotten session turn (#278).
   *
   * <p>Reached: every memory of the segment promoted from {@code turnId} of this incarnation of the
   * session, by the session owner's agent or by the caller's own agent (owner decision 2026-12-05),
   * never by another agent. Both come from engine provenance a caller cannot state: the turn ids
   * ({@code WorkingMemorySessions.SOURCE_TURNS}) and the session incarnation ({@code
   * WorkingMemorySessions.SOURCE_SESSION}). A turn id is a time and the session key names no agent,
   * so without both a session id used again, by the same agent or another, would reach what an
   * earlier incarnation promoted. A memory promoted before incarnations were stamped is not
   * reached.
   *
   * <p>A reached memory consolidation already folded (retired into a summary) is walked through to
   * the summary, and on through any fold above it, so a summary of forgotten turns is reached too.
   *
   * <p>A compaction summary ({@link Compaction#SUMMARY_KEY}) reached that way, or the current
   * version a caller edited it into (#554), is un-folded under {@code flag} and {@code
   * retire-exclusive} (#530, owner decision): every memory folded into it that carries no forgotten
   * turn of this incarnation is reinstated as a new version (a fresh id, {@link #UNFOLDED_FROM_KEY}
   * naming the folded version, its own turns and claims kept, the fold's claims dropped); a summary
   * folded into it that does carry one is un-folded in turn; then the summary is retired with
   * reason {@code SOURCE_RETIRED} naming the turn. No summariser runs: the next compaction folds
   * the reinstated memories again. The summary's text therefore stops being served, and what it
   * condensed apart from the forgotten turn stays recallable. The un-fold is all or nothing: when
   * the write policy refuses any write it makes (retiring the summary, closing a folded version,
   * admitting a reinstated one) or a folded version has no stored embedding to carry over, nothing
   * is written, the refusal is journalled and the summary flagged instead. A version reinstated by
   * an earlier attempt is not written again, so forgetting the turn again finishes an un-fold that
   * failed partway.
   *
   * <p>Under {@code retire-exclusive} a reached memory with no supporting turn left is retired with
   * reason {@code SOURCE_RETIRED}: for a promoted memory, none of its source turns is {@code
   * liveTurn}; for a summary, every source is retired, and every source folded into it has no
   * supporting turn left. A source promoted from another session or incarnation, or not from a
   * session at all, counts as supporting. One with support left, and every one under {@code flag},
   * is marked {@code staleSource} naming the turn; under {@code off} they are listed untouched. A
   * retirement refused by the write policy is journalled and flagged, as for a retired record's
   * derivations. What was derived from a retired memory in turn follows the usual cascade, and is
   * reported apart.
   *
   * @param owner the session's scope as it was opened, naming its owning agent if any
   * @param callerAgent the agent of the principal forgetting the turn, empty for none: what it
   *     promoted from the turn is reached too, as in a session the user opened
   * @param incarnation the session's incarnation; null reaches nothing
   * @param liveTurn whether a turn of this incarnation still supports what names it: every turn not
   *     forgotten, including one compaction folded out of the transcript
   * @param otherSessionTurnLive whether a turn of another session or incarnation, which a memory
   *     names because that turn restated it (#72), still supports it
   */
  public TurnCascade sessionTurnForgotten(
      MemoryScope owner,
      Optional<String> callerAgent,
      String incarnation,
      String turnId,
      java.util.function.Predicate<String> liveTurn,
      java.util.function.Predicate<WorkingMemorySessions.TurnRef> otherSessionTurnLive,
      Instant at) {
    Objects.requireNonNull(owner, "owner");
    Objects.requireNonNull(callerAgent, "callerAgent");
    Objects.requireNonNull(turnId, "turnId");
    Objects.requireNonNull(liveTurn, "liveTurn");
    Objects.requireNonNull(otherSessionTurnLive, "otherSessionTurnLive");
    Objects.requireNonNull(at, "at");
    var ownSession =
        owner
            .sessionId()
            .orElseThrow(() -> new IllegalArgumentException("a session scope names its session"));
    // A turn of this incarnation is live unless forgotten here; a turn of another session that
    // restated the memory (#72) is asked of that session.
    java.util.function.Predicate<WorkingMemorySessions.TurnRef> live =
        ref ->
            ref.sessionId().equals(ownSession) && ref.incarnation().equals(incarnation)
                ? liveTurn.test(ref.turnId())
                : otherSessionTurnLive.test(ref);
    var policy = derivedSourcePolicy;
    var retired = new ArrayList<String>();
    var flagged = new ArrayList<String>();
    var untouched = new ArrayList<String>();
    var reinstated = new ArrayList<String>();
    var unfolded = new java.util.LinkedHashSet<String>();
    var cascaded =
        collectingDerived(
            () -> {
              synchronized (writeLock) {
                var reached = new java.util.LinkedHashMap<String, MemoryRecord>();
                var folded = new java.util.ArrayDeque<MemoryRecord>();
                for (var record : segmentRecords(owner)) {
                  if (!namesTurn(record, owner, callerAgent, incarnation, turnId)) {
                    continue;
                  }
                  if (isCurrent(record)) {
                    reached.put(record.id(), record);
                  } else {
                    folded.add(record);
                  }
                }
                // Through what consolidation folded, to the summary that restates it now.
                var walked = new java.util.HashSet<String>();
                var viaFold = new java.util.HashSet<String>();
                MemoryRecord next;
                while ((next = folded.poll()) != null) {
                  if (!walked.add(next.id())) {
                    continue;
                  }
                  for (var derived : derivedOf(next.scope(), next.id())) {
                    if (!foldedInto(next, derived)) {
                      continue;
                    }
                    // A summary a caller edited since is reached as its current version (#554).
                    var head = isCurrent(derived) ? derived : editedHeadOf(derived);
                    if (head == null) {
                      folded.add(derived);
                      continue;
                    }
                    reached.putIfAbsent(head.id(), head);
                    // Only a compaction summary is un-folded (#554): another record that folded
                    // the memory is reached as any record derived from the turn is.
                    if (isCompactionSummary(head)) {
                      viaFold.add(head.id());
                    }
                  }
                }
                for (var record : reached.values()) {
                  if (policy == com.integrallis.memory.api.model.DerivedSourcePolicy.OFF) {
                    untouched.add(record.id());
                    continue;
                  }
                  if (viaFold.contains(record.id())) {
                    var plan = new UnfoldPlan(reinstatedVersionsIn(owner));
                    planUnfold(
                        record,
                        owner,
                        callerAgent,
                        incarnation,
                        live,
                        plan,
                        new java.util.HashSet<>());
                    var refusal = unfoldRefusal(record, plan);
                    if (refusal == null) {
                      // Every reinstated version is written before the summary is retired, so a
                      // failure partway leaves the summary current and a retry reaches it (#554).
                      reinstated.addAll(plan.alreadyReinstated());
                      for (var pair : plan.reinstate()) {
                        reinstated.add(reinstateFolded(pair.folded(), pair.summary(), turnId, at));
                      }
                      retireForgottenTurn(record, turnId, at);
                      retired.add(record.id());
                      unfolded.add(record.id());
                      unfolded.addAll(plan.unfolded());
                      continue;
                    }
                    journalConsolidation(
                        record,
                        AdmissionJournal.Outcome.REFUSED,
                        turnId,
                        "summary kept current although a folded turn was forgotten: " + refusal,
                        com.integrallis.memory.api.provenance.WriteAuthority.CONSOLIDATION,
                        at,
                        List.of());
                    flagDerived(record, turnId, "FORGOTTEN", at, new java.util.HashSet<>());
                    flagged.add(record.id());
                    continue;
                  }
                  if (policy
                          == com.integrallis.memory.api.model.DerivedSourcePolicy.RETIRE_EXCLUSIVE
                      && supportGone(
                          record,
                          owner,
                          callerAgent,
                          incarnation,
                          live,
                          new java.util.HashSet<>())) {
                    var refusal =
                        retirementRefusal(
                            Optional.of(
                                com.integrallis.memory.api.provenance.WriteAuthority.CONSOLIDATION),
                            writePolicies.forScope(record.scope()),
                            "retire derived memories");
                    if (refusal == null) {
                      retireForgottenTurn(record, turnId, at);
                      retired.add(record.id());
                      continue;
                    }
                    journalConsolidation(
                        record,
                        AdmissionJournal.Outcome.REFUSED,
                        turnId,
                        "memory kept current although no supporting turn is left: " + refusal,
                        com.integrallis.memory.api.provenance.WriteAuthority.CONSOLIDATION,
                        at,
                        List.of());
                  }
                  flagDerived(record, turnId, "FORGOTTEN", at, new java.util.HashSet<>());
                  flagged.add(record.id());
                }
              }
              return null;
            });
    var direct = new java.util.HashSet<String>(retired);
    direct.addAll(flagged);
    direct.addAll(untouched);
    direct.addAll(reinstated);
    var downstreamRetired = new ArrayList<String>();
    var downstreamFlagged = new ArrayList<String>();
    for (var id : cascaded.derived()) {
      if (direct.contains(id)) {
        continue;
      }
      var record = get(owner, id).orElse(null);
      if (record == null) {
        continue;
      }
      (isCurrent(record) ? downstreamFlagged : downstreamRetired).add(id);
    }
    return new TurnCascade(
        retired,
        flagged,
        untouched,
        downstreamRetired,
        downstreamFlagged,
        reinstated,
        List.copyOf(unfolded));
  }

  /**
   * Adds a restatement's session turns to the memory it restates (#72 review B1), instead of
   * admitting it: {@code true} when {@code candidate} is a memory promoted from a session that this
   * store already holds, current, under the same id, scope, type and text, from the same
   * incarnation of the same session. Its source turns ({@code WorkingMemorySessions.SOURCE_TURNS})
   * and {@code derivedFrom} become the union of both, so the memory is single-sourced only while
   * one turn states it: forgetting one of its turns leaves it supported by the others, and
   * forgetting the last retires it under {@code retire-exclusive}. Only a candidate at least as
   * trusted as the held memory adds support, and the held memory's trust is never changed: a less
   * trusted restatement answers {@code true} and adds nothing, so it is neither admitted over the
   * memory nor counted among the turns that keep it current (#651). Every restatement handled here
   * is journalled as {@code EXACT_DUPLICATE} and, under the repetition counter, counted on the
   * memory, as an admission duplicate is.
   *
   * <p>A memory id is deterministic over its segment, agent, type and text, so the same claim (or
   * the same turn's words) stated twice in a session promotes under one id. Admitting the second
   * replaced the first's provenance with its own, so forgetting the first turn no longer reached
   * it. Anything else, including a candidate the scope's write policy would refuse, a segment
   * erased since {@code readEpoch}, or a held memory from another incarnation, answers {@code
   * false} and is admitted as before.
   */
  public boolean addSessionSupport(MemoryRecord candidate, long readEpoch, Instant at) {
    Objects.requireNonNull(candidate, "candidate");
    Objects.requireNonNull(at, "at");
    var turns = sessionTurnsOf(candidate);
    var incarnation = candidate.metadata().get(WorkingMemorySessions.SOURCE_SESSION);
    if (turns.isEmpty() || incarnation == null) {
      return false;
    }
    synchronized (writeLock) {
      if (erasureEpoch(candidate.scope()) != readEpoch) {
        return false;
      }
      var authority = com.integrallis.memory.api.provenance.WriteAuthority.of(candidate.metadata());
      if (refusalOf(authority, writePolicies.forScope(candidate.scope())) != null) {
        return false;
      }
      var held = get(candidate.scope().segment(), candidate.id()).orElse(null);
      if (held == null
          || !isCurrent(held)
          || !held.scope().sameSegment(candidate.scope())
          || !held.scope().agentId().equals(candidate.scope().agentId())
          || !held.typeId().equals(candidate.typeId())
          || !held.content().equals(candidate.content())
          || held.metadata().get(WorkingMemorySessions.SOURCE_SESSION) == null) {
        return false;
      }
      // A turn of the held memory's own session and incarnation is named by its bare id in
      // wm.sourceTurns and derivedFrom; a turn of any other session or incarnation by a reference
      // in
      // wm.sourceTurnRefs, which no caller is shown (owner decision 2026-12-08: a restatement from
      // another session never overwrites the held claim; #72 review E1, D1).
      var sameSession =
          held.scope().sessionId().equals(candidate.scope().sessionId())
              && incarnation.equals(held.metadata().get(WorkingMemorySessions.SOURCE_SESSION));
      var candidateSession = candidate.scope().sessionId().orElse("");
      var refs =
          turns.stream()
              .map(
                  turn ->
                      new WorkingMemorySessions.TurnRef(candidateSession, incarnation, turn)
                          .encode())
              .toList();
      // Named in the journal by their ids only when they are the held memory's own session's.
      var named =
          sameSession
              ? "session turns " + String.join(",", turns)
              : turns.size() + " turn(s) of another session";
      // Support comes only from a turn at least as trusted as the claim (#72 review N1): a claim is
      // held as the weakest author of its turns (#651), so a less trusted turn may neither raise
      // nor lower it. Such a restatement is a plain duplicate: it adds nothing, and is not admitted
      // over the claim it repeats. Either way it is journalled and, under the repetition counter,
      // counted, as an admission duplicate is (#72 review J1).
      var candidateTrust = com.integrallis.memory.api.provenance.Trust.of(candidate.metadata());
      var heldTrust = com.integrallis.memory.api.provenance.Trust.of(held.metadata());
      var supports = candidateTrust.atLeast(heldTrust);
      var updated = held;
      String detail;
      if (supports && sameSession) {
        var mergedTurns = union(sessionTurnsOf(held), turns);
        var derivedKey = com.integrallis.memory.api.model.Derivation.DERIVED_FROM_KEY;
        var mergedDerived =
            union(
                com.integrallis.memory.api.model.Derivation.sourceIdsOf(
                    held.metadata().get(derivedKey)),
                com.integrallis.memory.api.model.Derivation.sourceIdsOf(
                    candidate.metadata().get(derivedKey)));
        updated =
            updated.withMetadata(WorkingMemorySessions.SOURCE_TURNS, String.join(",", mergedTurns));
        if (!mergedDerived.isEmpty()) {
          updated = updated.withMetadata(derivedKey, String.join(",", mergedDerived));
        }
        detail = "restated by " + named + "; source turns now " + String.join(",", mergedTurns);
      } else if (supports) {
        var heldRefs =
            java.util.Objects.requireNonNullElse(
                held.metadata().get(WorkingMemorySessions.SOURCE_TURN_REFS), "");
        var mergedRefs = union(heldRefs.isBlank() ? List.of() : List.of(heldRefs.split(",")), refs);
        updated =
            updated.withMetadata(
                WorkingMemorySessions.SOURCE_TURN_REFS, String.join(",", mergedRefs));
        detail = "restated by " + named + "; added as support";
      } else {
        detail =
            "restated by "
                + named
                + " at trust "
                + candidateTrust.declared()
                + ", below the claim's "
                + heldTrust.declared()
                + "; not added as support";
      }
      // #269: a restatement that supports the memory, from this session or another, states it
      // too, so the speaker is both merged: a user turn merged into an assistant's claim makes it
      // the user's, and an assistant echo never demotes one. A less trusted restatement, which adds
      // no support, changes the speaker no more. Only the speaker is written, never a turn id.
      if (supports) {
        var speakerKey =
            com.integrallis.memory.api.extraction.ExtractionAttribution.ASSERTED_BY_KEY;
        var speaker =
            com.integrallis.memory.api.extraction.ExtractionAttribution.merged(
                held.metadata().get(speakerKey), candidate.metadata().get(speakerKey));
        if (speaker != null) {
          updated = updated.withMetadata(speakerKey, speaker);
        }
      }
      if (repetitionCounter) {
        updated =
            updated
                .withMetadata(
                    com.integrallis.memory.api.model.Repetitions.KEY,
                    String.valueOf(
                        com.integrallis.memory.api.model.Repetitions.count(held.metadata()) + 1))
                .withMetadata(
                    com.integrallis.memory.api.model.Repetitions.REPEATED_AT_KEY, at.toString());
      }
      if (!updated.metadata().equals(held.metadata())) {
        writeWithExistingEmbedding(updated);
        commitIndexes();
      }
      journalConsolidation(
          updated,
          AdmissionJournal.Outcome.EXACT_DUPLICATE,
          held.id(),
          detail,
          authority.orElse(com.integrallis.memory.api.provenance.WriteAuthority.AGENT),
          at,
          List.of());
      return true;
    }
  }

  /**
   * What a resolution's journal line names (#703): its detail repeats the resolver's reason, free
   * text that may name any record the resolver reads, so the line names every record the item names
   * (its evidence's {@code namedIds} and its {@code derivedFrom}), and a journal read withholds the
   * detail from the readers the item's evidence is withheld from. For a legacy item the named
   * records remain unknown, so the whole-segment read check still applies to its journal line. With
   * no reason the detail names no record.
   */
  private static Optional<List<String>> reasonMayName(
      com.integrallis.memory.api.review.ReviewItem item, String lineRecordId, String reason) {
    if (reason == null || reason.isBlank()) {
      return Optional.of(List.of());
    }
    return item.namedIds()
        .map(
            ids ->
                union(ids, item.derivedFrom()).stream()
                    .filter(id -> !id.equals(lineRecordId))
                    .toList());
  }

  /** {@code first} then what {@code second} adds, each once, in order. */
  private static List<String> union(List<String> first, List<String> second) {
    var out = new java.util.LinkedHashSet<String>(first);
    out.addAll(second);
    return List.copyOf(out);
  }

  /**
   * Whether {@code record} was promoted from {@code owner}'s session in the incarnation {@code
   * incarnation}, by the owning agent (none when the session has none) or by {@code callerAgent},
   * read from engine provenance.
   */
  private static boolean promotedFromSession(
      MemoryRecord record, MemoryScope owner, Optional<String> callerAgent, String incarnation) {
    var agent = record.scope().agentId();
    if (incarnation == null
        || owner.sessionId().isEmpty()
        || !(owner.agentId().equals(agent) || callerAgent.equals(agent))) {
      return false;
    }
    var session = owner.sessionId().get();
    // Its own session's turns, or a turn of this session that restated it (#72): either names it.
    return turnRefsOf(record).stream()
        .anyMatch(ref -> ref.sessionId().equals(session) && ref.incarnation().equals(incarnation));
  }

  /**
   * Whether {@code record} names the turn {@code turnId} of {@code owner}'s session in the
   * incarnation {@code incarnation}, and the forgetting agent may reach it ({@link
   * #promotedFromSession}).
   */
  private static boolean namesTurn(
      MemoryRecord record,
      MemoryScope owner,
      Optional<String> callerAgent,
      String incarnation,
      String turnId) {
    return promotedFromSession(record, owner, callerAgent, incarnation)
        && turnRefsOf(record)
            .contains(
                new WorkingMemorySessions.TurnRef(
                    owner.sessionId().orElseThrow(), incarnation, turnId));
  }

  /**
   * Every session turn {@code record} names, each with its session and incarnation: a bare id in
   * {@code wm.sourceTurns} is a turn of the record's own session and {@code wm.sourceSession}; an
   * entry of {@code wm.sourceTurnRefs} is a turn of another session that restated it (#72).
   */
  private static List<WorkingMemorySessions.TurnRef> turnRefsOf(MemoryRecord record) {
    var home = record.scope().sessionId().orElse("");
    var incarnation =
        Objects.requireNonNullElse(record.metadata().get(WorkingMemorySessions.SOURCE_SESSION), "");
    // A bare id is a caller's turn id and is never decoded (#72 review E1): whatever it holds, it
    // names a turn of the record's own session.
    var out = new ArrayList<WorkingMemorySessions.TurnRef>();
    for (var turn : sessionTurnsOf(record)) {
      out.add(new WorkingMemorySessions.TurnRef(home, incarnation, turn));
    }
    out.addAll(
        WorkingMemorySessions.TurnRef.decodeAll(
            record.metadata().get(WorkingMemorySessions.SOURCE_TURN_REFS)));
    return List.copyOf(out);
  }

  private static List<String> sessionTurnsOf(MemoryRecord record) {
    return com.integrallis.memory.api.model.Derivation.sourceIdsOf(
        record.metadata().get(WorkingMemorySessions.SOURCE_TURNS));
  }

  /**
   * Whether consolidation folded {@code source} into {@code summary}, or into a version {@code
   * summary} was edited from ({@link #editChainOf}, #554): every retirement of it that the cascade
   * reacts to names one of them as its cause. A fold names the summary's id on its claim ({@link
   * InvalidationClaim#provenanceRef()}, #528), which no later change to the summary moves; a fold
   * written before that is matched by the summary's content hash as it was written, also without a
   * {@code staleSource} mark the cascade added since. Only a claim a fold wrote counts ({@link
   * #foldsInto}, #562): a caller's retraction citing the summary is a retraction.
   */
  private boolean foldedInto(MemoryRecord source, MemoryRecord summary) {
    var claims =
        source.validity().invalidations().stream()
            .filter(claim -> CASCADING_REASONS.contains(claim.reason()))
            .toList();
    if (claims.isEmpty()) {
      return false;
    }
    var ids = new java.util.HashSet<String>();
    var hashes = new java.util.HashSet<String>();
    for (var version : editChainOf(summary)) {
      ids.add(version.id());
      hashes.add(version.contentHash());
      hashes.add(
          version
              .withoutMetadata(com.integrallis.memory.api.model.Derivation.STALE_SOURCE_KEY)
              .contentHash());
    }
    return claims.stream().allMatch(claim -> foldsInto(claim, ids, hashes));
  }

  /**
   * Whether {@code claim} has the shape only a fold writes (#562): reason {@code SUPERSEDED},
   * caused by a memory named by its content hash, and naming that memory by id. Compaction's fold
   * writes exactly this (the summary's hash and id), as does the claim an un-fold closes a folded
   * version by. A caller's retraction through the facade ({@code Memory.invalidate} with a
   * provenance reference) names no cause hash and is never a fold claim, whatever id it cites, so
   * it can neither stand in for a fold nor be dropped when a fold is undone.
   */
  public static boolean isFoldClaim(InvalidationClaim claim) {
    return claim.reason() == InvalidationReason.SUPERSEDED
        && claim.causeContentHash().isPresent()
        && claim.provenanceRef().isPresent();
  }

  /**
   * Whether {@code claim} folded its record into the summary whose versions have {@code ids} and
   * {@code hashes} (#528, #562): a {@code SUPERSEDED} claim caused by a memory named by content
   * hash, as only a fold writes it, that names one of the versions by id or, for a fold written
   * before the fold named the summary's id, by one of their content hashes. A provenance reference
   * alone is never enough.
   */
  private static boolean foldsInto(
      InvalidationClaim claim, java.util.Set<String> ids, java.util.Set<String> hashes) {
    return claim.reason() == InvalidationReason.SUPERSEDED
        && claim.causeContentHash().isPresent()
        && (claim.provenanceRef().filter(ids::contains).isPresent()
            || hashes.contains(claim.causeContentHash().orElseThrow()));
  }

  /**
   * {@code summary} and the versions it was edited from (#554), {@code summary} first. An earlier
   * version is one that is closed and names the later one under {@link #SUPERSEDED_BY_KEY} (an
   * update, {@link #supersede}), or the belief a task revert restored as the later one ({@link
   * TaskRevertPlan#REINSTATES_KEY}, review of #558); a copy a duplicate merge retired ({@link
   * #MERGED_INTO_KEY}) is not an edit. Every key followed is engine provenance. Read from the
   * successor index and the record itself.
   */
  private List<MemoryRecord> editChainOf(MemoryRecord summary) {
    var chain = new ArrayList<MemoryRecord>();
    chain.add(summary);
    var seen = new java.util.HashSet<String>(List.of(summary.id()));
    var frontier = new java.util.ArrayDeque<MemoryRecord>(List.of(summary));
    while (!frontier.isEmpty()) {
      var later = frontier.poll();
      var earlierIds = new java.util.TreeSet<String>();
      var ids = idsBySuccessor.get(later.scope().segmentKey() + KEY_SEPARATOR + later.id());
      if (ids != null) {
        earlierIds.addAll(ids);
      }
      var restored = revertOriginIdOf(later);
      if (restored != null) {
        earlierIds.add(restored);
      }
      for (var id : earlierIds) {
        var earlier = get(later.scope(), id).orElse(null);
        if (earlier != null
            && !isCurrent(earlier)
            && (later.id().equals(earlier.metadata().get(SUPERSEDED_BY_KEY)) || id.equals(restored))
            && !earlier.metadata().containsKey(MERGED_INTO_KEY)
            && seen.add(id)) {
          chain.add(earlier);
          frontier.add(earlier);
        }
      }
    }
    return chain;
  }

  /**
   * The current version {@code closed} was edited into (#554), following {@link #SUPERSEDED_BY_KEY}
   * and the versions a task revert wrote to restore a version on the way (review of #558); null
   * when it was not edited, was merged away ({@link #MERGED_INTO_KEY}), or no version it leads to
   * is current.
   */
  private MemoryRecord editedHeadOf(MemoryRecord closed) {
    var seen = new java.util.HashSet<String>(List.of(closed.id()));
    var frontier = new java.util.ArrayDeque<MemoryRecord>(List.of(closed));
    while (!frontier.isEmpty()) {
      var cursor = frontier.poll();
      if (cursor.metadata().containsKey(MERGED_INTO_KEY)) {
        continue;
      }
      var next = new ArrayList<>(revertReinstatementsOf(cursor));
      var successorId = cursor.metadata().get(SUPERSEDED_BY_KEY);
      if (successorId != null) {
        get(cursor.scope(), successorId).ifPresent(next::add);
      }
      for (var version : next) {
        if (!seen.add(version.id())) {
          continue;
        }
        if (isCurrent(version)) {
          return version;
        }
        frontier.add(version);
      }
    }
    return null;
  }

  /**
   * Whether {@code summary} is a compaction summary: it, or a version it was edited from, carries
   * {@link Compaction#SUMMARY_KEY}, the engine's own mark, which an edit does not inherit (#554);
   * or, for a summary compaction wrote before that mark (#508, review of #558), a version carries
   * the {@code CONSOLIDATION} authority, which no caller may state, and every memory it was derived
   * from is closed by a claim that names that version by id, as compaction's fold does (#528).
   */
  private boolean isCompactionSummary(MemoryRecord summary) {
    for (var version : editChainOf(summary)) {
      if (version.metadata().containsKey(Compaction.SUMMARY_KEY) || foldedByCompaction(version)) {
        return true;
      }
    }
    return false;
  }

  /**
   * Whether {@code version} carries the {@code CONSOLIDATION} authority and every memory it names
   * under {@code derivedFrom} is stored, closed, and closed by a fold claim naming {@code version}
   * ({@link #foldsInto}, #562): a caller's retraction citing a tier section is not one.
   */
  private boolean foldedByCompaction(MemoryRecord version) {
    if (authorityOf(version).orElse(null)
        != com.integrallis.memory.api.provenance.WriteAuthority.CONSOLIDATION) {
      return false;
    }
    var sources = com.integrallis.memory.api.model.Derivation.sourceIdsOf(version);
    if (sources.isEmpty()) {
      return false;
    }
    var ids = java.util.Set.of(version.id());
    // Without a staleSource mark the hash is the same: a set, not Set.of, which refuses duplicates.
    var hashes =
        new java.util.HashSet<>(
            List.of(
                version.contentHash(),
                version
                    .withoutMetadata(com.integrallis.memory.api.model.Derivation.STALE_SOURCE_KEY)
                    .contentHash()));
    for (var sourceId : sources) {
      var source = get(version.scope(), sourceId).orElse(null);
      if (source == null
          || isCurrent(source)
          || source.validity().invalidations().stream()
              .noneMatch(claim -> foldsInto(claim, ids, hashes))) {
        return false;
      }
    }
    return true;
  }

  /** The source ids of {@code summary} and of every version it was edited from, in order (#554). */
  private List<String> foldedSourceIdsOf(MemoryRecord summary) {
    var ids = new java.util.LinkedHashSet<String>();
    for (var version : editChainOf(summary)) {
      ids.addAll(com.integrallis.memory.api.model.Derivation.sourceIdsOf(version));
    }
    return List.copyOf(ids);
  }

  /**
   * Whether nothing supports {@code record} any more once a session turn is forgotten (#278): a
   * memory promoted from this incarnation of the session when none of its source turns is live; one
   * promoted from another session or incarnation never; a summary when every source is retired and
   * every source folded into it has no support left either.
   */
  private boolean supportGone(
      MemoryRecord record,
      MemoryScope owner,
      Optional<String> callerAgent,
      String incarnation,
      java.util.function.Predicate<WorkingMemorySessions.TurnRef> liveTurn,
      java.util.Set<String> visited) {
    if (!visited.add(record.id())) {
      return false;
    }
    var turns = sessionTurnsOf(record);
    if (!turns.isEmpty()) {
      return promotedFromSession(record, owner, callerAgent, incarnation)
          && turnRefsOf(record).stream().noneMatch(liveTurn);
    }
    var sources = com.integrallis.memory.api.model.Derivation.sourceIdsOf(record);
    if (sources.isEmpty()) {
      return false;
    }
    for (var sourceId : sources) {
      var source = get(record.scope(), sourceId).orElse(null);
      if (source == null || !citationReach.live(record, source)) {
        continue;
      }
      if (believed(source, new java.util.HashSet<>())) {
        return false;
      }
      if (foldedInto(source, record)
          && !supportGone(source, owner, callerAgent, incarnation, liveTurn, visited)) {
        return false;
      }
    }
    return true;
  }

  /** A folded version to reinstate, with the summary it was folded into (#530). */
  private record FoldedPair(MemoryRecord folded, MemoryRecord summary) {}

  /**
   * What un-folding one compaction summary writes (#530, #554), gathered before anything is written
   * so the un-fold is all or nothing.
   *
   * @param reinstatedBy each folded version an earlier un-fold reinstated, to the id of the version
   *     that reinstated it: a retry does not write it again
   */
  private record UnfoldPlan(
      java.util.Map<String, String> reinstatedBy,
      List<FoldedPair> reinstate,
      List<String> alreadyReinstated,
      java.util.LinkedHashSet<String> unfolded) {
    UnfoldPlan(java.util.Map<String, String> reinstatedBy) {
      this(reinstatedBy, new ArrayList<>(), new ArrayList<>(), new java.util.LinkedHashSet<>());
    }
  }

  /**
   * Each version of {@code owner}'s segment an un-fold reinstated, to the id of the version that
   * reinstated it ({@link #UNFOLDED_FROM_KEY}).
   */
  private java.util.Map<String, String> reinstatedVersionsIn(MemoryScope owner) {
    var out = new java.util.HashMap<String, String>();
    for (var record : segmentRecords(owner)) {
      var from = record.metadata().get(UNFOLDED_FROM_KEY);
      if (from != null) {
        out.putIfAbsent(from, record.id());
      }
    }
    return out;
  }

  /**
   * Why {@code summary} cannot be un-folded as {@code plan} says, or null (#530, #554): the write
   * policy is asked for every write the un-fold makes, in the scope it makes it (retiring the
   * summary; closing each folded version and admitting its new version, as consolidation), and each
   * folded version must have a stored embedding to carry over.
   */
  private String unfoldRefusal(MemoryRecord summary, UnfoldPlan plan) {
    var consolidation =
        Optional.of(com.integrallis.memory.api.provenance.WriteAuthority.CONSOLIDATION);
    var refusal =
        retirementRefusal(
            consolidation, writePolicies.forScope(summary.scope()), "retire derived memories");
    if (refusal != null) {
      return refusal;
    }
    for (var pair : plan.reinstate()) {
      var folded = pair.folded();
      var policy = writePolicies.forScope(folded.scope());
      refusal = retirementRefusal(consolidation, policy, "close a folded memory");
      if (refusal != null) {
        return refusal;
      }
      if (!policy.mayAdmit(consolidation.get())) {
        return "authority "
            + consolidation.get()
            + " may not admit the reinstated version of "
            + folded.id()
            + " in this scope ("
            + policy.describe()
            + ")";
      }
      if (index.vectorOf(folded.scope(), folded.id()).isEmpty()) {
        return "no stored embedding to carry over for " + folded.id();
      }
    }
    return null;
  }

  /**
   * Gathers into {@code plan} what un-folding {@code summary} writes (#530): each folded version
   * carrying no forgotten turn of this incarnation is to come back as a new version, unless an
   * earlier attempt reinstated it already; a folded compaction summary carrying one is un-folded in
   * turn and stays retired, as does a folded memory promoted from a forgotten turn. Every version
   * reached is listed in {@link UnfoldPlan#unfolded()}. Reads only.
   */
  private void planUnfold(
      MemoryRecord summary,
      MemoryScope owner,
      Optional<String> callerAgent,
      String incarnation,
      java.util.function.Predicate<WorkingMemorySessions.TurnRef> liveTurn,
      UnfoldPlan plan,
      java.util.Set<String> visited) {
    if (!visited.add(summary.id())) {
      return;
    }
    for (var sourceId : foldedSourceIdsOf(summary)) {
      var source = get(summary.scope(), sourceId).orElse(null);
      if (source == null || isCurrent(source) || !foldedInto(source, summary)) {
        continue;
      }
      plan.unfolded().add(source.id());
      if (carriesForgottenTurn(
          source, owner, callerAgent, incarnation, liveTurn, new java.util.HashSet<>())) {
        if (sessionTurnsOf(source).isEmpty() && isCompactionSummary(source)) {
          planUnfold(source, owner, callerAgent, incarnation, liveTurn, plan, visited);
        }
        continue;
      }
      var earlier = plan.reinstatedBy().get(source.id());
      if (earlier != null) {
        // A retry (#554): this version was reinstated by an attempt that failed later.
        get(summary.scope(), earlier)
            .filter(MemoryStore::isCurrent)
            .ifPresent(version -> plan.alreadyReinstated().add(version.id()));
        continue;
      }
      plan.reinstate().add(new FoldedPair(source, summary));
    }
  }

  /**
   * Whether {@code record} restates a forgotten turn of this incarnation: it was promoted from one,
   * or it is a summary something folded into it restates one.
   */
  private boolean carriesForgottenTurn(
      MemoryRecord record,
      MemoryScope owner,
      Optional<String> callerAgent,
      String incarnation,
      java.util.function.Predicate<WorkingMemorySessions.TurnRef> liveTurn,
      java.util.Set<String> visited) {
    if (!visited.add(record.id())) {
      return false;
    }
    var turns = sessionTurnsOf(record);
    if (!turns.isEmpty()) {
      return promotedFromSession(record, owner, callerAgent, incarnation)
          && !turnRefsOf(record).stream().allMatch(liveTurn);
    }
    for (var sourceId : foldedSourceIdsOf(record)) {
      var source = get(record.scope(), sourceId).orElse(null);
      if (source != null
          && !isCurrent(source)
          && foldedInto(source, record)
          && carriesForgottenTurn(source, owner, callerAgent, incarnation, liveTurn, visited)) {
        return true;
      }
    }
    return false;
  }

  /**
   * Writes {@code folded} again as a new current version under a fresh id (#530, #554): its
   * content, embedding, valid-from and metadata, without the supersession pointers and without the
   * claims that folded it into {@code summary} ({@link #foldsInto}), marked {@link
   * #UNFOLDED_FROM_KEY} with the folded version's id. The id is minted afresh, so it does not grow
   * with every un-fold cycle. The folded version is closed at its own valid-from, recorded now, as
   * a task revert closes what it reinstates, so a read as of earlier knowledge still finds it and
   * no valid time answers both.
   */
  private String reinstateFolded(
      MemoryRecord folded, MemoryRecord summary, String turnId, Instant at) {
    var ids = new java.util.HashSet<String>();
    var hashes = new java.util.HashSet<String>();
    for (var version : editChainOf(summary)) {
      ids.add(version.id());
      hashes.add(version.contentHash());
      hashes.add(
          version
              .withoutMetadata(com.integrallis.memory.api.model.Derivation.STALE_SOURCE_KEY)
              .contentHash());
    }
    var kept = new java.util.LinkedHashSet<InvalidationClaim>();
    for (var claim : folded.validity().invalidations()) {
      // Only what folded it is dropped (#562): any other claim, a caller's retraction citing the
      // summary included, stays on the reinstated version.
      if (!foldsInto(claim, ids, hashes)) {
        kept.add(claim);
      }
    }
    var metadata = new java.util.LinkedHashMap<>(folded.metadata());
    metadata.remove(SUPERSEDED_BY_KEY);
    metadata.remove(MERGED_INTO_KEY);
    metadata.put(UNFOLDED_FROM_KEY, folded.id());
    var version =
        version(
            folded,
            "mem-" + java.util.UUID.randomUUID(),
            metadata,
            new com.integrallis.memory.api.temporal.TemporalValidity(
                folded.validity().validFrom(), kept, at, Instant.MAX),
            at);
    writeReinstated(version, folded.id());
    var closing =
        InvalidationClaim.causedBy(
                folded.validity().validFrom(),
                InvalidationReason.SUPERSEDED,
                version.contentHash(),
                DERIVATION_WRITER,
                at)
            .withProvenance(summary.id());
    writeWithExistingEmbedding(folded.withValidity(folded.validity().invalidate(closing)));
    commitIndexes();
    journalConsolidation(
        version,
        AdmissionJournal.Outcome.ADMITTED,
        folded.id(),
        "reinstated "
            + folded.id()
            + " as "
            + version.id()
            + ": summary "
            + summary.id()
            + " was un-folded because turn "
            + turnId
            + " was forgotten",
        com.integrallis.memory.api.provenance.WriteAuthority.CONSOLIDATION,
        at,
        List.of(folded.id(), summary.id()));
    return version.id();
  }

  /** Closes a memory with no supporting session turn left, journalled RETIRED naming the turn. */
  private void retireForgottenTurn(MemoryRecord derived, String turnId, Instant at) {
    var from = derived.validity().validFrom();
    var claim =
        InvalidationClaim.of(
                at.isBefore(from) ? from : at,
                InvalidationReason.SOURCE_RETIRED,
                DERIVATION_WRITER,
                at)
            .withProvenance(turnId);
    writeWithExistingEmbedding(derived.withValidity(derived.validity().invalidate(claim)));
    commitIndexes();
    // A turn id names a session turn, not a record (#701): the session mints it from the turn's
    // time (WorkingMemory.withTurnIds), so namedIds lists none. A stored record a caller gave the
    // same id is withheld as the other id from a reader that may not read it, and the detail
    // repeats only an id the reader already reads in the derived record's own source turns.
    journalConsolidation(
        derived,
        AdmissionJournal.Outcome.RETIRED,
        turnId,
        "retired by SOURCE_RETIRED: no supporting session turn of "
            + derived.id()
            + " is left (last forgotten "
            + turnId
            + ")",
        com.integrallis.memory.api.provenance.WriteAuthority.CONSOLIDATION,
        at,
        List.of());
    closeStaleItems(derived, "no supporting session turn left; retired by SOURCE_RETIRED", at);
    noteCascaded(derived.id());
  }

  /** Closes a derived record whose sources are all retired, journalled RETIRED naming the last. */
  private void retireDerived(
      MemoryRecord derived, MemoryRecord source, String reasons, Instant at) {
    var from = derived.validity().validFrom();
    var claim =
        InvalidationClaim.causedBy(
                at.isBefore(from) ? from : at,
                InvalidationReason.SOURCE_RETIRED,
                source.contentHash(),
                DERIVATION_WRITER,
                at)
            .withProvenance(source.id());
    writeWithExistingEmbedding(derived.withValidity(derived.validity().invalidate(claim)));
    commitIndexes();
    journalConsolidation(
        derived,
        AdmissionJournal.Outcome.RETIRED,
        source.id(),
        "retired by SOURCE_RETIRED: every source of "
            + derived.id()
            + " is retired (last "
            + source.id()
            + ", "
            + reasons
            + ")",
        com.integrallis.memory.api.provenance.WriteAuthority.CONSOLIDATION,
        at,
        List.of(source.id()));
    closeStaleItems(derived, "every source retired; retired by SOURCE_RETIRED", at);
    noteCascaded(derived.id());
  }

  /**
   * Marks a still-current derived record {@code staleSource}, journals it, raises one review item
   * per record, and marks what was derived from it in turn, naming the same retired source.
   */
  private void flagDerived(
      MemoryRecord derived,
      String sourceId,
      String reasons,
      Instant at,
      java.util.Set<String> visited) {
    if (!visited.add(derived.id())) {
      return;
    }
    var existing =
        com.integrallis.memory.api.model.Derivation.sourceIdsOf(
            derived.metadata().get(com.integrallis.memory.api.model.Derivation.STALE_SOURCE_KEY));
    if (!existing.contains(sourceId)) {
      var marked = new ArrayList<>(existing);
      marked.add(sourceId);
      var flagged =
          derived.withMetadata(
              com.integrallis.memory.api.model.Derivation.STALE_SOURCE_KEY,
              String.join(",", marked));
      writeWithExistingEmbedding(flagged);
      commitIndexes();
      journalConsolidation(
          flagged,
          AdmissionJournal.Outcome.STALE_SOURCE,
          sourceId,
          "source "
              + sourceId
              + " retired ("
              + reasons
              + "); still current, marked staleSource="
              + String.join(",", marked),
          com.integrallis.memory.api.provenance.WriteAuthority.CONSOLIDATION,
          at,
          union(List.of(sourceId), marked));
      raiseStaleItem(flagged, sourceId, reasons, at);
      noteCascaded(derived.id());
    }
    for (var up : currentDerivedOf(derived.scope(), derived.id())) {
      flagDerived(up, sourceId, reasons, at, visited);
    }
  }

  private void raiseStaleItem(MemoryRecord derived, String sourceId, String reasons, Instant at) {
    var open =
        reviewItems(derived.scope(), com.integrallis.memory.api.review.ReviewItem.Status.OPEN)
            .stream()
            .anyMatch(
                item ->
                    item.kind() == com.integrallis.memory.api.review.ReviewItem.Kind.STALE_SOURCE
                        && item.candidateId().equals(derived.id()));
    if (open) {
      return;
    }
    var item =
        new com.integrallis.memory.api.review.ReviewItem(
                "review-" + java.util.UUID.randomUUID(),
                derived.scope().segment(),
                com.integrallis.memory.api.review.ReviewItem.Kind.STALE_SOURCE,
                derived.id(),
                Optional.empty(),
                com.integrallis.memory.api.model.Derivation.sourceIdsOf(derived),
                "source "
                    + sourceId
                    + " retired ("
                    + reasons
                    + "): re-derive or retire "
                    + derived.id(),
                com.integrallis.memory.api.review.ReviewItem.Status.OPEN,
                at,
                Optional.empty())
            .naming(List.of(sourceId));
    putReview(reviewKeyOf(derived.scope(), item.id()), ReviewItemCodec.encode(item));
  }

  /** Resolves a retired derived record's open STALE_SOURCE item, so the queue does not keep it. */
  private void closeStaleItems(MemoryRecord derived, String reason, Instant at) {
    for (var item :
        reviewItems(derived.scope(), com.integrallis.memory.api.review.ReviewItem.Status.OPEN)) {
      if (item.kind() == com.integrallis.memory.api.review.ReviewItem.Kind.STALE_SOURCE
          && item.candidateId().equals(derived.id())) {
        var resolved =
            item.resolvedBy(
                new com.integrallis.memory.api.review.ReviewResolution(
                    com.integrallis.memory.api.review.ReviewResolution.Action.DISMISS,
                    DERIVATION_WRITER,
                    com.integrallis.memory.api.provenance.WriteAuthority.CONSOLIDATION,
                    at,
                    reason));
        putReview(reviewKeyOf(derived.scope(), item.id()), ReviewItemCodec.encode(resolved));
      }
    }
  }

  private void noteCascaded(String derivedId) {
    var sink = cascadeSink.get();
    if (sink != null) {
      sink.add(derivedId);
    }
  }

  /**
   * An operation's result and the derived memories it flagged or retired (#267).
   *
   * @param derived ids, in the order they were touched, without repeats
   */
  public record Cascaded<T>(T result, List<String> derived) {
    public Cascaded {
      derived = List.copyOf(derived);
    }
  }

  /**
   * Turns the review queue on or off (#84). On, a conflict admission leaves standing — a claim not
   * trusted enough, or not authorised, to supersede the one it contradicts — becomes an open review
   * item and its candidate is not recalled until the item is resolved. Off (the default, and every
   * measurement's configuration), behaviour is exactly as before.
   */
  public void reviewQueue(boolean enabled) {
    this.reviewQueue = enabled;
  }

  public boolean reviewQueueEnabled() {
    return reviewQueue;
  }

  private volatile boolean reviewQueue;

  private volatile com.integrallis.memory.api.admission.RoleLadders roleLadders =
      new com.integrallis.memory.api.admission.RoleLadders(java.util.Map.of());

  /** Installs the operator's tenant role ladders; an empty map disables role precedence. */
  public void roleLadders(com.integrallis.memory.api.admission.RoleLadders ladders) {
    roleLadders = Objects.requireNonNull(ladders, "ladders");
  }

  /** Number of configured tenant ladders, without exposing tenant names or role policy. */
  public int roleLadderTenants() {
    return roleLadders.size();
  }

  /** Installs the per-scope write policy (#22). */
  public void writePolicies(com.integrallis.memory.api.admission.WritePolicies value) {
    this.writePolicies = Objects.requireNonNull(value, "writePolicies");
  }

  /** The per-scope write policy in force. */
  public com.integrallis.memory.api.admission.WritePolicies writePolicies() {
    return writePolicies;
  }

  /** Installs the admission quota (#56). */
  public void admissionQuota(com.integrallis.memory.api.admission.AdmissionQuota value) {
    this.quota = Objects.requireNonNull(value, "quota");
  }

  /** The admission quota in force. */
  public com.integrallis.memory.api.admission.AdmissionQuota admissionQuota() {
    return quota;
  }

  /**
   * Counts an exact duplicate against the writer quota, or refuses it when full (#698). Ingest-only
   * callers must pay the same quota for a duplicate as for new text, or the remaining capacity
   * discloses what the partition holds. The check and increment share admission's write lock, so
   * concurrent duplicates and new records cannot overspend it. This does not change the stored
   * record; ordinary readers' duplicates remain uncounted.
   */
  public AdmissionDecision countDuplicateAgainstQuota(AdmissionDecision.ExactDuplicate duplicate) {
    Objects.requireNonNull(duplicate, "duplicate");
    synchronized (writeLock) {
      var candidate = duplicate.candidate();
      var writer = com.integrallis.memory.api.admission.AdmissionQuota.writerOf(candidate.scope());
      var current = quota;
      var refused = current.mayAdmit(writer, candidate.scope());
      if (refused != null) {
        return new AdmissionDecision.Refused(candidate, refused);
      }
      current.record(writer, candidate.scope());
      return duplicate;
    }
  }

  /** The retrieval configuration in force — part of the evidence for any measurement taken here. */
  public RetrievalSettings settings() {
    return settings;
  }

  /**
   * Stores {@code record} with its {@code embedding}, replacing any memory with the same
   * identifier.
   *
   * <p>The write and its journal line are one step under the write lock (#338), so an erasure of
   * the segment comes wholly before it, which leaves the record standing as a write made after the
   * erasure, or wholly after it, which removes the record and redacts the line. Unlocked, the
   * document, vector, lexical entry and line could fall on either side of the erasure separately.
   *
   * @throws IllegalArgumentException if the embedding's length is not the index's dimension
   */
  public void remember(MemoryRecord record, float[] embedding) {
    Objects.requireNonNull(record, "record");
    Objects.requireNonNull(embedding, "embedding");
    synchronized (writeLock) {
      requireDerivationWithinSegment(record, CandidateAccess.ALL);
      // The raw engine's write: no caller's reach to narrow it (#469 review).
      requireNotAllSourcesAbsent(record, CandidateAccess.ALL);
      rememberLocked(record, embedding);
    }
  }

  /**
   * As {@link #remember(MemoryRecord, float[])}, for a record this system derived (#317, #340):
   * {@code readEpoch} is the segment's erasure epoch the derivation captured with {@link
   * #erasureEpoch} <em>before</em> it read its sources. If an erasure of the segment ran since, the
   * derivation read data the erasure removed, and the write is refused with {@link
   * StaleErasureEpochException}, checked under the write lock, which is where an erasure opens its
   * epoch. The caller retries from fresh reads (which no longer see the erased data) or drops the
   * derivation.
   *
   * @throws StaleErasureEpochException if the segment was erased since {@code readEpoch}
   */
  public void remember(MemoryRecord record, float[] embedding, long readEpoch) {
    Objects.requireNonNull(record, "record");
    Objects.requireNonNull(embedding, "embedding");
    synchronized (writeLock) {
      requireEpoch(record.scope(), readEpoch);
      rememberLocked(record, embedding);
    }
  }

  private void rememberLocked(MemoryRecord record, float[] embedding) {
    {
      requireSelectedSourcesLive(record);
      requireOwnedSupersessionMarker(record);
      recordConstruction(record.scope(), record.validity().recordedAt());
      write(record, embedding, CandidateAccess.ALL);
      commitIndexes();
      // Every write is a journal line (#50), this one included: it bypasses admission, and the
      // line says so, because a record that appeared without a decision is exactly what an auditor
      // asks.
      var current = journal;
      if (current != null) {
        current.record(
            entryFor(
                record,
                AdmissionJournal.Outcome.ADMITTED,
                null,
                "direct write (no admission checks)",
                record.validity().recordedAt(),
                List.of()));
      }
    }
  }

  /**
   * Decides what a candidate memory means given what the segment already holds, then acts on it.
   *
   * <p>The stage order is fixed, not configurable: exact-hash dedup, then structural contradiction,
   * then semantic dedup. Contradictions are precisely the memories that look like near-duplicates —
   * "prefers email" against "prefers phone" — so a pipeline that measures similarity first swallows
   * them (MemClaw, arXiv 2606.24535, measured: only 90 of 200 contradictions admitted in the wrong
   * order). An order knob would exist only to reintroduce that defect, so there is none.
   *
   * <p>Nothing is ever deleted here. A duplicate is simply not written twice; a contradicted memory
   * is invalidated by claim and remains readable as of the time it was believed (the raw layer
   * never shrinks — arXiv 2608.28978); a near-duplicate is admitted and reported, because
   * consolidation is a later curation decision made with more evidence than admission has.
   *
   * @return the decision, after the governor has observed it
   */
  public AdmissionDecision admit(
      MemoryRecord candidate,
      float[] embedding,
      AdmissionSettings settings,
      MemoryGovernor governor,
      Instant now,
      CandidateAccess access) {
    return admit(
        withCurrentTypeKeys(candidate), embedding, settings, governor, now, null, access, null);
  }

  /**
   * As {@link #admit(MemoryRecord, float[], AdmissionSettings, MemoryGovernor, Instant,
   * CandidateAccess)}, for a record this system derived (#317, #340): refused with {@link
   * StaleErasureEpochException}, under the write lock and before anything is written, if the
   * segment's erasure epoch is no longer {@code readEpoch}, the epoch the derivation captured
   * before it read its sources.
   *
   * @throws StaleErasureEpochException if the segment was erased since {@code readEpoch}
   */
  public AdmissionDecision admit(
      MemoryRecord candidate,
      float[] embedding,
      AdmissionSettings settings,
      MemoryGovernor governor,
      Instant now,
      long readEpoch,
      CandidateAccess access) {
    return admit(
        withCurrentTypeKeys(candidate),
        embedding,
        settings,
        governor,
        now,
        Long.valueOf(readEpoch),
        access,
        null);
  }

  /**
   * The admission every route ends in.
   *
   * @param access the records the decision may compare the candidate with
   * @param closes the version this admission's caller closed first (an update), or null
   */
  private AdmissionDecision admit(
      MemoryRecord candidate,
      float[] embedding,
      AdmissionSettings settings,
      MemoryGovernor governor,
      Instant now,
      Long readEpoch,
      CandidateAccess access,
      String closes) {
    Objects.requireNonNull(candidate, "candidate");
    Objects.requireNonNull(access, "access");
    Objects.requireNonNull(embedding, "embedding");
    Objects.requireNonNull(settings, "settings");
    Objects.requireNonNull(governor, "governor");
    Objects.requireNonNull(now, "now");
    requireReadableTypeFields(candidate, closes, access);

    AdmissionDecision decision;
    var authority = com.integrallis.memory.api.provenance.WriteAuthority.of(candidate.metadata());
    var policy = writePolicies.forScope(candidate.scope());
    var refusal = refusalOf(authority, policy);
    if (refusal != null) {
      // Refused before anything is written or indexed: the store keeps nothing it was not
      // authorised to keep, and the refusal is a decision the governor and the journal both see.
      decision = new AdmissionDecision.Refused(candidate, refusal);
      journalOf(decision, now);
      governor.onAdmission(decision);
      return decision;
    }
    // Supply the conservative scope-owner key (#56, #456); the server's quota maps this to its
    // authenticated request principal (#725). A write's claimed role never sets the counter.
    var writer = com.integrallis.memory.api.admission.AdmissionQuota.writerOf(candidate.scope());
    var quotaRefusal = quota.mayAdmit(writer, candidate.scope());
    if (quotaRefusal != null && !holdsExactly(candidate, settings, access)) {
      decision = new AdmissionDecision.Refused(candidate, quotaRefusal);
      journalOf(decision, now);
      governor.onAdmission(decision);
      return decision;
    }
    // The typed decision gate (#69) is a model call: gated() asks it before the write lock is
    // taken and re-validates the answer under it; the admission below reads that answer.
    var decided =
        gated(
            candidate,
            settings,
            closes,
            access,
            () ->
                admitLocked(
                    candidate, embedding, settings, policy, governor, now, readEpoch, access,
                    closes));
    cascadeRetiredSources();
    // Every decision reaches the governor, the in-lock quota refusal included (#456 review).
    governor.onAdmission(decided);
    return decided;
  }

  /** {@link #admit}'s locked half: everything from the epoch check to the journal line. */
  private AdmissionDecision admitLocked(
      MemoryRecord candidate,
      float[] embedding,
      AdmissionSettings settings,
      com.integrallis.memory.api.admission.WritePolicy policy,
      MemoryGovernor governor,
      Instant now,
      Long readEpoch,
      CandidateAccess access,
      String closes) {
    AdmissionDecision decision;
    String reasserted = null;
    var writer = com.integrallis.memory.api.admission.AdmissionQuota.writerOf(candidate.scope());
    {
      synchronized (writeLock) {
        requireSelectedSourcesLive(candidate);
        if (readEpoch != null) {
          requireEpoch(candidate.scope(), readEpoch);
        } else {
          requireDerivationWithinSegment(candidate, access);
          requireNotAllSourcesAbsent(candidate, access);
        }
        requireOwnedSupersessionMarker(candidate);
        recordConstruction(candidate.scope(), now);
        // Quota is checked again inside the lock so concurrent admissions from the same writer
        // do not race past the limit; the fast-path check above skips the lock when already over.
        var lockedRefusal = quota.mayAdmit(writer, candidate.scope());
        if (lockedRefusal != null && !holdsExactly(candidate, settings, access)) {
          decision = new AdmissionDecision.Refused(candidate, lockedRefusal);
          journalOf(decision, now);
          return decision;
        }
        decision =
            decide(
                candidate,
                embedding,
                settings,
                policy,
                now,
                preparedAnswer(candidate, settings, closes, access),
                access);
        // Counted only for what was written: an exact duplicate or a refusal stores nothing.
        if (!(decision instanceof AdmissionDecision.ExactDuplicate)
            && !(decision instanceof AdmissionDecision.Refused)) {
          quota.record(writer, candidate.scope());
        }
        // Read under the lock, so the closed reading named is the one this decision saw; and only
        // when a journal will carry it, so the hot path with no journal pays nothing.
        if (journal != null && !(decision instanceof AdmissionDecision.ExactDuplicate)) {
          reasserted = reassertedReadingOf(candidate, access);
        }
        if (reviewQueue || decision instanceof AdmissionDecision.RoleOutranked) {
          enqueueIfConflict(decision, now);
        }
        // #85: under the repetition counter an exact duplicate is counted on the memory it
        // repeats, under this same hold of the lock, and committed like any other write.
        var counted =
            repetitionCounter
                && decision instanceof AdmissionDecision.ExactDuplicate duplicate
                && countRepetition(candidate.scope(), duplicate.existingId(), now, access);
        // #687: a restating document's citation joins the held fact's, under the same hold.
        var cited =
            decision instanceof AdmissionDecision.ExactDuplicate restated
                && addCitations(candidate, restated.existingId(), access);
        // Everything decide() wrote becomes visible before anyone hears about it. The embedded
        // stores do not need the commit; a generation-based store does, and the governor must never
        // observe a decision whose writes cannot yet be read back.
        if (!(decision instanceof AdmissionDecision.ExactDuplicate) || counted || cited) {
          commitIndexes();
        }
        // Journalled before the governor hears, so an observer that reads the segment (a dreaming
        // trigger, #30) sees the generation this decision completed, its journal line included. And
        // under the lock (#338): written after it, the line naming the candidate's subject could
        // land after an erasure that removed the candidate had redacted the journal.
        journalOf(decision, now, reasserted);
      }
    }
    return decision;
  }

  /**
   * The one lookup admission's gate and quota path reads stored records through (#475 review): the
   * records {@code index} holds under {@code key} in the scope's segment that {@code access}
   * admits. Every comparison a decision makes (exact dedup, the claim key and its widening, the
   * gate's incumbent and its re-validation, the quota's duplicate check, near-duplicate neighbours)
   * goes through here, so an access view applies to all of them or none.
   */
  private List<MemoryRecord> candidates(
      Lookup kind, MemoryScope scope, String key, CandidateAccess access) {
    var index =
        switch (kind) {
          case CONTENT_HASH -> idsByContentHash;
          case CLAIM -> idsByClaimKey;
        };
    return lookup(index, scope, key).stream().filter(access.admits()).toList();
  }

  /**
   * The {@code n} nearest neighbours in the scope's segment that {@code access} admits, best first.
   * Over-fetches until it has {@code n} visible ones or the segment runs out, so neighbours the
   * view hides cannot push a visible near duplicate out of the window (#475 review). #478 can push
   * the view into the index search; this is the correct, slower form.
   */
  private List<ScoredId> visibleNeighbours(
      float[] embedding, MemoryScope scope, int n, CandidateAccess access) {
    var filter = MemoryFilter.any().inScope(scope.segment());
    var counted = false;
    for (var k = n; ; k *= 4) {
      var hits = index.search(embedding, k, filter);
      var visible =
          hits.stream().filter(hit -> candidate(scope, hit.id(), access).isPresent()).toList();
      if (visible.size() >= n || hits.size() < k) {
        return visible.subList(0, Math.min(n, visible.size()));
      }
      if (k >= NEIGHBOUR_FETCH_WARNING && !counted) {
        // #469 review: past this many neighbours the view is hiding most of the segment from this
        // writer. Correctness wins over the cap: the fetch keeps widening (to the whole segment at
        // worst) rather than returning a window a visible near duplicate may sit behind. Counted
        // and logged, because it is a full scan; #478's index pushdown is the efficient form.
        counted = true;
        neighbourFetchWidenings.incrementAndGet();
        System.getLogger(MemoryStore.class.getName())
            .log(
                System.Logger.Level.WARNING,
                "near-duplicate search widened past "
                    + NEIGHBOUR_FETCH_WARNING
                    + " neighbours under access view "
                    + access.id()
                    + " in segment "
                    + scope.segmentKey());
      }
    }
  }

  /** Past this many fetched neighbours {@link #visibleNeighbours} counts and logs the widening. */
  private static final int NEIGHBOUR_FETCH_WARNING = 5120;

  private final java.util.concurrent.atomic.AtomicLong neighbourFetchWidenings =
      new java.util.concurrent.atomic.AtomicLong();

  /** How often a near-duplicate search widened past {@value #NEIGHBOUR_FETCH_WARNING} (#469). */
  long neighbourFetchWidenings() {
    return neighbourFetchWidenings.get();
  }

  /**
   * The stored vector of a record admission already holds through its view ({@link #candidates},
   * {@link #candidate}): a read by an id the view admitted, never a way to find one.
   */
  private Optional<float[]> candidateVector(MemoryRecord admitted) {
    return index.vectorOf(admitted.scope(), admitted.id());
  }

  /** A neighbour {@link #candidates} would admit: the vector index's hit, read through access. */
  private Optional<MemoryRecord> candidate(MemoryScope scope, String id, CandidateAccess access) {
    return get(scope, id).filter(access.admits());
  }

  /** Whether {@code candidate} is a user's claim admitted under speaker-precedence (#269). */
  private static boolean userCorrectsUnderSpeakerPrecedence(
      AdmissionSettings settings, MemoryRecord candidate) {
    return settings.extractionPolicy().attribution()
            == com.integrallis.memory.api.extraction.ExtractionAttribution.SPEAKER_PRECEDENCE
        && com.integrallis.memory.api.extraction.ExtractionAttribution.USER.equals(
            candidate
                .metadata()
                .get(com.integrallis.memory.api.extraction.ExtractionAttribution.ASSERTED_BY_KEY));
  }

  /**
   * The readings a user's correction under speaker-precedence closes beside the incumbent (#269,
   * review of #672). Speaker-precedence leaves an assistant's claim open beside the user's it may
   * not override, so a single-valued key can hold two open readings; adjudication closes only the
   * one it picked, and the user's correction then left the other current beside it. Selected before
   * anything is written, each held to what admission holds the incumbent to:
   *
   * <ul>
   *   <li>user- or assistant-asserted: the readings speaker-precedence put side by side; any other
   *       speaker's reading stays as admission left it;
   *   <li>valid time: a reading valid from after the correction is not closed by it, as an earlier
   *       claim arriving late is history rather than a correction of the incumbent;
   *   <li>the update gate, when on: the correction must be signalled and measure at least the
   *       gate's similarity against the reading's stored vector.
   * </ul>
   *
   * The trust gate needs no check here: the incumbent is the most trusted open reading on the key
   * ({@link #adjudicationIncumbent}) and the correction passed the trust gate against it, so it may
   * retire every other reading; the scope's write policy was checked for the same writer.
   */
  private List<MemoryRecord> readingsBesideIncumbent(
      MemoryRecord candidate,
      float[] embedding,
      List<MemoryRecord> existing,
      String subject,
      String matchedPredicate,
      MemoryRecord incumbent,
      AdmissionSettings settings) {
    var speakerKey = com.integrallis.memory.api.extraction.ExtractionAttribution.ASSERTED_BY_KEY;
    var speakers =
        java.util.Set.of(
            com.integrallis.memory.api.extraction.ExtractionAttribution.USER,
            com.integrallis.memory.api.extraction.ExtractionAttribution.ASSISTANT);
    var signalled = "true".equals(candidate.metadata().get("updateSignal"));
    var beside = new ArrayList<MemoryRecord>();
    for (var reading : existing) {
      if (reading.id().equals(incumbent.id())
          || !reading.validity().isOpenValidity()
          || isMultiValued(candidate)
          || isMultiValued(reading)
          || !subject.equals(reading.metadata().get("subject"))
          || !matchedPredicate.equals(reading.metadata().get("predicate"))
          || reading.content().equals(candidate.content())
          || !speakers.contains(reading.metadata().getOrDefault(speakerKey, ""))
          || candidate.validity().validFrom().isBefore(reading.validity().validFrom())) {
        continue;
      }
      if (settings.updateGate()) {
        var vector = candidateVector(reading);
        if (!signalled
            || vector.isEmpty()
            || cosine(embedding, vector.get()) < settings.updateGateThreshold()) {
          continue;
        }
      }
      beside.add(reading);
    }
    return List.copyOf(beside);
  }

  /**
   * Closes {@code beside}, the readings {@link #readingsBesideIncumbent} selected, by the claim
   * that closed the incumbent: each points at the correction and is journalled, and the open review
   * items of the incumbent and of each are withdrawn.
   *
   * @return the ids closed, for {@link AdmissionDecision.Contradicts#alsoClosed}
   */
  private List<String> closeReadingsBesideIncumbent(
      MemoryRecord candidate,
      List<MemoryRecord> beside,
      MemoryRecord incumbent,
      MemoryRecord superseding,
      InvalidationClaim claim,
      com.integrallis.memory.api.provenance.WriteAuthority authority,
      AdmissionSettings settings,
      Instant now) {
    var cause = "speaker-precedence: the user's correction " + superseding.id();
    var journalled =
        authority != null
            ? authority
            : com.integrallis.memory.api.provenance.WriteAuthority.of(candidate.metadata())
                .orElse(com.integrallis.memory.api.provenance.WriteAuthority.AGENT);
    for (var reading : beside) {
      writeWithExistingEmbedding(
          reading
              .withValidity(reading.validity().invalidate(claim))
              .withMetadata(SUPERSEDED_BY_KEY, superseding.id()));
      journalConsolidation(
          reading,
          AdmissionJournal.Outcome.SUPERSEDED,
          superseding.id(),
          cause + " also closes " + reading.id(),
          journalled,
          now,
          // The detail names the correction and the reading it closes.
          List.of(superseding.id(), reading.id()));
    }
    var closed = new ArrayList<MemoryRecord>(List.of(incumbent));
    closed.addAll(beside);
    for (var reading : closed) {
      withdrawReviewsOf(reading.scope(), reading, cause, settings.writerId(), authority, now);
    }
    // Named on the decision, so what reacts to a retirement (a consolidation tier, the facade's
    // trunk re-derivation) reaches every reading the correction closed, not only the incumbent.
    return beside.stream().map(MemoryRecord::id).toList();
  }

  /**
   * The claim adjudication acts on (#456 review D3/D4): of the open-ended claims on the matched key
   * whose text differs from the candidate's, the most trusted; for a ranked candidate, ties go to
   * the highest-ranked author, then the one valid from latest, then recorded latest, then id.
   * Without a ranked candidate, role ordering is omitted. Cardinality excludes a many-valued pair
   * unless {@code ignoreCardinality} (the gate has decided the pair contradicts). {@code
   * excludeId}, when given, is a version about to be closed (an update's own predecessor).
   * Most-trusted rather than latest: otherwise an attacker shields themselves by planting one
   * untrusted claim and having every later claim compared with that instead of the authoritative
   * record.
   */
  private Optional<MemoryRecord> adjudicationIncumbent(
      MemoryRecord candidate,
      List<MemoryRecord> existing,
      String subject,
      String matchedPredicate,
      boolean ignoreCardinality,
      String excludeId) {
    var rankedCandidate = roleLadders.rank(candidate).isPresent();
    var order =
        Comparator.comparing(
                (MemoryRecord r) -> com.integrallis.memory.api.provenance.Trust.of(r.metadata()))
            // A pending lower-role claim cannot shield the owner from the next contradiction.
            // Trust remains first; role precedence only breaks ties in a configured tenant.
            .thenComparingInt(
                r -> rankedCandidate ? -roleLadders.rank(r).orElse(Integer.MAX_VALUE) : 0)
            .thenComparing(r -> r.validity().validFrom())
            .thenComparing(r -> r.validity().recordedAt())
            .thenComparing(MemoryRecord::id);
    return existing.stream()
        .filter(r -> excludeId == null || !excludeId.equals(r.id()))
        // Open-ended, not "believed right now". A claim whose validity begins LATER than this
        // one is still a claim on the same key and still contradicts it.
        .filter(r -> r.validity().isOpenValidity())
        // Cardinality decides whether a second value contradicts the first. "Employer" holds one
        // value at a time, so a new one supersedes; "language" holds many.
        .filter(r -> ignoreCardinality || !(isMultiValued(candidate) || isMultiValued(r)))
        // Compared with the predicate the lookup matched, so a declared vocabulary corrects
        // across names (#54's review).
        .filter(r -> subject.equals(r.metadata().get("subject")))
        .filter(r -> matchedPredicate.equals(r.metadata().get("predicate")))
        .filter(r -> !r.content().equals(candidate.content()))
        .max(order);
  }

  /**
   * The claims on the candidate's key, widened through the installed equivalence only when the
   * exact key finds none, and the predicate the lookup matched; empty when admission would not
   * adjudicate this candidate at all.
   */
  private Optional<java.util.Map.Entry<List<MemoryRecord>, String>> claimsOnKey(
      MemoryRecord candidate, AdmissionSettings settings, CandidateAccess access) {
    if (!settings.contradictionDetection()) {
      return Optional.empty();
    }
    var subject = candidate.metadata().get("subject");
    var predicate = candidate.metadata().get("predicate");
    if (subject == null
        || predicate == null
        || (typeConflictBearing != null && !typeConflictBearing.test(candidate.typeId()))) {
      return Optional.empty();
    }
    var existing =
        candidates(Lookup.CLAIM, candidate.scope(), subject + KEY_SEPARATOR + predicate, access);
    var matched = predicate;
    if (existing.isEmpty()) {
      for (var alternative :
          equivalence.alternativesFor(
              predicate, knownPredicatesVisible(candidate.scope(), 256, access))) {
        var widened =
            candidates(
                Lookup.CLAIM, candidate.scope(), subject + KEY_SEPARATOR + alternative, access);
        if (!widened.isEmpty()) {
          existing = widened;
          matched = alternative;
          break;
        }
      }
    }
    return Optional.of(java.util.Map.entry(existing, matched));
  }

  /**
   * The claim the typed decision gate is asked about (#69): exactly the incumbent adjudication acts
   * on when the gate decides (cardinality aside), never a closed record.
   */
  private Optional<MemoryRecord> gateIncumbent(
      MemoryRecord candidate,
      AdmissionSettings settings,
      String excludeId,
      CandidateAccess access) {
    return claimsOnKey(candidate, settings, access)
        .flatMap(
            claims ->
                adjudicationIncumbent(
                    candidate,
                    claims.getKey(),
                    candidate.metadata().get("subject"),
                    claims.getValue(),
                    true,
                    excludeId));
  }

  /**
   * Asks the gate about the incumbent, holding no lock: a model call may take seconds. Bounded by
   * the gate's timeout; a classification that throws, times out or answers nothing usable is a
   * failure, counted, and the (subject, predicate) rule decides.
   */
  private GateAnswer askGate(
      com.integrallis.memory.api.admission.TypedDecisionGate gate,
      MemoryRecord candidate,
      AdmissionSettings settings,
      String excludeId,
      CandidateAccess access) {
    var incumbent = gateIncumbent(candidate, settings, excludeId, access);
    if (incumbent.isEmpty()) {
      return GateAnswer.NONE;
    }
    var asked = incumbent.get();
    // 0 pending, 1 answered in time, 2 abandoned by the caller. A classification that finishes
    // after its caller gave up is counted as discarded; it is never interrupted mid-decode,
    // because whether the decision runtime tolerates an interrupt there is not documented.
    var state = new java.util.concurrent.atomic.AtomicInteger();
    var task =
        new java.util.concurrent.FutureTask<>(
            () -> {
              var answer = gate.classify(candidate, asked);
              if (!state.compareAndSet(0, 1)) {
                gateAnswersDiscarded.incrementAndGet();
              }
              return answer;
            });
    Thread.ofVirtual().name("memory-decision-gate").start(task);
    try {
      com.integrallis.memory.api.admission.TypedDecisionGate.Result result;
      try {
        result = task.get(gateTimeout.toNanos(), java.util.concurrent.TimeUnit.NANOSECONDS);
      } catch (java.util.concurrent.TimeoutException late) {
        if (state.compareAndSet(0, 2)) {
          throw late;
        }
        // Answered between the timeout and this line: the answer is here, so use it.
        result = task.get();
      }
      if (result == null || result.decision() == null || !Double.isFinite(result.confidence())) {
        gateFailures.incrementAndGet();
        return GateAnswer.RULE;
      }
      return new GateAnswer(asked.id(), asked.contentHash(), asked.validity(), result);
    } catch (InterruptedException e) {
      state.compareAndSet(0, 2);
      Thread.currentThread().interrupt();
      gateFailures.incrementAndGet();
      return GateAnswer.RULE;
    } catch (java.util.concurrent.ExecutionException
        | java.util.concurrent.TimeoutException
        | RuntimeException e) {
      gateFailures.incrementAndGet();
      return GateAnswer.RULE;
    }
  }

  /**
   * Under the write lock: whether {@code answer} is about the incumbent admission would ask about
   * now, with the content and the validity it had when asked. No incumbent then and none now also
   * holds; {@link GateAnswer#RULE} always holds.
   */
  private boolean stillAnswers(
      GateAnswer answer,
      MemoryRecord candidate,
      AdmissionSettings settings,
      String excludeId,
      CandidateAccess access) {
    if (answer == GateAnswer.RULE) {
      return true;
    }
    var now = gateIncumbent(candidate, settings, excludeId, access);
    if (answer.result() == null) {
      return now.isEmpty();
    }
    return now.isPresent()
        && now.get().id().equals(answer.incumbentId())
        && now.get().contentHash().equals(answer.incumbentHash())
        && now.get().validity().equals(answer.incumbentValidity());
  }

  /**
   * What a prepared answer is keyed on (#475 review R1): the segment, the claim key, the claim's
   * text and the access view, everything the gate's question depends on. Not the record id, which
   * hashes metadata (an OKF reading's carried verifications) the question does not read.
   */
  private static String preparedKey(MemoryRecord candidate, String closes, CandidateAccess access) {
    return String.join(
        String.valueOf(KEY_SEPARATOR),
        candidate.scope().segmentKey(),
        String.valueOf(candidate.metadata().get("subject")),
        String.valueOf(candidate.metadata().get("predicate")),
        candidate.content(),
        String.valueOf(closes),
        access.id());
  }

  /**
   * Runs {@code lockedWork} under the write lock with the typed decision gate's answer for {@code
   * candidate} asked beforehand, outside it (#456 review D5), and re-validated inside: when the
   * incumbent changed meanwhile the gate is asked again, at most {@link #MAX_GATE_ATTEMPTS} times,
   * and then the (subject, predicate) rule decides ({@link #gateFallbacks()}). With no gate, or
   * when the caller already holds the lock, the work just runs; an admission under the lock with no
   * prepared answer never asks the gate there.
   *
   * @param excludeId a version {@code lockedWork} closes before admitting, or null
   */
  private <T> T gated(
      MemoryRecord candidate,
      AdmissionSettings settings,
      String excludeId,
      CandidateAccess access,
      java.util.function.Supplier<T> lockedWork) {
    return gated(List.of(new GateCandidate(candidate, excludeId)), settings, access, lockedWork);
  }

  /**
   * {@link #gated(MemoryRecord, AdmissionSettings, String, CandidateAccess,
   * java.util.function.Supplier)} for several records. One answer per record, kept by position, so
   * two records sharing a claim key are each checked against their own answer (#475 review F3).
   */
  private <T> T gated(
      List<GateCandidate> candidates,
      AdmissionSettings settings,
      CandidateAccess access,
      java.util.function.Supplier<T> lockedWork) {
    var gate = typedDecisionGate;
    if (gate == null || candidates.isEmpty() || Thread.holdsLock(writeLock)) {
      synchronized (writeLock) {
        return lockedWork.get();
      }
    }
    for (var attempt = 1; ; attempt++) {
      var answers = new ArrayList<GateAnswer>(candidates.size());
      for (var candidate : candidates) {
        answers.add(askGate(gate, candidate.record(), settings, candidate.closes(), access));
      }
      synchronized (writeLock) {
        var stale = false;
        for (var i = 0; i < candidates.size(); i++) {
          var candidate = candidates.get(i);
          var answer = answers.get(i);
          if (!stillAnswers(answer, candidate.record(), settings, candidate.closes(), access)) {
            stale = true;
            if (answer.result() != null) {
              gateAnswersDiscarded.incrementAndGet();
            }
          }
        }
        if (stale) {
          if (attempt < MAX_GATE_ATTEMPTS) {
            // An incumbent moved while the gate was being asked: ask again about the new ones.
            gateReRuns.incrementAndGet();
            continue;
          }
          gateStaleFallbacks.incrementAndGet();
          answers.replaceAll(answer -> GateAnswer.RULE);
        }
        var prepared = preparedGate.get();
        var keys = new ArrayList<String>(candidates.size());
        for (var i = 0; i < candidates.size(); i++) {
          var candidate = candidates.get(i);
          var key = preparedKey(candidate.record(), candidate.closes(), access);
          keys.add(key);
          // Records with one key ask one question: their answers are interchangeable.
          prepared.put(key, answers.get(i));
        }
        try {
          return lockedWork.get();
        } finally {
          keys.forEach(prepared::remove);
        }
      }
    }
  }

  /**
   * Runs {@code work} under the write lock with the typed decision gate asked about each of {@code
   * candidates} beforehand, outside it, so an admission of one of them that {@code work} makes
   * under the lock uses that answer and no model is called while every writer waits (#456 review
   * D5). For a read-decide-write sequence that must be one step to every other writer, such as an
   * OKF re-import (#367) or a dreaming proposal's acceptance: the calls inside take the same lock
   * again, which they may (it is reentrant). Each candidate is the record exactly as admission will
   * store it, with the version it closes; an answer that goes stale inside {@code work} (an earlier
   * admission in it moved the incumbent) is not applied, and the rule decides. With no gate
   * installed it just runs {@code work} under the lock. {@code access} is the reach every admission
   * inside {@code work} acts with, and the gate is asked under it (#469).
   */
  public <T> T atomicallyGated(
      List<GateCandidate> candidates,
      AdmissionSettings settings,
      CandidateAccess access,
      java.util.function.Supplier<T> work) {
    Objects.requireNonNull(candidates, "candidates");
    Objects.requireNonNull(settings, "settings");
    Objects.requireNonNull(access, "access");
    Objects.requireNonNull(work, "work");
    return gated(List.copyOf(candidates), settings, access, work);
  }

  /**
   * The gate's answer for an admission running under the write lock: the one {@link #gated}
   * prepared, already validated; with none prepared, {@link GateAnswer#NONE} when there is no
   * incumbent to ask about, else the (subject, predicate) rule, counted as a fallback, since the
   * gate is never asked under the lock.
   */
  private GateAnswer preparedAnswer(
      MemoryRecord candidate, AdmissionSettings settings, String closes, CandidateAccess access) {
    if (typedDecisionGate == null) {
      return GateAnswer.NONE;
    }
    var answer = preparedGate.get().get(preparedKey(candidate, closes, access));
    if (answer != null) {
      // Validated when it was prepared; re-checked here because an earlier admission under the
      // same hold (one change of a proposal, say) may have moved the incumbent since.
      if (stillAnswers(answer, candidate, settings, closes, access)) {
        return answer;
      }
      if (answer.result() != null) {
        gateAnswersDiscarded.incrementAndGet();
      }
      gateStaleFallbacks.incrementAndGet();
      return GateAnswer.RULE;
    }
    if (gateIncumbent(candidate, settings, closes, access).isEmpty()) {
      return GateAnswer.NONE;
    }
    // A route that holds the write lock and admits a claim with an incumbent without preparing
    // the gate's answer first is a wiring defect: loud under assertions (tests), counted and
    // decided by the rule in production, and never a model call under the lock.
    assert false
        : "no prepared gate answer for an admission under a held write lock: " + candidate.id();
    gateUnderLockFallbacks.incrementAndGet();
    return GateAnswer.RULE;
  }

  /**
   * Word-level Jaccard similarity between two texts, for the semantic near-duplicate rejection gate
   * (#389). Tokenises on non-alphabetic characters and lower-cases.
   */
  private static double jaccard(String a, String b) {
    var tokensA = new java.util.HashSet<String>();
    var tokensB = new java.util.HashSet<String>();
    for (var token : a.toLowerCase().split("[^a-z]+")) {
      if (!token.isEmpty()) {
        tokensA.add(token);
      }
    }
    for (var token : b.toLowerCase().split("[^a-z]+")) {
      if (!token.isEmpty()) {
        tokensB.add(token);
      }
    }
    if (tokensA.isEmpty() && tokensB.isEmpty()) {
      return 1.0;
    }
    var union = new java.util.HashSet<>(tokensA);
    union.addAll(tokensB);
    var intersection = new java.util.HashSet<>(tokensA);
    intersection.retainAll(tokensB);
    return (double) intersection.size() / union.size();
  }

  /**
   * Whether exact dedup will find the candidate already held: such a write stores nothing, so the
   * admission quota neither refuses nor counts it (#456 review).
   */
  private boolean holdsExactly(
      MemoryRecord candidate, AdmissionSettings settings, CandidateAccess access) {
    if (!settings.exactDedup()) {
      return false;
    }
    for (var record :
        candidates(Lookup.CONTENT_HASH, candidate.scope(), candidate.contentHash(), access)) {
      if (record.contentHash().equals(candidate.contentHash())
          && alreadyHoldsReading(record, candidate)) {
        return true;
      }
    }
    return restatedFactOf(candidate, access) != null;
  }

  /**
   * The current fact {@code candidate} restates from another document (#687), or null: a held
   * memory with the candidate's claim key, type, text and agent that, like the candidate, cites a
   * source ({@link com.integrallis.memory.api.model.SourceLayer#SOURCE_ID_KEY}) under the same
   * citing writer. Only the citation differs, so the candidate says nothing the store does not hold
   * except where it was said. A memory that cites no source was stated directly and is never one: a
   * document restating it must not make it depend on that document.
   */
  private MemoryRecord restatedFactOf(MemoryRecord candidate, CandidateAccess access) {
    var claimKey = claimKeyOf(candidate);
    if (claimKey == null || citedSourcesOf(candidate).isEmpty()) {
      return null;
    }
    for (var record : candidates(Lookup.CLAIM, candidate.scope(), claimKey, access)) {
      if (!record.id().equals(candidate.id())
          && claimKey.equals(claimKeyOf(record))
          && record.typeId().equals(candidate.typeId())
          && record.content().equals(candidate.content())
          && record.scope().sameSegment(candidate.scope())
          && record.scope().agentId().equals(candidate.scope().agentId())
          && sameCitationWriter(record, candidate)
          && isCurrent(record)
          && !citedSourcesOf(record).isEmpty()) {
        return record;
      }
    }
    return null;
  }

  /** A citation retains the permissions of the writer who supplied it. */
  private static boolean sameCitationWriter(MemoryRecord held, MemoryRecord candidate) {
    var key = com.integrallis.memory.api.provenance.EngineProvenance.CITED_AS;
    return Objects.equals(held.metadata().get(key), candidate.metadata().get(key));
  }

  /** The source records {@code record} cites (#266), each once. */
  private static List<String> citedSourcesOf(MemoryRecord record) {
    return com.integrallis.memory.api.model.Derivation.sourceIdsOf(
        record.metadata().get(com.integrallis.memory.api.model.SourceLayer.SOURCE_ID_KEY));
  }

  /**
   * Adds the citation of {@code candidate}, a fact restated from another document, to the held fact
   * {@code heldId} (#687), as {@link #addSessionSupport} adds a restating turn: its {@code
   * sourceId} and {@code derivedFrom} become the union of both, so a fact several documents state
   * depends on each and is retired under {@code retire-exclusive} only when every one is gone. Only
   * a restatement at least as trusted as the fact adds support: a less trusted document neither
   * lowers the fact nor keeps it current. A more trusted one raises the fact to its trust, with
   * what raised it ({@link com.integrallis.memory.api.provenance.Trust#RAISED_BY_KEY}), so
   * absorbing a restatement never loses the trust it was stated at. Under {@link #writeLock}.
   *
   * @return whether the held fact was rewritten
   */
  private boolean addCitations(MemoryRecord candidate, String heldId, CandidateAccess access) {
    var cited = citedSourcesOf(candidate);
    if (cited.isEmpty()) {
      return false;
    }
    var held = candidate(candidate.scope(), heldId, access).orElse(null);
    if (held == null
        || !isCurrent(held)
        || citedSourcesOf(held).isEmpty()
        || !held.scope().agentId().equals(candidate.scope().agentId())
        || !sameCitationWriter(held, candidate)
        || !com.integrallis.memory.api.provenance.Trust.of(candidate.metadata())
            .atLeast(com.integrallis.memory.api.provenance.Trust.of(held.metadata()))) {
      return false;
    }
    var candidateTrust = com.integrallis.memory.api.provenance.Trust.of(candidate.metadata());
    var raises =
        candidateTrust.compareTo(com.integrallis.memory.api.provenance.Trust.of(held.metadata()))
            > 0;
    var derivedKey = com.integrallis.memory.api.model.Derivation.DERIVED_FROM_KEY;
    var sources = union(citedSourcesOf(held), cited);
    var derived =
        union(
            com.integrallis.memory.api.model.Derivation.sourceIdsOf(
                held.metadata().get(derivedKey)),
            com.integrallis.memory.api.model.Derivation.sourceIdsOf(
                candidate.metadata().get(derivedKey)));
    var updated =
        held.withMetadata(
            com.integrallis.memory.api.model.SourceLayer.SOURCE_ID_KEY, String.join(",", sources));
    if (!derived.isEmpty()) {
      updated = updated.withMetadata(derivedKey, String.join(",", derived));
    }
    if (raises) {
      var raisedBy = com.integrallis.memory.api.provenance.Trust.RAISED_BY_KEY;
      updated =
          updated.withMetadata(
              com.integrallis.memory.api.provenance.Trust.TRUST_KEY, candidateTrust.declared());
      updated =
          candidate.metadata().containsKey(raisedBy)
              ? updated.withMetadata(raisedBy, candidate.metadata().get(raisedBy))
              : updated.withoutMetadata(raisedBy);
    }
    if (updated.metadata().equals(held.metadata())) {
      return false;
    }
    writeWithExistingEmbedding(updated);
    return true;
  }

  /**
   * Whether a stored record with the candidate's content already holds the candidate's reading
   * (#125), so that storing the candidate would say nothing new.
   *
   * <p>The content hash covers segment, type, content and metadata but not validity, so equal
   * hashes alone do not make a duplicate. A record no longer current in transaction time is not
   * what the store believes, and holds nothing. An open reading holds the content outright. A
   * closed reading (retracted, expired, superseded, stale) holds it only over its own valid window:
   * a candidate valid from inside that window re-sends what the store already has, and re-ingesting
   * the same source must not reopen what a later event closed; a candidate valid from after it
   * reasserts the fact, which is new information and is stored as a new reading.
   */
  private static boolean alreadyHoldsReading(MemoryRecord stored, MemoryRecord candidate) {
    var validity = stored.validity();
    return validity.isCurrentRecord()
        && (validity.isOpenValidity() || validity.isValidAt(candidate.validity().validFrom()));
  }

  /**
   * The id of a closed reading with the candidate's exact content, or null: what a stored candidate
   * reasserts, so its journal line says so rather than reading as content never seen.
   */
  private String reassertedReadingOf(MemoryRecord candidate, CandidateAccess access) {
    for (var record :
        candidates(Lookup.CONTENT_HASH, candidate.scope(), candidate.contentHash(), access)) {
      if (!record.id().equals(candidate.id())
          && record.contentHash().equals(candidate.contentHash())
          && !alreadyHoldsReading(record, candidate)) {
        return record.id();
      }
    }
    return null;
  }

  /**
   * Why the policy refuses this write, or null. A write with no authority passes only a permissive
   * policy: once a scope restricts writers, an unidentified one is not among those allowed.
   */
  private static String refusalOf(
      java.util.Optional<com.integrallis.memory.api.provenance.WriteAuthority> authority,
      com.integrallis.memory.api.admission.WritePolicy policy) {
    if (authority.isEmpty()) {
      return policy.isPermissive()
          ? null
          : "no write authority, and this scope's policy restricts writers";
    }
    return policy.mayAdmit(authority.get())
        ? null
        : "authority "
            + authority.get()
            + " may not admit in this scope ("
            + policy.describe()
            + ")";
  }

  /**
   * Why the policy refuses this authority retiring an existing memory here, or null: the one
   * retirement check (#22) that supersession, a scoped forget (#85) and compaction (#268) all make,
   * so a {@code may-supersede} setting means the same thing on every path that closes a memory. A
   * retirement with no authority passes only a permissive policy.
   *
   * @param action what the authority would be doing, for the refusal's wording
   */
  static String retirementRefusal(
      java.util.Optional<com.integrallis.memory.api.provenance.WriteAuthority> authority,
      com.integrallis.memory.api.admission.WritePolicy policy,
      String action) {
    if (authority.isEmpty()) {
      return policy.isPermissive()
          ? null
          : "no write authority, and this scope's policy restricts writers";
    }
    return policy.maySupersede(authority.get())
        ? null
        : "authority "
            + authority.get()
            + " may not "
            + action
            + " in this scope ("
            + policy.describe()
            + ")";
  }

  /** Why the update gate held a candidate back, for the decision and the journal (#70). */
  private static String possibleUpdateReason(
      boolean signalled, boolean incumbentHasVector, double similarity, double threshold) {
    if (!signalled) {
      return "no updateSignal=true in the candidate's metadata";
    }
    if (!incumbentHasVector) {
      return "the incumbent has no stored vector to measure against";
    }
    return String.format("similarity %.3f is below the gate's %.2f", similarity, threshold);
  }

  /** Cosine similarity, or NaN when the vectors cannot be compared (length or zero norm). */
  private static double cosine(float[] a, float[] b) {
    if (a.length != b.length) {
      return Double.NaN;
    }
    double dot = 0;
    double na = 0;
    double nb = 0;
    for (var i = 0; i < a.length; i++) {
      dot += a[i] * b[i];
      na += a[i] * a[i];
      nb += b[i] * b[i];
    }
    if (na == 0 || nb == 0) {
      return Double.NaN;
    }
    return dot / Math.sqrt(na * nb);
  }

  /**
   * Admission's trust gate (#268 reuses it for compaction): whether a writer at {@code retirer}
   * trust may close a memory held at {@code incumbent} trust. Below the incumbent it may not; the
   * incumbent keeps its validity.
   */
  static boolean trustAllowsRetiring(
      com.integrallis.memory.api.provenance.Trust retirer,
      com.integrallis.memory.api.provenance.Trust incumbent) {
    return retirer.atLeast(incumbent);
  }

  private AdmissionDecision decide(
      MemoryRecord candidate,
      float[] embedding,
      AdmissionSettings settings,
      com.integrallis.memory.api.admission.WritePolicy policy,
      Instant now,
      GateAnswer gateAnswer,
      CandidateAccess access) {
    // #613: a write under the id of a stored record this writer may not reach would replace that
    // record (keys name the segment and the id only). Refused where the decision would write, so a
    // decision that stores nothing (a duplicate) answers as it would for a free id.
    var refusedId = hiddenIdRefusal(candidate, access);
    // Both questions below are key lookups, and both used to be answered by decoding the whole
    // segment. That cost O(n) per admission and O(n^2) to ingest one document — measured at 4.1x
    // per doubling — which was invisible until fact extraction made a segment 20,000 records and
    // a trunk rebuild admitting 3,300 records timed out at 900 seconds.
    if (settings.exactDedup()) {
      for (var record :
          candidates(Lookup.CONTENT_HASH, candidate.scope(), candidate.contentHash(), access)) {
        // The index may over-include after a metadata rewrite changed a hash, so the decoded
        // record is still checked rather than trusted.
        if (record.contentHash().equals(candidate.contentHash())
            && alreadyHoldsReading(record, candidate)) {
          return new AdmissionDecision.ExactDuplicate(candidate, record.id());
        }
      }
      // #687: a fact another document restates differs from the held one only in its citation,
      // which the content hash covers; it is the held fact's duplicate, and admitLocked adds its
      // citation there (addCitations).
      var restated = restatedFactOf(candidate, access);
      if (restated != null) {
        return new AdmissionDecision.ExactDuplicate(candidate, restated.id());
      }
    }

    // #389: Semantic near-duplicate rejection gate (MemClaw insight).
    // When a candidate is both semantically similar AND textually overlapping (Jaccard) to an
    // existing record of the same type, reject it BEFORE contradiction detection — because
    // a contradiction can share enough words to be swallowed before the adjudicator sees it.
    // Each measure has its own cut: cosine and word-set Jaccard sit on different scales, and one
    // shared cut refused "Jordan prefers phone" after "Jordan prefers email" (overlap 0.5) at no
    // cosine cut that still admitted pairs whose embeddings disagree. The gate runs after exact
    // dedup and before (s,p) lookup.
    if (settings.semanticNearDuplicateRejection()) {
      var threshold = (float) settings.nearDuplicateRejectionCosine();
      var neighbours = visibleNeighbours(embedding, candidate.scope(), 5, access);
      for (var neighbour : neighbours) {
        if (neighbour.score() < threshold) {
          break;
        }
        var existing = candidate(candidate.scope(), neighbour.id(), access);
        if (existing.isEmpty()) {
          continue;
        }
        var record = existing.get();
        if (!record.typeId().equals(candidate.typeId())) {
          continue;
        }
        if (jaccard(record.content(), candidate.content())
            >= settings.nearDuplicateRejectionJaccard()) {
          // The original is the line's other id, so the journal's visibility rules act on it
          // (review of #669): a reader who may not read it is not shown the refusal.
          return new AdmissionDecision.Refused(
              candidate,
              "semantic near-duplicate of "
                  + record.id()
                  + " (embedding="
                  + neighbour.score()
                  + ")",
              java.util.Optional.of(record.id()));
        }
      }
    }

    if (settings.contradictionDetection()) {
      var subject = candidate.metadata().get("subject");
      var predicate = candidate.metadata().get("predicate");
      if (subject != null && predicate != null) {
        // #39: scoped supersession. A type that is not conflict-bearing stores beside the
        // incumbent rather than retiring it. Default (no predicate set) is backward-compatible:
        // every type is treated as conflict-bearing.
        if (typeConflictBearing != null && !typeConflictBearing.test(candidate.typeId())) {
          if (refusedId != null) {
            return refusedId;
          }
          write(candidate, embedding, access);
          return new AdmissionDecision.Admitted(candidate);
        }
        // Through the one candidate lookup (#475 review): the candidate's key, widened to relations
        // a
        // declared vocabulary says name the same thing only when the exact key found nothing --
        // measured 2026-09-07, a correction pair extracted as `location` and `located-in`
        // superseded on 3 of 6 repetitions where stable-predicate pairs managed 6 of 6. Inferring
        // the equivalence from predicate-name similarity was measured and REJECTED
        // (docs/proposals/predicate-vocabulary.md 3a).
        var claims = claimsOnKey(candidate, settings, access).orElseThrow();
        var existing = claims.getKey();
        var matchedPredicate = claims.getValue();

        // #69 typed decision gate: model-based classification of candidate vs incumbent.
        // When the gate is confident, it replaces the (subject, predicate) logic.
        // Set when the gate answers CONTRADICTS at or above its threshold: the gate, not the
        // relation's cardinality, has decided this claim contradicts the incumbent.
        var gateSaysContradicts = false;
        // Set when the gate answers NEW at or above its threshold: no supersession, and the rest of
        // admission (near-duplicate handling, the write) runs as it does when the (subject,
        // predicate) rule finds no incumbent (#475 review R4).
        var gateSaysNew = false;
        // Asked outside the lock and validated against this incumbent before decide() ran.
        // The incumbent it was asked about is exactly the one adjudication below acts on when
        // the gate decides (adjudicationIncumbent, cardinality aside): never a closed record.
        var asked =
            gateAnswer.result() == null
                ? null
                : candidate(candidate.scope(), gateAnswer.incumbentId(), access);
        if (asked != null && asked.isPresent()) {
          gateAnswersUsed.incrementAndGet();
          var incumbent = asked.get();
          var result = gateAnswer.result();
          switch (result.decision()) {
            case DUPLICATE -> {
              // Only a reading the store still holds can make the candidate a duplicate: the same
              // validity check exact dedup applies (alreadyHoldsReading).
              if (result.confidence() >= gateDuplicateAt
                  && alreadyHoldsReading(incumbent, candidate)) {
                return new AdmissionDecision.ExactDuplicate(candidate, incumbent.id());
              }
            }
            case NEW -> gateSaysNew = result.confidence() >= gateDuplicateAt;
            case CONTRADICTS -> {
              // At or above its threshold the gate decides WHETHER this is a correction, in place
              // of the relation's cardinality; the (s,p) supersession below still decides HOW it
              // lands (most-trusted incumbent, trust gate, valid-time order). Below it, the (s,p)
              // rule decides both, as with no gate.
              gateSaysContradicts = result.confidence() >= gateContradictsAt;
            }
          }
        }

        // The most-trusted incumbent, found in ONE pass. Sorting the segment on every admit was
        // O(n log n) per claim and so O(n^2 log n) to ingest one — fine on fixtures and ruinous on
        // a document that extracts twenty thousand facts, which is the shape this actually runs on.
        // Written before the benchmark reached it; caught by reading the scan after a timeout in a
        // neighbouring arm, not by the timeout itself.
        //
        // Why most-trusted rather than first-found: otherwise an attacker shields themselves by
        // planting one untrusted claim and superseding that instead of the authoritative record.
        // Ties between equally trusted claims fall to the one valid from latest, then recorded
        // latest, then id: one deterministic choice, shared with the typed decision gate.
        var incumbent =
            gateSaysNew
                ? null
                : adjudicationIncumbent(
                        candidate, existing, subject, matchedPredicate, gateSaysContradicts, null)
                    .orElse(null);
        var incumbentTrustLevel =
            incumbent == null
                ? com.integrallis.memory.api.provenance.Trust.UNTRUSTED
                : com.integrallis.memory.api.provenance.Trust.of(incumbent.metadata());

        if (incumbent != null) {
          // #70: update gate. With the gate on, a claim on an incumbent's key supersedes it only
          // when the caller marked it as an update (metadata updateSignal=true) AND it measures at
          // least the gate's cosine similarity against the incumbent's stored vector. Anything
          // else is written beside the incumbent as a possible update and routed to review; the
          // incumbent keeps its validity. The similarity is measured, never assumed: an incumbent
          // without a stored vector fails the gate and the reason says so.
          if (settings.updateGate()) {
            var signalled = "true".equals(candidate.metadata().get("updateSignal"));
            var incumbentVector = candidateVector(incumbent);
            var similarity = incumbentVector.map(v -> cosine(embedding, v)).orElse(Double.NaN);
            var similarEnough =
                incumbentVector.isPresent() && similarity >= settings.updateGateThreshold();
            if (!signalled || !similarEnough) {
              if (refusedId != null) {
                return refusedId;
              }
              write(candidate, embedding, access);
              return new AdmissionDecision.PossibleUpdate(
                  candidate,
                  incumbent.id(),
                  similarity,
                  possibleUpdateReason(
                      signalled,
                      incumbentVector.isPresent(),
                      similarity,
                      settings.updateGateThreshold()));
            }
          }

          // Which claim is the correction is decided by when each was TRUE, not by which request
          // arrived first. Arrival order is right for a stream and wrong for anything ingested
          // concurrently: measured 2026-09-06, a document naming Dickens at item 107 and Darwin at
          // item 146 ended with Dickens current because four workers raced.
          //
          // An earlier claim arriving late is history, not a correction. It is admitted and
          // bounded where the later claim takes over, so the timeline stays ordered and the
          // current answer is the later statement either way.
          if (candidate.validity().validFrom().isBefore(incumbent.validity().validFrom())) {
            var bounded =
                candidate.withValidity(
                    candidate
                        .validity()
                        .invalidate(
                            InvalidationClaim.causedBy(
                                incumbent.validity().validFrom(),
                                InvalidationReason.SUPERSEDED,
                                incumbent.contentHash(),
                                settings.writerId(),
                                now)));
            if (refusedId != null) {
              return refusedId;
            }
            write(bounded, embedding, access);
            return new AdmissionDecision.Contradicts(bounded, incumbent.id());
          }
          var candidateTrust = com.integrallis.memory.api.provenance.Trust.of(candidate.metadata());
          // Trust gates the supersession, not the admission. A claim that cannot be believed over
          // the incumbent is still written — discarding raw memory is something this store never
          // does — but it does not get to close the incumbent's validity.
          if (!trustAllowsRetiring(candidateTrust, incumbentTrustLevel)) {
            if (refusedId != null) {
              return refusedId;
            }
            write(candidate, embedding, access);
            return new AdmissionDecision.ContradictsUntrusted(
                candidate, incumbent.id(), candidateTrust, incumbentTrustLevel);
          }
          // #269 speaker-precedence: an assistant's claim never overrides a user's. Written beside
          // it, as an under-trusted claim is, and the incumbent keeps its validity; trust
          // untouched.
          if (settings
              .extractionPolicy()
              .attribution()
              .holdsAgainst(candidate.metadata(), incumbent.metadata())) {
            if (refusedId != null) {
              return refusedId;
            }
            write(candidate, embedding, access);
            return new AdmissionDecision.SpeakerPrecedenceHeld(candidate, incumbent.id());
          }
          // Pointers at both ends, so a reader landing on either reaches the other in one lookup.
          // The superseding record is built before the claim because contentHash covers metadata.
          var writer =
              com.integrallis.memory.api.provenance.WriteAuthority.of(candidate.metadata());
          if (writer.isPresent() && !policy.maySupersede(writer.get())) {
            // Admitted, not superseding: stored beside the incumbent, which keeps its validity --
            // the same shape as an under-trusted claim, for an authority the scope does not let
            // retire what is already there (#22).
            if (refusedId != null) {
              return refusedId;
            }
            write(candidate, embedding, access);
            return new AdmissionDecision.SupersessionDenied(
                candidate, incumbent.id(), writer.get());
          }
          var outranked = roleOutranked(candidate, incumbent);
          if (outranked != null) {
            if (refusedId != null) return refusedId;
            write(candidate, embedding, access);
            return outranked;
          }
          var superseding = candidate.withMetadata(SUPERSEDES_KEY, incumbent.id());
          var claim =
              InvalidationClaim.causedBy(
                  superseding.validity().validFrom(),
                  InvalidationReason.CONTRADICTED,
                  superseding.contentHash(),
                  settings.writerId(),
                  now);
          // NOTE the two clocks above: the claim's `at` is when the incumbent stopped being true
          // (the candidate's own validFrom, below), while `recordedAt` is when we learned it. They
          // must not be swapped — closing an interval at wall-clock time while opening it at
          // document time produces a record like "[until 2026-09-06T13:46]" beside one like
          // "[until 2000-01-01T00:00:02]", which a preflight print caught.
          if (refusedId != null) {
            return refusedId;
          }
          // Every check on what the correction closes runs before anything is written (review of
          // #672): a reading it may not close is left out here, never refused part way.
          var corrects = userCorrectsUnderSpeakerPrecedence(settings, candidate);
          var beside =
              corrects
                  ? readingsBesideIncumbent(
                      candidate,
                      embedding,
                      existing,
                      subject,
                      matchedPredicate,
                      incumbent,
                      settings)
                  : List.<MemoryRecord>of();
          writeWithExistingEmbedding(
              incumbent
                  .withValidity(incumbent.validity().invalidate(claim))
                  .withMetadata(SUPERSEDED_BY_KEY, superseding.id()));
          write(superseding, embedding, access);
          var alsoClosed =
              !corrects
                  ? List.<String>of()
                  : closeReadingsBesideIncumbent(
                      candidate,
                      beside,
                      incumbent,
                      superseding,
                      claim,
                      writer.orElse(null),
                      settings,
                      now);
          return new AdmissionDecision.Contradicts(superseding, incumbent.id(), alsoClosed);
        }
      }
    }

    if (settings.semanticDedup()) {
      // Near-duplication is only meaningful within a type: an audit record can sit at cosine 1.0
      // from a semantic memory without being any kind of duplicate of it, and the reference system
      // could never compare across types at all — each type module held its own store.
      var neighbours = visibleNeighbours(embedding, candidate.scope(), 5, access);
      for (var neighbour : neighbours) {
        // At the score's precision (#219): a pair exactly at 0.9 scores the float nearest 0.9,
        // which is below the double 0.9, and "at or above" must include it.
        if (neighbour.score() < (float) settings.nearDuplicateSimilarity()) {
          break;
        }
        var sameType =
            candidate(candidate.scope(), neighbour.id(), access)
                .map(record -> record.typeId().equals(candidate.typeId()))
                .orElse(false);
        if (sameType) {
          if (refusedId != null) {
            return refusedId;
          }
          write(candidate, embedding, access);
          return new AdmissionDecision.NearDuplicate(candidate, neighbour.id(), neighbour.score());
        }
      }
    }

    if (refusedId != null) {
      return refusedId;
    }
    write(candidate, embedding, access);
    return new AdmissionDecision.Admitted(candidate);
  }

  /**
   * A stored memory's embedding in the scope's segment, when the index still holds one — what
   * curation compares. By segment and id (#500): ids are unique within a segment only.
   */
  public java.util.Optional<float[]> vectorOf(MemoryScope scope, String id) {
    return index.vectorOf(Objects.requireNonNull(scope, "scope"), Objects.requireNonNull(id, "id"));
  }

  /** Nearest neighbours by embedding alone, unfiltered by validity — a curation primitive. */
  public List<com.integrallis.memory.api.query.ScoredId> searchVectors(
      float[] vector, int k, MemoryFilter filter) {
    Objects.requireNonNull(vector, "vector");
    Objects.requireNonNull(filter, "filter");
    return index.search(vector, k, filter);
  }

  /**
   * Rebuilds the indexes from whatever the document store holds, re-embedding each record's content
   * with {@code embed}.
   *
   * <p>A durable document store outlives the process; the vector and text indexes do not, so
   * without this a restarted server answers {@code get} correctly and {@code recall} not at all —
   * the worst failure shape there is, because it looks like a retrieval bug rather than a missing
   * step. Callers own the decision: re-indexing costs one embedding per record and belongs at
   * startup, not on a request path.
   *
   * <p>The two indexes are checked separately (#199). A persistent vector index comes back from a
   * restart holding every record while an in-memory text index comes back empty; filling the text
   * index only for records missing from the vector index left the lexical half of hybrid recall
   * empty after such a restart. A record the vector index holds is not re-embedded; a record the
   * text index lacks is put back in it, which costs no embedding.
   *
   * <p><b>Migration, and when it fails</b> (#500, review of #505). A vector index written before
   * #500 holds documents under bare record ids, and such a document's vector may be another
   * tenant's: one tenant's upsert replaced the other's entry, and a later attribute refresh kept
   * the replaced vector. This reindex embeds each such record again ({@link
   * VectorIndex#needsReembedding}). If {@code embed} throws, the exception propagates and the
   * records not yet reached stay as they were: a store that carries on serving after catching it
   * keeps serving those bare-id documents, whose vectors may belong to another tenant, until a
   * reindex completes. The server, the MCP server and the Spring AI autoconfiguration do not catch
   * it, so their startup fails instead.
   *
   * @param scopes the segments to rebuild; each is scanned once
   * @return how many records were embedded into the vector index, re-embeddings of bare-id
   *     documents included
   */
  public int reindex(
      Iterable<MemoryScope> scopes, java.util.function.Function<String, float[]> embed) {
    Objects.requireNonNull(scopes, "scopes");
    Objects.requireNonNull(embed, "embed");
    var rebuilt = 0;
    var relexed = 0;
    var refreshed = 0;
    synchronized (writeLock) {
      for (var scope : scopes) {
        claimIndex.clear(scope);
        loadedClaimSegments.remove(scope.segmentKey());
        for (var record : segmentRecords(scope)) {
          // Unconditionally, and before the vector-index check: the admission lookups live only in
          // memory, so a restored segment has none. Rebuilding them only for records missing from
          // the vector index would leave a persistent store silently unable to detect duplicates
          // or contradictions after a restart — the failure would look like a store that had
          // simply never seen those claims.
          reindexLookups(record);
          if (!index.contains(record.scope(), record.id())) {
            index.upsert(record, embed.apply(record.content()));
            rebuilt++;
          } else if (index.needsReembedding(record)) {
            // Written under the bare id by a build before #500, so its vector may be another
            // segment's (review of #505): embedded again, once, as the record says.
            index.upsert(record, embed.apply(record.content()));
            rebuilt++;
          } else if (index.needsRefresh(record)) {
            // Written by an older build: under the bare id (#500), or without the known-time
            // claims column (#501). The index cannot rewrite it alone, since the fields it lacks
            // come from the record; it keeps its vector, so this costs no embedding.
            index.upsertRecord(record);
            refreshed++;
          }
          if (textIndex.isPresent() && !textIndex.get().contains(record.scope(), record.id())) {
            textIndex.get().index(record);
            relexed++;
          }
        }
        loadedClaimSegments.add(scope.segmentKey());
      }
      if (rebuilt > 0 || relexed > 0 || refreshed > 0) {
        commitIndexes();
      }
    }
    return rebuilt;
  }

  /**
   * When dreaming's schedule is next due, as last written by {@link
   * #dreamScheduleNextDue(Instant)}; empty when no schedule has run over this store (#230).
   */
  public Optional<Instant> dreamScheduleNextDue() {
    return documents.get(DREAM_SCHEDULE_KEY).map(Instant::parse);
  }

  /**
   * Records when dreaming's schedule is next due, so that a schedule whose period spans a restart
   * still fires (#230).
   */
  public void dreamScheduleNextDue(Instant nextDue) {
    documents.put(DREAM_SCHEDULE_KEY, Objects.requireNonNull(nextDue, "nextDue").toString());
  }

  /**
   * Every segment key the document store holds, decoded from record keys — how a restarted process
   * discovers what it is holding without being told.
   */
  public List<MemoryScope> segments() {
    var seen = new java.util.LinkedHashSet<MemoryScope>();
    for (var key : documents.keysWithPrefix(RECORD_KEY_PREFIX)) {
      var parts = key.substring(RECORD_KEY_PREFIX.length()).split(String.valueOf(KEY_SEPARATOR));
      if (parts.length >= 2) {
        seen.add(MemoryScope.of(parts[0], parts[1]));
      }
    }
    return List.copyOf(seen);
  }

  /**
   * Every record in the scope's segment, decoded — what maintenance and audits iterate.
   *
   * <p>Returns all records regardless of validity: history is part of the segment, and a caller
   * that wants only the currently-believed view filters on {@code validity().isValidAt(now)}.
   */
  public List<MemoryRecord> records(MemoryScope scope) {
    Objects.requireNonNull(scope, "scope");
    return List.copyOf(segmentRecords(scope));
  }

  /**
   * Every version a claim ever had, oldest first — the auditor's question.
   *
   * <p>Datomic's {@code history}, and the read half of what the admission journal made durable.
   * {@link #recall} answers "what do you believe now"; this answers "what have you ever believed
   * about this, and when did each version stop". Nothing is filtered: superseded versions, expired
   * ones and invalidated ones are all present, because a history with the retracted parts removed
   * is not a history.
   *
   * <p>Each returned record carries its own {@link
   * com.integrallis.memory.api.temporal.TemporalValidity}, so the assertion and the retraction are
   * both readable off it — {@code recordedAt} says when the system learned it, {@code validFrom}
   * and {@code validTo()} when it was true, and {@code invalidations} carry who bounded it and why.
   *
   * <p>Ordered by transaction time, not valid time. "What did we know, in the order we knew it" is
   * the question an incident review asks; a fact recorded late about an early event belongs where
   * it was recorded, not where it claims to belong.
   *
   * <p>Read off the claim index, so it costs a lookup and a decode of a handful rather than a scan
   * of the segment. That index accumulates and never drops an id, which is what makes it a history
   * rather than a view of the current version — and {@link #reindex} rebuilds it unconditionally,
   * so a restarted process can still answer this.
   *
   * @param subject the claim's subject
   * @param predicate the claim's relation, exactly — no equivalence widening, because a history
   *     that quietly folded in a differently-named relation would misattribute one claim's versions
   *     to another
   */
  public List<MemoryRecord> history(MemoryScope scope, String subject, String predicate) {
    Objects.requireNonNull(scope, "scope");
    Objects.requireNonNull(subject, "subject");
    Objects.requireNonNull(predicate, "predicate");
    var found = lookup(idsByClaimKey, scope.segment(), subject + KEY_SEPARATOR + predicate);
    return found.stream()
        .sorted(
            Comparator.comparing((MemoryRecord record) -> record.validity().recordedAt())
                // Ties broken by id so the order is total and a diff of two histories is stable;
                // bulk ingest routinely stamps many claims with one instant.
                .thenComparing(MemoryRecord::id))
        .toList();
  }

  /**
   * Proposes predicate merges for a scope under the installed equivalence, writing nothing (#54).
   *
   * <p>The dry run is the only way to obtain a plan, and the default: applying is a separate call
   * that takes the plan back. With the default equivalence ({@link PredicateEquivalence#none()})
   * the plan is empty, which is the shipped behaviour.
   *
   * @see #proposePredicateConsolidation(MemoryScope, PredicateEquivalence, String)
   */
  public com.integrallis.memory.core.consolidation.PredicateConsolidationPlan
      proposePredicateConsolidation(MemoryScope scope) {
    var installed = equivalence;
    return proposePredicateConsolidation(
        scope,
        installed,
        installed == PredicateEquivalence.none() ? "installed equivalence (none)" : "installed");
  }

  /**
   * Proposes predicate merges for a scope under a given signal, writing nothing (#54): the merges
   * with their evidence counts, every claim that would move key, and the supersessions that would
   * newly fire or stop firing. Reads the segment and nothing else — no access times are touched, no
   * journal line is written, no index changes.
   *
   * @param signal which predicates may stand for one another; a declared vocabulary today (via
   *     {@link PredicateEquivalence#fromVocabulary}), #53's object-domain signal once it passes its
   *     gate. Name-embedding similarity was measured and rejected and is not offered.
   * @param signalLabel how the signal is recorded in the plan, beside the result
   */
  public com.integrallis.memory.core.consolidation.PredicateConsolidationPlan
      proposePredicateConsolidation(
          MemoryScope scope, PredicateEquivalence signal, String signalLabel) {
    Objects.requireNonNull(scope, "scope");
    // Captured before the read (#317, #340): applying refuses the plan if the segment is erased.
    var readEpoch = erasureEpoch(scope);
    return com.integrallis.memory.core.consolidation.PredicateConsolidation.plan(
        scope, segmentRecords(scope), signal, signalLabel, this::isMultiValuedRelation, readEpoch);
  }

  /**
   * Proposes predicate merges under #53's object-domain signal, writing nothing: two relations
   * stand for one another when the Jaccard overlap of the objects their claims in this segment
   * assert is at least {@code threshold} ({@link PredicateEquivalence#fromDomainAgreement}). The
   * domains are read from the same read of the segment the plan is computed from, so the plan's
   * fingerprint covers the evidence the signal used.
   *
   * <p>A dry run only: it installs nothing, so admission keeps the installed equivalence. #53's
   * labelled must-merge / must-not-merge sweep has not run, so no threshold is endorsed and the
   * caller must name one.
   *
   * @param threshold the Jaccard floor in [0, 1]
   */
  public com.integrallis.memory.core.consolidation.PredicateConsolidationPlan
      proposePredicateConsolidationByDomainAgreement(MemoryScope scope, double threshold) {
    Objects.requireNonNull(scope, "scope");
    if (!(threshold >= 0.0 && threshold <= 1.0)) {
      throw new IllegalArgumentException("threshold must be in [0, 1]: " + threshold);
    }
    var readEpoch = erasureEpoch(scope);
    var records = segmentRecords(scope);
    var domains =
        com.integrallis.memory.core.consolidation.PredicateConsolidation.objectDomains(records);
    var signal =
        PredicateEquivalence.fromDomainAgreement(
            predicate -> domains.getOrDefault(predicate, java.util.Set.of()), threshold);
    return com.integrallis.memory.core.consolidation.PredicateConsolidation.plan(
        scope,
        records,
        signal,
        "domain-agreement threshold=" + threshold,
        this::isMultiValuedRelation,
        readEpoch);
  }

  /**
   * Plans queued for review (#54), by plan id. Kept in memory, as dreamed proposals are: a store
   * reopened by a new process holds none, and an item naming one it does not hold can only be
   * dismissed.
   */
  private final java.util.concurrent.ConcurrentHashMap<
          String, com.integrallis.memory.core.consolidation.PredicateConsolidationPlan>
      queuedPlans = new java.util.concurrent.ConcurrentHashMap<>();

  /**
   * The order each held plan was first queued in (review of #643): what the bound drops by, so at
   * one instant the oldest queued goes first and the plan just queued never does.
   */
  private final java.util.concurrent.ConcurrentHashMap<String, Long> queuedPlanOrder =
      new java.util.concurrent.ConcurrentHashMap<>();

  private final java.util.concurrent.atomic.AtomicLong queuedPlanCount =
      new java.util.concurrent.atomic.AtomicLong();

  /**
   * How many queued plans one segment's review queue holds (#614). Plans are held in memory, so
   * without a bound a caller queueing plan after plan (a new signal label or threshold makes a new
   * plan id) grows the process without limit. Queueing past it drops the segment's oldest held plan
   * and closes its item, as dreaming does past {@code DreamCadence.RETAINED}; oldest means first
   * queued, so the plan just queued is never the one dropped.
   *
   * <p>The bound is the segment's, not a principal's: any principal that may queue a plan for the
   * segment (one that curates it: a user or operator, or an agent while agent memories are not
   * private) can, by queueing 32 more, evict plans another such principal queued there. Their items
   * are closed with the reason, not silently lost.
   */
  public static final int QUEUED_PLANS_PER_SEGMENT = 32;

  /** How many queued plans the segment holds (#614): at most {@link #QUEUED_PLANS_PER_SEGMENT}. */
  int queuedPlansHeld(MemoryScope scope) {
    var segmentKey = scope.segmentKey();
    return (int)
        queuedPlans.values().stream()
            .filter(plan -> plan.scope().segmentKey().equals(segmentKey))
            .count();
  }

  /**
   * Queues a dry-run plan for a person to decide (#54, #84): opens a {@link
   * com.integrallis.memory.api.review.ReviewItem.Kind#PREDICATE_CONSOLIDATION
   * PREDICATE_CONSOLIDATION} review item whose candidate is the plan id and whose {@code
   * derivedFrom} lists the claims it would move, and holds the plan until the item is settled.
   *
   * <p>Writes the item and nothing else: no record and no journal line, so the plan's fingerprint
   * does not move and queueing it cannot make it stale. Idempotent: a plan with an open item gets
   * that item back.
   *
   * @throws IllegalArgumentException when the plan proposes nothing: there is nothing to review
   * @throws StaleErasureEpochException when the segment was erased since the plan was read
   */
  public com.integrallis.memory.api.review.ReviewItem queuePredicateConsolidation(
      com.integrallis.memory.core.consolidation.PredicateConsolidationPlan plan, Instant now) {
    Objects.requireNonNull(plan, "plan");
    Objects.requireNonNull(now, "now");
    if (plan.isEmpty()) {
      throw new IllegalArgumentException(
          "predicate consolidation plan "
              + plan.id()
              + " under "
              + plan.signal()
              + " proposes nothing; there is nothing to review");
    }
    var scope = plan.scope();
    synchronized (writeLock) {
      requireEpoch(scope, plan.erasureEpoch());
      var existing =
          reviewItems(scope, com.integrallis.memory.api.review.ReviewItem.Status.OPEN).stream()
              .filter(
                  i ->
                      i.kind()
                          == com.integrallis.memory.api.review.ReviewItem.Kind
                              .PREDICATE_CONSOLIDATION)
              .filter(i -> i.candidateId().equals(plan.id()))
              .findFirst();
      // One plan id is one fingerprint under one signal: a second copy is the same plan.
      queuedPlans.put(plan.id(), plan);
      queuedPlanOrder.putIfAbsent(plan.id(), queuedPlanCount.getAndIncrement());
      if (existing.isPresent()) {
        return existing.get();
      }
      var moved =
          plan.moves().stream()
              .map(
                  com.integrallis.memory.core.consolidation.PredicateConsolidationPlan.KeyMove
                      ::recordId)
              .distinct()
              .toList();
      var merges =
          plan.merges().stream()
              .map(
                  merge ->
                      String.join(
                              ", ",
                              merge.members().stream()
                                  .map(
                                      com.integrallis.memory.core.consolidation
                                              .PredicateConsolidationPlan.Member
                                          ::predicate)
                                  .toList())
                          + " -> "
                          + merge.target())
              .toList();
      var item =
          new com.integrallis.memory.api.review.ReviewItem(
                  "review-" + java.util.UUID.randomUUID(),
                  scope.segment(),
                  com.integrallis.memory.api.review.ReviewItem.Kind.PREDICATE_CONSOLIDATION,
                  plan.id(),
                  java.util.Optional.empty(),
                  moved,
                  "predicate consolidation "
                      + plan.id()
                      + " under "
                      + plan.signal()
                      + ": "
                      + String.join("; ", merges)
                      + "; "
                      + plan.moves().size()
                      + " claims move key, "
                      + plan.newlyFiring().size()
                      + " supersessions start firing, "
                      + plan.stoppedFiring().size()
                      + " stop",
                  com.integrallis.memory.api.review.ReviewItem.Status.OPEN,
                  now,
                  java.util.Optional.empty())
              .naming(List.of());
      putReviewAt(reviewKeyOf(scope, item.id()), ReviewItemCodec.encode(item), plan.erasureEpoch());
      dropOldestQueuedPlans(scope, now);
      return item;
    }
  }

  /**
   * Drops the segment's oldest held plans past {@link #QUEUED_PLANS_PER_SEGMENT} (#614), closing
   * each one's open item as dismissed with the reason, so no item waits on a plan nobody holds.
   * Writes no record and no journal line, as queueing does. Under the write lock.
   */
  private void dropOldestQueuedPlans(MemoryScope scope, Instant now) {
    var held =
        reviewItems(scope, com.integrallis.memory.api.review.ReviewItem.Status.OPEN).stream()
            .filter(
                i ->
                    i.kind()
                        == com.integrallis.memory.api.review.ReviewItem.Kind
                            .PREDICATE_CONSOLIDATION)
            .filter(i -> queuedPlans.containsKey(i.candidateId()))
            .sorted(
                Comparator.comparingLong(
                    (com.integrallis.memory.api.review.ReviewItem i) ->
                        queuedPlanOrder.getOrDefault(i.candidateId(), Long.MIN_VALUE)))
            .toList();
    for (int i = 0; i < held.size() - QUEUED_PLANS_PER_SEGMENT; i++) {
      var oldest = held.get(i);
      queuedPlans.remove(oldest.candidateId());
      queuedPlanOrder.remove(oldest.candidateId());
      var closed =
          oldest.resolvedBy(
              new com.integrallis.memory.api.review.ReviewResolution(
                  com.integrallis.memory.api.review.ReviewResolution.Action.DISMISS,
                  "consolidation",
                  com.integrallis.memory.api.provenance.WriteAuthority.CONSOLIDATION,
                  now,
                  "plan dropped: more than "
                      + QUEUED_PLANS_PER_SEGMENT
                      + " plans were queued for this segment"));
      putReview(reviewKeyOf(scope, closed.id()), ReviewItemCodec.encode(closed));
    }
  }

  /**
   * Settles a {@link com.integrallis.memory.api.review.ReviewItem.Kind#PREDICATE_CONSOLIDATION
   * PREDICATE_CONSOLIDATION} item (#54). ACCEPT_CANDIDATE applies the plan through {@link
   * #applyPredicateConsolidation}, its compare-and-set included: a segment that moved since the
   * plan refuses it with {@link StaleWriteException}, and an authority the scope's policy does not
   * let re-key is refused with {@link IllegalStateException} (journalled REFUSED); in both cases
   * nothing is written and the item stays open. DISMISS and KEEP_INCUMBENT discard the plan and
   * write no record and no journal line. KEEP_BOTH does not apply to a plan.
   *
   * @throws java.util.NoSuchElementException when no open item of this kind has the id, or (on
   *     acceptance) the plan it names is no longer held, as after a restart; dismiss it then
   */
  public com.integrallis.memory.api.review.ReviewItem resolvePredicateConsolidation(
      MemoryScope scope,
      String itemId,
      com.integrallis.memory.api.review.ReviewResolution.Action action,
      String by,
      com.integrallis.memory.api.provenance.WriteAuthority authority,
      String reason,
      Instant now) {
    Objects.requireNonNull(scope, "scope");
    Objects.requireNonNull(itemId, "itemId");
    Objects.requireNonNull(action, "action");
    Objects.requireNonNull(by, "by");
    Objects.requireNonNull(authority, "authority");
    Objects.requireNonNull(now, "now");
    synchronized (writeLock) {
      var item =
          reviewItem(scope, itemId)
              .filter(i -> i.status() == com.integrallis.memory.api.review.ReviewItem.Status.OPEN)
              .filter(
                  i ->
                      i.kind()
                          == com.integrallis.memory.api.review.ReviewItem.Kind
                              .PREDICATE_CONSOLIDATION)
              .orElseThrow(
                  () ->
                      new java.util.NoSuchElementException(
                          "no open predicate consolidation review item " + itemId));
      if (action == com.integrallis.memory.api.review.ReviewResolution.Action.KEEP_BOTH) {
        throw new IllegalArgumentException(
            "review "
                + itemId
                + " is a predicate consolidation plan: accept it (ACCEPT_CANDIDATE) or discard it"
                + " (DISMISS, KEEP_INCUMBENT); KEEP_BOTH does not apply");
      }
      if (action == com.integrallis.memory.api.review.ReviewResolution.Action.ACCEPT_CANDIDATE) {
        var plan = queuedPlans.get(item.candidateId());
        if (plan == null) {
          throw new java.util.NoSuchElementException(
              "predicate consolidation plan "
                  + item.candidateId()
                  + " is no longer held (the server restarted since it was queued); dismiss"
                  + " review "
                  + itemId
                  + " and queue the plan again");
        }
        applyPredicateConsolidation(plan, by, authority, now);
      }
      queuedPlans.remove(item.candidateId());
      queuedPlanOrder.remove(item.candidateId());
      var resolved =
          item.resolvedBy(
              new com.integrallis.memory.api.review.ReviewResolution(
                  action, by, authority, now, reason));
      putReview(reviewKeyOf(scope, resolved.id()), ReviewItemCodec.encode(resolved));
      return resolved;
    }
  }

  /**
   * Applies a dry-run plan (#54): an explicit, separate call, never a side effect of proposing.
   *
   * <p>A compare-and-set on the scope: the plan's fingerprint must still match every claim in it,
   * or nothing is written, a CONFLICT line is journalled and {@link StaleWriteException} names the
   * current fingerprint. Then, under the write lock, each claim the plan moves — and each claim a
   * newly firing supersession touches — gets a new version: same content, same valid time, the
   * target predicate, and markers naming the record it replaced and the plan. The replaced record
   * is never deleted: it gains a {@code rekeyedTo} pointer, a SUPERSEDED claim at its own
   * valid-from recorded at {@code now}, and a transaction time closed at {@code now}, so it answers
   * no current or time-travel query while an as-of-earlier-knowledge query still finds it. Newly
   * firing supersessions then land as CONTRADICTED claims at the later claim's valid-from. Every
   * claim this writes carries the plan id as its provenance, which is what {@link
   * #revertPredicateConsolidation} undoes by.
   *
   * <p>Not routed through a review item: #29's review-and-accept path does not exist yet. A caller
   * that wants a person in the loop shows them {@link
   * com.integrallis.memory.core.consolidation.PredicateConsolidationPlan#render()} first.
   *
   * @param authority who is applying; the scope's policy must let it admit and supersede
   * @return the versions written, old id to new id
   * @throws StaleWriteException if the scope changed since the plan was computed
   * @throws IllegalStateException if the authority may not supersede here (journalled REFUSED), or
   *     a moved record has no stored embedding to carry over
   */
  public com.integrallis.memory.core.consolidation.PredicateConsolidationPlan.Outcome
      applyPredicateConsolidation(
          com.integrallis.memory.core.consolidation.PredicateConsolidationPlan plan,
          String writerId,
          com.integrallis.memory.api.provenance.WriteAuthority authority,
          Instant now) {
    Objects.requireNonNull(plan, "plan");
    Objects.requireNonNull(writerId, "writerId");
    Objects.requireNonNull(now, "now");
    var scope = plan.scope();
    synchronized (writeLock) {
      // The plan was computed from reads made under its epoch (#317, #340).
      requireEpoch(scope, plan.erasureEpoch());
      var records = segmentRecords(scope);
      var fingerprint =
          com.integrallis.memory.core.consolidation.PredicateConsolidation.fingerprint(records);
      if (!fingerprint.equals(plan.fingerprint())) {
        journalConsolidation(
            scope,
            plan.id(),
            null,
            null,
            AdmissionJournal.Outcome.CONFLICT,
            null,
            "predicate consolidation plan is stale: expected "
                + plan.fingerprint()
                + ", current "
                + fingerprint
                + "; signal "
                + plan.signal(),
            authority,
            now,
            List.of());
        throw new StaleWriteException(plan.id(), plan.fingerprint(), fingerprint, null);
      }
      requireMayRekey(scope, plan.id(), authority, now);
      // The gate's decision and its evidence, from the read the fingerprint just matched (#53).
      var evidence =
          com.integrallis.memory.core.consolidation.PredicateConsolidation.mergeEvidence(
              plan,
              com.integrallis.memory.core.consolidation.PredicateConsolidation.objectDomains(
                  records));
      var byId = new java.util.HashMap<String, MemoryRecord>();
      records.forEach(r -> byId.put(r.id(), r));
      var targets = new java.util.HashMap<String, String>();
      plan.moves().forEach(m -> targets.put(m.recordId(), m.to()));
      var touched = new java.util.TreeSet<String>(targets.keySet());
      for (var s : plan.newlyFiring()) {
        touched.add(s.earlierId());
        touched.add(s.laterId());
      }
      var vectors = new java.util.HashMap<String, float[]>();
      for (var id : touched) {
        vectors.put(
            id,
            index
                .vectorOf(scope, id)
                .orElseThrow(
                    () ->
                        new IllegalStateException("no stored embedding to carry over for " + id)));
      }
      var next = new java.util.LinkedHashMap<String, MemoryRecord>();
      for (var id : touched) {
        var old = byId.get(id);
        var metadata = new java.util.HashMap<>(old.metadata());
        var target = targets.get(id);
        if (target != null) {
          metadata.put(
              com.integrallis.memory.core.consolidation.PredicateConsolidation.PREDICATE_WAS_KEY,
              old.metadata().get("predicate"));
          metadata.put("predicate", target);
        }
        metadata.put(
            com.integrallis.memory.core.consolidation.PredicateConsolidation.REKEYED_FROM_KEY, id);
        metadata.put(
            com.integrallis.memory.core.consolidation.PredicateConsolidation.CONSOLIDATION_KEY,
            plan.id());
        next.put(id, version(old, id + "~" + plan.id(), metadata, old.validity(), now));
      }
      // Pointers first, so each closing claim names the later claim's final content hash.
      for (var s : plan.newlyFiring()) {
        var earlierVersionId = s.earlierId() + "~" + plan.id();
        next.put(s.laterId(), next.get(s.laterId()).withMetadata(SUPERSEDES_KEY, earlierVersionId));
      }
      var fired = new ArrayList<MemoryRecord[]>();
      for (var s : plan.newlyFiring()) {
        var earlier = next.get(s.earlierId());
        var later = next.get(s.laterId());
        var at = later.validity().validFrom();
        // A claim already closed earlier than this keeps its earlier end: claims only narrow.
        if (at.isBefore(earlier.validity().validTo())) {
          var claim =
              InvalidationClaim.causedBy(
                      at, InvalidationReason.CONTRADICTED, later.contentHash(), writerId, now)
                  .withProvenance(plan.id());
          next.put(
              s.earlierId(),
              earlier
                  .withValidity(earlier.validity().invalidate(claim))
                  .withMetadata(SUPERSEDED_BY_KEY, later.id()));
          fired.add(new MemoryRecord[] {later, earlier});
        }
      }
      var versions = new java.util.LinkedHashMap<String, String>();
      for (var entry : next.entrySet()) {
        var old = byId.get(entry.getKey());
        var replacement = entry.getValue();
        write(replacement, vectors.get(entry.getKey()), CandidateAccess.ALL);
        writeWithExistingEmbedding(retireForRekey(old, replacement, plan.id(), writerId, now));
        versions.put(old.id(), replacement.id());
      }
      commitIndexes();
      for (var entry : next.entrySet()) {
        var old = byId.get(entry.getKey());
        var replacement = entry.getValue();
        var detail =
            "predicate consolidation "
                + plan.id()
                + ": "
                + old.metadata().get("predicate")
                + " -> "
                + replacement.metadata().get("predicate")
                + evidenceOf(evidence, old.metadata().get("predicate"));
        journalConsolidation(
            old,
            AdmissionJournal.Outcome.RETIRED,
            replacement.id(),
            "re-keyed by " + detail,
            authority,
            now,
            List.of());
        journalConsolidation(
            replacement,
            AdmissionJournal.Outcome.ADMITTED,
            old.id(),
            "re-keyed by " + detail,
            authority,
            now,
            List.of());
      }
      for (var pair : fired) {
        journalConsolidation(
            pair[0],
            AdmissionJournal.Outcome.SUPERSEDED,
            pair[1].id(),
            "predicate consolidation "
                + plan.id()
                + ": later claim bounded the earlier one under the merged key"
                + evidenceOf(evidence, pair[0].metadata().get("predicate")),
            authority,
            now,
            List.of());
      }
      return new com.integrallis.memory.core.consolidation.PredicateConsolidationPlan.Outcome(
          plan.id(), versions, fired.size());
    }
  }

  /** {@code "; <evidence>"} for a predicate in one of the plan's merges, else nothing. */
  private static String evidenceOf(java.util.Map<String, String> evidence, String predicate) {
    var line = predicate == null ? null : evidence.get(predicate);
    return line == null ? "" : "; " + line;
  }

  /**
   * Undoes an applied predicate consolidation (#54), by writing more history rather than erasing
   * any: every version the plan wrote that still stands is retired the same way the plan retired
   * its originals, and each original is restored as a new version — its own predicate and metadata,
   * its own validity minus the claims the plan added, plus any claim landed on the plan's version
   * since. Journalled line for line like the application. Reverting twice reverts nothing the
   * second time.
   *
   * @return the versions written, plan version id to restored id; empty when nothing was left
   */
  public com.integrallis.memory.core.consolidation.PredicateConsolidationPlan.Outcome
      revertPredicateConsolidation(
          MemoryScope scope,
          String planId,
          String writerId,
          com.integrallis.memory.api.provenance.WriteAuthority authority,
          Instant now) {
    Objects.requireNonNull(scope, "scope");
    Objects.requireNonNull(planId, "planId");
    Objects.requireNonNull(writerId, "writerId");
    Objects.requireNonNull(now, "now");
    synchronized (writeLock) {
      var records = segmentRecords(scope);
      var applied =
          records.stream()
              .filter(com.integrallis.memory.core.consolidation.PredicateConsolidation::isLiveClaim)
              .filter(
                  r ->
                      planId.equals(
                          r.metadata()
                              .get(
                                  com.integrallis.memory.core.consolidation.PredicateConsolidation
                                      .CONSOLIDATION_KEY)))
              .sorted(Comparator.comparing(MemoryRecord::id))
              .toList();
      if (applied.isEmpty()) {
        // A plan no record carries, live or closed, was never applied here: not "nothing left".
        var known =
            records.stream()
                .anyMatch(
                    r ->
                        planId.equals(
                            r.metadata()
                                .get(
                                    com.integrallis.memory.core.consolidation.PredicateConsolidation
                                        .CONSOLIDATION_KEY)));
        if (!known) {
          throw new java.util.NoSuchElementException(
              "no predicate consolidation " + planId + " was applied in " + scope.segmentKey());
        }
        return new com.integrallis.memory.core.consolidation.PredicateConsolidationPlan.Outcome(
            planId, java.util.Map.of(), 0);
      }
      requireMayRekey(scope, planId, authority, now);
      var revertId = planId + "-revert";
      var versions = new java.util.LinkedHashMap<String, String>();
      for (var version : applied) {
        var sourceId =
            version
                .metadata()
                .get(
                    com.integrallis.memory.core.consolidation.PredicateConsolidation
                        .REKEYED_FROM_KEY);
        var source =
            get(scope, sourceId)
                .orElseThrow(
                    () ->
                        new java.util.NoSuchElementException("re-keyed source gone: " + sourceId));
        var metadata = new java.util.HashMap<>(source.metadata());
        metadata.remove(
            com.integrallis.memory.core.consolidation.PredicateConsolidation.REKEYED_TO_KEY);
        var claims = new java.util.LinkedHashSet<InvalidationClaim>();
        source.validity().invalidations().stream()
            .filter(c -> !c.provenanceRef().equals(Optional.of(planId)))
            .forEach(claims::add);
        version.validity().invalidations().stream()
            .filter(c -> !c.provenanceRef().equals(Optional.of(planId)))
            .forEach(claims::add);
        var validity =
            new com.integrallis.memory.api.temporal.TemporalValidity(
                source.validity().validFrom(), claims, now, Instant.MAX);
        var restored = version(source, sourceId + "~" + revertId, metadata, validity, now);
        var vector =
            index
                .vectorOf(version.scope(), version.id())
                .orElseThrow(
                    () ->
                        new IllegalStateException(
                            "no stored embedding to carry over for " + version.id()));
        write(restored, vector, CandidateAccess.ALL);
        writeWithExistingEmbedding(retireForRekey(version, restored, revertId, writerId, now));
        versions.put(version.id(), restored.id());
        var detail = "predicate consolidation " + planId + " reverted";
        journalConsolidation(
            version,
            AdmissionJournal.Outcome.RETIRED,
            restored.id(),
            detail,
            authority,
            now,
            List.of());
        journalConsolidation(
            restored,
            AdmissionJournal.Outcome.ADMITTED,
            version.id(),
            detail,
            authority,
            now,
            List.of());
      }
      commitIndexes();
      return new com.integrallis.memory.core.consolidation.PredicateConsolidationPlan.Outcome(
          planId, versions, 0);
    }
  }

  /** A copy of {@code source} under a new id, metadata and validity, recorded at {@code now}. */
  private static MemoryRecord version(
      MemoryRecord source,
      String id,
      java.util.Map<String, String> metadata,
      com.integrallis.memory.api.temporal.TemporalValidity validity,
      Instant now) {
    return new MemoryRecord(
        id,
        source.scope(),
        source.typeId(),
        source.content(),
        metadata,
        new com.integrallis.memory.api.temporal.TemporalValidity(
            validity.validFrom(), validity.invalidations(), now, Instant.MAX),
        source.lastAccessedAt(),
        source.accessCount(),
        source.importance(),
        source.access());
  }

  /**
   * The replaced record of a re-key, never deleted: a pointer to its replacement, a SUPERSEDED
   * claim at its <em>own</em> valid-from carrying {@code provenance}, and its transaction time
   * closed at {@code now}.
   *
   * <p>Closing at its own valid-from rather than at {@code now} is the point. The replacement
   * carries the same fact over the same valid time, so the original holds at no valid time any more
   * — closing it at {@code now} would leave both versions answering every time-travel query before
   * {@code now}. The claim is recorded at {@code now}, so a query asked as of earlier knowledge
   * ({@link com.integrallis.memory.api.temporal.TemporalValidity#isValidAt(Instant, Instant)})
   * still sees the original and not the replacement, which is what was known then.
   */
  private static MemoryRecord retireForRekey(
      MemoryRecord old, MemoryRecord replacement, String provenance, String writerId, Instant now) {
    var validity =
        old.validity()
            .invalidate(
                InvalidationClaim.causedBy(
                        old.validity().validFrom(),
                        InvalidationReason.SUPERSEDED,
                        replacement.contentHash(),
                        writerId,
                        now)
                    .withProvenance(provenance));
    if (validity.isCurrentRecord() && !now.isBefore(validity.recordedAt())) {
      validity = validity.supersede(now);
    }
    return old.withValidity(validity)
        .withMetadata(
            com.integrallis.memory.core.consolidation.PredicateConsolidation.REKEYED_TO_KEY,
            replacement.id());
  }

  /**
   * Refuses a re-key the scope's policy does not allow: it writes new versions and retires old
   * ones, so it needs both admit and supersede. Journals a REFUSED line before throwing.
   */
  private void requireMayRekey(
      MemoryScope scope,
      String planId,
      com.integrallis.memory.api.provenance.WriteAuthority authority,
      Instant now) {
    var policy = writePolicies.forScope(scope);
    String refusal = null;
    if (authority == null) {
      if (!policy.isPermissive()) {
        refusal = "no write authority, and this scope's policy restricts writers";
      }
    } else if (!policy.mayAdmit(authority) || !policy.maySupersede(authority)) {
      refusal =
          "authority "
              + authority
              + " may not re-key claims in this scope ("
              + policy.describe()
              + ")";
    }
    if (refusal != null) {
      journalConsolidation(
          scope,
          planId,
          null,
          null,
          AdmissionJournal.Outcome.REFUSED,
          null,
          refusal,
          authority,
          now,
          List.of());
      throw new IllegalStateException(refusal);
    }
  }

  /** A line about {@code record}; {@code named} is every other record id the detail names. */
  private void journalConsolidation(
      MemoryRecord record,
      AdmissionJournal.Outcome outcome,
      String otherId,
      String detail,
      com.integrallis.memory.api.provenance.WriteAuthority authority,
      Instant now,
      List<String> named) {
    journalConsolidation(
        record.scope(),
        record.id(),
        record.metadata().get("subject"),
        record.metadata().get("predicate"),
        outcome,
        otherId,
        detail,
        authority,
        now,
        named);
  }

  private void journalConsolidation(
      MemoryScope scope,
      String id,
      String subject,
      String predicate,
      AdmissionJournal.Outcome outcome,
      String otherId,
      String detail,
      com.integrallis.memory.api.provenance.WriteAuthority authority,
      Instant now,
      List<String> named) {
    var current = journal;
    if (current == null) {
      return;
    }
    current.record(
        new AdmissionJournal.Entry(
                nextSequence(scope),
                now,
                scope.segmentKey(),
                id,
                outcome,
                Optional.ofNullable(subject),
                Optional.ofNullable(predicate),
                Optional.ofNullable(otherId),
                detail,
                Optional.ofNullable(authority))
            .naming(named));
  }

  /**
   * Everything whose <em>transaction</em> time moved at or after an instant — "what changed since".
   *
   * <p>Datomic's {@code since}, and the mode that would have made our own cross-build confusion
   * legible: after a migration, a model swap or a bad ingest, the question is not what the segment
   * holds but what moved. Answering it by valid time instead would return facts that became true
   * after the cutoff while missing the ones the migration itself rewrote, which is the opposite of
   * what is being asked.
   *
   * <p>Three things count as a change, and a record qualifies on any of them: it was
   * <b>recorded</b> then, it <b>stopped being current</b> then (superseded), or it was
   * <b>invalidated</b> then (retracted, expired, forgotten). Leaving out the last two would report
   * an ingest as the only kind of event and make a mass retraction invisible.
   *
   * <p>A scan of the segment, unlike {@link #history} — there is no index on transaction time, and
   * adding one would cost every write to serve an audit query. Sized accordingly: this is an
   * operator and harness surface, not a hot path.
   *
   * @param transactionTime inclusive lower bound
   */
  public List<MemoryRecord> since(MemoryScope scope, Instant transactionTime) {
    Objects.requireNonNull(scope, "scope");
    Objects.requireNonNull(transactionTime, "transactionTime");
    return segmentRecords(scope).stream()
        .filter(record -> changedAtOrAfter(record, transactionTime))
        .sorted(
            Comparator.comparing((MemoryRecord record) -> record.validity().recordedAt())
                .thenComparing(MemoryRecord::id))
        .toList();
  }

  /** Whether any transaction-time event on this record lands at or after the bound. */
  private static boolean changedAtOrAfter(MemoryRecord record, Instant bound) {
    var validity = record.validity();
    if (!validity.recordedAt().isBefore(bound)) {
      return true;
    }
    if (!validity.isCurrentRecord() && !validity.expiredAt().isBefore(bound)) {
      return true;
    }
    return validity.invalidations().stream().anyMatch(claim -> !claim.recordedAt().isBefore(bound));
  }

  /**
   * Lands an invalidation claim on a stored record.
   *
   * <p>This is the lifecycle's write path: expiry and forgetting retire memories by claim, never by
   * deletion, so a retired memory stays readable as of when it was believed.
   *
   * <p>A claim that changes nothing lands nothing (#612): when the record already holds a claim by
   * the same writer, of the same reason, cause and provenance, that closes it no later and was
   * recorded no later, every as-of read and every claim listing answers the same with or without
   * the new one. So the same writer re-retracting a retired record (a retried DELETE) writes no
   * claim and no journal line, and does not count toward the claim limit. Another writer's claim
   * always lands: who closed a record is part of what a revert decides on ({@code TaskRevertPlan}).
   *
   * @return whether the record existed
   */
  public boolean invalidate(MemoryScope scope, String id, InvalidationClaim claim) {
    Objects.requireNonNull(claim, "claim");
    synchronized (writeLock) {
      var record = get(scope, id);
      if (record.isEmpty()) {
        return false;
      }
      if (alreadyClosedBy(record.get(), claim)) {
        // The cascade is idempotent, so a retry after a crash between this record's write and
        // the cascade still repairs what was derived from it. The RETIRED line is not written
        // again: whether it is missing is answerable only by reading the whole journal back on
        // every retry, and a journal write is best-effort on every path (it never throws).
        cascadeRetiredSources();
        return true;
      }
      writeWithExistingEmbedding(
          record.get().withValidity(record.get().validity().invalidate(claim)));
      commitIndexes();
      // Every lifecycle retirement passes through here -- TTL expiry, relevance forgetting, and an
      // explicit retraction alike -- so journalling once at the chokepoint covers all three. A
      // trail that recorded admissions but not disappearances would have a hole exactly where
      // "why did this vanish?" is asked.
      var current = journal;
      if (current != null) {
        current.record(
            entryFor(
                record.get(),
                AdmissionJournal.Outcome.RETIRED,
                null,
                "retired by " + claim.reason() + " (writer " + claim.writerId() + ")",
                claim.recordedAt(),
                List.of()));
      }
      cascadeRetiredSources();
      return true;
    }
  }

  /**
   * Whether {@code record} already holds a claim that makes {@code claim} redundant (#612): the
   * same writer, reason, cause hash and provenance, closing the record at or before {@code claim}
   * does and recorded at or before it. Such a claim changes no read at any valid or known-at
   * instant, and names no writer the record does not already name.
   */
  private static boolean alreadyClosedBy(MemoryRecord record, InvalidationClaim claim) {
    return record.validity().invalidations().stream()
        .anyMatch(
            held ->
                held.writerId().equals(claim.writerId())
                    && held.reason() == claim.reason()
                    && held.causeContentHash().equals(claim.causeContentHash())
                    && held.provenanceRef().equals(claim.provenanceRef())
                    && !held.at().isAfter(claim.at())
                    && !held.recordedAt().isAfter(claim.recordedAt()));
  }

  /**
   * The dry run of reverting one task's direct writes (#293): what {@link #applyTaskRevert} would
   * retire, reinstate, hold for review and leave alone, read under the write lock so it describes
   * one state. Writes nothing and journals nothing. See {@link TaskRevertPlan} for what counts as
   * the task's.
   *
   * @param writer the segment, narrowed to the task's agent (none: the user writing directly) and
   *     optionally its session
   * @param since the instant the task started; inclusive
   * @param until the instant it ended, exclusive; null for no bound
   * @param access what the caller may read and write: records it does not admit are not seen
   */
  public TaskRevertPlan planTaskRevert(
      MemoryScope writer, Instant since, Instant until, CandidateAccess access) {
    Objects.requireNonNull(writer, "writer");
    Objects.requireNonNull(since, "since");
    Objects.requireNonNull(access, "access");
    synchronized (writeLock) {
      return TaskRevertPlan.compute(
          segmentRecords(writer.segment()), writer, since, until, access.admits());
    }
  }

  /**
   * Reverts one task's direct writes (#293), in the {@link #revertPredicateConsolidation} pattern:
   * history is written, never erased. Under the write lock the dry run is computed again over the
   * same view and must match {@code fingerprint} (an apply of a dry run already applied is a no-op
   * answering that revert's id); then:
   *
   * <ul>
   *   <li>each task record to retire gets a RETRACTED claim at its own valid-from, recorded now: as
   *       known now it never held, as known before the revert it still answers; an open review item
   *       on it is withdrawn;
   *   <li>each belief to reinstate is written as a new version and the original is closed at its
   *       own valid-from (a SUPERSEDED claim recorded now), so exactly one of them holds as known
   *       now; the new version must come out current, or the apply fails loudly;
   *   <li>each held belief is written as a held version with a CONFLICT or INFERRED review item,
   *       and each pinned task write gets an INFERRED review item and stays;
   * </ul>
   *
   * <p>Every record retired or written carries {@link TaskRevertPlan#TASK_REVERT_KEY}, and every
   * journal line names the revert and the agent whose record it is, so reverting twice reverts
   * nothing the second time.
   *
   * @param by who asked, named on every claim
   * @param authority the authority the revert carries; the scope's policy must let it admit (a
   *     reinstated version is a write) and supersede (a retirement closes a record), and only a
   *     HUMAN authority retires a HUMAN-authored record
   * @param settings the admission settings a reopened write is settled under against a reinstated
   *     belief (#491), so the settling decides as admission would; its extraction attribution
   *     applies speaker-precedence there (#269)
   * @param access the caller's view, as for {@link #planTaskRevert}
   * @throws TaskRevertPlan.StaleException if the segment moved since the dry run (journalled
   *     CONFLICT); nothing is reverted
   * @throws TaskRevertPlan.RefusedException if the policy or the authority gate refuses (journalled
   *     REFUSED); nothing is reverted
   */
  public TaskRevertPlan.Outcome applyTaskRevert(
      MemoryScope writer,
      Instant since,
      Instant until,
      String fingerprint,
      String by,
      com.integrallis.memory.api.provenance.WriteAuthority authority,
      AdmissionSettings settings,
      Instant now,
      CandidateAccess access) {
    Objects.requireNonNull(writer, "writer");
    Objects.requireNonNull(since, "since");
    Objects.requireNonNull(fingerprint, "fingerprint");
    Objects.requireNonNull(by, "by");
    Objects.requireNonNull(settings, "settings");
    Objects.requireNonNull(now, "now");
    Objects.requireNonNull(access, "access");
    var segment = writer.segment();
    synchronized (writeLock) {
      var records = segmentRecords(segment);
      var plan = TaskRevertPlan.compute(records, writer, since, until, access.admits());
      var revertId = plan.revertId();
      if (!plan.fingerprint().equals(fingerprint)) {
        var asked = TaskRevertPlan.revertIdOf(fingerprint);
        if (records.stream()
            .anyMatch(r -> asked.equals(r.metadata().get(TaskRevertPlan.TASK_REVERT_KEY)))) {
          // This dry run was applied already: answering it again changes nothing (review N1).
          return new TaskRevertPlan.Outcome(asked, List.of(), List.of(), List.of());
        }
        journalRevert(
            segment,
            TASK_REVERT_LINE,
            null,
            AdmissionJournal.Outcome.CONFLICT,
            null,
            "task revert by " + by + " refused: the segment moved since the dry run",
            authority,
            now,
            List.of());
        throw new TaskRevertPlan.StaleException(fingerprint, plan.fingerprint());
      }
      if (plan.isEmpty()) {
        return new TaskRevertPlan.Outcome(revertId, List.of(), List.of(), List.of());
      }
      var refusal = taskRevertRefusal(segment, plan, authority);
      if (refusal != null) {
        journalRevert(
            segment,
            TASK_REVERT_LINE,
            null,
            AdmissionJournal.Outcome.REFUSED,
            null,
            "task revert by " + by + " refused: " + refusal,
            authority,
            now,
            // The refusal may name the HUMAN-written record it would not retire.
            plan.retire());
        throw new TaskRevertPlan.RefusedException(refusal);
      }
      var cause = "task revert " + revertId + " by " + by;
      var taskCauses =
          TaskRevertPlan.taskCauses(
              records.stream().filter(access.admits()).toList(), writer, since, until);
      var retired = new ArrayList<String>();
      for (var id : plan.retire()) {
        var record = get(segment, id).orElseThrow();
        var claim =
            InvalidationClaim.of(
                record.validity().validFrom(), InvalidationReason.RETRACTED, by, now);
        // A held write's review item goes with it: left open, accepting it would make a retired
        // record the belief.
        var withdrawn = withdrawReviewsOf(segment, record, cause, by, authority, now);
        writeWithExistingEmbedding(
            record
                .withValidity(record.validity().invalidate(claim))
                .withoutMetadata(REVIEW_KEY)
                .withMetadata(TaskRevertPlan.TASK_REVERT_KEY, revertId));
        retired.add(id);
        journalRevert(
            record,
            AdmissionJournal.Outcome.RETIRED,
            null,
            cause
                + ": written by the task since "
                + since
                + (withdrawn.isEmpty()
                    ? ""
                    : "; review " + String.join(", ", withdrawn) + " withdrawn"),
            authority,
            now,
            List.of());
      }
      var restored = new ArrayList<TaskRevertPlan.Restored>();
      var restoredIds = new java.util.HashMap<String, String>();
      for (var reinstatement : plan.reinstate()) {
        var original = get(segment, reinstatement.incumbentId()).orElseThrow();
        var version = reinstatedVersion(original, revertId, taskCauses, now);
        writeReinstated(version, original.id());
        if (!get(segment, version.id()).map(TaskRevertPlan::isCurrent).orElse(false)) {
          throw new IllegalStateException(
              "task revert " + revertId + " wrote " + version.id() + " closed; it must be current");
        }
        // Closed at its own valid-from, recorded now: as known now only the new version holds,
        // and a read as of earlier knowledge still finds the original (review S3).
        var closing =
            InvalidationClaim.causedBy(
                original.validity().validFrom(),
                InvalidationReason.SUPERSEDED,
                version.contentHash(),
                by,
                now);
        writeWithExistingEmbedding(original.withValidity(original.validity().invalidate(closing)));
        restored.add(new TaskRevertPlan.Restored(original.id(), version.id()));
        restoredIds.put(original.id(), version.id());
        journalRevert(
            original,
            AdmissionJournal.Outcome.RETIRED,
            version.id(),
            cause + ": reinstated as " + version.id(),
            authority,
            now,
            List.of(version.id()));
        journalRevert(
            version,
            AdmissionJournal.Outcome.ADMITTED,
            original.id(),
            cause
                + ": reinstated "
                + original.id()
                + ", superseded by task write "
                + reinstatement.supersededBy(),
            authority,
            now,
            List.of(original.id(), reinstatement.supersededBy()));
      }
      var items = new ArrayList<String>();
      settleReinstated(
          segment,
          plan,
          records,
          restoredIds,
          by,
          cause,
          authority,
          settings.extractionPolicy().attribution(),
          now,
          items);
      for (var held : plan.review()) {
        String candidate;
        com.integrallis.memory.api.review.ReviewItem.Kind kind;
        MemoryRecord journalled;
        if (held.kind() == TaskRevertPlan.Held.Kind.PINNED) {
          journalled = get(segment, held.recordId()).orElseThrow();
          candidate = journalled.id();
          kind = com.integrallis.memory.api.review.ReviewItem.Kind.INFERRED;
        } else {
          var original = get(segment, held.recordId()).orElseThrow();
          journalled =
              reinstatedVersion(original, revertId, taskCauses, now)
                  .withMetadata(REVIEW_KEY, "pending");
          writeReinstated(journalled, original.id());
          candidate = journalled.id();
          kind =
              held.currentId().isPresent()
                  ? com.integrallis.memory.api.review.ReviewItem.Kind.CONFLICT
                  : com.integrallis.memory.api.review.ReviewItem.Kind.INFERRED;
        }
        var incumbent =
            held.kind() == TaskRevertPlan.Held.Kind.PINNED
                ? java.util.Optional.<String>empty()
                : held.currentId().map(id -> restoredIds.getOrDefault(id, id));
        var item =
            new com.integrallis.memory.api.review.ReviewItem(
                    "review-" + java.util.UUID.randomUUID(),
                    segment,
                    kind,
                    candidate,
                    incumbent,
                    kind == com.integrallis.memory.api.review.ReviewItem.Kind.INFERRED
                            && held.kind() != TaskRevertPlan.Held.Kind.PINNED
                        ? List.of(held.recordId())
                        : List.of(),
                    cause + ": " + held.reason(),
                    com.integrallis.memory.api.review.ReviewItem.Status.OPEN,
                    now,
                    java.util.Optional.empty())
                .naming(held.named());
        putReview(reviewKeyOf(segment, item.id()), ReviewItemCodec.encode(item));
        items.add(item.id());
        journalRevert(
            journalled,
            held.kind() == TaskRevertPlan.Held.Kind.PINNED
                ? AdmissionJournal.Outcome.REFUSED
                : AdmissionJournal.Outcome.ADMITTED,
            held.kind() == TaskRevertPlan.Held.Kind.PINNED ? null : held.recordId(),
            cause + ": " + held.reason() + "; review " + item.id(),
            authority,
            now,
            held.named());
      }
      commitIndexes();
      cascadeRetiredSources();
      return new TaskRevertPlan.Outcome(revertId, retired, restored, items);
    }
  }

  /**
   * Why the scope's policy or the authority gate refuses a task revert, or null. The policy must
   * let the authority admit and supersede. And, as admission's trust gate keeps a less-trusted
   * claim from retiring a more-trusted one, a revert retires a HUMAN-authored record only under a
   * HUMAN authority (review S1).
   */
  private String taskRevertRefusal(
      MemoryScope segment,
      TaskRevertPlan plan,
      com.integrallis.memory.api.provenance.WriteAuthority authority) {
    var policy = writePolicies.forScope(segment);
    var refusal =
        retirementRefusal(java.util.Optional.ofNullable(authority), policy, "revert a task");
    if (refusal != null) {
      return refusal;
    }
    if (authority != null && !policy.mayAdmit(authority)) {
      return "authority " + authority + " may not admit in this scope (" + policy.describe() + ")";
    }
    for (var id : plan.retire()) {
      var record = get(segment, id).orElseThrow();
      if (authorityOf(record).orElse(null)
              == com.integrallis.memory.api.provenance.WriteAuthority.HUMAN
          && authority != com.integrallis.memory.api.provenance.WriteAuthority.HUMAN) {
        return "authority "
            + authority
            + " may not retire "
            + id
            + ", which a HUMAN authority wrote; revert as HUMAN";
      }
    }
    return null;
  }

  /** A revert's journal line, naming the agent whose record it is (review N3). */
  private void journalRevert(
      MemoryRecord record,
      AdmissionJournal.Outcome outcome,
      String otherId,
      String detail,
      com.integrallis.memory.api.provenance.WriteAuthority authority,
      Instant now,
      List<String> named) {
    var current = journal;
    if (current == null) {
      return;
    }
    current.record(
        new AdmissionJournal.Entry(
                nextSequence(record.scope()),
                now,
                record.scope().segmentKey(),
                record.id(),
                outcome,
                Optional.ofNullable(record.metadata().get("subject")),
                Optional.ofNullable(record.metadata().get("predicate")),
                Optional.ofNullable(otherId),
                detail,
                Optional.ofNullable(authority),
                record.scope().agentId())
            .naming(named));
  }

  /** A revert's journal line naming no stored record (a refusal or a conflict). */
  private void journalRevert(
      MemoryScope segment,
      String id,
      String otherId,
      AdmissionJournal.Outcome outcome,
      String subject,
      String detail,
      com.integrallis.memory.api.provenance.WriteAuthority authority,
      Instant now,
      List<String> named) {
    journalConsolidation(
        segment, id, subject, null, outcome, otherId, detail, authority, now, named);
  }

  /**
   * Resolves, as DISMISS, every open review item whose candidate is {@code record}, for a task
   * revert retiring it; the resolution's reason names the revert, so a later attempt to settle the
   * item is refused with it. The resolution carries the revert's authority, or the record's own
   * when the revert has none (a permissive scope). Called under the write lock.
   *
   * @return the ids of the items withdrawn
   */
  private List<String> withdrawReviewsOf(
      MemoryScope segment,
      MemoryRecord record,
      String cause,
      String by,
      com.integrallis.memory.api.provenance.WriteAuthority authority,
      Instant now) {
    if (!record.metadata().containsKey(REVIEW_KEY)) {
      return List.of();
    }
    var resolver =
        authority != null
            ? authority
            : com.integrallis.memory.api.provenance.WriteAuthority.of(record.metadata())
                .orElse(com.integrallis.memory.api.provenance.WriteAuthority.CONSOLIDATION);
    var withdrawn = new ArrayList<String>();
    for (var item :
        reviewItems(segment, com.integrallis.memory.api.review.ReviewItem.Status.OPEN)) {
      if (!item.candidateId().equals(record.id())) {
        continue;
      }
      var resolved =
          item.resolvedBy(
              new com.integrallis.memory.api.review.ReviewResolution(
                  com.integrallis.memory.api.review.ReviewResolution.Action.DISMISS,
                  by,
                  resolver,
                  now,
                  "withdrawn: " + cause + " retired its candidate " + record.id()));
      putReview(reviewKeyOf(segment, item.id()), ReviewItemCodec.encode(resolved));
      withdrawn.add(item.id());
    }
    return withdrawn;
  }

  /**
   * Settles beliefs a task revert brought back that the same task write closed, when one of them
   * was bounded by it as history (#491): a late write valid from before the task's write was closed
   * where that write began, and the belief the write replaced comes back beside it. Without the
   * task's write, admission would have compared the late write with that belief, so it does now:
   * each bounded belief, in the order the originals were recorded, is settled against every other
   * restored belief recorded before it and still open, with {@link #supersedeReadingLocked}
   * (admission's history bound, trust gate and write policy, in that order). When a gate refuses,
   * both stay current and a CONFLICT review item naming the revert asks a person. Beliefs a task
   * write replaced or merged away and nothing bounded are left as restored: copies a merge retired
   * come back as they were. Called under the write lock.
   */
  private void settleReinstated(
      MemoryScope segment,
      TaskRevertPlan plan,
      List<MemoryRecord> records,
      java.util.Map<String, String> restoredIds,
      String by,
      String cause,
      com.integrallis.memory.api.provenance.WriteAuthority authority,
      com.integrallis.memory.api.extraction.ExtractionAttribution attribution,
      Instant now,
      List<String> items) {
    var byId = new java.util.HashMap<String, MemoryRecord>();
    records.forEach(r -> byId.put(r.id(), r));
    var groups = new java.util.LinkedHashMap<String, List<MemoryRecord>>();
    for (var reinstatement : plan.reinstate()) {
      var original = byId.get(reinstatement.incumbentId());
      if (original == null || !restoredIds.containsKey(original.id())) {
        continue;
      }
      groups
          .computeIfAbsent(chainEnd(reinstatement.supersededBy(), byId), k -> new ArrayList<>())
          .add(original);
    }
    for (var group : groups.values()) {
      group.sort(
          java.util.Comparator.comparing((MemoryRecord r) -> r.validity().recordedAt())
              .thenComparing(MemoryRecord::id));
      for (int i = 1; i < group.size(); i++) {
        var late = group.get(i);
        if (late.metadata().containsKey(SUPERSEDED_BY_KEY)) {
          continue; // replaced or merged away, not bounded: nothing to settle
        }
        for (int j = 0; j < i; j++) {
          var earlierId = restoredIds.get(group.get(j).id());
          var lateId = restoredIds.get(late.id());
          var earlier = get(segment, earlierId).orElse(null);
          if (earlier == null || !TaskRevertPlan.isCurrent(earlier)) {
            continue;
          }
          // Under the revert's admission settings, so speaker-precedence holds here too (#269).
          var decision = supersedeReadingLocked(segment, earlierId, lateId, by, attribution, now);
          if (decision instanceof AdmissionDecision.Contradicts) {
            journalRevert(
                get(segment, lateId).orElseThrow(),
                AdmissionJournal.Outcome.SUPERSEDED,
                earlierId,
                cause + ": " + lateId + " and " + earlierId + " settled as admission would have",
                authority,
                now,
                List.of(earlierId));
            continue;
          }
          var item =
              new com.integrallis.memory.api.review.ReviewItem(
                      "review-" + java.util.UUID.randomUUID(),
                      segment,
                      com.integrallis.memory.api.review.ReviewItem.Kind.CONFLICT,
                      lateId,
                      java.util.Optional.of(earlierId),
                      List.of(),
                      cause
                          + ": "
                          + late.id()
                          + " was bounded by the reverted task write and comes back beside "
                          + group.get(j).id()
                          + ", which it may not supersede ("
                          + decision.getClass().getSimpleName()
                          + ")",
                      com.integrallis.memory.api.review.ReviewItem.Status.OPEN,
                      now,
                      java.util.Optional.empty())
                  .naming(
                      List.copyOf(
                          new java.util.LinkedHashSet<>(
                              List.of(lateId, earlierId, late.id(), group.get(j).id()))));
          putReview(reviewKeyOf(segment, item.id()), ReviewItemCodec.encode(item));
          items.add(item.id());
          journalRevert(
              get(segment, lateId).orElseThrow(),
              AdmissionJournal.Outcome.SUPERSESSION_REFUSED,
              earlierId,
              cause + ": " + item.evidence() + "; review " + item.id(),
              authority,
              now,
              // The evidence quoted names the records the revert found, as the item does.
              item.namedIds().orElse(List.of()));
        }
      }
    }
  }

  /** The last record along {@code id}'s supersession chain, within {@code byId}. */
  private static String chainEnd(String id, java.util.Map<String, MemoryRecord> byId) {
    var cursor = id;
    var seen = new java.util.HashSet<String>();
    while (seen.add(cursor)) {
      var record = byId.get(cursor);
      var next = record == null ? null : record.metadata().get(SUPERSEDED_BY_KEY);
      if (next == null) {
        return cursor;
      }
      cursor = next;
    }
    return cursor;
  }

  /**
   * A new version of {@code original} for a task revert: its content and metadata without the
   * supersession pointer, its own valid-from, and only the claims the task's writes did not cause
   * (matched by {@link TaskRevertPlan#causedByTask}), recorded at {@code now} under {@code
   * <id>~<revertId>}.
   */
  private static MemoryRecord reinstatedVersion(
      MemoryRecord original, String revertId, TaskRevertPlan.TaskCauses taskCauses, Instant now) {
    var metadata = new java.util.LinkedHashMap<>(original.metadata());
    metadata.remove(SUPERSEDED_BY_KEY);
    metadata.remove(MERGED_INTO_KEY);
    metadata.remove(REVIEW_KEY);
    metadata.put(TaskRevertPlan.TASK_REVERT_KEY, revertId);
    metadata.put(TaskRevertPlan.REINSTATES_KEY, original.id());
    var kept =
        new java.util.LinkedHashSet<>(TaskRevertPlan.claimsNotCausedByTask(original, taskCauses));
    return version(
        original,
        original.id() + "~" + revertId,
        metadata,
        new com.integrallis.memory.api.temporal.TemporalValidity(
            original.validity().validFrom(), kept, now, Instant.MAX),
        now);
  }

  /** Writes a reinstated version with the original's stored embedding. */
  private void writeReinstated(MemoryRecord version, String incumbentId) {
    var vector =
        index
            .vectorOf(version.scope(), incumbentId)
            .orElseThrow(
                () ->
                    new IllegalStateException(
                        "no stored embedding to carry over for " + incumbentId));
    write(version, vector, CandidateAccess.ALL);
  }

  /**
   * Replaces a memory with a new version, conditionally on the content hash the writer expects to
   * replace (#24): optimistic concurrency for many writers on one store.
   *
   * <p>Atomic under the write lock: the check, the closing of the old version and the admission of
   * the replacement happen together, so of two writers holding the same hash exactly one wins and
   * the other receives the winner's hash. The old version is closed by claim, never deleted, and
   * names its replacement under {@link #SUPERSEDED_BY_KEY}, which is the link a stale writer is
   * told about. A null {@code expectedHash} is the unconditional update the REST surface has always
   * offered, now atomic too.
   *
   * @return the replacement's admission decision
   * @throws StaleWriteException if {@code expectedHash} is given and is not the memory's current
   *     hash, or the memory is no longer current; nothing is written, and a CONFLICT line is
   *     journalled
   * @throws java.util.NoSuchElementException if no memory has that id in the scope
   */
  public AdmissionDecision supersede(
      MemoryScope scope,
      String id,
      String expectedHash,
      MemoryRecord replacement,
      float[] embedding,
      AdmissionSettings settings,
      MemoryGovernor governor,
      Instant now,
      String writerId,
      CandidateAccess access) {
    return supersede(
        scope,
        id,
        expectedHash,
        replacement,
        embedding,
        settings,
        governor,
        now,
        writerId,
        null,
        access);
  }

  /**
   * As {@link #supersede(MemoryScope, String, String, MemoryRecord, float[], AdmissionSettings,
   * MemoryGovernor, Instant, String, CandidateAccess)}, for a replacement derived from what its
   * writer read at erasure epoch {@code readEpoch} (#340): refused with {@link
   * StaleErasureEpochException}, writing nothing, if the segment was erased since. Checked under
   * the write lock with the rest, so an erasure cannot land between the check and the write.
   */
  public AdmissionDecision supersede(
      MemoryScope scope,
      String id,
      String expectedHash,
      MemoryRecord replacement,
      float[] embedding,
      AdmissionSettings settings,
      MemoryGovernor governor,
      Instant now,
      String writerId,
      Long readEpoch,
      CandidateAccess access) {
    Objects.requireNonNull(replacement, "replacement");
    Objects.requireNonNull(access, "access");
    return supersedeCurrent(
        scope,
        id,
        expectedHash,
        withCurrentTypeKeys(replacement),
        embedding,
        settings,
        governor,
        now,
        writerId,
        readEpoch,
        access);
  }

  /** {@link #supersede}, for a replacement whose fields are already under their current keys. */
  private AdmissionDecision supersedeCurrent(
      MemoryScope scope,
      String id,
      String expectedHash,
      MemoryRecord replacement,
      float[] embedding,
      AdmissionSettings settings,
      MemoryGovernor governor,
      Instant now,
      String writerId,
      Long readEpoch,
      CandidateAccess access) {
    // The typed decision gate is asked about the replacement before the lock, as if the version it
    // replaces were already closed, and never about that version (#456 review D2, D5).
    return gated(
        replacement,
        settings,
        id,
        access,
        () ->
            supersedeLocked(
                scope,
                id,
                expectedHash,
                replacement,
                embedding,
                settings,
                governor,
                now,
                writerId,
                access,
                readEpoch));
  }

  /** {@link #supersede}'s locked half. */
  private AdmissionDecision supersedeLocked(
      MemoryScope scope,
      String id,
      String expectedHash,
      MemoryRecord replacement,
      float[] embedding,
      AdmissionSettings settings,
      MemoryGovernor governor,
      Instant now,
      String writerId,
      CandidateAccess access,
      Long readEpoch) {
    synchronized (writeLock) {
      if (readEpoch != null) {
        requireEpoch(scope, readEpoch);
      }
      requireOwnedSupersessionMarker(replacement);
      var current = requireCurrent(scope, id, expectedHash, replacement, now, access);
      // Before the old version closes, as every other reason the replacement might be refused.
      requireReadableTypeFields(replacement, current.id(), access);
      // Every reason the replacement might not be stored is settled BEFORE the old version is
      // closed (#15). Closing first and admitting second left a refused replacement with the
      // memory retired and nothing in its place, and a duplicate one pointing at an id never
      // written.
      var authority =
          com.integrallis.memory.api.provenance.WriteAuthority.of(replacement.metadata());
      var policy = writePolicies.forScope(replacement.scope());
      var refusal = refusalOf(authority, policy);
      if (refusal == null) {
        refusal = retirementRefusal(authority, policy, "supersede");
      }
      if (refusal != null) {
        return decided(new AdmissionDecision.Refused(replacement, refusal), governor, now);
      }
      if (replacement.contentHash().equals(current.contentHash())) {
        // Nothing the hash covers changed: an edit that changes nothing is not a new version, and
        // the quota neither refuses nor counts it (#475 review R3).
        return decided(
            new AdmissionDecision.ExactDuplicate(replacement, current.id()), governor, now);
      }
      MemoryRecord openDuplicate = null;
      if (settings.exactDedup()) {
        for (var record :
            candidates(Lookup.CONTENT_HASH, scope, replacement.contentHash(), access)) {
          if (record.contentHash().equals(replacement.contentHash())
              && record.validity().isOpenValidity()
              && record.validity().isCurrentRecord()) {
            openDuplicate = record;
            break;
          }
        }
      }
      if (openDuplicate == null) {
        // The writer's admission quota (#456 review D1), settled before the close: refused after
        // it, the memory was retired with nothing in its place. Not for a replacement the store
        // already holds as a current memory, which writes no new record.
        var quotaRefusal =
            quota.mayAdmit(
                com.integrallis.memory.api.admission.AdmissionQuota.writerOf(replacement.scope()),
                replacement.scope());
        if (quotaRefusal != null) {
          return decided(new AdmissionDecision.Refused(replacement, quotaRefusal), governor, now);
        }
        // #613: settled before the close, as every other reason the replacement might not be
        // stored is (#15): a replacement under a hidden id is refused with the old version current.
        var refusedId = hiddenIdRefusal(replacement, access);
        if (refusedId != null) {
          return decided(refusedId, governor, now);
        }
      }
      var successorId = openDuplicate != null ? openDuplicate.id() : replacement.id();
      var claim =
          InvalidationClaim.causedBy(
              now, InvalidationReason.SUPERSEDED, replacement.contentHash(), writerId, now);
      var closed =
          current
              .withValidity(current.validity().invalidate(claim))
              .withMetadata(SUPERSEDED_BY_KEY, successorId);
      writeWithExistingEmbedding(closed);
      commitIndexes();
      // The closed version's line (#50), before the replacement's, so a history read in sequence
      // order shows the old version end and then the new one begin.
      var journalling = journal;
      if (journalling != null) {
        journalling.record(
            entryFor(
                closed,
                AdmissionJournal.Outcome.RETIRED,
                successorId,
                "superseded by " + successorId + " (writer " + writerId + ")",
                now,
                List.of(successorId)));
      }
      cascadeRetiredSources();
      if (openDuplicate != null) {
        // The new reading already exists as a current memory: the old version now points at it,
        // and no second copy is written.
        return decided(
            new AdmissionDecision.ExactDuplicate(replacement, openDuplicate.id()), governor, now);
      }
      // Exact dedup already ran above against current memories. Left on, it would also match a
      // CLOSED reading with the same content and drop the replacement, retiring the memory with
      // nothing in its place: a fact reasserted after a retraction must be stored again.
      return admit(
          replacement, embedding, settings.withoutExactDedup(), governor, now, null, access, id);
    }
  }

  /** Reports a decision that stored nothing new to the governor and the journal. */
  private AdmissionDecision decided(
      AdmissionDecision decision, MemoryGovernor governor, Instant now) {
    journalOf(decision, now);
    governor.onAdmission(decision);
    return decision;
  }

  /**
   * Closes a memory as superseded by another the segment already holds (#28): the closing half of
   * {@link #supersede} with no replacement written, because the survivor already says it.
   *
   * <p>Atomic under the write lock. The memory is closed by {@code claim}, never deleted, and names
   * the survivor under {@link #SUPERSEDED_BY_KEY}, as a superseded memory names its replacement;
   * the journal gets the same RETIRED line {@link #supersede} writes.
   *
   * <p>Under compaction's rule (#268's class, #489 review): a pinned memory, or one whose trust is
   * above the survivor's, is kept, with a REFUSED journal line naming the survivor. A merge is a
   * machine's judgment that two memories say the same thing, and it does not outrank a pin or a
   * higher-trust record any more than a compaction pass does.
   *
   * @return {@code false}, writing nothing, when the memory is absent or no longer open and
   *     current, or the survivor is absent or no longer open and current; {@code false} with only a
   *     REFUSED line when the pin or the trust gate keeps it ({@link #compactionKeeps})
   */
  public boolean retireInFavourOf(
      MemoryScope scope, String id, String survivorId, InvalidationClaim claim) {
    Objects.requireNonNull(claim, "claim");
    Objects.requireNonNull(survivorId, "survivorId");
    synchronized (writeLock) {
      var record = get(scope, id).orElse(null);
      var survivor = get(scope, survivorId).orElse(null);
      if (record == null
          || survivor == null
          || id.equals(survivorId)
          || !record.validity().isOpenValidity()
          || !record.validity().isCurrentRecord()
          || !survivor.validity().isOpenValidity()
          || !survivor.validity().isCurrentRecord()) {
        return false;
      }
      var survivorTrust = com.integrallis.memory.api.provenance.Trust.of(survivor.metadata());
      var kept = compactionKeeps(record, survivorTrust);
      if (kept != null) {
        journalConsolidation(
            record,
            AdmissionJournal.Outcome.REFUSED,
            survivorId,
            "merge kept this memory: "
                + (kept == CompactionRetirement.KEPT_PINNED
                    ? "pinned"
                    : "its trust "
                        + com.integrallis.memory.api.provenance.Trust.of(record.metadata())
                        + " is above the survivor's "
                        + survivorTrust),
            com.integrallis.memory.api.provenance.WriteAuthority.CONSOLIDATION,
            claim.recordedAt(),
            List.of());
        return false;
      }
      var closed =
          record
              .withValidity(record.validity().invalidate(claim))
              .withMetadata(SUPERSEDED_BY_KEY, survivorId)
              .withMetadata(MERGED_INTO_KEY, survivorId);
      writeWithExistingEmbedding(closed);
      commitIndexes();
      var journalling = journal;
      if (journalling != null) {
        journalling.record(
            entryFor(
                closed,
                AdmissionJournal.Outcome.RETIRED,
                survivorId,
                "superseded by " + survivorId + " (writer " + claim.writerId() + ")",
                claim.recordedAt(),
                List.of(survivorId)));
      }
      cascadeRetiredSources();
      return true;
    }
  }

  /**
   * Retires a memory conditionally on its current content hash (#24).
   *
   * @return {@code true} once retired
   * @throws StaleWriteException if the hash is stale or the memory is no longer current
   */
  public boolean invalidate(
      MemoryScope scope,
      String id,
      String expectedHash,
      InvalidationReason reason,
      String writerId,
      Instant now,
      CandidateAccess access) {
    // Ungated: the caller has checked the principal (SecuredMemoryStore's invalidate).
    return retireAsCaller(scope, id, expectedHash, reason, null, null, writerId, now, access)
        == null;
  }

  /**
   * Retires a memory a caller asked to retract, conditionally on its current content hash, through
   * the gates every other retire path applies (#490): the scope's write policy for {@code
   * authority} ({@code retirementRefusal}, the check supersession, a scoped forget and compaction
   * make), then the pin and the trust gate ({@link #compactionKeeps}) against {@code retirerTrust},
   * the trust the caller holds. A refusal is journalled REFUSED naming the reason and retires
   * nothing.
   *
   * <p>With {@code authority} and {@code retirerTrust} both null the retirement is ungated: what
   * {@link #invalidate(MemoryScope, String, String, InvalidationReason, String, Instant,
   * CandidateAccess)} does for a caller that checked the principal itself.
   *
   * @param authority the caller's write authority, or null (with {@code retirerTrust}) for none
   * @param retirerTrust the most trust the caller may retire: {@link
   *     com.integrallis.memory.api.provenance.Trust#REPORTED} for a caller nothing authenticated
   * @return null once retired, or why it was not
   * @throws StaleWriteException if the hash is stale or the memory is no longer current
   * @throws java.util.NoSuchElementException if no memory has that id in the scope
   */
  public String retireAsCaller(
      MemoryScope scope,
      String id,
      String expectedHash,
      InvalidationReason reason,
      com.integrallis.memory.api.provenance.WriteAuthority authority,
      com.integrallis.memory.api.provenance.Trust retirerTrust,
      String writerId,
      Instant now,
      CandidateAccess access) {
    Objects.requireNonNull(expectedHash, "expectedHash");
    Objects.requireNonNull(access, "access");
    if ((authority == null) != (retirerTrust == null)) {
      throw new IllegalArgumentException("a gated retirement names both authority and trust");
    }
    synchronized (writeLock) {
      // A stale hash is reported along versions the writer may see only (#469 review).
      var current = requireCurrent(scope, id, expectedHash, null, now, access);
      if (authority == null) {
        invalidate(scope, id, InvalidationClaim.of(now, reason, writerId, now));
        return null;
      }
      var refusal =
          retirementRefusal(
              java.util.Optional.of(authority), writePolicies.forScope(scope), "retire memories");
      if (refusal == null) {
        var kept = compactionKeeps(current, retirerTrust);
        if (kept == CompactionRetirement.KEPT_PINNED) {
          refusal = "the memory is pinned; unpin it before retiring it";
        } else if (kept == CompactionRetirement.KEPT_BY_TRUST) {
          refusal =
              "its trust "
                  + com.integrallis.memory.api.provenance.Trust.of(current.metadata())
                  + " is above the retirer's "
                  + retirerTrust;
        }
      }
      if (refusal != null) {
        journalConsolidation(
            current,
            AdmissionJournal.Outcome.REFUSED,
            null,
            reason + " by " + writerId + " refused: " + refusal,
            authority,
            now,
            List.of());
        return refusal;
      }
      invalidate(scope, id, InvalidationClaim.of(now, reason, writerId, now));
      return null;
    }
  }

  /**
   * Why a caller holding {@code editorTrust} may not replace {@code id}'s current reading with an
   * edit of its own (#549), or null when it may: the pin and the trust gate a retirement passes
   * ({@link #compactionKeeps}), since a supersession retires the reading it replaces. A refusal is
   * journalled REFUSED naming the reason and writes nothing else. The answer holds only for the
   * version {@code expectedHash} names, which the content hash ties to its pin and trust: a later
   * supersession conditioned on the same hash cannot replace a version this check did not see.
   *
   * @param editorTrust the trust the editor holds: {@link
   *     com.integrallis.memory.api.provenance.Trust#REPORTED} for a caller nothing authenticated
   * @return null when the edit may proceed, or why it may not
   * @throws StaleWriteException if the hash is stale or the memory is no longer current
   * @throws java.util.NoSuchElementException if no memory has that id in the scope
   */
  public String editRefusal(
      MemoryScope scope,
      String id,
      String expectedHash,
      com.integrallis.memory.api.provenance.WriteAuthority authority,
      com.integrallis.memory.api.provenance.Trust editorTrust,
      String writerId,
      Instant now,
      CandidateAccess access) {
    Objects.requireNonNull(expectedHash, "expectedHash");
    Objects.requireNonNull(authority, "authority");
    Objects.requireNonNull(editorTrust, "editorTrust");
    Objects.requireNonNull(access, "access");
    synchronized (writeLock) {
      var current = requireCurrent(scope, id, expectedHash, null, now, access);
      var kept = compactionKeeps(current, editorTrust);
      if (kept == null) {
        return null;
      }
      var refusal =
          kept == CompactionRetirement.KEPT_PINNED
              ? "the memory is pinned; unpin it before editing it"
              : "its trust "
                  + com.integrallis.memory.api.provenance.Trust.of(current.metadata())
                  + " is above the editor's "
                  + editorTrust;
      journalConsolidation(
          current,
          AdmissionJournal.Outcome.REFUSED,
          null,
          "edit by " + writerId + " refused: " + refusal,
          authority,
          now,
          List.of());
      return refusal;
    }
  }

  /**
   * The memory, if it is still the version the writer expected; otherwise a conflict naming the
   * current head (followed along {@link #SUPERSEDED_BY_KEY}) and a CONFLICT journal line.
   */
  private MemoryRecord requireCurrent(
      MemoryScope scope,
      String id,
      String expectedHash,
      MemoryRecord attempted,
      Instant now,
      CandidateAccess access) {
    var current =
        candidate(scope, id, access)
            .orElseThrow(() -> new java.util.NoSuchElementException("no memory " + id));
    var open = current.validity().isOpenValidity();
    if (expectedHash == null
        || (open
            && (current.contentHash().equals(expectedHash)
                || access.shown().apply(current).contentHash().equals(expectedHash)))) {
      return current;
    }
    var head = current;
    for (var hop = 0; hop < 64 && !head.validity().isOpenValidity(); hop++) {
      var next = head.metadata().get(SUPERSEDED_BY_KEY);
      // Only along versions the writer may see (#469 review): a chain that ends in another
      // agent's private record reports it as retired, never its id or hash.
      var nextRecord =
          next == null ? Optional.<MemoryRecord>empty() : candidate(scope, next, access);
      if (nextRecord.isEmpty()) {
        break;
      }
      head = nextRecord.get();
    }
    var live = head.validity().isOpenValidity();
    var stale =
        new StaleWriteException(
            id,
            expectedHash,
            live ? access.shown().apply(head).contentHash() : null,
            live ? head.id() : null);
    var journalling = journal;
    if (journalling != null) {
      var subjectOf = attempted != null ? attempted : current;
      journalling.record(
          new AdmissionJournal.Entry(
                  nextSequence(scope),
                  now,
                  scope.segmentKey(),
                  id,
                  AdmissionJournal.Outcome.CONFLICT,
                  java.util.Optional.ofNullable(current.metadata().get("subject")),
                  java.util.Optional.ofNullable(current.metadata().get("predicate")),
                  java.util.Optional.ofNullable(live ? head.id() : null),
                  "expected "
                      + expectedHash
                      + (live ? ", current " + head.contentHash() : ", memory retired"),
                  authorityOf(subjectOf))
              .naming(List.of()));
    }
    throw stale;
  }

  /**
   * Applies an invalidation event to a segment (#26): every open claim whose subject is the event's
   * and whose predicate matches its pattern is closed with the event's reason at {@code
   * occurredAt}, known from {@code recordedAt}, written by {@code event:<source>}. Nothing else is
   * touched and nothing is deleted. Each closure is a RETIRED journal line carrying the event's
   * authority and reference; an event that closes nothing is an EVENT_NO_MATCH line.
   *
   * <p>This is the engine's unchecked face. A caller acting for a principal goes through {@code
   * SecuredMemoryStore.applyEvent}, which guards every matching claim through {@link
   * #applyEvent(MemoryScope, com.integrallis.memory.api.temporal.InvalidationEvent, String,
   * java.util.function.Consumer)}.
   *
   * @return the ids of the claims closed, in segment order
   */
  public List<String> applyEvent(
      MemoryScope scope, com.integrallis.memory.api.temporal.InvalidationEvent event) {
    return applyEvent(scope, event, null, record -> {});
  }

  /**
   * Applies an invalidation event on someone's behalf (#26), showing every matching open claim to
   * {@code guard} before any is closed. The guard refuses a claim by throwing, and a refusal closes
   * nothing: an event retires every claim it bears on or none of them, so a caller allowed to close
   * part of a match cannot close that part while the rest stays silently open. Matching, guarding
   * and closing happen under one write lock, so the guarded set is the closed set.
   *
   * @param appliedBy who applied the event, named in each journal line; {@code null} omits it
   * @param guard sees each matching open claim; throws to refuse the whole event
   * @return the ids of the claims closed, in segment order
   */
  public List<String> applyEvent(
      MemoryScope scope,
      com.integrallis.memory.api.temporal.InvalidationEvent event,
      String appliedBy,
      java.util.function.Consumer<MemoryRecord> guard) {
    Objects.requireNonNull(scope, "scope");
    Objects.requireNonNull(event, "event");
    Objects.requireNonNull(guard, "guard");
    var closed = new ArrayList<String>();
    synchronized (writeLock) {
      var matching = eventMatches(scope, event);
      matching.forEach(guard);
      var claim =
          InvalidationClaim.of(
              event.occurredAt(), event.reason(), "event:" + event.source(), event.recordedAt());
      for (var record : matching) {
        writeWithExistingEmbedding(record.withValidity(record.validity().invalidate(claim)));
        closed.add(record.id());
      }
      if (!closed.isEmpty()) {
        commitIndexes();
      }
      // Journalled under the lock (#317), so every line carries the epoch its record was closed
      // under; recorded after the lock, an erasure in between gave it the erasure's epoch.
      journalEvent(scope, event, appliedBy, closed, matching);
    }
    cascadeRetiredSources();
    return closed;
  }

  /** Checks every matching claim under the write lock, without closing or journalling any. */
  public List<String> previewEvent(
      MemoryScope scope,
      com.integrallis.memory.api.temporal.InvalidationEvent event,
      java.util.function.Consumer<MemoryRecord> guard) {
    Objects.requireNonNull(scope, "scope");
    Objects.requireNonNull(event, "event");
    Objects.requireNonNull(guard, "guard");
    synchronized (writeLock) {
      var matching = eventMatches(scope, event);
      matching.forEach(guard);
      return matching.stream().map(MemoryRecord::id).toList();
    }
  }

  /** Called under the write lock by both event preview and apply. */
  private List<MemoryRecord> eventMatches(
      MemoryScope scope, com.integrallis.memory.api.temporal.InvalidationEvent event) {
    return segmentRecords(scope).stream()
        .filter(record -> record.validity().isOpenValidity())
        .filter(record -> event.subject().equals(record.metadata().get("subject")))
        .filter(record -> event.matches(record.metadata().get("predicate")))
        .toList();
  }

  /** The journal lines of an applied invalidation event; called under the write lock. */
  private void journalEvent(
      MemoryScope scope,
      com.integrallis.memory.api.temporal.InvalidationEvent event,
      String appliedBy,
      List<String> closed,
      List<MemoryRecord> matching) {
    var current = journal;
    if (current != null) {
      var cause =
          "event "
              + event.source()
              + " ("
              + event.reason()
              + ")"
              + (event.reference().isBlank() ? "" : ": " + event.reference())
              + (appliedBy == null || appliedBy.isBlank() ? "" : "; applied by " + appliedBy);
      for (var id : closed) {
        var record = matching.stream().filter(r -> r.id().equals(id)).findFirst().orElseThrow();
        current.record(
            new AdmissionJournal.Entry(
                    nextSequence(scope),
                    event.recordedAt(),
                    scope.segmentKey(),
                    id,
                    AdmissionJournal.Outcome.RETIRED,
                    java.util.Optional.ofNullable(record.metadata().get("subject")),
                    java.util.Optional.ofNullable(record.metadata().get("predicate")),
                    java.util.Optional.empty(),
                    "closed by " + cause,
                    java.util.Optional.of(event.authority()))
                .naming(List.of()));
      }
      if (closed.isEmpty()) {
        current.record(
            new AdmissionJournal.Entry(
                    nextSequence(scope),
                    event.recordedAt(),
                    scope.segmentKey(),
                    EVENT_LINE,
                    AdmissionJournal.Outcome.EVENT_NO_MATCH,
                    java.util.Optional.of(event.subject()),
                    java.util.Optional.empty(),
                    java.util.Optional.empty(),
                    "no open claim of "
                        + event.subject()
                        + " matches "
                        + event.predicatePattern()
                        + "; "
                        + cause,
                    java.util.Optional.of(event.authority()))
                .naming(List.of()));
      }
    }
  }

  /**
   * Retires one memory selected by a scoped forget (#85): its validity is closed by {@code claim}
   * (reason {@code FORGOTTEN}, the issuer as writer, the dry run as provenance) and a RETIRED line
   * is journalled with the forget's detail and the apply's authority. Never a deletion: the memory
   * stops being current and stays readable as of when it was believed. Removing bytes is {@link
   * #erase}.
   *
   * @return whether a current memory was found and retired; false for one already closed
   */
  public boolean retireSelected(
      MemoryScope scope,
      String id,
      InvalidationClaim claim,
      String detail,
      com.integrallis.memory.api.provenance.WriteAuthority authority) {
    Objects.requireNonNull(claim, "claim");
    Objects.requireNonNull(detail, "detail");
    synchronized (writeLock) {
      var record = get(scope, id);
      if (record.isEmpty()
          || !record.get().validity().isOpenValidity()
          || !record.get().validity().isCurrentRecord()) {
        return false;
      }
      writeWithExistingEmbedding(
          record.get().withValidity(record.get().validity().invalidate(claim)));
      commitIndexes();
      var current = journal;
      if (current != null) {
        current.record(
            new AdmissionJournal.Entry(
                    nextSequence(scope),
                    claim.recordedAt(),
                    scope.segmentKey(),
                    id,
                    AdmissionJournal.Outcome.RETIRED,
                    java.util.Optional.ofNullable(record.get().metadata().get("subject")),
                    java.util.Optional.ofNullable(record.get().metadata().get("predicate")),
                    java.util.Optional.empty(),
                    detail,
                    java.util.Optional.ofNullable(authority))
                .naming(List.of()));
      }
      cascadeRetiredSources();
      return true;
    }
  }

  /** The record id of the journal line a scoped forget's apply, or its refusal, writes (#85). */
  public static final String FORGET_LINE = "(forget)";

  /** The record id of the journal line a compaction pass refused by policy writes (#268). */
  public static final String COMPACTION_LINE = "(compaction)";

  /**
   * Refuses a compaction pass the scope's write policy does not allow (#268), with the same checks
   * supersession and a scoped forget make: compaction retires memories, so {@code CONSOLIDATION}
   * must be an authority that may supersede here; consolidation also writes a summary, so with
   * {@code writes} it must also be one that may admit. Journals one REFUSED {@value
   * #COMPACTION_LINE} line naming the operation when it refuses.
   *
   * @param operation the pass, for the journal line ({@code deduplicate}, {@code consolidate})
   * @param writes whether the pass also writes a record
   * @return the refusal, or null when the pass may run
   */
  public String compactionRefusal(
      MemoryScope scope, String operation, boolean writes, Instant now) {
    Objects.requireNonNull(scope, "scope");
    Objects.requireNonNull(operation, "operation");
    var authority =
        java.util.Optional.of(com.integrallis.memory.api.provenance.WriteAuthority.CONSOLIDATION);
    var policy = writePolicies.forScope(scope);
    var refusal = writes ? refusalOf(authority, policy) : null;
    if (refusal == null) {
      refusal = retirementRefusal(authority, policy, "retire memories");
    }
    if (refusal != null) {
      synchronized (writeLock) {
        journalConsolidation(
            scope,
            COMPACTION_LINE,
            null,
            null,
            AdmissionJournal.Outcome.REFUSED,
            null,
            operation + " refused: " + refusal,
            authority.get(),
            now,
            List.of());
      }
    }
    return refusal;
  }

  /** What {@link #retireByCompaction} did with one record (#268). */
  public enum CompactionRetirement {
    /** Closed by the compaction's claim. */
    RETIRED,
    /** Kept: pinned, and a pin is a person's judgment the summariser does not outrank. */
    KEPT_PINNED,
    /** Kept: its trust is above the trust of what would replace it. */
    KEPT_BY_TRUST,
    /** Nothing to do: absent, or no longer current. */
    NOT_CURRENT
  }

  /**
   * The survivor of a group of duplicate copies: the copy of highest {@link
   * com.integrallis.memory.api.provenance.Trust}, then the earliest {@code recordedAt}, then the
   * smallest id so the choice never depends on the order the copies were listed in. The dreamed
   * duplicate merge, its regrouping when a proposal invalidates the survivor, and {@code
   * Compaction.deduplicate} all elect by it (#498, #499 review; owner decision "highest trust
   * everywhere"), so every path keeps the same copy.
   *
   * <p>A pin does not elect (owner decision after the #526 review): any writer may post {@code
   * pinned: true}, so a pin that broke ties let a plain writer's near-duplicate retire the copy it
   * restated. Trust may elect because raising it needs a credential (#515). A copy {@link
   * #compactionKeeps} would keep against the survivor is left current, so a pinned copy is never
   * retired; it is kept beside the survivor.
   *
   * @throws java.util.NoSuchElementException if {@code copies} is empty
   */
  public static MemoryRecord duplicateSurvivor(java.util.Collection<MemoryRecord> copies) {
    return copies.stream().min(SURVIVOR_FIRST).orElseThrow();
  }

  /**
   * {@link #duplicateSurvivor}'s order: the survivor sorts first. {@code Compaction} walks by it.
   */
  static final java.util.Comparator<MemoryRecord> SURVIVOR_FIRST =
      java.util.Comparator.comparing(
              (MemoryRecord r) -> com.integrallis.memory.api.provenance.Trust.of(r.metadata()),
              java.util.Comparator.reverseOrder())
          .thenComparing((MemoryRecord r) -> r.validity().recordedAt())
          .thenComparing(MemoryRecord::id);

  /**
   * Why compaction must keep this record when what replaces it carries {@code replacementTrust}, or
   * null when it may be retired (#268). The same question {@link #retireByCompaction} asks, so a
   * pass can choose what to fold before it writes anything.
   */
  public static CompactionRetirement compactionKeeps(
      MemoryRecord record, com.integrallis.memory.api.provenance.Trust replacementTrust) {
    if (LifecycleMaintenance.isPinned(record)) {
      return CompactionRetirement.KEPT_PINNED;
    }
    if (!trustAllowsRetiring(
        replacementTrust, com.integrallis.memory.api.provenance.Trust.of(record.metadata()))) {
      return CompactionRetirement.KEPT_BY_TRUST;
    }
    return null;
  }

  /**
   * Retires one record on a compaction pass's behalf (#268), unless it is pinned or its trust is
   * above {@code replacementTrust} (admission's trust gate). A kept record is a REFUSED journal
   * line naming the replacement and the reason, under {@code CONSOLIDATION}; a retired one is the
   * RETIRED line {@link #invalidate(MemoryScope, String, InvalidationClaim)} writes. The caller has
   * already passed {@link #compactionRefusal}.
   *
   * @param replacementId the survivor or summary, named in the refusal line
   */
  public CompactionRetirement retireByCompaction(
      MemoryScope scope,
      String id,
      InvalidationClaim claim,
      com.integrallis.memory.api.provenance.Trust replacementTrust,
      String replacementId) {
    return retireByCompaction(scope, id, claim, replacementTrust, replacementId, false);
  }

  /**
   * As {@link #retireByCompaction(MemoryScope, String, InvalidationClaim,
   * com.integrallis.memory.api.provenance.Trust, String)}; with {@code namesReplacement}, a retired
   * record also names {@code replacementId} under {@link #SUPERSEDED_BY_KEY}, as a dreamed merge's
   * retirement does ({@link #retireInFavourOf}). Deduplication passes it (#526 review): the
   * survivor holds the same fact, and a task revert follows {@code supersededBy} to bring the
   * retired copy back when it retires the survivor; without the link the revert left no copy
   * current.
   */
  public CompactionRetirement retireByCompaction(
      MemoryScope scope,
      String id,
      InvalidationClaim claim,
      com.integrallis.memory.api.provenance.Trust replacementTrust,
      String replacementId,
      boolean namesReplacement) {
    Objects.requireNonNull(claim, "claim");
    Objects.requireNonNull(replacementTrust, "replacementTrust");
    synchronized (writeLock) {
      var record = get(scope, id).orElse(null);
      if (record == null
          || !record.validity().isOpenValidity()
          || !record.validity().isCurrentRecord()) {
        return CompactionRetirement.NOT_CURRENT;
      }
      var kept = compactionKeeps(record, replacementTrust);
      if (kept == null) {
        if (namesReplacement) {
          Objects.requireNonNull(replacementId, "replacementId");
          retireNaming(record, replacementId, claim);
        } else {
          invalidate(scope, id, claim);
        }
        return CompactionRetirement.RETIRED;
      }
      var detail = "compaction kept this memory: " + keptReason(kept, record, replacementTrust);
      journalConsolidation(
          record,
          AdmissionJournal.Outcome.REFUSED,
          replacementId,
          detail,
          com.integrallis.memory.api.provenance.WriteAuthority.CONSOLIDATION,
          claim.recordedAt(),
          List.of());
      return kept;
    }
  }

  /**
   * Retires each of {@code ids} as {@link #retireByCompaction(MemoryScope, String,
   * InvalidationClaim, com.integrallis.memory.api.provenance.Trust, String, boolean)} does (never
   * naming the replacement), for a pass that is run again and again, such as the legacy summary
   * rebuild (#551, #581): a kept memory whose latest state-changing journal line is that same
   * REFUSED line is reported kept without another line. When {@code rederived}, the line must also
   * name the same {@code replacementId}: a run that re-derived other sections says something new. A
   * run that re-derived nothing says nothing new about a memory it keeps.
   *
   * <p>One hold of the write lock, and one read of the journal for a batch that retires nothing,
   * however many memories it keeps (#581) — the case of a pass run again and again. A retirement
   * can write other memories of the batch (a cascade flags what derives from it), so the journal is
   * read again after each one; a write since a memory's last refusal always re-arms it. The read
   * can still miss a refusal of a candidate journalled outside the lock (an admission refused for
   * policy or quota); the next run then writes the line. Ordered by journal sequence, never by
   * timestamps from two clocks; reads and access denials change nothing and are skipped.
   *
   * @param replacementTrust the trust each memory would be replaced with, by id; an id it lacks is
   *     not retired
   * @param rederived whether this run re-derived anything, named by {@code replacementId}
   * @return each id's outcome, in {@code ids} order
   */
  public java.util.Map<String, CompactionRetirement> retireByCompactionOnce(
      MemoryScope scope,
      List<String> ids,
      InvalidationClaim claim,
      java.util.Map<String, com.integrallis.memory.api.provenance.Trust> replacementTrust,
      String replacementId,
      boolean rederived) {
    Objects.requireNonNull(scope, "scope");
    Objects.requireNonNull(claim, "claim");
    Objects.requireNonNull(replacementTrust, "replacementTrust");
    var outcomes = new java.util.LinkedHashMap<String, CompactionRetirement>();
    synchronized (writeLock) {
      var latest = latestStateChanges(scope, new java.util.HashSet<>(ids));
      for (var id : ids) {
        var trust = replacementTrust.get(id);
        if (trust == null) {
          continue;
        }
        var record = get(scope, id).orElse(null);
        if (record == null
            || !record.validity().isOpenValidity()
            || !record.validity().isCurrentRecord()) {
          outcomes.put(id, CompactionRetirement.NOT_CURRENT);
          continue;
        }
        var kept = compactionKeeps(record, trust);
        if (kept == null) {
          invalidate(scope, id, claim);
          outcomes.put(id, CompactionRetirement.RETIRED);
          // The retirement's cascade may have written later memories of this batch: read again.
          latest = latestStateChanges(scope, new java.util.HashSet<>(ids));
          continue;
        }
        var detail = "compaction kept this memory: " + keptReason(kept, record, trust);
        var last = latest.get(id);
        var sameRefusal =
            last != null
                && last.outcome() == AdmissionJournal.Outcome.REFUSED
                && last.detail().equals(detail)
                && (!rederived || last.otherId().equals(Optional.ofNullable(replacementId)));
        if (!sameRefusal) {
          journalConsolidation(
              record,
              AdmissionJournal.Outcome.REFUSED,
              replacementId,
              detail,
              com.integrallis.memory.api.provenance.WriteAuthority.CONSOLIDATION,
              claim.recordedAt(),
              List.of());
        }
        outcomes.put(id, kept);
      }
    }
    return outcomes;
  }

  private static String keptReason(
      CompactionRetirement kept,
      MemoryRecord record,
      com.integrallis.memory.api.provenance.Trust replacementTrust) {
    return kept == CompactionRetirement.KEPT_PINNED
        ? "pinned"
        : "its trust "
            + com.integrallis.memory.api.provenance.Trust.of(record.metadata())
            + " is above the replacement's "
            + replacementTrust;
  }

  /**
   * Each of {@code ids}' latest state-changing journal line in the scope's segment, from one read
   * of the journal (#581); empty when no journal is installed or it cannot be read back.
   */
  private java.util.Map<String, AdmissionJournal.Entry> latestStateChanges(
      MemoryScope scope, java.util.Set<String> ids) {
    var latest = new java.util.HashMap<String, AdmissionJournal.Entry>();
    journalEntries(scope)
        .ifPresent(
            entries -> {
              for (var entry : entries) {
                if (!ids.contains(entry.recordId())
                    || entry.outcome() == AdmissionJournal.Outcome.ACCESS_DENIED
                    || entry.outcome() == AdmissionJournal.Outcome.GRANT_USED
                    || entry.outcome() == AdmissionJournal.Outcome.EVENT_NO_MATCH) {
                  continue;
                }
                latest.merge(
                    entry.recordId(), entry, (a, c) -> a.sequence() >= c.sequence() ? a : c);
              }
            });
    return latest;
  }

  /**
   * Closes {@code record} by {@code claim} and names {@code replacementId} under {@link
   * #SUPERSEDED_BY_KEY}, journalling the RETIRED line {@link #invalidate(MemoryScope, String,
   * InvalidationClaim)} writes with the replacement as the other record. Under the write lock.
   */
  private void retireNaming(MemoryRecord record, String replacementId, InvalidationClaim claim) {
    var closed =
        record
            .withValidity(record.validity().invalidate(claim))
            .withMetadata(SUPERSEDED_BY_KEY, replacementId)
            .withMetadata(MERGED_INTO_KEY, replacementId);
    writeWithExistingEmbedding(closed);
    commitIndexes();
    var journalling = journal;
    if (journalling != null) {
      journalling.record(
          entryFor(
              record,
              AdmissionJournal.Outcome.RETIRED,
              replacementId,
              "retired by " + claim.reason() + " (writer " + claim.writerId() + ")",
              claim.recordedAt(),
              List.of()));
    }
    cascadeRetiredSources();
  }

  /**
   * Refuses a scoped forget the segment's write policy (#22) does not allow (#85): a forget closes
   * memories, so the authority must be one that may supersede here, and a forget with no authority
   * passes only a permissive policy. Journals a REFUSED line naming the dry run before throwing,
   * and retires nothing.
   *
   * @throws com.integrallis.memory.api.erasure.ForgetRefusedException when the policy refuses
   */
  public void requireMayForget(
      MemoryScope scope,
      String previewId,
      com.integrallis.memory.api.provenance.WriteAuthority authority,
      String who,
      Instant now) {
    var refusal =
        retirementRefusal(
            java.util.Optional.ofNullable(authority),
            writePolicies.forScope(scope),
            "retire memories");
    if (refusal != null) {
      journalForget(
          scope,
          AdmissionJournal.Outcome.REFUSED,
          previewId,
          "forget by " + who + " refused: " + refusal,
          authority,
          now);
      throw new com.integrallis.memory.api.erasure.ForgetRefusedException(refusal);
    }
  }

  /**
   * Journals one {@value #FORGET_LINE} line for a scoped forget (#85): its apply ({@code
   * FORGET_APPLIED}), or an apply refused by policy ({@code REFUSED}) or because the segment moved
   * ({@code CONFLICT}). The dry run's id is the {@code otherId}. A no-op when no journal is
   * installed.
   */
  public void journalForget(
      MemoryScope scope,
      AdmissionJournal.Outcome outcome,
      String previewId,
      String detail,
      com.integrallis.memory.api.provenance.WriteAuthority authority,
      Instant now) {
    Objects.requireNonNull(outcome, "outcome");
    Objects.requireNonNull(previewId, "previewId");
    Objects.requireNonNull(detail, "detail");
    synchronized (writeLock) {
      var current = journal;
      if (current == null) {
        return;
      }
      current.record(
          new AdmissionJournal.Entry(
                  nextSequence(scope),
                  now,
                  scope.segmentKey(),
                  FORGET_LINE,
                  outcome,
                  java.util.Optional.empty(),
                  java.util.Optional.empty(),
                  java.util.Optional.of(previewId),
                  detail,
                  java.util.Optional.ofNullable(authority))
              .naming(List.of()));
    }
  }

  /**
   * A record's decision history from the journal alone (#50), following supersession forward; empty
   * when no journal is installed or it cannot be read back.
   */
  public Optional<List<AdmissionJournal.Entry>> journalHistory(MemoryScope scope, String id) {
    var current = journal;
    if (current == null) {
      return Optional.empty();
    }
    return current.read().map(entries -> AdmissionJournal.history(entries, scope.segmentKey(), id));
  }

  /**
   * Every journal entry for the scope's segment, in sequence order (#14) — what a projection
   * renders as its log. Empty when no journal is installed or it cannot be read back, which a
   * caller must report rather than render as "nothing happened".
   */
  public Optional<List<AdmissionJournal.Entry>> journalEntries(MemoryScope scope) {
    Objects.requireNonNull(scope, "scope");
    var current = journal;
    if (current == null) {
      return Optional.empty();
    }
    var segment = scope.segmentKey();
    return current
        .read()
        .map(
            entries ->
                entries.stream()
                    .filter(e -> e.scope().equals(segment))
                    .sorted(java.util.Comparator.comparingLong(AdmissionJournal.Entry::sequence))
                    .toList());
  }

  /**
   * The segment's records and journal entries, read together under the write lock (#27): no
   * admission, supersession, invalidation, forget or erasure can land between the two reads, so the
   * pair describes one state of the segment. What a dreaming generation is built from.
   *
   * <p>Two writes are not excluded, because they do not take the write lock anywhere: recall's
   * access-time write-back and read-side journal lines ({@link #journalRead}). Either can land
   * during a snapshot; a hash precondition taken from the snapshot then fails, which is the safe
   * direction.
   */
  public SegmentSnapshot snapshot(MemoryScope scope) {
    Objects.requireNonNull(scope, "scope");
    synchronized (writeLock) {
      return new SegmentSnapshot(records(scope), journalEntries(scope));
    }
  }

  /**
   * A segment's records and journal entries read under one lock (#27).
   *
   * @param records every record in the segment, current and closed
   * @param journal the segment's journal entries in sequence order; empty when no journal is
   *     installed or it cannot be read back
   */
  public record SegmentSnapshot(
      List<MemoryRecord> records, Optional<List<AdmissionJournal.Entry>> journal) {

    public SegmentSnapshot {
      records = List.copyOf(records);
      journal = Objects.requireNonNull(journal, "journal").map(List::copyOf);
    }
  }

  /**
   * Runs {@code action} holding the write lock, handing it the segment's snapshot taken under that
   * same hold (#29): a compare-and-set over a whole generation. The action compares the snapshot
   * with what it expects and, if it still holds, writes through this store's ordinary mutators,
   * which take the lock again on the same thread (it is reentrant). No other writer's admission,
   * supersession, invalidation, verification, forget or erasure lands between the comparison and
   * the action's last write.
   *
   * <p>What still lands concurrently is what never takes the lock: recall's access-time write-back
   * and read-side journal lines ({@link #journalRead}). A precondition built for this method should
   * therefore exclude them, as {@code Generation#stateHash()} does.
   *
   * <p>The action runs with every writer of the store blocked. It must not call a model, wait on
   * another thread that writes to this store, or do anything slow it could do beforehand:
   * acceptance embeds its records before it calls this.
   *
   * @return what the action returned
   */
  public <T> T atomically(
      MemoryScope scope, java.util.function.Function<SegmentSnapshot, T> action) {
    Objects.requireNonNull(scope, "scope");
    Objects.requireNonNull(action, "action");
    synchronized (writeLock) {
      return action.apply(snapshot(scope));
    }
  }

  /**
   * Journals one line for an accepted dreaming proposal (#29), beside the lines each of its changes
   * wrote on its own path: record id {@value #PROPOSAL_LINE}, outcome {@code PROPOSAL_ACCEPTED},
   * the proposal id as {@code otherId}, authority {@code CONSOLIDATION}, and a detail naming who
   * accepted it and what it changed. A no-op when no journal is installed.
   */
  public void journalProposalAccepted(
      MemoryScope scope, String proposalId, String detail, Instant now, List<String> named) {
    Objects.requireNonNull(proposalId, "proposalId");
    Objects.requireNonNull(detail, "detail");
    synchronized (writeLock) {
      var current = journal;
      if (current == null) {
        return;
      }
      current.record(
          new AdmissionJournal.Entry(
                  nextSequence(scope),
                  now,
                  scope.segmentKey(),
                  PROPOSAL_LINE,
                  AdmissionJournal.Outcome.PROPOSAL_ACCEPTED,
                  java.util.Optional.empty(),
                  java.util.Optional.empty(),
                  java.util.Optional.of(proposalId),
                  detail,
                  java.util.Optional.of(
                      com.integrallis.memory.api.provenance.WriteAuthority.CONSOLIDATION))
              .naming(named));
    }
  }

  /**
   * Journals a staged memory that left working memory without being promoted (#294): one {@code
   * RETIRED} line naming the candidate, its segment, and in {@code detail} the session and why. The
   * candidate never reached this store, so nothing here changes; the line is what lets "never
   * extracted" be told from "extracted, then dropped". A no-op when no journal is installed.
   */
  public void journalStagedDiscarded(MemoryRecord staged, String detail, Instant now) {
    Objects.requireNonNull(staged, "staged");
    Objects.requireNonNull(detail, "detail");
    Objects.requireNonNull(now, "now");
    synchronized (writeLock) {
      var current = journal;
      if (current == null) {
        return;
      }
      current.record(
          entryFor(staged, AdmissionJournal.Outcome.RETIRED, null, detail, now, List.of()));
    }
  }

  /**
   * Journals one {@value #TASK_LINE} line for a settled task scope (#292): outcome {@code
   * TASK_SETTLED}, the task id as {@code otherId}, the authority the settlement carried, and a
   * detail naming the outcome, how the staged notes were settled and the counts. Each note also
   * wrote its own line on its own path (an admission line when promoted, a {@code RETIRED} line
   * when discarded); this one ties them together. The line names as its agent (#307) the agent
   * component of {@code scope}, the task's own, so that under agent privacy the agent that ran the
   * task reads its line. A no-op when no journal is installed.
   */
  public void journalTaskSettled(
      MemoryScope scope,
      String taskId,
      String detail,
      com.integrallis.memory.api.provenance.WriteAuthority authority,
      Instant now) {
    Objects.requireNonNull(scope, "scope");
    Objects.requireNonNull(taskId, "taskId");
    Objects.requireNonNull(detail, "detail");
    Objects.requireNonNull(now, "now");
    synchronized (writeLock) {
      var current = journal;
      if (current == null) {
        return;
      }
      current.record(
          new AdmissionJournal.Entry(
                  nextSequence(scope),
                  now,
                  scope.segmentKey(),
                  TASK_LINE,
                  AdmissionJournal.Outcome.TASK_SETTLED,
                  java.util.Optional.empty(),
                  java.util.Optional.empty(),
                  java.util.Optional.of(taskId),
                  detail,
                  java.util.Optional.ofNullable(authority),
                  scope.agentId())
              .naming(List.of()));
    }
  }

  /**
   * Refuses, before anything is written, a candidate whose type's view could not read a field it
   * sets (#614, review of #643): a task's status must be one the task board reads ({@link
   * com.integrallis.memory.core.types.AgentTypes#invalidFields}). Every admission checks it here,
   * so the facade, MCP, OKF import and a library caller are held to it as REST is. A field left as
   * the version being replaced holds it is not checked, so a task stored before the rule can still
   * be updated; the version being replaced is only {@code closes}, the one the caller closes, and
   * only when it is of the candidate's type. The replaced version is read through the caller's
   * access view, so a version it may not read counts as none. The engine's direct write ({@link
   * #remember}) is not an admission and is not checked.
   *
   * @throws IllegalArgumentException naming the field and the values it takes
   */
  private void requireReadableTypeFields(
      MemoryRecord candidate, String closes, CandidateAccess access) {
    // Only a real replacement (the version the caller closes), and only of the same type: a
    // supersedes marker the candidate carries, or a note of another type, exempts nothing (review
    // of #643).
    var previous =
        closes == null
            ? java.util.Map.<String, String>of()
            : candidate(candidate.scope(), closes, access)
                .filter(replaced -> replaced.typeId().equals(candidate.typeId()))
                .map(MemoryRecord::metadata)
                .orElse(java.util.Map.of());
    com.integrallis.memory.core.types.AgentTypes.invalidFields(
            candidate.typeId(), candidate.metadata(), previous)
        .ifPresent(
            problem -> {
              throw new IllegalArgumentException(problem);
            });
  }

  /**
   * {@code candidate} with each field an earlier release wrote under another key moved to its
   * current one (#614 item 2): a task's progress written as {@code status} becomes {@link
   * com.integrallis.memory.core.types.TaskGraph#PROGRESS_KEY}. Accepted on input for one release;
   * the same record when nothing moves.
   */
  private static MemoryRecord withCurrentTypeKeys(MemoryRecord candidate) {
    var metadata = candidate.metadata();
    var current =
        com.integrallis.memory.core.types.AgentTypes.withCurrentKeys(candidate.typeId(), metadata);
    if (current == metadata) {
      return candidate;
    }
    var moved = candidate;
    for (var key : metadata.keySet()) {
      if (!current.containsKey(key)) {
        moved = moved.withoutMetadata(key);
      }
    }
    for (var entry : current.entrySet()) {
      if (!entry.getValue().equals(metadata.get(entry.getKey()))) {
        moved = moved.withMetadata(entry.getKey(), entry.getValue());
      }
    }
    return moved;
  }

  /** The record id of the journal line a settled task scope writes (#292). */
  public static final String TASK_LINE = "(task)";

  /** The record id of the journal line an accepted proposal writes (#29). */
  public static final String PROPOSAL_LINE = "(proposal)";

  /** The record id of the journal line a scope's construction writes (#55). */
  public static final String CONSTRUCTION_LINE = "(construction)";

  /** The record id of the journal line an event that closed no claim writes. */
  public static final String EVENT_LINE = "(event)";

  /** The record id of the journal line a refused or conflicting task revert writes (#293). */
  public static final String TASK_REVERT_LINE = "(task-revert)";

  /**
   * Every record id a journal line carries that is not a record (#684): such a line's {@code
   * otherId}, when it has one, is a task, proposal or forget preview id, or a record a read named,
   * and none of those is a stored record by its kind. A journal read tells a purged record from
   * these by the line's record id.
   */
  public static final java.util.Set<String> NON_RECORD_LINES =
      java.util.Set.of(
          com.integrallis.memory.core.dreaming.Generation.READ_LINE,
          FORGET_LINE,
          COMPACTION_LINE,
          TASK_LINE,
          PROPOSAL_LINE,
          CONSTRUCTION_LINE,
          EVENT_LINE,
          TASK_REVERT_LINE);

  /**
   * The sequence a read-side line takes (review of #643): the segment's last assigned one, shared
   * rather than advanced, or 0 before any. Sequences are per segment and every reader sees the ones
   * on the lines it may read, so a read-side line taking its own would leave a gap a caller can
   * count: a refusal for a hidden id, which the caller never sees, would show as a gap an absent id
   * does not leave. Read-side lines are annotations on the segment's state rather than decisions in
   * it (they are already outside {@code Generation.stateHash}), so one ordered after the decision
   * whose sequence it shares loses nothing: lines are read back in file order within a sequence. A
   * reader resuming "after sequence N" does not get the read-side lines numbered N.
   */
  private long readSequence(MemoryScope scope) {
    var next =
        sequences
            .computeIfAbsent(scope.segmentKey(), k -> new java.util.concurrent.atomic.AtomicLong())
            .get();
    return next == 0 ? 0 : next - 1;
  }

  /**
   * Records a read-side decision in the journal (#83): a grant used, or an agent's memories
   * withheld. A no-op when no journal is installed; never throws, like every journal write. It
   * takes no sequence of its own ({@link #readSequence}).
   */
  public void journalRead(
      MemoryScope scope,
      AdmissionJournal.Outcome outcome,
      String detail,
      com.integrallis.memory.api.provenance.WriteAuthority authority,
      Instant now) {
    journalRead(scope, outcome, null, detail, authority, now);
  }

  /**
   * As {@link #journalRead(MemoryScope, AdmissionJournal.Outcome, String,
   * com.integrallis.memory.api.provenance.WriteAuthority, Instant)}, naming as the line's other
   * record the stored record the decision was about (#614): a direct read or a write refused for a
   * record the caller may not read. The line keeps the read-side record id, so it stays out of the
   * segment's state hash, and a journal view shows it only to those who may read the named record,
   * so the refused caller cannot tell a hidden id from an absent one by its journal.
   *
   * @param namedId the record the decision was about, or null for none
   */
  public void journalRead(
      MemoryScope scope,
      AdmissionJournal.Outcome outcome,
      String namedId,
      String detail,
      com.integrallis.memory.api.provenance.WriteAuthority authority,
      Instant now) {
    var current = journal;
    if (current == null) {
      return;
    }
    current.record(
        new AdmissionJournal.Entry(
                readSequence(scope),
                now,
                scope.segmentKey(),
                com.integrallis.memory.core.dreaming.Generation.READ_LINE,
                outcome,
                java.util.Optional.empty(),
                java.util.Optional.empty(),
                java.util.Optional.ofNullable(namedId),
                detail,
                java.util.Optional.ofNullable(authority))
            .naming(List.of()));
  }

  /** Queues a conflict admission left standing (#84). Called under the write lock. */
  private void enqueueIfConflict(AdmissionDecision decision, Instant now) {
    String incumbent;
    String evidence;
    switch (decision) {
      case AdmissionDecision.ContradictsUntrusted c -> {
        incumbent = c.unseatedId();
        evidence = "candidate is " + c.candidateTrust() + ", incumbent is " + c.incumbentTrust();
      }
      case AdmissionDecision.SupersessionDenied d -> {
        incumbent = d.unseatedId();
        evidence = "authority " + d.deniedAuthority() + " may not supersede in this scope";
      }
      case AdmissionDecision.PossibleUpdate p -> {
        incumbent = p.incumbentId();
        evidence = "possible update: " + p.reason();
      }
      case AdmissionDecision.SpeakerPrecedenceHeld h -> {
        incumbent = h.unseatedId();
        evidence = "speaker-precedence: an assistant claim may not override a user claim";
      }
      case AdmissionDecision.RoleOutranked r -> {
        incumbent = r.incumbentId();
        evidence =
            "role-precedence: candidate rank "
                + r.candidateRank()
                + ", incumbent rank "
                + r.incumbentRank()
                + " (zero is highest)";
      }
      default -> {
        return;
      }
    }
    var candidate = decision.candidate();
    writeWithExistingEmbedding(candidate.withMetadata(REVIEW_KEY, "pending"));
    var item =
        new com.integrallis.memory.api.review.ReviewItem(
                "review-" + java.util.UUID.randomUUID(),
                candidate.scope().segment(),
                com.integrallis.memory.api.review.ReviewItem.Kind.CONFLICT,
                candidate.id(),
                java.util.Optional.of(incumbent),
                List.of(),
                evidence,
                com.integrallis.memory.api.review.ReviewItem.Status.OPEN,
                now,
                java.util.Optional.empty())
            .naming(List.of());
    putReview(reviewKeyOf(candidate.scope(), item.id()), ReviewItemCodec.encode(item));
  }

  /**
   * Holds a record this system inferred for review (#84) rather than admitting it: it is stored, so
   * nothing is lost, but it is not recalled until a person accepts it. The hook for an inference
   * made outside a dreaming proposal; it works whether or not the conflict queue is switched on,
   * because the caller asked for review explicitly. Journalled as ADMITTED with the item named in
   * the detail.
   *
   * <p>Dreaming (#29) does not call this: a proposal's records are written only when the proposal
   * is accepted, as one compare-and-set, and a rejected proposal leaves no trace. Holding each
   * proposed record here would write it and a journal line at dream time, which moves the segment
   * the proposal was computed against (making it stale) and leaves a retired record behind on
   * rejection. A proposal is queued whole instead, by {@link #queueProposal}.
   *
   * <p>The inference read its sources before calling this, so it passes the segment's erasure epoch
   * it captured before reading them (#317, #340), and an erasure since refuses the write ({@link
   * StaleErasureEpochException}). The review item is stamped with the record's epoch, so the two
   * are erased together.
   *
   * @param candidate the inferred record; it must carry {@code derivedFrom}, within its segment
   * @param readEpoch {@link #erasureEpoch} of the segment, captured before reading the sources
   * @return the open item
   * @throws IllegalArgumentException if the candidate names no sources
   * @throws StaleErasureEpochException if the segment was erased since {@code readEpoch}
   * @throws com.integrallis.memory.api.review.ResolutionRefusedException if the scope's policy
   *     refuses its authority (journalled REFUSED)
   */
  public com.integrallis.memory.api.review.ReviewItem queueInferred(
      MemoryRecord candidate, float[] embedding, Instant now, long readEpoch) {
    Objects.requireNonNull(candidate, "candidate");
    Objects.requireNonNull(embedding, "embedding");
    Objects.requireNonNull(now, "now");
    var sources = com.integrallis.memory.api.model.Derivation.sourceIdsOf(candidate);
    if (sources.isEmpty()) {
      throw new IllegalArgumentException(
          "an inferred record must name its sources under one of "
              + com.integrallis.memory.api.model.Derivation.CITATION_KEYS
              + ": "
              + candidate.id());
    }
    var authority = com.integrallis.memory.api.provenance.WriteAuthority.of(candidate.metadata());
    var refusal = refusalOf(authority, writePolicies.forScope(candidate.scope()));
    if (refusal != null) {
      journalOf(new AdmissionDecision.Refused(candidate, refusal), now);
      throw new com.integrallis.memory.api.review.ResolutionRefusedException(refusal);
    }
    var item =
        new com.integrallis.memory.api.review.ReviewItem(
                "review-" + java.util.UUID.randomUUID(),
                candidate.scope().segment(),
                com.integrallis.memory.api.review.ReviewItem.Kind.INFERRED,
                candidate.id(),
                java.util.Optional.empty(),
                sources,
                "inferred from " + String.join(",", sources),
                com.integrallis.memory.api.review.ReviewItem.Status.OPEN,
                now,
                java.util.Optional.empty())
            .naming(sources);
    var held = candidate.withMetadata(REVIEW_KEY, "pending");
    synchronized (writeLock) {
      requireEpoch(candidate.scope(), readEpoch);
      recordConstruction(candidate.scope(), now);
      write(held, embedding, CandidateAccess.ALL);
      putReviewAt(
          reviewKeyOf(candidate.scope(), item.id()),
          ReviewItemCodec.encode(item),
          provenanceEpoch(held));
      commitIndexes();
      // Journalled under the lock (#317): an erasure raises the segment's epoch under it too, so
      // the line is stamped with the epoch the record was written under, never a later one.
      var current = journal;
      if (current != null) {
        current.record(
            entryFor(
                held,
                AdmissionJournal.Outcome.ADMITTED,
                null,
                "held for review " + item.id() + " (" + item.evidence() + ")",
                now,
                // The evidence names what the record was inferred from.
                item.derivedFrom()));
      }
    }
    return item;
  }

  /**
   * Opens a {@link com.integrallis.memory.api.review.ReviewItem.Kind#PROPOSAL PROPOSAL} review item
   * for a dreamed proposal (#29, #84), so the review queue lists it beside conflicts and inferred
   * records. The item is an index entry: its candidate id is the proposal id, and the proposal
   * stays where dreaming keeps it.
   *
   * <p>Writes the item and nothing else: no record and no journal line, so the segment's state hash
   * ({@code Generation#stateHash()}) does not move and the proposal is not made stale by being
   * queued. Idempotent: a proposal that already has an open item gets that item back.
   *
   * @param segment the segment the proposal is for
   * @param proposalId the proposal's id
   * @param actsOn the records the proposal's changes target, in order, without repeats
   * @param evidence what the proposal would do, for a reviewer scanning the queue
   * @param epoch the segment's erasure epoch the dream run captured before it read (#317, #340);
   *     the item is stamped with it
   * @return the open item
   * @throws StaleErasureEpochException if the segment was erased since {@code epoch}: the proposal
   *     was dreamed from data the erasure removed
   */
  public com.integrallis.memory.api.review.ReviewItem queueProposal(
      MemoryScope segment,
      String proposalId,
      List<String> actsOn,
      String evidence,
      Instant now,
      long epoch) {
    Objects.requireNonNull(segment, "segment");
    Objects.requireNonNull(proposalId, "proposalId");
    Objects.requireNonNull(actsOn, "actsOn");
    Objects.requireNonNull(now, "now");
    synchronized (writeLock) {
      requireEpoch(segment, epoch);
      var existing = openProposalItem(segment, proposalId);
      if (existing.isPresent()) {
        return existing.get();
      }
      var item =
          new com.integrallis.memory.api.review.ReviewItem(
                  "review-" + java.util.UUID.randomUUID(),
                  segment.segment(),
                  com.integrallis.memory.api.review.ReviewItem.Kind.PROPOSAL,
                  proposalId,
                  java.util.Optional.empty(),
                  actsOn,
                  evidence,
                  com.integrallis.memory.api.review.ReviewItem.Status.OPEN,
                  now,
                  java.util.Optional.empty())
              .naming(actsOn);
      putReviewAt(reviewKeyOf(segment, item.id()), ReviewItemCodec.encode(item), epoch);
      return item;
    }
  }

  /**
   * Closes the open PROPOSAL item for a proposal that has been accepted or rejected (#29, #84), so
   * the queue and the proposal listing cannot disagree. Like opening it, closing it writes no
   * record and no journal line: acceptance has journalled its own lines, and rejection leaves the
   * journal untouched by design.
   *
   * @return the closed item; empty when the proposal had no open item (an identity proposal, or one
   *     already closed)
   */
  public java.util.Optional<com.integrallis.memory.api.review.ReviewItem> closeProposalReview(
      MemoryScope scope,
      String proposalId,
      com.integrallis.memory.api.review.ReviewResolution how) {
    Objects.requireNonNull(proposalId, "proposalId");
    Objects.requireNonNull(how, "how");
    synchronized (writeLock) {
      var open = openProposalItem(scope, proposalId);
      if (open.isEmpty()) {
        return java.util.Optional.empty();
      }
      var resolved = open.get().resolvedBy(how);
      putReview(reviewKeyOf(scope, resolved.id()), ReviewItemCodec.encode(resolved));
      return java.util.Optional.of(resolved);
    }
  }

  /**
   * Closes every open PROPOSAL item, in every segment, whose proposal {@code held} does not hold:
   * what a dreaming cadence calls when it starts, because proposals are kept in memory and a store
   * reopened by a new process has items pointing at proposals nobody holds any more. Writes no
   * record and no journal line.
   *
   * @return how many items were closed
   */
  public int closeProposalReviewsNotHeld(
      java.util.function.Predicate<String> held,
      com.integrallis.memory.api.review.ReviewResolution how) {
    Objects.requireNonNull(held, "held");
    Objects.requireNonNull(how, "how");
    var closed = 0;
    synchronized (writeLock) {
      for (var key : documents.keysWithPrefix(REVIEW_KEY_PREFIX)) {
        var item = documents.get(key).map(MemoryStore::unstamped).map(ReviewItemCodec::decode);
        if (item.isPresent()
            && item.get().kind() == com.integrallis.memory.api.review.ReviewItem.Kind.PROPOSAL
            && item.get().status() == com.integrallis.memory.api.review.ReviewItem.Status.OPEN
            && !held.test(item.get().candidateId())) {
          putReview(key, ReviewItemCodec.encode(item.get().resolvedBy(how)));
          closed++;
        }
      }
    }
    return closed;
  }

  /** The review item with this id in the segment, open or resolved (#84). */
  public java.util.Optional<com.integrallis.memory.api.review.ReviewItem> reviewItem(
      MemoryScope scope, String itemId) {
    Objects.requireNonNull(itemId, "itemId");
    return documents
        .get(reviewKeyOf(scope, itemId))
        .map(MemoryStore::unstamped)
        .map(ReviewItemCodec::decode);
  }

  private java.util.Optional<com.integrallis.memory.api.review.ReviewItem> openProposalItem(
      MemoryScope scope, String proposalId) {
    return reviewItems(scope, com.integrallis.memory.api.review.ReviewItem.Status.OPEN).stream()
        .filter(i -> i.kind() == com.integrallis.memory.api.review.ReviewItem.Kind.PROPOSAL)
        .filter(i -> i.candidateId().equals(proposalId))
        .findFirst();
  }

  /** The review items in a segment with this status, oldest first (#84). */
  public List<com.integrallis.memory.api.review.ReviewItem> reviewItems(
      MemoryScope scope, com.integrallis.memory.api.review.ReviewItem.Status status) {
    return reviewItems(scope, status, Instant.MAX);
  }

  /**
   * The review items in a segment with this status queued at or before {@code createdAtOrBefore},
   * oldest first (#84): "what has waited at least this long" is a cutoff the caller computes.
   */
  public List<com.integrallis.memory.api.review.ReviewItem> reviewItems(
      MemoryScope scope,
      com.integrallis.memory.api.review.ReviewItem.Status status,
      Instant createdAtOrBefore) {
    Objects.requireNonNull(scope, "scope");
    Objects.requireNonNull(status, "status");
    Objects.requireNonNull(createdAtOrBefore, "createdAtOrBefore");
    var items = new ArrayList<com.integrallis.memory.api.review.ReviewItem>();
    for (var key :
        documents.keysWithPrefix(REVIEW_KEY_PREFIX + scope.segmentKey() + KEY_SEPARATOR)) {
      documents
          .get(key)
          .map(MemoryStore::unstamped)
          .map(ReviewItemCodec::decode)
          .filter(i -> i.status() == status && !i.createdAt().isAfter(createdAtOrBefore))
          .ifPresent(items::add);
    }
    items.sort(
        Comparator.comparing(com.integrallis.memory.api.review.ReviewItem::createdAt)
            .thenComparing(com.integrallis.memory.api.review.ReviewItem::id));
    return items;
  }

  /**
   * How many review items are open across every segment (#84), for an operator's {@code /config}.
   * Reads every item, so it costs one decode per item ever queued; it is not on a write path.
   */
  public int openReviewCount() {
    var open = 0;
    for (var key : documents.keysWithPrefix(REVIEW_KEY_PREFIX)) {
      var item = documents.get(key).map(MemoryStore::unstamped).map(ReviewItemCodec::decode);
      if (item.isPresent()
          && item.get().status() == com.integrallis.memory.api.review.ReviewItem.Status.OPEN) {
        open++;
      }
    }
    return open;
  }

  /**
   * Settles an open review item (#84). Every resolution is an admission with the resolver's
   * authority and a journal line: accepting supersedes the incumbent (SUPERSEDED); keeping the
   * incumbent or dismissing retires the candidate, never deleting it (RETIRED); keeping both
   * releases the candidate to recall (ADMITTED).
   *
   * <p>Accepting a conflict's candidate retires the incumbent, and the trust gate that queued the
   * conflict refused exactly that to the candidate. So the acceptance is held to the same rule as
   * admission ({@code trustAllowsRetiring}): what retires the incumbent is the candidate's trust or
   * the resolver's, whichever is higher, and it must reach the incumbent's. A resolver that vouches
   * for nothing beyond a plain write passes {@link
   * com.integrallis.memory.api.provenance.Trust#REPORTED}; a surface passes more only for a
   * resolver it authenticated (the server: an {@code X-Trust-Credential} with the verifier or
   * operator role, at the trust the deployment gives that credential's id), never for a level the
   * request names. Keeping the incumbent, dismissing and keeping both retire nothing that was
   * believed, so they need no vouching.
   *
   * @param vouched the most trust the resolver may vouch for
   * @return the resolved item
   *     <p>An inferred item (no incumbent) accepted or kept is released (ADMITTED); dismissed,
   *     retired.
   * @throws java.util.NoSuchElementException if there is no open item with that id
   * @throws IllegalArgumentException if the action is KEEP_INCUMBENT on an inferred item, or the
   *     item is a PROPOSAL, which only {@code ProposalReview} settles
   * @throws com.integrallis.memory.api.review.ResolutionRefusedException if the scope's write
   *     policy refuses the resolver's authority for this action, or the resolver vouches for less
   *     trust than accepting the candidate would retire (journalled REFUSED; the item stays open)
   */
  public com.integrallis.memory.api.review.ReviewItem resolve(
      MemoryScope scope,
      String itemId,
      com.integrallis.memory.api.review.ReviewResolution.Action action,
      String by,
      com.integrallis.memory.api.provenance.WriteAuthority authority,
      com.integrallis.memory.api.provenance.Trust vouched,
      String reason,
      Instant now) {
    return resolve(scope, itemId, action, by, authority, vouched, java.util.Set.of(), reason, now);
  }

  /**
   * Resolves with roles established by the caller's credential, never roles supplied in a request.
   * Accepting a lower-role candidate requires at least the incumbent author's rank (#464).
   */
  public com.integrallis.memory.api.review.ReviewItem resolve(
      MemoryScope scope,
      String itemId,
      com.integrallis.memory.api.review.ReviewResolution.Action action,
      String by,
      com.integrallis.memory.api.provenance.WriteAuthority authority,
      com.integrallis.memory.api.provenance.Trust vouched,
      java.util.Set<String> resolverRoles,
      String reason,
      Instant now) {
    Objects.requireNonNull(vouched, "vouched");
    Objects.requireNonNull(resolverRoles, "resolverRoles");
    var key = reviewKeyOf(scope, itemId);
    synchronized (writeLock) {
      var item =
          documents
              .get(key)
              .map(MemoryStore::unstamped)
              .map(ReviewItemCodec::decode)
              .orElseThrow(
                  () -> new java.util.NoSuchElementException("no open review item " + itemId));
      if (item.status() != com.integrallis.memory.api.review.ReviewItem.Status.OPEN) {
        // Settled already, by a person or withdrawn by a task revert (#293): say which, so a
        // caller trying to accept a withdrawn candidate learns why it cannot.
        var settled = item.resolution().orElse(null);
        throw new java.util.NoSuchElementException(
            "no open review item "
                + itemId
                + (settled == null
                    ? ""
                    : ": already resolved "
                        + settled.action()
                        + " by "
                        + settled.by()
                        + (settled.reason().isBlank() ? "" : " (" + settled.reason() + ")")));
      }
      if (item.kind() == com.integrallis.memory.api.review.ReviewItem.Kind.PROPOSAL) {
        // A proposal is accepted as a compare-and-set over its basis, or rejected, by
        // ProposalReview; settling the item here would close it without doing either.
        throw new IllegalArgumentException(
            "review "
                + itemId
                + " is a dreamed proposal: resolve it through ProposalReview (Memory.resolve)");
      }
      if (item.kind()
          == com.integrallis.memory.api.review.ReviewItem.Kind.PREDICATE_CONSOLIDATION) {
        // Settling it here would close it without applying or discarding the plan (#54).
        throw new IllegalArgumentException(
            "review "
                + itemId
                + " is a predicate consolidation plan: resolve it through"
                + " resolvePredicateConsolidation (Memory.resolve)");
      }
      var candidate =
          get(scope, item.candidateId())
              .orElseThrow(
                  () ->
                      new java.util.NoSuchElementException(
                          "candidate gone: " + item.candidateId()));
      var staleSource =
          item.kind() == com.integrallis.memory.api.review.ReviewItem.Kind.STALE_SOURCE;
      // A stale-source item's candidate is a current derived record, not a held one (#267): kept,
      // the reviewer vouches for it and the mark goes; dismissed, it is retired.
      var released =
          staleSource
              ? candidate
                  .withoutMetadata(REVIEW_KEY)
                  .withoutMetadata(com.integrallis.memory.api.model.Derivation.STALE_SOURCE_KEY)
              : candidate.withoutMetadata(REVIEW_KEY);
      var cause =
          "review "
              + itemId
              + " "
              + action
              + " by "
              + by
              + (reason == null || reason.isBlank() ? "" : ": " + reason);
      var inferred =
          item.kind() == com.integrallis.memory.api.review.ReviewItem.Kind.INFERRED || staleSource;
      if (inferred
          && action == com.integrallis.memory.api.review.ReviewResolution.Action.KEEP_INCUMBENT) {
        throw new IllegalArgumentException(
            "review " + itemId + " is an inferred record with no incumbent to keep");
      }
      requireMayResolve(scope, item, action, authority, cause, now);
      requireTrustMayResolve(scope, item, candidate, action, authority, vouched, cause, now);
      requireRoleMayResolve(scope, item, candidate, action, authority, resolverRoles, cause, now);
      AdmissionJournal.Outcome outcome;
      String otherId = null;
      MemoryRecord journalled;
      // Accepting an inference releases it: there is no incumbent for it to supersede.
      var effective =
          inferred
                  && action
                      == com.integrallis.memory.api.review.ReviewResolution.Action.ACCEPT_CANDIDATE
              ? com.integrallis.memory.api.review.ReviewResolution.Action.KEEP_BOTH
              : action;
      switch (effective) {
        case ACCEPT_CANDIDATE -> {
          var incumbentId = item.incumbentId().orElseThrow();
          var incumbent =
              get(scope, incumbentId)
                  .orElseThrow(
                      () -> new java.util.NoSuchElementException("incumbent gone: " + incumbentId));
          var claim =
              InvalidationClaim.causedBy(
                  now, InvalidationReason.CONTRADICTED, released.contentHash(), by, now);
          writeWithExistingEmbedding(
              incumbent
                  .withValidity(incumbent.validity().invalidate(claim))
                  .withMetadata(SUPERSEDED_BY_KEY, released.id()));
          journalled = released.withMetadata(SUPERSEDES_KEY, incumbentId);
          writeWithExistingEmbedding(journalled);
          outcome = AdmissionJournal.Outcome.SUPERSEDED;
          otherId = incumbentId;
        }
        case KEEP_INCUMBENT, DISMISS -> {
          var claim = InvalidationClaim.of(now, InvalidationReason.RETRACTED, by, now);
          journalled = released.withValidity(released.validity().invalidate(claim));
          writeWithExistingEmbedding(journalled);
          outcome = AdmissionJournal.Outcome.RETIRED;
        }
        case KEEP_BOTH -> {
          journalled = released;
          writeWithExistingEmbedding(journalled);
          outcome = AdmissionJournal.Outcome.ADMITTED;
        }
        default -> throw new IllegalStateException("unhandled " + action);
      }
      commitIndexes();
      var resolved =
          item.resolvedBy(
              new com.integrallis.memory.api.review.ReviewResolution(
                  action, by, authority, now, reason));
      putReview(key, ReviewItemCodec.encode(resolved));
      var current = journal;
      if (current != null) {
        current.record(
            new AdmissionJournal.Entry(
                    nextSequence(scope),
                    now,
                    scope.segmentKey(),
                    journalled.id(),
                    outcome,
                    java.util.Optional.ofNullable(journalled.metadata().get("subject")),
                    java.util.Optional.ofNullable(journalled.metadata().get("predicate")),
                    java.util.Optional.ofNullable(otherId),
                    cause,
                    java.util.Optional.of(authority))
                .naming(reasonMayName(item, journalled.id(), reason)));
      }
      cascadeRetiredSources();
      return resolved;
    }
  }

  /**
   * Refuses a resolution the scope's write policy (#22) would refuse as an admission: every action
   * writes, so the resolver's authority must be one that may admit here, and accepting a conflict's
   * candidate retires the incumbent, so it must also be one that may supersede. Otherwise a
   * resolution would be the way around the policy that queued the conflict. Journalled REFUSED.
   */
  private void requireMayResolve(
      MemoryScope scope,
      com.integrallis.memory.api.review.ReviewItem item,
      com.integrallis.memory.api.review.ReviewResolution.Action action,
      com.integrallis.memory.api.provenance.WriteAuthority authority,
      String cause,
      Instant now) {
    var policy = writePolicies.forScope(scope);
    var supersedes =
        action == com.integrallis.memory.api.review.ReviewResolution.Action.ACCEPT_CANDIDATE
            && item.kind() == com.integrallis.memory.api.review.ReviewItem.Kind.CONFLICT;
    String refusal = null;
    if (!policy.mayAdmit(authority)) {
      refusal =
          "authority " + authority + " may not write in this scope (" + policy.describe() + ")";
    } else if (supersedes && !policy.maySupersede(authority)) {
      refusal =
          "authority " + authority + " may not supersede in this scope (" + policy.describe() + ")";
    }
    if (refusal != null) {
      journalConsolidation(
          scope,
          item.candidateId(),
          null,
          null,
          AdmissionJournal.Outcome.REFUSED,
          item.incumbentId().orElse(null),
          cause + " refused: " + refusal,
          authority,
          now,
          List.of());
      throw new com.integrallis.memory.api.review.ResolutionRefusedException(refusal);
    }
  }

  /**
   * Refuses accepting a conflict's candidate over an incumbent more trusted than both the candidate
   * and the resolver (#518): the admission trust gate's rule, applied to the resolution that would
   * otherwise be the way around it. Journalled REFUSED, naming both levels.
   */
  private void requireTrustMayResolve(
      MemoryScope scope,
      com.integrallis.memory.api.review.ReviewItem item,
      MemoryRecord candidate,
      com.integrallis.memory.api.review.ReviewResolution.Action action,
      com.integrallis.memory.api.provenance.WriteAuthority authority,
      com.integrallis.memory.api.provenance.Trust vouched,
      String cause,
      Instant now) {
    if (action != com.integrallis.memory.api.review.ReviewResolution.Action.ACCEPT_CANDIDATE
        || item.kind() != com.integrallis.memory.api.review.ReviewItem.Kind.CONFLICT
        || item.incumbentId().isEmpty()) {
      return;
    }
    var incumbent = get(scope, item.incumbentId().get());
    if (incumbent.isEmpty()) {
      return; // the accept path reports a vanished incumbent itself
    }
    var incumbentTrust = com.integrallis.memory.api.provenance.Trust.of(incumbent.get().metadata());
    var candidateTrust = com.integrallis.memory.api.provenance.Trust.of(candidate.metadata());
    var retirer = candidateTrust.atLeast(vouched) ? candidateTrust : vouched;
    if (trustAllowsRetiring(retirer, incumbentTrust)) {
      return;
    }
    var refusal =
        "the incumbent is "
            + incumbentTrust.declared()
            + "; accepting a "
            + candidateTrust.declared()
            + " candidate over it needs a resolver vouching for at least "
            + incumbentTrust.declared()
            + ", and this one vouches for "
            + vouched.declared();
    journalConsolidation(
        scope,
        item.candidateId(),
        null,
        null,
        AdmissionJournal.Outcome.REFUSED,
        item.incumbentId().orElse(null),
        cause + " refused: " + refusal,
        authority,
        now,
        List.of());
    throw new com.integrallis.memory.api.review.ResolutionRefusedException(refusal);
  }

  private static String reviewKeyOf(MemoryScope scope, String itemId) {
    return REVIEW_KEY_PREFIX + scope.segmentKey() + KEY_SEPARATOR + itemId;
  }

  private AdmissionDecision.RoleOutranked roleOutranked(
      MemoryRecord candidate, MemoryRecord incumbent) {
    var ladders = roleLadders;
    var lower = ladders.rank(candidate);
    var higher = ladders.rank(incumbent);
    return lower.isPresent() && higher.isPresent() && lower.getAsInt() > higher.getAsInt()
        ? new AdmissionDecision.RoleOutranked(
            candidate, incumbent.id(), lower.getAsInt(), higher.getAsInt())
        : null;
  }

  private void requireRoleMayResolve(
      MemoryScope scope,
      com.integrallis.memory.api.review.ReviewItem item,
      MemoryRecord candidate,
      com.integrallis.memory.api.review.ReviewResolution.Action action,
      com.integrallis.memory.api.provenance.WriteAuthority authority,
      java.util.Set<String> resolverRoles,
      String cause,
      Instant now) {
    if (action != com.integrallis.memory.api.review.ReviewResolution.Action.ACCEPT_CANDIDATE
        || item.kind() != com.integrallis.memory.api.review.ReviewItem.Kind.CONFLICT
        || item.incumbentId().isEmpty()) return;
    var incumbent = get(scope, item.incumbentId().get());
    if (incumbent.isEmpty()) return;
    var outranked = roleOutranked(candidate, incumbent.get());
    if (outranked == null) return;
    var resolver = roleLadders.rank(scope.tenantId(), resolverRoles);
    if (resolver.isPresent() && resolver.getAsInt() <= outranked.incumbentRank()) return;
    var refusal =
        "role-precedence: accepting this candidate needs resolver rank "
            + outranked.incumbentRank()
            + " or higher (zero is highest)";
    journalConsolidation(
        scope,
        item.candidateId(),
        null,
        null,
        AdmissionJournal.Outcome.REFUSED,
        item.incumbentId().orElse(null),
        cause + " refused: " + refusal,
        authority,
        now,
        List.of());
    throw new com.integrallis.memory.api.review.ResolutionRefusedException(refusal);
  }

  /** Every record in the candidate's segment, decoded. Admission is a segment-local question. */
  private List<MemoryRecord> segmentRecords(MemoryScope scope) {
    var records = new ArrayList<MemoryRecord>();
    for (var key : documents.keysWithPrefix(keyPrefixOf(scope))) {
      documents
          .get(key)
          .map(MemoryStore::unstamped)
          .map(MemoryRecordCodec::decode)
          .ifPresent(records::add);
    }
    return records;
  }

  /** The memory with this identifier within {@code scope}, or empty if none is stored. */
  public Optional<MemoryRecord> get(MemoryScope scope, String id) {
    Objects.requireNonNull(scope, "scope");
    Objects.requireNonNull(id, "id");
    return documents
        .get(keyOf(scope, id))
        .map(MemoryStore::unstamped)
        .map(MemoryRecordCodec::decode);
  }

  /**
   * The {@code k} memories most similar to {@code query} that satisfy {@code filter}, nearest
   * first.
   *
   * <p>Retrieval is an access: every returned memory has its access count and retention strength
   * incremented as of {@code now}. The returned records are the memories <em>as they were</em> —
   * the bookkeeping is a side effect, not part of the answer.
   *
   * @throws IllegalArgumentException if the query's length is not the index's dimension, or {@code
   *     k} is not positive
   */
  public List<MemoryRecord> recall(
      MemoryScope scope, float[] query, int k, MemoryFilter filter, Instant now) {
    Objects.requireNonNull(scope, "scope");
    Objects.requireNonNull(query, "query");
    Objects.requireNonNull(filter, "filter");
    Objects.requireNonNull(now, "now");

    // Isolation is applied here rather than trusted to the caller: a recall that forgot to scope
    // its filter would otherwise read across tenants. It is enforced at the *segment*, so agents
    // sharing a subject read each other's memories; narrowing by agent is an explicit filter.
    // Apply the same default time as hydration before either index spends its hit budget.
    var scoped = candidateFilter(filter, scope, now);
    return hydrateAndTouch(
        scope, semanticCandidates(query, reach(k), scoped), filter, now, true, k);
  }

  /**
   * Whether a hybrid recall may have more than one ranking to fuse: both retrievers, the source
   * layer's channels, the temporal window or the entity boost.
   */
  private boolean fusesRankings() {
    return (settings.semanticEnabled() && settings.lexicalEnabled() && textIndex.isPresent())
        || settings.sourceChannel()
        || settings.temporalWindow()
        || settings.entityBoost();
  }

  /** The hits a recall of {@code window} places ranks: those places and the lookahead (#699). */
  private int reach(int window) {
    return (int) Math.min((long) window + placementWindow(), Integer.MAX_VALUE);
  }

  /**
   * The filter both indexes search with: the caller's, defaulted to "believed now", pinned to the
   * segment, and, unless the caller named the types it wants, without the source layer (#266). A
   * source record is the text facts were extracted from; it is read by id or by naming its type,
   * never surfaced beside the facts it produced.
   */
  private static MemoryFilter candidateFilter(MemoryFilter filter, MemoryScope scope, Instant now) {
    var scoped = filter.validAt(filter.validAt().orElse(now)).inScope(scope.segment());
    return filter.typeIds().isEmpty()
        ? scoped.withoutTypeIds(com.integrallis.memory.api.model.SourceLayer.TYPE_ID)
        : scoped;
  }

  /**
   * Semantic candidates worth ranking — those with an actual similarity to the query. The lexical
   * index already excludes non-matches by construction; the vector index returns everything, so the
   * threshold is applied here.
   */
  private List<ScoredId> semanticCandidates(float[] query, int k, MemoryFilter filter) {
    return index.search(query, k, filter).stream()
        .filter(hit -> hit.score() > settings.similarityFloor())
        .toList();
  }

  /**
   * Whether {@code memory} held at {@code believedAt}, read as known at {@code knownAt} when given:
   * the record was current then and no claim recorded by then had closed it (#293 re-review).
   */
  private static boolean holdsAt(
      MemoryRecord memory, Instant believedAt, Optional<Instant> knownAt) {
    var validity = memory.validity();
    return knownAt
        .map(known -> validity.wasKnownAt(known) && validity.isValidAt(believedAt, known))
        .orElseGet(() -> validity.isValidAt(believedAt));
  }

  /**
   * Loads the records behind a ranked hit list into {@code window} places and, when {@code touch}
   * is set, records that each was read.
   */
  private List<MemoryRecord> hydrateAndTouch(
      MemoryScope scope,
      List<ScoredId> hits,
      MemoryFilter filter,
      Instant now,
      boolean touch,
      int window) {
    return hydrateAndTouch(
        scope, hits, filter, now, touch, window, RecallAccess.ALL, id -> get(scope, id));
  }

  /**
   * Whether a stored record can be served by a recall under {@code filter} at {@code now}: valid at
   * the filter's instant (or now), known at its known-at instant, and not pending review. The one
   * rule a secured window and the #478 deepening share (review of #487).
   */
  private boolean servable(MemoryRecord memory, MemoryFilter filter, Instant now) {
    var believedAt = filter.validAt().orElse(now);
    return holdsAt(memory, believedAt, filter.knownAt())
        && !staleAtRead(memory, believedAt)
        && !"pending".equals(memory.metadata().get(REVIEW_KEY));
  }

  /**
   * Whether {@link #excludeStale} leaves {@code memory} out of a recall believed at {@code
   * believedAt}: its authored {@code stale_after} has come by then (#58). Public so the claim walk
   * applies the same rule (#612).
   */
  public boolean staleAtRead(MemoryRecord memory, Instant believedAt) {
    return excludeStale
        && com.integrallis.memory.api.temporal.StaleAfter.isStaleAt(memory.metadata(), believedAt);
  }

  /**
   * How many of the window's {@code wanted} places the retrieved hits would fill (#478, review of
   * #487): distinct hits the caller may read, {@link #servable}, and admitted by a fresh {@link
   * RecallAccess#admitter}, so a granted owner's records over the cap do not count. At most {@code
   * wanted}.
   */
  private int windowFilled(
      Retrieved retrieved,
      int wanted,
      MemoryFilter filter,
      Instant now,
      RecallAccess access,
      java.util.function.Function<String, Optional<MemoryRecord>> load) {
    var admitter = access.admitter();
    var seen = new java.util.HashSet<String>();
    var filled = 0;
    for (var ranking : retrieved.rankings()) {
      for (var hit : ranking) {
        if (!seen.add(hit.id())) {
          continue;
        }
        var memory = load.apply(hit.id());
        if (memory.isPresent()
            && access.readable(memory.get())
            && servable(memory.get(), filter, now)
            && admitter.test(memory.get())
            && ++filled >= wanted) {
          return filled;
        }
      }
    }
    return filled;
  }

  /**
   * Hydration into {@code window} places, drawn from the first {@code window +} {@link
   * #RECENCY_LOOKAHEAD} hits the caller is admitted to. The hits arrive already limited to what
   * {@link RecallAccess#readable} allows; a current record that {@link RecallAccess#admit} refuses
   * (a granted owner's record over the grant's cap) is skipped without taking a position or being
   * touched, and reported as withheld. Every other hit takes its position as before, including one
   * the validity filters below then drop, so with {@link RecallAccess#ALL} the positions are
   * exactly the hits' own. Place n takes the best-scored record of the first {@code n +
   * RECENCY_LOOKAHEAD} positions not yet placed, or, when the validity filters left none there, the
   * first record not yet placed (#699).
   */
  private List<MemoryRecord> hydrateAndTouch(
      MemoryScope scope,
      List<ScoredId> allHits,
      MemoryFilter filter,
      Instant now,
      boolean touch,
      int window,
      RecallAccess access,
      java.util.function.Function<String, Optional<MemoryRecord>> load) {
    return hydrate(scope, allHits, filter, now, touch, window, window, access, load).head();
  }

  /**
   * What {@link #hydrate} returns: the first {@code head} places of the window, ranked, diversified
   * and (when asked) touched exactly as a window of {@code head} would be; and the window's
   * remaining places, servable at the read's instants, in fused order and untouched (#390's
   * backfill pool).
   */
  private record Hydrated(List<MemoryRecord> head, List<MemoryRecord> backfill) {}

  /**
   * {@link #hydrateAndTouch} over a window of {@code window} places of which only the first {@code
   * head} are ranked and touched; the rest come back as {@link Hydrated#backfill}, so a trust quota
   * can refill a slot without the deeper window changing the order of the first {@code head}
   * (review of #691).
   */
  private Hydrated hydrate(
      MemoryScope scope,
      List<ScoredId> allHits,
      MemoryFilter filter,
      Instant now,
      boolean touch,
      int window,
      int head,
      RecallAccess access,
      java.util.function.Function<String, Optional<MemoryRecord>> load) {
    var reach = reach(window);
    var hits = new ArrayList<ScoredId>(Math.min(reach, allHits.size()));
    // Each admitted hit's position among every hit the window met, the cap's refusals included.
    var metAt = new ArrayList<Integer>(Math.min(reach, allHits.size()));
    record Refused(ScoredId hit, MemoryRecord memory, int position) {}
    // What the grant's cap refused. Reported as withheld only when it would have been placed had
    // the cap allowed it (review of #719): a refusal in the lookahead that would not have reached
    // a place is no record kept from the caller.
    var overCap = new ArrayList<Refused>();
    for (var hit : allHits) {
      if (hits.size() >= reach) {
        break;
      }
      if (access != RecallAccess.ALL) {
        // A secured window holds only what the caller is served (review of #487): a record that
        // is gone, not current, not yet known or pending review takes no place, by the same rule
        // the deepening counts with (servable), and one admit refuses is set aside above.
        var memory = load.apply(hit.id()).filter(found -> servable(found, filter, now));
        if (memory.isEmpty()) {
          continue;
        }
        if (!access.admit(memory.get())) {
          overCap.add(new Refused(hit, memory.get(), hits.size() + overCap.size()));
          continue;
        }
      }
      metAt.add(hits.size() + overCap.size());
      hits.add(hit);
    }
    var headHits = hits.subList(0, Math.min(reach(head), hits.size()));

    // Recall answers with what is currently believed: a memory retired by claim — expired,
    // contradicted, superseded — stops surfacing the moment its claim lands, unless the caller
    // explicitly asks for another instant, which is the bi-temporal time-travel query.
    var believedAt = filter.validAt().orElse(now);
    // The OTHER temporal axis, and until 2026-09-07 it was declared and ignored. `validAt` asks
    // what was TRUE at an instant; `knownAt` asks what the system KNEW at one. They differ exactly
    // where an audit lives: a fact can have been true all along and only recorded on Tuesday, and
    // "why did the agent not know this on Monday" is answerable only by the second question.
    //
    // MemoryFilter has carried `knownAt` since it was written and nothing consulted it, so a
    // caller could set it and receive a confident answer to a question it had not asked. That is
    // the same defect class as a stage that never runs, and it is why this is filtered here rather
    // than left to a caller to remember.
    var knownAt = filter.knownAt();

    var ranked = new ArrayList<RankedHit>(headHits.size());
    for (var position = 0; position < headHits.size(); position++) {
      var hit = headHits.get(position);
      var at = position;
      get(scope, hit.id())
          .filter(memory -> holdsAt(memory, believedAt, knownAt))
          .filter(memory -> !staleAtRead(memory, believedAt))
          .filter(memory -> !"pending".equals(memory.metadata().get(REVIEW_KEY)))
          .ifPresent(
              memory -> {
                ranked.add(new RankedHit(memory, at, hit.score()));
              });
    }
    var order = placeByLookahead(ranked, head, now);
    if (!overCap.isEmpty()) {
      // The same placement over every hit the window met, as though the cap allowed all of them:
      // a refusal that takes a place there is a record the cap kept from this page.
      var met = new ArrayList<RankedHit>(ranked.size() + overCap.size());
      for (var r : ranked) {
        met.add(new RankedHit(r.memory(), metAt.get(r.position()), r.raw()));
      }
      for (var refused : overCap) {
        met.add(new RankedHit(refused.memory(), refused.position(), refused.hit().score()));
      }
      met.sort(Comparator.comparingInt(RankedHit::position));
      var wouldPlace = new java.util.HashSet<String>();
      placeByLookahead(met, head, now).forEach(r -> wouldPlace.add(r.id()));
      for (var refused : overCap) {
        if (!wouldPlace.contains(refused.memory().id())) {
          continue;
        }
        access.withheld(refused.memory());
        var trace = access.trace();
        if (trace != null) {
          trace.exclude(
              refused.hit().id(),
              com.integrallis.memory.api.query.RecallManifest.Rule.BUDGET,
              "over the grant's cap");
        }
      }
    }

    List<MemoryRecord> recalled = order;
    if (settings.diversityEnabled()) {
      recalled = diversify(recalled);
    }
    if (touch && !recalled.isEmpty()) {
      // Only the write-back is locked, never the ranking above (#338): it must not interleave with
      // an erasure, or it writes the erased records back after the certificate.
      synchronized (writeLock) {
        recalled.forEach(memory -> touch(memory, now));
        commitIndexes();
      }
    }
    var selected =
        recalled.stream().map(MemoryRecord::id).collect(java.util.stream.Collectors.toSet());
    var backfill = new ArrayList<MemoryRecord>();
    for (var hit : hits) {
      if (selected.contains(hit.id())) {
        continue;
      }
      get(scope, hit.id())
          .filter(memory -> holdsAt(memory, believedAt, knownAt))
          .filter(memory -> !staleAtRead(memory, believedAt))
          .filter(memory -> !"pending".equals(memory.metadata().get(REVIEW_KEY)))
          .ifPresent(backfill::add);
    }
    return new Hydrated(recalled, List.copyOf(backfill));
  }

  /** Whether recall blends relevance with recency or importance. */
  private boolean blends() {
    return settings.recencyEnabled() || settings.importanceWeight() > 0.0;
  }

  /**
   * The window each place is chosen from: the recency lookahead when a blend applies, otherwise the
   * fused-score re-rank's own window (#844), so with no blend the lookahead changes nothing.
   */
  private int placementWindow() {
    return blends() ? recencyLookahead : settings.fusedRerankWindow();
  }

  /** A hydrated hit in retrieval order, before recency and importance are blended. */
  private record RankedHit(MemoryRecord memory, int position, double raw) {}

  /**
   * Fills each place from its lookahead (#699), normalizing scores by only the hits reached at that
   * place. A larger recall may discover a higher fused score later; using that future maximum for
   * earlier places changes the recency blend and breaks pagination. The waiting list holds at most
   * the lookahead plus one, so re-scoring it when the scale grows is bounded. Already placed hits
   * remain part of the running normalization maximum.
   */
  private List<MemoryRecord> placeByLookahead(
      List<RankedHit> inPositionOrder, int window, Instant now) {
    // With no blend, scoreOf is the normalised fused score: this is the fused-score re-rank (#844)
    // over its own window; with a blend, the blended score over the recency lookahead.
    return blends()
        ? placeWithin(inPositionOrder, window, recencyLookahead, now)
        : rerankByFusedScore(inPositionOrder, window);
  }

  /**
   * The fused-score re-rank (#844): place n is the best fused score among the first {@code n +}
   * {@link RetrievalSettings#fusedRerankWindow()} positions not yet placed, ties by id; a window of
   * 0 leaves fused place order. The same construction as the blend's placement, with relevance
   * alone as the key, so results are those recall gave before the step was named (pinned by {@code
   * FusedScoreRerankTest}).
   */
  private List<MemoryRecord> rerankByFusedScore(List<RankedHit> inPositionOrder, int window) {
    return placeWithin(inPositionOrder, window, settings.fusedRerankWindow(), null);
  }

  /**
   * Places {@code window} records, each the best-scored of the hits whose position is below {@code
   * places + 1 + lookahead} and not yet placed; the score is {@link #scoreOf} at {@code now} of the
   * relevance normalised by the hits reached so far, or that relevance alone when {@code now} is
   * {@code null}.
   */
  private List<MemoryRecord> placeWithin(
      List<RankedHit> inPositionOrder, int window, int lookahead, Instant now) {
    var waiting = new ArrayList<RankedHit>(lookahead + 1);
    var placed = new ArrayList<MemoryRecord>(Math.min(window, inPositionOrder.size()));
    var next = 0;
    double maxScore = 0.0;
    while (placed.size() < window && (next < inPositionOrder.size() || !waiting.isEmpty())) {
      var bound = (long) placed.size() + 1 + lookahead;
      while (next < inPositionOrder.size() && inPositionOrder.get(next).position() < bound) {
        var hit = inPositionOrder.get(next++);
        waiting.add(hit);
        maxScore = Math.max(maxScore, hit.raw());
      }
      if (waiting.isEmpty()) {
        var hit = inPositionOrder.get(next++);
        waiting.add(hit);
        maxScore = Math.max(maxScore, hit.raw());
      }
      var scale = maxScore;
      var better =
          Comparator.comparingDouble(
                  (RankedHit hit) -> {
                    var relevance = scale > 0.0 ? hit.raw() / scale : hit.raw();
                    return now == null ? relevance : scoreOf(relevance, hit.memory(), now);
                  })
              .reversed()
              .thenComparing(hit -> hit.memory().id());
      var best = waiting.stream().min(better).orElseThrow();
      waiting.remove(best);
      placed.add(best.memory());
    }
    return placed;
  }

  /**
   * The {@code k} memories best matching a query given both its text and its embedding, drawn from
   * {@code scope}'s segment.
   *
   * <p>The two retrievers answer different questions. The embedding finds memories that mean
   * something similar; the text finds memories containing the exact tokens — an identifier, a code,
   * a name — that an embedding blurs away. Their results are fused by rank rather than score,
   * because a cosine similarity and a BM25 score are not on a comparable scale, so a memory both
   * retrievers rank well outranks one that a single retriever is confident about.
   *
   * <p>Falls back to semantic-only retrieval when the store was built without a lexical index.
   *
   * @throws IllegalArgumentException if the embedding's length is not the index's dimension, or
   *     {@code k} is not positive
   */
  public List<MemoryRecord> recall(
      MemoryScope scope,
      String queryText,
      float[] queryEmbedding,
      int k,
      MemoryFilter filter,
      Instant now) {
    return recall(scope, queryText, queryEmbedding, k, filter, now, true);
  }

  /**
   * Hybrid recall as {@link #recall(MemoryScope, String, float[], int, MemoryFilter, Instant)},
   * with the access-time write-back chosen by the caller (#128).
   *
   * <p>With {@code touch} false this is a read and nothing else: no access count, no last-access
   * time and no index commit, so the store after the call is byte-for-byte the store before it.
   * Write-back perturbs later rankings (a sweep of queries partly measured its own order), so a
   * caller comparing recall results across time or configuration must not touch.
   *
   * @param touch whether each returned memory records the read
   */
  public List<MemoryRecord> recall(
      MemoryScope scope,
      String queryText,
      float[] queryEmbedding,
      int k,
      MemoryFilter filter,
      Instant now,
      boolean touch) {
    return recall(scope, queryText, queryEmbedding, k, filter, now, touch, RecallAccess.ALL);
  }

  /**
   * Every retriever's ranking for one recall, the channel each came from ({@link RecallTrace}'s
   * names), whether any came back with all it was asked, and the question's time window when the
   * temporal channel read one.
   */
  private record Retrieved(
      List<List<ScoredId>> rankings,
      List<String> channels,
      boolean saturated,
      Optional<com.integrallis.memory.core.retrieval.TimeWindowParser.Window> window) {}

  /**
   * Runs each enabled retriever at depth {@code candidates}: the semantic and lexical channels,
   * then, when on, the source layer's (#266). Empty lexical rankings are left out, as fusing them
   * would only change the score scale. {@code saturated} is whether any retriever returned exactly
   * {@code candidates} hits, so a deeper fetch could find more (#478).
   */
  private Retrieved retrieve(
      MemoryScope scope,
      String queryText,
      float[] queryEmbedding,
      MemoryFilter filter,
      MemoryFilter scoped,
      int candidates,
      Instant now,
      RecallAccess access) {
    var rankings = new ArrayList<List<ScoredId>>(2);
    var channels = new ArrayList<String>(2);
    var saturated = new boolean[1];
    java.util.function.BiConsumer<String, List<ScoredId>> add =
        (channel, hits) -> {
          saturated[0] |= hits.size() >= candidates;
          if (!hits.isEmpty()) {
            rankings.add(hits);
            channels.add(channel);
          }
        };
    if (settings.semanticEnabled()) {
      var hits = semanticCandidates(queryEmbedding, candidates, scoped);
      saturated[0] |= hits.size() >= candidates;
      rankings.add(hits);
      channels.add("semantic");
    }
    if (settings.lexicalEnabled()) {
      textIndex.ifPresent(
          text -> add.accept("lexical", text.search(queryText, candidates, scoped)));
    }
    // #266: the source layer as its own retriever, fused like the others and appended after them
    // so the first ranking stays the semantic channel the difficulty gate reads. Naming the type
    // lifts the default exclusion. Only when the caller named no types: a caller who asked for
    // particular types gets those and nothing else.
    if (settings.sourceChannel() && filter.typeIds().isEmpty()) {
      var sources = scoped.withTypeIds(com.integrallis.memory.api.model.SourceLayer.TYPE_ID);
      if (settings.semanticEnabled()) {
        add.accept("source-semantic", semanticCandidates(queryEmbedding, candidates, sources));
      }
      if (settings.lexicalEnabled()) {
        textIndex.ifPresent(
            text -> add.accept("source-lexical", text.search(queryText, candidates, sources)));
      }
    }
    // #68 and #71: two further rankings, appended after the others, each read from the segment's
    // records the recall may serve. Neither changes a saturation verdict: they do not page.
    Optional<com.integrallis.memory.core.retrieval.TimeWindowParser.Window> window =
        Optional.empty();
    if (settings.temporalWindow() || settings.entityBoost()) {
      var eligible = new ArrayList<MemoryRecord>();
      var window0 =
          settings.temporalWindow()
              ? com.integrallis.memory.core.retrieval.TimeWindowParser.parse(
                  queryText, filter.validAt().orElse(now))
              : Optional.<com.integrallis.memory.core.retrieval.TimeWindowParser.Window>empty();
      for (var memory : segmentRecords(scope)) {
        // Only what the caller may read: an entity's spread (n) or a window's ranking must not
        // count another agent's private records, or a score would reveal they exist.
        if (scoped.matches(memory)
            && access.readable(memory)
            && servable(memory, filter, now)
            && (filter.knownAt().isPresent() || memory.validity().isCurrentRecord())) {
          eligible.add(memory);
        }
      }
      // A grant's cap bounds these channels as it bounds what recall serves (review of #603): a
      // granted owner's records beyond the cap neither count toward an entity's spread nor take a
      // place in the window's ranking. A fresh admitter, so no cap a served record spends is
      // spent here; it is asked most recent event first, then by id, so the same records pass on
      // every recall.
      eligible.sort(
          Comparator.comparing(
                  (MemoryRecord memory) -> memory.validity().validFrom(), Comparator.reverseOrder())
              .thenComparing(MemoryRecord::id));
      eligible.removeIf(access.admitter().negate());
      if (window0.isPresent()) {
        window = window0;
        var inside = window0.get();
        var ranked = temporalRanking(eligible, inside, queryEmbedding, candidates);
        if (!ranked.isEmpty()) {
          rankings.add(ranked);
          channels.add("temporalWindow");
        }
      }
      if (settings.entityBoost()) {
        var boosted =
            com.integrallis.memory.core.retrieval.EntityIndex.of(eligible)
                .boost(queryText, candidates);
        if (!boosted.isEmpty()) {
          rankings.add(boosted);
          channels.add("entity");
        }
      }
    }
    return new Retrieved(List.copyOf(rankings), List.copyOf(channels), saturated[0], window);
  }

  /**
   * The temporal channel's ranking (#68): the memories that happened inside {@code window}, best
   * first by cosine similarity to the query when the semantic channel runs (otherwise every score
   * is 0), then latest event time, then id. At most {@code candidates}.
   */
  private List<ScoredId> temporalRanking(
      List<MemoryRecord> eligible,
      com.integrallis.memory.core.retrieval.TimeWindowParser.Window window,
      float[] queryEmbedding,
      int candidates) {
    record Dated(MemoryRecord memory, float score) {}
    var dated = new ArrayList<Dated>();
    for (var memory : eligible) {
      if (!window.covers(memory.validity())) {
        continue;
      }
      var score =
          settings.semanticEnabled()
              ? index
                  .vectorOf(memory.scope(), memory.id())
                  .map(vector -> cosine(queryEmbedding, vector))
                  .filter(Double::isFinite) // a zero vector or a length mismatch: no similarity
                  .map(Double::floatValue)
                  .orElse(0.0f)
              : 0.0f;
      dated.add(new Dated(memory, score));
    }
    return dated.stream()
        .sorted(
            Comparator.comparingDouble((Dated d) -> d.score())
                .reversed()
                .thenComparing(
                    (Dated d) -> d.memory().validity().validFrom(), Comparator.reverseOrder())
                .thenComparing(d -> d.memory().id()))
        .limit(candidates)
        .map(d -> new ScoredId(d.memory().id(), d.score()))
        .toList();
  }

  /**
   * What a recall may serve its caller (PR #451 reviews), given by a secured store. A record that
   * is not {@link #readable} takes no part in the recall at all: it is removed from each channel's
   * ranking before fusion, so it contributes neither rank nor score; it never reaches the window,
   * the reranker, the difficulty gate or the claim walk; and it is never touched.
   */
  public interface RecallAccess {

    /** Every record is served: the behaviour of a recall nobody secures. */
    RecallAccess ALL = record -> true;

    /** Whether the caller may read this record at all. Must not depend on call order. */
    boolean readable(MemoryRecord record);

    /**
     * Whether a readable, current record takes a place in the result; called once per record in
     * served order, so it may enforce a count (a grant's cap). Refused records are reported to
     * {@link #withheld} and neither take a place nor are touched. The claim walk asks the same
     * question, after the served records, for each claim a chain would narrate, so served and
     * narrated records share one count.
     */
    default boolean admit(MemoryRecord record) {
      return true;
    }

    /**
     * A fresh, side-effect-free copy of {@link #admit}'s rule with its own counts (review of #487):
     * the #478 deepening asks it how many places the hits would fill without spending the caps
     * {@link #admit} enforces. Must agree with {@link #admit} given the same records in order.
     */
    default java.util.function.Predicate<MemoryRecord> admitter() {
      return record -> true;
    }

    /**
     * {@code filter} narrowed by what the caller may read that an index can evaluate (#478): the
     * agent owners an isolated agent may be served ({@link MemoryFilter#ownedByAnyOf}). Used only
     * when the first window comes back short, so a recall whose window fills ranks as before.
     */
    default MemoryFilter narrow(MemoryFilter filter) {
      return filter;
    }

    /**
     * A record withheld from the caller's result: an unreadable one that held one of the first
     * {@code k} positions of the fused order before unreadable records were removed (so it would
     * have been served had the caller been allowed to read it), or one {@link #admit} refused.
     * Unreadable records ranked below those positions are not reported: they were never going to be
     * in the result.
     */
    default void withheld(MemoryRecord record) {}

    /**
     * A record a claim walk admitted and will serve, as itself or inside a narration (PR #451 final
     * check), so a secured caller can journal a grant spent by the walk whichever way the expansion
     * is rendered.
     */
    default void walked(MemoryRecord record) {}

    /**
     * Where the recall records why each candidate it did not serve was left out (#519), or null
     * when nobody asked: the classification is one more pass over the candidates, paid only then.
     */
    default RecallTrace trace() {
      return null;
    }
  }

  /**
   * Hybrid recall as {@link #recall(MemoryScope, String, float[], int, MemoryFilter, Instant,
   * boolean)}, told which records the caller will actually be served. The difficulty gate (#289)
   * decides only from those: a record the caller cannot read (another agent's private memory, one
   * the evaluator denies) must not decide whether the caller's recall is reranked, or whether the
   * reranker ran would reveal that such a record exists. Unserved records are also skipped before
   * the result is cut to size and before the reranker sees it, so the caller gets up to {@code k}
   * records it may read even when unreadable ones rank above them; the caller still applies its own
   * read filter afterwards.
   *
   * @param access what the caller may be served; see {@link RecallAccess}
   */
  public List<MemoryRecord> recall(
      MemoryScope scope,
      String queryText,
      float[] queryEmbedding,
      int k,
      MemoryFilter filter,
      Instant now,
      boolean touch,
      RecallAccess access) {
    return recall(scope, queryText, queryEmbedding, k, filter, now, touch, access, true);
  }

  /** Ranked single-segment stage, before a coordinated cross-segment graph expansion. */
  public List<MemoryRecord> recallRanked(
      MemoryScope scope,
      String queryText,
      float[] queryEmbedding,
      int k,
      MemoryFilter filter,
      Instant now,
      boolean touch,
      RecallAccess access) {
    return recall(scope, queryText, queryEmbedding, k, filter, now, touch, access, false);
  }

  private List<MemoryRecord> recall(
      MemoryScope scope,
      String queryText,
      float[] queryEmbedding,
      int k,
      MemoryFilter filter,
      Instant now,
      boolean touch,
      RecallAccess access,
      boolean expand) {
    Objects.requireNonNull(access, "access");
    Objects.requireNonNull(scope, "scope");
    Objects.requireNonNull(queryText, "queryText");
    Objects.requireNonNull(queryEmbedding, "queryEmbedding");
    Objects.requireNonNull(filter, "filter");
    Objects.requireNonNull(now, "now");
    if (k <= 0) {
      throw new IllegalArgumentException("k must be positive: " + k);
    }
    // Apply the same default time as hydration before either index spends its hit budget.
    var scoped = candidateFilter(filter, scope, now);
    // Callers legitimately pass huge k to mean "everything"; k * overFetch must saturate, not
    // overflow into a negative candidate count that silently returns nothing (found live when a
    // list-all through search produced an empty explorer).
    // With a reranker, each retriever fetches at least what the rerank stage asks for (#221);
    // otherwise a rerank over-fetch above overFetch was silently capped at it.
    var perResult =
        reranker.isPresent()
            ? Math.max(settings.overFetch(), rerankOverFetch)
            : settings.overFetch();
    var wanted = reranker.isPresent() ? k * rerankOverFetch : k;
    var perK = (int) Math.min((long) k * perResult, Integer.MAX_VALUE);
    // Each retriever reaches at least the hits hydration places from (#699), so a small k still
    // sees the lookahead below it. With more than one ranking to fuse, fused place n reads the
    // first n x perResult entries of each (fuseByPlace), so each retriever reaches that for every
    // place hydration may use. Only the first window grows: the deepening cap below stays a
    // multiple of k x perResult.
    var candidates =
        fusesRankings()
            ? (int) Math.min((long) reach(wanted) * perResult, Integer.MAX_VALUE)
            : Math.max(perK, reach(wanted));
    var quotaOn = settings.trustQuota() < 1.0;
    var window = quotaOn ? Math.max(wanted, candidates) : wanted;
    // One decode per record per recall (review of #487): every round, the window and hydration
    // read the same records.
    var loaded = new java.util.HashMap<String, Optional<MemoryRecord>>();
    java.util.function.Function<String, Optional<MemoryRecord>> load =
        id -> loaded.computeIfAbsent(id, key -> get(scope, key));
    java.util.function.Predicate<String> mayRead =
        id -> load.apply(id).map(access::readable).orElse(true);
    var retrieved =
        retrieve(scope, queryText, queryEmbedding, filter, scoped, candidates, now, access);
    // One retriever needs no fusion, and fusing a single ranking would only add a rounding step.
    // The whole fused order is kept, and the cut to `wanted` happens at hydration after records the
    // caller will not be served are skipped (PR #451 review): cutting first let another agent's
    // private memories fill the window, so the reranker saw them and security then left the caller
    // with fewer than k although k readable memories matched. Fusion sorts before it truncates, so
    // the first `wanted` of the full order are the ones a cut to `wanted` returned.
    if (access != RecallAccess.ALL && !retrieved.rankings().isEmpty()) {
      // Unreadable records leave every channel before fusion (PR #451 re-review), so they shape
      // neither rank nor score of what the caller is served. First, the ones that would have held
      // one of the k result positions of the first window are reported as withheld, which is what
      // the access-denied journal line means.
      var first = retrieved.rankings();
      var unfiltered = first.size() == 1 ? first.getFirst() : fusion.fuse(first, k);
      for (var i = 0; i < Math.min(k, unfiltered.size()); i++) {
        var id = unfiltered.get(i).id();
        if (!mayRead.test(id)) {
          load.apply(id).ifPresent(access::withheld);
        }
      }
    }
    // #478: each retriever fetches `candidates` hits, and those the caller is not served are
    // skipped below. When they fill a retriever's whole window (another agent's private records,
    // records held for clearance, pending ones, a granted owner's beyond the cap), fewer than
    // `wanted` remain although more exist further down. Then the caller's own narrowing travels
    // into the indexes as a filter (RecallAccess.narrow: the agent owners it may read), and what
    // cannot travel is fetched at twice the depth while a retriever came back full and the window
    // is still short, up to recallDeepening times the first depth. A recall that stops at that cap
    // returns what it found and is counted (recallDeepeningCapped). When the first window is full,
    // nothing is fetched again, so a recall nobody's access narrows ranks exactly as before.
    if (access != RecallAccess.ALL
        && retrieved.saturated()
        && windowFilled(retrieved, wanted, filter, now, access, load) < wanted) {
      var narrowed = access.narrow(scoped);
      // The cap is recallDeepening times k x perResult, as before #699; never below the first
      // window, so a cap of 1 still never deepens.
      var limit =
          (int)
              Math.max(
                  candidates,
                  Math.min((long) perK * Math.max(1, recallDeepening), Integer.MAX_VALUE));
      var depth = candidates;
      // Searched again at the same depth only when the narrowing excludes a hit the first window
      // held; otherwise it would return the same hits (re-review of #487).
      var first = retrieved;
      if (!narrowed.equals(scoped)
          && first.rankings().stream()
              .flatMap(List::stream)
              .map(hit -> load.apply(hit.id()))
              .flatMap(Optional::stream)
              .anyMatch(memory -> !narrowed.matches(memory))) {
        retrieved =
            retrieve(scope, queryText, queryEmbedding, filter, narrowed, depth, now, access);
      }
      while (retrieved.saturated()
          && windowFilled(retrieved, wanted, filter, now, access, load) < wanted) {
        if (depth >= limit) {
          recallDeepeningCapped.incrementAndGet();
          break;
        }
        depth = (int) Math.min(2L * depth, limit);
        retrieved =
            retrieve(scope, queryText, queryEmbedding, filter, narrowed, depth, now, access);
      }
    }
    var rankings = new ArrayList<List<ScoredId>>(retrieved.rankings());
    if (access != RecallAccess.ALL) {
      rankings.replaceAll(
          ranking -> ranking.stream().filter(hit -> mayRead.test(hit.id())).toList());
    }
    var pool = Math.max(1, rankings.stream().mapToInt(List::size).sum());
    List<ScoredId> fused;
    if (rankings.size() == 1) {
      fused = rankings.getFirst();
    } else if (fusion instanceof AdaptiveFusion adaptive) {
      // #12: counted, never kept: the gate's per-query scores belong to the caller who recalled,
      // and /config is store-global (review of #600).
      var gate = AdaptiveFusion.gate(rankings);
      adaptiveGates.record(gate);
      fused = adaptive.fuse(rankings, pool, gate);
    } else if (fusion instanceof ReciprocalRankFusion byRank) {
      // Place by place (#699), so the fused order does not depend on how deep k made each
      // retriever fetch: pages of one search partition one order.
      fused = byRank.fuseByPlace(rankings, perResult);
    } else {
      fused = fusion.fuse(rankings, pool);
    }
    // #71's explain: each channel's ranking as it entered fusion, after unreadable records left
    // it, and the fused order, on the trace a caller asked for (the one #519's manifest uses).
    var signals = access.trace();
    if (signals != null) {
      signals.rankings(retrieved.channels(), rankings);
      signals.fused(fused);
      retrieved.window().ifPresent(signals::window);
    }
    var hydrated =
        hydrate(scope, fused, filter, now, touch && !quotaOn, window, wanted, access, load);
    var recalled = hydrated.head();

    // #391: Intent gate. Classify the query before the precision stage; the only routing it does
    // is skipping rerank. It never changes expansion depth: graphHops means the same thing with
    // the gate on or off, so an operator's 0 stays 0 for an entity query too.
    var skipRerankByIntent =
        intentClassifier != null && intentClassifier.classify(queryText).skipsRerank();

    // Where each ordering below cuts the list: at k; with the quota on, the whole ordering is kept,
    // and its places below k join the quota's backfill pool.
    var cut = quotaOn ? Integer.MAX_VALUE : k;
    List<MemoryRecord> ranked;
    if (reranker.isEmpty() || recalled.size() <= 1) {
      ranked = recalled;
    } else {
      // Difficulty gate (#289): when first-stage semantic retrieval is already confident
      // (max raw cosine score at or above threshold), skip the precision stage entirely.
      // This is a fast path on queries with near-identical embedding matches; the reranker
      // cannot improve on certainty. A threshold of 0 or below disables the gate.
      var threshold = settings.difficultyGateThreshold();
      if (threshold > 0.0f && settings.semanticEnabled() && !rankings.isEmpty()) {
        // The best semantic score among the records this recall serves: hydration has already
        // dropped what recall never returns (held for review, expired, filtered) and what the
        // caller may not read (`served`). Raw index hits are not evidence of confidence in a
        // result list that does not contain them (PR #451 review).
        var semanticScores = new java.util.HashMap<String, Float>();
        for (var hit : rankings.getFirst()) {
          semanticScores.merge(hit.id(), hit.score(), Math::max);
        }
        float maxSemantic = 0.0f;
        for (var memory : recalled) {
          var score = semanticScores.get(memory.id());
          if (score != null && score > maxSemantic) {
            maxSemantic = score;
          }
        }
        if (maxSemantic >= threshold) {
          rerankSkippedByGate.incrementAndGet();
          ranked = recalled.size() <= cut ? recalled : List.copyOf(recalled.subList(0, cut));
        } else if (skipRerankByIntent) {
          // #391: Intent gate override — temporal and contradiction queries skip rerank.
          rerankSkippedByIntent.incrementAndGet();
          ranked = recalled.size() <= cut ? recalled : List.copyOf(recalled.subList(0, cut));
        } else {
          // The precision stage: the reranker orders the survivors, and only its top k return.
          rerankRuns.incrementAndGet();
          var order =
              reranker
                  .get()
                  .rerank(queryText, recalled.stream().map(MemoryRecord::content).toList());
          var reranked = new ArrayList<MemoryRecord>(Math.min(cut, order.size()));
          var seen = new java.util.HashSet<Integer>();
          for (var position : order) {
            if (position == null
                || position < 0
                || position >= recalled.size()
                || !seen.add(position)) {
              continue; // a model inventing or repeating indices must not corrupt results
            }
            reranked.add(recalled.get(position));
            if (reranked.size() == cut) {
              break;
            }
          }
          // A reranker that dropped valid candidates still owes the caller k where k exist.
          for (var memory : recalled) {
            if (reranked.size() == cut) {
              break;
            }
            if (!reranked.contains(memory)) {
              reranked.add(memory);
            }
          }
          ranked = List.copyOf(reranked);
        }
      } else if (skipRerankByIntent) {
        rerankSkippedByIntent.incrementAndGet();
        ranked = recalled.size() <= cut ? recalled : List.copyOf(recalled.subList(0, cut));
      } else {
        // The precision stage: the reranker orders the survivors, and only its top k return.
        rerankRuns.incrementAndGet();
        var order =
            reranker.get().rerank(queryText, recalled.stream().map(MemoryRecord::content).toList());
        var reranked = new ArrayList<MemoryRecord>(Math.min(cut, order.size()));
        var seen = new java.util.HashSet<Integer>();
        for (var position : order) {
          if (position == null
              || position < 0
              || position >= recalled.size()
              || !seen.add(position)) {
            continue; // a model inventing or repeating indices must not corrupt results
          }
          reranked.add(recalled.get(position));
          if (reranked.size() == cut) {
            break;
          }
        }
        // A reranker that dropped valid candidates still owes the caller k where k exist.
        for (var memory : recalled) {
          if (reranked.size() == cut) {
            break;
          }
          if (!reranked.contains(memory)) {
            reranked.add(memory);
          }
        }
        ranked = List.copyOf(reranked);
      }
    }

    // #390: Trust occupancy quota — cap the fraction of untrusted content in retrieved results.
    var trustQuota = settings.trustQuota();
    var trace = access.trace();
    if (quotaOn) {
      // The k places the quota-off recall returns, then the pool below them: the ordering's own
      // places past k (a reranker's or a gate's order), then the window's unranked remainder.
      var top = ranked.size() <= k ? ranked : List.copyOf(ranked.subList(0, k));
      var refill = new ArrayList<MemoryRecord>(ranked.subList(top.size(), ranked.size()));
      for (var memory : hydrated.backfill()) {
        if (!refill.contains(memory) && !top.contains(memory)) {
          refill.add(memory);
        }
      }
      var beforeQuota = top;
      var candidatesForQuota = new ArrayList<MemoryRecord>(top);
      candidatesForQuota.addAll(refill);
      ranked =
          com.integrallis.memory.core.retrieval.TrustQuota.apply(
              candidatesForQuota, top.size(), trustQuota);
      if (touch && !ranked.isEmpty()) {
        // The read is recorded on what is returned, never on an over-fetched record the quota or
        // the cut to k left out (#390). Locked as hydration's write-back is (#338).
        var returned = ranked;
        synchronized (writeLock) {
          returned.forEach(memory -> touch(memory, now));
          commitIndexes();
        }
      }
      if (trace != null) {
        var kept = new java.util.HashSet<String>();
        ranked.forEach(memory -> kept.add(memory.id()));
        // An untrusted record the quota-off recall would have returned, and this one does not.
        for (var memory : beforeQuota) {
          if (!kept.contains(memory.id())
              && com.integrallis.memory.api.provenance.Trust.of(memory.metadata())
                  == com.integrallis.memory.api.provenance.Trust.UNTRUSTED) {
            trace.exclude(
                memory.id(),
                com.integrallis.memory.api.query.RecallManifest.Rule.BUDGET,
                "over the trust quota of " + trustQuota);
          }
        }
      }
    }

    // The walk believes at the recall's valid-time instant, as the recall itself does (#612): a
    // claim not yet stale then, or not yet superseded, is an edge in a recall as of then.
    var result =
        expandAlongClaims(
            List.of(scope),
            queryText,
            ranked,
            k,
            filter.validAt().orElse(now),
            expand ? settings.graphHops() : 0,
            access,
            settings.narrateExpansion());
    if (trace != null) {
      traceCandidates(trace, retrieved, result, k, filter, now, access, load);
    }
    return result;
  }

  /**
   * Records, for the manifest (#519), why each candidate a retriever returned and the recall did
   * not serve was left out, unless a stage recorded it already: a record the store no longer holds
   * is skipped (neither named nor counted), one the caller may not read is counted, one not current
   * as read is {@code LIFECYCLE}, and every other was ranked below the cut, {@code BUDGET}.
   */
  private static void traceCandidates(
      RecallTrace trace,
      Retrieved retrieved,
      List<MemoryRecord> result,
      int k,
      MemoryFilter filter,
      Instant now,
      RecallAccess access,
      java.util.function.Function<String, Optional<MemoryRecord>> load) {
    var served = new java.util.HashSet<String>();
    result.forEach(memory -> served.add(memory.id()));
    var believedAt = filter.validAt().orElse(now);
    var knownAt = filter.knownAt();
    var seen = new java.util.HashSet<String>();
    for (var ranking : retrieved.rankings()) {
      for (var hit : ranking) {
        var id = hit.id();
        if (!seen.add(id) || served.contains(id) || trace.accounted(id)) {
          continue;
        }
        var found = load.apply(id);
        if (found.isEmpty()) {
          continue;
        }
        var memory = found.get();
        if (!access.readable(memory)) {
          trace.unreadable(id);
        } else if (knownAt.isPresent() && !memory.validity().wasKnownAt(knownAt.get())) {
          trace.exclude(
              id,
              com.integrallis.memory.api.query.RecallManifest.Rule.LIFECYCLE,
              "not yet recorded at knownAt " + knownAt.get());
        } else if (!holdsAt(memory, believedAt, knownAt)) {
          trace.exclude(
              id,
              com.integrallis.memory.api.query.RecallManifest.Rule.LIFECYCLE,
              "not valid at " + believedAt + " (retired, superseded or expired)");
        } else if ("pending".equals(memory.metadata().get(REVIEW_KEY))) {
          trace.exclude(
              id,
              com.integrallis.memory.api.query.RecallManifest.Rule.LIFECYCLE,
              "held for review");
        } else {
          trace.exclude(
              id,
              com.integrallis.memory.api.query.RecallManifest.Rule.BUDGET,
              "ranked below the cut to " + k);
        }
      }
    }
  }

  /**
   * The recall policy in force, as text (#519): the retrieval settings, the reranker and its
   * over-fetch, the deepening cap, the intent gate, the review queue, and the two read-time
   * switches that change what a recall serves, exclude-stale (#58) and append-current-version
   * (#520). A manifest records its digest, so a recall can be told apart from one taken under
   * another policy.
   */
  public String recallPolicy() {
    return settings
        + " reranker="
        + reranker.isPresent()
        + " rerankOverFetch="
        + rerankOverFetch
        + " deepening="
        + recallDeepening
        + " intentGate="
        + (intentClassifier != null)
        + " reviewQueue="
        + reviewQueue
        + " excludeStale="
        + excludeStale
        + " appendCurrentVersion="
        + appendCurrentVersion;
  }

  /**
   * #388: Team-memory recall. Searches across multiple scopes in order, deduplicating by segment
   * and record id.
   *
   * <p>The primary scope's results are ranked and returned first; supplementary scopes backfill
   * where the primary returned fewer than {@code k} distinct records. Ranking is scope-local:
   * scores from different segments are not blended, so the order respects each scope's internal
   * relevance and the primary scope's results always lead. A single access-filtered graph walk then
   * follows claims across the selected segments, under one degree and path budget.
   *
   * @param scopes ordered: first is primary, the rest are supplementary
   */
  public List<MemoryRecord> recall(
      java.util.List<MemoryScope> scopes,
      String queryText,
      float[] queryEmbedding,
      int k,
      MemoryFilter filter,
      Instant now,
      boolean touch) {
    var selected = new java.util.LinkedHashMap<MemoryScope, RecallAccess>();
    scopes.forEach(scope -> selected.putIfAbsent(scope.segment(), RecallAccess.ALL));
    return recall(selected, queryText, queryEmbedding, k, filter, now, touch);
  }

  /** Primary-first ranked recall and one graph walk over host-authorized segments. */
  private List<MemoryRecord> recall(
      java.util.SequencedMap<MemoryScope, RecallAccess> callers,
      String queryText,
      float[] queryEmbedding,
      int k,
      MemoryFilter filter,
      Instant now,
      boolean touch) {
    var selected = new java.util.LinkedHashMap<String, RecallAccess>();
    var scopes = new java.util.ArrayList<MemoryScope>();
    callers.forEach(
        (scope, access) -> {
          if (selected.putIfAbsent(scope.segmentKey(), Objects.requireNonNull(access)) == null)
            scopes.add(scope.segment());
        });
    if (scopes.isEmpty() || k < 1)
      throw new IllegalArgumentException("at least one scope and a positive limit required");
    var primary = scopes.getFirst();
    if (scopes.size() == 1)
      return recall(
          primary,
          queryText,
          queryEmbedding,
          k,
          filter,
          now,
          touch,
          selected.get(primary.segmentKey()));
    if (scopes.stream().anyMatch(scope -> !primary.tenantId().equals(scope.tenantId())))
      throw new IllegalArgumentException("multi-partition recall must stay within one tenant");
    var have = new java.util.HashSet<RecalledIdentity>();
    var union = new ArrayList<MemoryRecord>();
    for (var scope : scopes) {
      if (union.size() >= k) break;
      var partial =
          recall(
              scope,
              queryText,
              queryEmbedding,
              k,
              filter,
              now,
              touch && scope.equals(primary),
              selected.get(scope.segmentKey()),
              false);
      for (var record : partial)
        if (union.size() < k && have.add(recalledIdentity(record))) union.add(record);
    }
    return expandClaims(callers, queryText, union, k, filter, now);
  }

  /**
   * Expands already-authorized ranked records through one graph of explicitly selected segments.
   * The caller retains each segment's admission counters from the ranked stage. A narration is
   * formed only when its new evidence belongs to one segment; otherwise sources stay separate.
   */
  public List<MemoryRecord> expandClaims(
      java.util.SequencedMap<MemoryScope, RecallAccess> callers,
      String queryText,
      List<MemoryRecord> ranked,
      int k,
      MemoryFilter filter,
      Instant now) {
    var selected = new java.util.LinkedHashMap<String, RecallAccess>();
    var scopes = new ArrayList<MemoryScope>();
    callers.forEach(
        (scope, bound) -> {
          if (selected.putIfAbsent(scope.segmentKey(), Objects.requireNonNull(bound)) != null)
            throw new IllegalArgumentException("each segment needs exactly one access binding");
          scopes.add(scope.segment());
        });
    if (scopes.isEmpty() || k < 1)
      throw new IllegalArgumentException("at least one scope and a positive limit required");
    var tenant = scopes.getFirst().tenantId();
    if (scopes.stream().anyMatch(scope -> !tenant.equals(scope.tenantId()))
        || ranked.stream().anyMatch(record -> !selected.containsKey(record.scope().segmentKey())))
      throw new IllegalArgumentException(
          "claim expansion must stay within the selected tenant and segments");
    var access =
        new RecallAccess() {
          private RecallAccess forRecord(MemoryRecord record) {
            return selected.get(record.scope().segmentKey());
          }

          @Override
          public boolean readable(MemoryRecord record) {
            var bound = forRecord(record);
            return bound != null
                && bound.readable(record)
                && (filter.knownAt().isEmpty()
                    || record.validity().wasKnownAt(filter.knownAt().get()));
          }

          @Override
          public boolean admit(MemoryRecord record) {
            var bound = forRecord(record);
            return bound != null && bound.admit(record);
          }

          @Override
          public void walked(MemoryRecord record) {
            forRecord(record).walked(record);
          }
        };
    // A cross-segment walk retains source scopes; narration may combine only one segment's claims.
    return expandAlongClaims(
        scopes,
        queryText,
        ranked,
        k,
        filter.validAt().orElse(now),
        settings.graphHops(),
        access,
        settings.narrateExpansion());
  }

  private record RecalledIdentity(String segment, String id) {}

  private static RecalledIdentity recalledIdentity(MemoryRecord record) {
    return new RecalledIdentity(record.scope().segmentKey(), record.id());
  }

  /**
   * Adds the memories a claim walk crosses, walking no deeper than {@code effectiveGraphHops}.
   *
   * <p>Seeds come from two places, and both matter. The query names entities the graph holds claims
   * about, and the results just retrieved name more — a walk anchored only to the question misses
   * chains that retrieval already half-found, and one anchored only to the results cannot start
   * where the question points.
   *
   * <p>This returns <em>more</em> than {@code k}: the retrieved results in their ranked order,
   * followed by the walked-in evidence. That is deliberate. Spending retrieval slots on walk
   * evidence would displace the very results the walk started from, so expansion adds a second
   * budget rather than competing for the first.
   *
   * <p>Assembly looks up candidate IDs by scoped endpoint and predicate, then hydrates the visible
   * neighbourhood. Startup reindex builds the lookup; a store opened without it rebuilds once on
   * its first graph recall. Vocabulary matching still visits the indexed names, and a dense hub can
   * require many candidate reads before the existing degree limit is applied.
   */
  private List<MemoryRecord> expandAlongClaims(
      List<MemoryScope> scopes,
      String queryText,
      List<MemoryRecord> recalled,
      int k,
      Instant believedAt,
      int effectiveGraphHops,
      RecallAccess access,
      boolean narrate) {
    if (effectiveGraphHops < 1) {
      return recalled;
    }
    // Deliberately not short-circuiting on empty results. Seeding reads the question, not the
    // results, so a walk can answer where retrieval returned nothing — which is exactly what
    // happens when the only similar claim has since been superseded.
    // Only claims the caller may read enter the graph (PR #451 re-review): the walk's narration is
    // a synthetic record in the evidence's source segment, so every crossed claim is served.
    com.integrallis.memory.core.graph.ClaimGraph.QueryView view;
    synchronized (writeLock) {
      for (var scope : scopes) {
        if (!loadedClaimSegments.contains(scope.segmentKey())) {
          // Startup reindex normally builds this; opening without it still stays correct.
          for (var record : segmentRecords(scope)) claimIndex.index(record);
          loadedClaimSegments.add(scope.segmentKey());
        }
      }
      view =
          scopes.size() == 1
              ? com.integrallis.memory.core.graph.ClaimGraph.neighbourhood(
                  this,
                  claimIndex,
                  scopes.getFirst(),
                  queryText,
                  recalled,
                  believedAt,
                  effectiveGraphHops,
                  access::readable)
              : com.integrallis.memory.core.graph.ClaimGraph.neighbourhood(
                  this,
                  claimIndex,
                  scopes,
                  queryText,
                  recalled,
                  believedAt,
                  effectiveGraphHops,
                  access::readable);
    }
    var graph = view.graph();
    if (graph.size() == 0) {
      return recalled; // nothing carries claim shape: expansion is a no-op, not an error
    }
    var seeds = new java.util.LinkedHashSet<>(view.seeds());
    // The walk's evidence, deduplicated against what retrieval already returned.
    var have = new java.util.LinkedHashSet<RecalledIdentity>();
    recalled.forEach(memory -> have.add(recalledIdentity(memory)));
    var expanded = new ArrayList<>(recalled);
    // Longest chains first, and each chain added whole or not at all. Half a chain is the worst
    // thing to spend context on: the model pays for a hop that leads somewhere it cannot see, and
    // a dangling link reads as evidence when it answers nothing. Under a tight budget the complete
    // chain is the one worth having, so it goes in ahead of its own prefixes.
    // Depth comes from the question, capped by configuration. graphHops stops meaning "how deep"
    // and starts meaning "no deeper than", which keeps the stage ablatable — 0 still disables it.
    var depth = view.depth();
    var paths = new ArrayList<com.integrallis.memory.core.graph.ClaimGraph.Path>();
    for (var seed : seeds) {
      paths.addAll(graph.walk(seed, depth));
    }
    paths.sort(
        Comparator.comparingInt(
                (com.integrallis.memory.core.graph.ClaimGraph.Path p) -> p.edges().size())
            .reversed());
    // One walked memory per requested result per hop: expansion may reach as wide as it was told
    // it could walk deep, and no wider.
    var budget = (int) Math.min((long) k * depth, Integer.MAX_VALUE);
    var added = 0;
    for (var path : paths) {
      var fresh =
          path.evidence().stream()
              .filter(memory -> !have.contains(recalledIdentity(memory)))
              .toList();
      if (fresh.isEmpty() || added + fresh.size() > budget) {
        continue; // a chain that does not fit is skipped whole, never truncated
      }
      // A walked claim is served as surely as a retrieved one, so a claim read through a grant
      // counts against the grant's cap together with the records already served, and a chain that
      // needs a claim over the cap is skipped whole (PR #451 review). Admission is checked claim
      // by claim; a chain refused part-way keeps the cap it already spent, which can only narrate
      // less, never more, than the cap allows.
      if (!fresh.stream().allMatch(access::admit)) {
        continue;
      }
      fresh.forEach(access::walked);
      var trace = access.trace();
      if (trace != null) {
        // Served, as itself or inside the narration: no rule left it out (#519).
        fresh.forEach(memory -> trace.served(memory.id()));
      }
      fresh.forEach(memory -> have.add(recalledIdentity(memory)));
      expanded.addAll(fresh);
      added += fresh.size();
    }
    if (!narrate || expanded.size() == recalled.size()) {
      return List.copyOf(expanded);
    }
    // The walk chose what to bring; the trunk rendering decides what it costs. Measured
    // 2026-09-06: at equal depth a walk and a trunk retrieve the same claims, so this is not a
    // different retrieval — it is the same evidence, narrated once per entity instead of listed as
    // separate records, for 33% fewer tokens. The walked claims collapse into one synthetic
    // record; the originally retrieved results are untouched.
    var walked = expanded.subList(recalled.size(), expanded.size());
    var sourceScope = walked.getFirst().scope().segment();
    if (walked.stream().anyMatch(record -> !sourceScope.sameSegment(record.scope()))) {
      // Derivation IDs are segment-local. Combining segments into one synthetic record would
      // misattribute those citations; keep the individually scoped evidence instead.
      return List.copyOf(expanded);
    }
    var narration =
        com.integrallis.memory.core.graph.ClaimTrunk.narrateClaims(
            this, seeds.iterator().next(), walked, believedAt);
    if (narration.isBlank()) {
      return List.copyOf(expanded);
    }
    var rendered = new ArrayList<>(recalled);
    // Ephemeral and never stored: it is a rendering of what this query walked, so it cannot go
    // stale, and its id resolves to nothing on purpose — callers must not try to fetch it back.
    rendered.add(
        MemoryRecord.create(
            "walk:" + seeds.iterator().next(),
            sourceScope,
            walked.getFirst().typeId(),
            narration,
            java.util.Map.of(
                com.integrallis.memory.core.graph.ClaimTrunk.ANCHOR_KEY,
                seeds.iterator().next(),
                "derivedFrom",
                walked.stream()
                    .map(MemoryRecord::id)
                    .collect(java.util.stream.Collectors.joining(","))),
            believedAt));
    return List.copyOf(rendered);
  }

  /** Metadata key on a retired claim naming the record that replaced it. */
  public static final String SUPERSEDED_BY_KEY = "supersededBy";

  /**
   * Recall's mark on a served historical record under {@link #appendCurrentVersion} (#520): the
   * current records appended for it. {@link
   * com.integrallis.memory.api.provenance.EngineProvenance#CURRENT_VERSION}; never stored.
   */
  public static final String CURRENT_VERSION_KEY =
      com.integrallis.memory.api.provenance.EngineProvenance.CURRENT_VERSION;

  /**
   * Recall's mark on a current record appended under {@link #appendCurrentVersion} (#520): the
   * historical records it is the current version of. {@link
   * com.integrallis.memory.api.provenance.EngineProvenance#CURRENT_VERSION_OF}; never stored.
   */
  public static final String CURRENT_VERSION_OF_KEY =
      com.integrallis.memory.api.provenance.EngineProvenance.CURRENT_VERSION_OF;

  /**
   * Recall's marks on a served current derived record under {@link #appendCurrentVersion} (#520):
   * its retired sources and, by position, their current versions. {@link
   * com.integrallis.memory.api.provenance.EngineProvenance#STALE_SOURCE_RETIRED}; never stored.
   */
  public static final String STALE_SOURCE_RETIRED_KEY =
      com.integrallis.memory.api.provenance.EngineProvenance.STALE_SOURCE_RETIRED;

  /** {@link com.integrallis.memory.api.provenance.EngineProvenance#STALE_SOURCE_CURRENT} (#520). */
  public static final String STALE_SOURCE_CURRENT_KEY =
      com.integrallis.memory.api.provenance.EngineProvenance.STALE_SOURCE_CURRENT;

  /**
   * Recall's marks on a current record appended for a derived record's retired source (#520): the
   * sources it is the current version of and, by position, the derived records. {@link
   * com.integrallis.memory.api.provenance.EngineProvenance#CURRENT_VERSION_OF_SOURCE}; never
   * stored.
   */
  public static final String CURRENT_VERSION_OF_SOURCE_KEY =
      com.integrallis.memory.api.provenance.EngineProvenance.CURRENT_VERSION_OF_SOURCE;

  /**
   * {@link com.integrallis.memory.api.provenance.EngineProvenance#CURRENT_VERSION_OF_SOURCE_FOR}
   * (#520).
   */
  public static final String CURRENT_VERSION_OF_SOURCE_FOR_KEY =
      com.integrallis.memory.api.provenance.EngineProvenance.CURRENT_VERSION_OF_SOURCE_FOR;

  /**
   * A current record {@link #currentVersionsOf} found for a served record (#520).
   *
   * @param head the current record
   * @param retiredSource empty when {@code head} ends the served record's own {@link
   *     #SUPERSEDED_BY_KEY} chain (the served record is historical); otherwise the id of the
   *     retired source, named in the served record's {@code staleSource}, whose chain it ends
   */
  public record CurrentVersion(MemoryRecord head, Optional<String> retiredSource) {
    public CurrentVersion {
      Objects.requireNonNull(head, "head");
      Objects.requireNonNull(retiredSource, "retiredSource");
    }
  }

  /**
   * Metadata key on a copy a duplicate merge retired, naming its survivor beside {@link
   * #SUPERSEDED_BY_KEY} (#532): {@link
   * com.integrallis.memory.api.provenance.EngineProvenance#MERGED_INTO}. Written only by {@link
   * #retireInFavourOf} and by compaction's deduplicate ({@link #retireByCompaction} naming the
   * replacement).
   */
  public static final String MERGED_INTO_KEY =
      com.integrallis.memory.api.provenance.EngineProvenance.MERGED_INTO;

  /**
   * Metadata key on an episode reinstated by un-folding (#530), naming the folded version it
   * reinstates (#554): {@link
   * com.integrallis.memory.api.provenance.EngineProvenance#UNFOLDED_FROM}.
   */
  public static final String UNFOLDED_FROM_KEY =
      com.integrallis.memory.api.provenance.EngineProvenance.UNFOLDED_FROM;

  /** Metadata key on a current claim naming the record it replaced. */
  public static final String SUPERSEDES_KEY = "supersedes";

  /**
   * The metadata key an earlier extraction path wrote its per-claim cardinality guess under.
   *
   * <p>Retained because stored records still carry it and a constant is better than a string
   * literal in whatever reads them. <b>Nothing in admission consults it.</b> See {@link
   * #isMultiValued}: the declared vocabulary is the only authority, and it is the only one because
   * the guess was measured to cost accuracy.
   */
  public static final String CARDINALITY_KEY = "cardinality";

  /**
   * Whether a claim's predicate holds several values at once.
   *
   * <p><b>Only a declared vocabulary decides this. Undeclared relations are single-valued.</b>
   * Cardinality is a property of the <em>relation</em>, not of one sentence about it — E14 recorded
   * us learning that when "speaks German" retired "speaks French" — and the fix at the time carried
   * it as per-record metadata written by a model on each extraction. That lets one predicate
   * disagree with itself across records, the same fragmentation class E84 measured on predicate
   * names: a relation the extractor called single-valued on Monday and multi-valued on Tuesday
   * supersedes inconsistently, and the failure is silent.
   *
   * <p>That per-claim guess is gone. It was measured to cost 2.6 points on FactConsolidation, and
   * the direction is the one the design predicts: a guess of "many" on a relation that really holds
   * one value suppresses the retirement, the stale value stays current, and a later question is
   * answered from it. Temporal databases put cardinality on the attribute and store it once ({@code
   * docs/proposals/datomic-concepts.md}, Predicate cardinality); this now does the same.
   *
   * <p>Defaulting undeclared relations to single-valued is the aggressive choice and it is
   * deliberate. It is also not destructive here: superseding does not delete the earlier record, it
   * stops the earlier record being current, and both readings remain stored and addressable. A
   * memory that declines to retire accumulates contradictions it cannot rank; one that retires
   * wrongly can still be asked what it used to hold. Deployments with genuinely multi-valued
   * relations declare them, and a declaration is now the only thing that is listened to.
   */
  private boolean isMultiValued(MemoryRecord record) {
    if (lastWriteWins) {
      // Every relation treated as single-valued, so any new value on a (subject, predicate)
      // retires the incumbent. This is the rule a cache implements and the rule concurrent work
      // implements, and it is what role-typing is claimed to improve on. Kept as a first-class
      // arm rather than described in prose, because a claimed differentiator that is never run
      // against the thing it differs from is an assertion.
      return false;
    }
    return isMultiValuedRelation(record.metadata().get("predicate"));
  }

  /**
   * {@link #isMultiValued} for a relation by name, so a consolidation replay asks the same rule.
   */
  private boolean isMultiValuedRelation(String predicate) {
    if (lastWriteWins || predicate == null || predicate.isBlank()) {
      return false;
    }
    return predicates.singleValued(predicate).map(single -> !single).orElse(false);
  }

  /**
   * Whether supersession ignores cardinality entirely — the last-write-wins arm.
   *
   * <p>Off by default. On, the store behaves as an unconditional revoke-under-key: correct exactly
   * when every relation is functional, and destructive otherwise, which is the claim
   * \textsc{Cantor}'s role-typing rests on.
   */
  public void lastWriteWins(boolean value) {
    this.lastWriteWins = value;
  }

  /** Whether this store is configured as last-write-wins rather than role-typed. */
  public boolean isLastWriteWins() {
    return lastWriteWins;
  }

  /**
   * Installs the declared relation schema used for cardinality.
   *
   * <p>Settable rather than constructor-injected for the same reason as the equivalence: a
   * vocabulary is a file an administrator edits and may reload, not a property of construction.
   */
  public void predicateSchema(PredicateResolver value) {
    this.predicates = value == null ? PredicateResolver.using(PredicateVocabulary.none()) : value;
  }

  /**
   * The relation schema installed now: what a writer of a claim key resolves a predicate with, so a
   * key it writes is the key this store compares (#193).
   */
  public PredicateResolver predicateSchema() {
    return predicates;
  }

  /**
   * The rank a hit carries into sorting: its retrieval score, optionally re-weighted by recency and
   * by the memory's own importance.
   *
   * <p>Importance is blended rather than added: at weight {@code w} the score becomes {@code
   * (1-w)·relevance + w·importance}, so a memory can never out-rank a more relevant one by
   * importance alone unless the caller asks for that trade explicitly. The weight is zero unless
   * configured, which makes this exactly today's behaviour until an ablation says otherwise.
   */
  private double scoreOf(double retrievalScore, MemoryRecord memory, Instant now) {
    var score =
        settings.recencyEnabled()
            ? recency.score(
                retrievalScore,
                settings.semanticWeight(),
                memory.createdAt(),
                memory.lastAccessedAt(),
                now)
            : retrievalScore;
    var weight = settings.importanceWeight();
    return weight <= 0.0 ? score : (1 - weight) * score + weight * memory.importance();
  }

  /** Supersedes a reading only if the segment has not been erased since the caller read it. */
  public AdmissionDecision supersedeReading(
      MemoryScope scope,
      String incumbentId,
      String supersedingId,
      AdmissionSettings settings,
      Instant now,
      long readEpoch,
      CandidateAccess access) {
    synchronized (writeLock) {
      requireEpoch(scope, readEpoch);
      return supersedeReading(scope, incumbentId, supersedingId, settings, now, access);
    }
  }

  /** Adds carried verification events only under the epoch in which their reading was read. */
  public Optional<MemoryRecord> addVerifications(
      MemoryScope scope,
      String id,
      List<Verification> verifications,
      long readEpoch,
      CandidateAccess access) {
    synchronized (writeLock) {
      requireEpoch(scope, readEpoch);
      return addVerifications(scope, id, verifications, access);
    }
  }

  /**
   * Admits a reading whose caller will finish a gated supersession under {@link #atomicallyGated},
   * only if its read epoch still belongs to the segment. The durable pending marker is store-owned:
   * ordinary admit/remember and other new-record writes refuse it. A failed write leaves it for the
   * next import; settling removes it.
   */
  public AdmissionDecision admitForSupersession(
      MemoryRecord candidate,
      float[] embedding,
      AdmissionSettings settings,
      Instant now,
      long readEpoch,
      CandidateAccess access) {
    Objects.requireNonNull(candidate, "candidate");
    Objects.requireNonNull(access, "access");
    if (candidate.metadata().containsKey(SUPERSESSION_PENDING_KEY)) {
      throw new IllegalArgumentException("reserved metadata: " + SUPERSESSION_PENDING_KEY);
    }
    var current = withCurrentTypeKeys(candidate);
    requireReadableTypeFields(current, null, access);
    var marked = current.withMetadata(SUPERSESSION_PENDING_KEY, "okf-import");
    return gated(
        marked,
        settings,
        null,
        access,
        () -> {
          requireEpoch(candidate.scope(), readEpoch);
          return admitPendingLocked(marked, embedding, settings, now, access);
        });
  }

  /** Settles a supersession intent only under the epoch in which it was read. */
  public Optional<MemoryRecord> settleSupersession(MemoryScope scope, String id, long readEpoch) {
    synchronized (writeLock) {
      requireEpoch(scope, readEpoch);
      return settleSupersession(scope, id);
    }
  }

  /**
   * Closes one current reading of a claim in favour of another stored reading of it, with the
   * checks admission applies to a contradiction, in admission's order (#367).
   *
   * <p>Admission compares two claims on one key only when their text differs, so a reading whose
   * metadata changed and whose text did not is stored beside the incumbent, both current. This is
   * how a caller that knows the two are readings of one statement (an OKF re-import whose front
   * matter changed) settles them as admission would ({@code decide}), step for step:
   *
   * <ol>
   *   <li>when the superseding reading's {@code validFrom} is earlier than the incumbent's, it is
   *       history: it is bounded where the incumbent begins, with an {@link
   *       InvalidationReason#SUPERSEDED} claim, and the incumbent stays open. This closes nothing
   *       the incumbent holds, so it needs no supersede right and no trust, as in admission;
   *   <li>otherwise its trust must be at least the incumbent's, or the result is {@link
   *       AdmissionDecision.ContradictsUntrusted} and nothing changes;
   *   <li>then the scope's write policy must let its authority supersede, or the result is {@link
   *       AdmissionDecision.SupersessionDenied} and nothing changes;
   *   <li>then the incumbent is closed at the superseding reading's {@code validFrom}, and both
   *       carry admission's pointers: {@link #SUPERSEDED_BY_KEY} on the incumbent, {@link
   *       #SUPERSEDES_KEY} on the superseding reading.
   * </ol>
   *
   * <p>A bounded or closing result is {@link AdmissionDecision.Contradicts}, whose candidate is the
   * superseding reading as stored afterwards (closed when it was bounded as history).
   *
   * @return the decision; {@link AdmissionDecision.Admitted} when either reading is no longer open
   * @throws IllegalArgumentException when either id names no stored record
   */
  public AdmissionDecision supersedeReading(
      MemoryScope scope,
      String incumbentId,
      String supersedingId,
      AdmissionSettings settings,
      Instant now,
      CandidateAccess access) {
    Objects.requireNonNull(scope, "scope");
    Objects.requireNonNull(settings, "settings");
    Objects.requireNonNull(now, "now");
    Objects.requireNonNull(access, "access");
    synchronized (writeLock) {
      requireWithinReach(scope, incumbentId, access);
      return supersedeReadingLocked(scope, incumbentId, supersedingId, settings, now);
    }
  }

  /** Refuses a write to a record outside the writer's reach (#469 review); nothing is written. */
  private void requireWithinReach(MemoryScope scope, String id, CandidateAccess access) {
    if (access != CandidateAccess.ALL && candidate(scope, id, access).isEmpty()) {
      throw new IllegalArgumentException(
          "no memory " + id + " within this write's reach (" + access.id() + ")");
    }
  }

  /**
   * {@link #supersedeReading}'s body, under the write lock: a caller that must check something
   * first under the same lock (an erasure-epoch check, for one) calls it after that check.
   */
  private AdmissionDecision supersedeReadingLocked(
      MemoryScope scope,
      String incumbentId,
      String supersedingId,
      AdmissionSettings settings,
      Instant now) {
    return supersedeReadingLocked(
        scope,
        incumbentId,
        supersedingId,
        settings.writerId(),
        settings.extractionPolicy().attribution(),
        now);
  }

  /** {@link #supersedeReadingLocked}, its claims written by {@code writerId}. */
  private AdmissionDecision supersedeReadingLocked(
      MemoryScope scope,
      String incumbentId,
      String supersedingId,
      String writerId,
      com.integrallis.memory.api.extraction.ExtractionAttribution attribution,
      Instant now) {
    var incumbent =
        get(scope, incumbentId)
            .orElseThrow(() -> new IllegalArgumentException("no record " + incumbentId));
    var superseding =
        get(scope, supersedingId)
            .orElseThrow(() -> new IllegalArgumentException("no record " + supersedingId));
    if (!incumbent.validity().isOpenValidity() || !superseding.validity().isOpenValidity()) {
      return new AdmissionDecision.Admitted(superseding);
    }
    // 1. History first, with no gate: an earlier reading arriving late closes nothing.
    if (superseding.validity().validFrom().isBefore(incumbent.validity().validFrom())) {
      invalidate(
          scope,
          supersedingId,
          InvalidationClaim.causedBy(
              incumbent.validity().validFrom(),
              InvalidationReason.SUPERSEDED,
              incumbent.contentHash(),
              writerId,
              now));
      return new AdmissionDecision.Contradicts(
          get(scope, supersedingId).orElseThrow(), incumbentId);
    }
    // 2. Trust, then 3. the write policy: decide()'s order.
    var supersedingTrust = Trust.of(superseding.metadata());
    var incumbentTrust = Trust.of(incumbent.metadata());
    if (!trustAllowsRetiring(supersedingTrust, incumbentTrust)) {
      return new AdmissionDecision.ContradictsUntrusted(
          superseding, incumbentId, supersedingTrust, incumbentTrust);
    }
    // #269 speaker-precedence, as decide() applies it.
    if (attribution.holdsAgainst(superseding.metadata(), incumbent.metadata())) {
      return new AdmissionDecision.SpeakerPrecedenceHeld(superseding, incumbentId);
    }
    var writer = com.integrallis.memory.api.provenance.WriteAuthority.of(superseding.metadata());
    if (writer.isPresent() && !writePolicies.forScope(scope).maySupersede(writer.get())) {
      return new AdmissionDecision.SupersessionDenied(superseding, incumbentId, writer.get());
    }
    var outranked = roleOutranked(superseding, incumbent);
    if (outranked != null) {
      var alreadyQueued =
          reviewItems(scope, com.integrallis.memory.api.review.ReviewItem.Status.OPEN).stream()
              .anyMatch(
                  i ->
                      i.candidateId().equals(supersedingId)
                          && i.incumbentId().filter(incumbentId::equals).isPresent());
      if (!alreadyQueued) {
        enqueueIfConflict(outranked, now);
        commitIndexes();
      }
      // The candidate already exists: this is a refused operation, not another stored admission.
      journalConsolidation(
          scope,
          supersedingId,
          null,
          null,
          AdmissionJournal.Outcome.REFUSED,
          incumbentId,
          "role-precedence: explicit supersession refused",
          writer.orElse(null),
          now,
          List.of());
      return outranked;
    }
    // 4. Close the incumbent, with pointers at both ends as decide() writes them. The superseding
    // reading is rebuilt with its pointer before the claim is made, because its content hash
    // covers its metadata and the claim names that hash.
    var pointed = superseding.withMetadata(SUPERSEDES_KEY, incumbentId);
    writeWithExistingEmbedding(pointed);
    writeWithExistingEmbedding(incumbent.withMetadata(SUPERSEDED_BY_KEY, pointed.id()));
    invalidate(
        scope,
        incumbentId,
        InvalidationClaim.causedBy(
            pointed.validity().validFrom(),
            InvalidationReason.SUPERSEDED,
            pointed.contentHash(),
            writerId,
            now));
    return new AdmissionDecision.Contradicts(get(scope, supersedingId).orElseThrow(), incumbentId);
  }

  /**
   * Metadata key a caller sets on a reading it admits as the first of two writes, the second being
   * {@link #supersedeReading} (#367): while it is present, the reading's supersession is
   * unfinished. A write that fails between the two leaves the key behind, which is how a later run
   * tells an orphan of its own failed write from a reading a gate decision left current on purpose,
   * and finishes only the former. Not part of what a reading says to an OKF import's comparison.
   */
  public static final String SUPERSESSION_PENDING_KEY = "supersessionPending";

  // Only explicit supersession admission can create the reserved marker. Guarded by writeLock.
  private MemoryRecord pendingAdmission;

  private AdmissionDecision admitPendingLocked(
      MemoryRecord marked,
      float[] embedding,
      AdmissionSettings settings,
      Instant now,
      CandidateAccess access) {
    synchronized (writeLock) {
      var previous = pendingAdmission;
      pendingAdmission = marked;
      try {
        return admit(marked, embedding, settings, d -> {}, now, access);
      } finally {
        pendingAdmission = previous;
      }
    }
  }

  private void requireOwnedSupersessionMarker(MemoryRecord record) {
    requireWriteLock();
    if (record.metadata().containsKey(SUPERSESSION_PENDING_KEY)
        && (pendingAdmission == null
            || !record.id().equals(pendingAdmission.id())
            || !record.scope().equals(pendingAdmission.scope()))) {
      throw new IllegalArgumentException("reserved metadata: " + SUPERSESSION_PENDING_KEY);
    }
  }

  /**
   * Removes {@link #SUPERSESSION_PENDING_KEY} from a stored reading once its supersession is
   * settled, whatever the outcome (closed, bounded as history, or refused by a gate).
   *
   * @return the updated reading, or empty if there is none with that id
   */
  public Optional<MemoryRecord> settleSupersession(MemoryScope scope, String id) {
    Objects.requireNonNull(scope, "scope");
    Objects.requireNonNull(id, "id");
    synchronized (writeLock) {
      return settleSupersessionLocked(scope, id);
    }
  }

  /** {@link #settleSupersession}'s body, under the write lock. */
  private Optional<MemoryRecord> settleSupersessionLocked(MemoryScope scope, String id) {
    var existing = get(scope, id);
    if (existing.isEmpty() || !existing.get().metadata().containsKey(SUPERSESSION_PENDING_KEY)) {
      return existing;
    }
    var settled = existing.get().withoutMetadata(SUPERSESSION_PENDING_KEY);
    writeWithExistingEmbedding(settled);
    commitIndexes();
    return Optional.of(settled);
  }

  /**
   * Adds verification events carried in from outside, such as an OKF re-import's re-confirmation of
   * unchanged content (#367), to a stored memory.
   *
   * <p>Not {@link #verify}: these are evidence of checks made elsewhere, before the store learned
   * of them, so they may predate the memory's {@code recordedAt}, and they confer no trust here, as
   * an import's verifications on a first admission confer none. Each event is journalled.
   *
   * @return the updated memory, or empty if there is none with that id
   */
  public Optional<MemoryRecord> addVerifications(
      MemoryScope scope, String id, List<Verification> verifications, CandidateAccess access) {
    Objects.requireNonNull(scope, "scope");
    Objects.requireNonNull(id, "id");
    Objects.requireNonNull(verifications, "verifications");
    Objects.requireNonNull(access, "access");
    synchronized (writeLock) {
      requireWithinReach(scope, id, access);
      return addVerificationsLocked(scope, id, verifications);
    }
  }

  /**
   * {@link #addVerifications}'s body, under the write lock: a caller that must check something
   * first under the same lock (an erasure-epoch check, for one) calls it after that check.
   */
  private Optional<MemoryRecord> addVerificationsLocked(
      MemoryScope scope, String id, List<Verification> verifications) {
    var existing = get(scope, id);
    if (existing.isEmpty()) {
      return Optional.empty();
    }
    var events = new ArrayList<>(Verification.allOf(existing.get().metadata()));
    events.addAll(verifications);
    var updated =
        existing.get().withMetadata(Verification.VERIFIED_KEY, Verification.encode(events));
    writeWithExistingEmbedding(updated);
    commitIndexes();
    var journalling = journal;
    if (journalling != null) {
      for (var verification : verifications) {
        journalling.record(
            entryFor(
                updated,
                AdmissionJournal.Outcome.VERIFIED,
                null,
                "verification carried in: "
                    + verification.by()
                    + " at "
                    + verification.at()
                    + verification.note().map(note -> "; " + note).orElse(""),
                verification.at(),
                List.of()));
      }
    }
    return Optional.of(updated);
  }

  /**
   * Records that someone checked a memory, and lifts its trust if the check earned it.
   *
   * <p>A2. {@link Trust} is a scalar and answers "how much is this believed"; compliance asks
   * <em>who last verified this and when</em>, which a scalar cannot answer at all. The event is
   * appended to the record — so it survives with the journal off — and mirrored into the trail.
   *
   * <p><b>The scalar stays the gate.</b> Trust decides supersession and caps derivation, and those
   * paths must keep reading one comparable value. So a verification raises the level when it
   * confers a higher one and never lowers it: this operation is evidence being added, and evidence
   * accumulating cannot make a fact less checked than it already was. Withdrawing confidence is
   * invalidation, which is a different operation with a different audit meaning, and conflating the
   * two would let "I checked this and it is wrong" be recorded as a slightly weaker endorsement.
   *
   * <p><b>The consistency rule is this store's own, and it is free.</b> A verification that
   * predates the memory's {@code recordedAt} is refused: nobody checked a fact here before this
   * store had it. This catches the ordinary clock and backfill errors that otherwise turn an audit
   * trail into a confidently wrong one, and it costs one comparison.
   *
   * <p>It is not an OKF rule (#367). It compares a live check with {@code recordedAt}, when this
   * store learned the fact, not with {@code validFrom}. okf-agent-memory gates a verification older
   * than {@code generated.at}, but the normative OKF v0.2 text makes {@code verified} independent
   * of {@code generated.at} (SPEC.md:392-393 at {@code 62432a0}). An OKF import carries a bundle's
   * verifications as part of the concept it admits; they record checks made before the import, so
   * they always predate its {@code recordedAt}, and they never pass through this method.
   *
   * @param scope the segment the memory lives in
   * @param id the memory's id
   * @param verification the check, whose time may be earlier than now but not earlier than the
   *     memory
   * @return the updated memory, or empty if there is none with that id
   * @throws IllegalArgumentException if the verification predates the memory it describes
   */
  public Optional<MemoryRecord> verify(MemoryScope scope, String id, Verification verification) {
    Objects.requireNonNull(scope, "scope");
    Objects.requireNonNull(id, "id");
    Objects.requireNonNull(verification, "verification");
    synchronized (writeLock) {
      var existing = get(scope, id);
      if (existing.isEmpty()) {
        return Optional.empty();
      }
      var record = existing.get();
      var recordedAt = record.validity().recordedAt();
      if (verification.at().isBefore(recordedAt)) {
        throw new IllegalArgumentException(
            "verification at "
                + verification.at()
                + " predates the memory it describes, recorded at "
                + recordedAt
                + "; a fact cannot have been checked before the system had it");
      }

      var events = Verification.appended(record.metadata(), verification);
      var updated = record.withMetadata(Verification.VERIFIED_KEY, Verification.encode(events));
      var current = Trust.of(record.metadata());
      if (verification.conferred().compareTo(current) > 0) {
        updated = updated.withMetadata(Trust.TRUST_KEY, verification.conferred().declared());
        // What raised it (#515 review): the verifier, whom the caller authenticated.
        updated = updated.withMetadata(Trust.RAISED_BY_KEY, verification.by());
      }
      writeWithExistingEmbedding(updated);
      commitIndexes();

      var journalling = journal;
      if (journalling != null) {
        journalling.record(
            entryFor(
                updated,
                AdmissionJournal.Outcome.VERIFIED,
                null,
                "verified by "
                    + verification.by()
                    + " at "
                    + verification.at()
                    + " as "
                    + verification.conferred().declared()
                    + verification.note().map(note -> "; " + note).orElse(""),
                verification.at(),
                List.of()));
      }
      return Optional.of(updated);
    }
  }

  /**
   * Closes the real-world validity of a memory at {@code at}: it stops being true from then on, but
   * remains retrievable as of an earlier instant. History is never deleted.
   *
   * <p>Delegates to the claim overload rather than bounding the record directly, which fixes two
   * holes this path used to have. It went through {@code TemporalValidity.invalidate(Instant)},
   * whose convenience constructor stamps the claim's {@code recordedAt} from <em>the record being
   * invalidated</em> — sensible for a synthesised bound with no transaction of its own, wrong here,
   * where the store is retracting now and {@code at} is when. The retraction's transaction time was
   * therefore lost, and {@link #since} could not see a retraction at all: a mass retirement after a
   * bad migration was invisible to the exact query asked to find it. It also wrote the record
   * directly and so never journalled, leaving a hole in the trail precisely where "why did this
   * vanish?" gets asked.
   *
   * @return {@code true} if a memory was found and invalidated
   */
  public boolean invalidate(MemoryScope scope, String id, Instant at) {
    Objects.requireNonNull(scope, "scope");
    Objects.requireNonNull(id, "id");
    Objects.requireNonNull(at, "at");
    // SUPERSEDED preserves what this overload has always meant; only the transaction time and the
    // journalling change.
    return invalidate(
        scope, id, InvalidationClaim.of(at, InvalidationReason.SUPERSEDED, "unknown", at));
  }

  /**
   * Erases every memory belonging to a subject, irreversibly, and returns evidence that it was
   * done.
   *
   * <p>This is <em>not</em> forgetting. {@link #invalidate} and a scoped forget are relevance
   * operations — a memory stops surfacing, or stops being true, but history stays answerable, which
   * is the entire point of the bi-temporal model. Erasure is a compliance operation that has to
   * defeat that model on purpose: after it, the subject's memories are unrecoverable at every point
   * in time.
   *
   * <p>It acts on the whole segment, so narrowing the scope to an agent or session has no effect —
   * a subject's right to erasure is not one agent's view of them. At this tier the records are
   * physically deleted; where a segment is encrypted, the same contract is met by destroying its
   * key, and the certificate is what stays constant between the two.
   *
   * <p><b>What it has to reach.</b> Not only the records. The claim index is keyed by {@code
   * segment ∥ subject ∥ predicate}, so the subject is inside a key and survives a deletion of the
   * records it points at; and the admission journal records {@code subject} and {@code predicate}
   * for every decision, which makes it the one place the erased subject is still written down. Both
   * are cleared here. The claim graph needs no such handling because {@code ClaimGraph.assemble}
   * rebuilds it per query from the records, so it empties when they go.
   *
   * <p>An {@link AdmissionJournal.Outcome#EXCISED} entry is written <em>after</em> the redaction,
   * carrying no subject: the fact of the erasure stays auditable, its content does not. When the
   * journal cannot redact, the records still go and {@link ErasureCertificate#complete()} reports
   * false — an erasure is never blocked by an unredactable trail, and never silently claimed over
   * one either.
   *
   * <p><b>Derived memories.</b> Distillation exists and persists: {@code Consolidation} stores
   * sections, arcs and globals, {@code Compaction} stores summaries, and trunks are stored too —
   * all carrying a {@code derivedFrom} edge to their sources. They are covered here, but only
   * <em>incidentally</em>: each is written to the same scope as its sources, so a segment-wide
   * erasure sweeps them up without knowing they were derived.
   *
   * <p>That invariant is load-bearing, so since 2026-09-07 it is enforced rather than assumed: see
   * {@link #requireDerivationWithinSegment}, which refuses a derived record whose sources live in
   * another segment. While it holds, this erasure is complete by construction and needs no
   * derivation walk — which is why there is none. {@code docs/proposals/derived-memory-erasure.md}
   * records what would have to change to allow cross-segment rollups, and what erasure would then
   * owe them.
   *
   * @param scope any scope in the segment to erase; narrowing is ignored
   * @param requestId the erasure request being fulfilled, for correlation
   *     <p><b>Hidden now, purged later</b> (#317). The deletions make the segment unreadable at
   *     once, but a file-backed store keeps the bytes until it is rewritten. The certificate is
   *     therefore {@code PENDING}, with a deadline of {@code at} plus {@link #purgeWindow()}, and
   *     is recorded in the {@link #erasureLedger() ledger} before it is returned; {@link
   *     #purgeErasedBytes} does the rewrite, for every pending erasure at once.
   * @param at when erasure completed
   * @param issuedBy who performed it
   * @param complete true to complete the erasure here ({@code PENDING}); false to leave the ledger
   *     entry {@code BEGUN} for a caller (the facade) that has further stages to run before it
   *     calls {@link #completeErasure}
   */
  public ErasureCertificate erase(
      MemoryScope scope, String requestId, Instant at, String issuedBy, boolean complete) {
    Objects.requireNonNull(scope, "scope");
    Objects.requireNonNull(at, "at");

    var segment = scope.segment();
    var segmentKey = segment.segmentKey();
    // The write-ahead step has opened the erasure's epoch, durably, before anything is deleted
    // (#317). From here everything stamped below it is erased and everything at or above it, a
    // write that raced the erasure and landed after the epoch rose included, survives: in this
    // store, in the sessions, the journal, the dreaming proposals and every deployment store alike.
    var begun = beginErasure(scope, requestId, at, issuedBy);
    if (begun.purgeStatus() != com.integrallis.memory.api.erasure.PurgeStatus.BEGUN) {
      return begun;
    }
    var epoch = begun.segmentEpoch();
    long erased = deleteBelow(segment, epoch);
    synchronized (writeLock) {
      // The sequence restarts, so the segment's trail starts again at 0 with the EXCISED entry.
      // Keeping it would let the count of a segment's prior decisions outlive the decisions
      // themselves, which is a weak disclosure.
      sequences.remove(segmentKey);
    }
    // The EXCISED line is an ordinary append. The erased lines are already hidden from every read
    // (the store's journal reads leave out lines below the segment's epoch); the purge pass removes
    // them from the file and counts them on the certificate.
    var current = journal;
    // Nothing is counted here: the erased lines are hidden, and the purge pass removes them and
    // puts the count on the certificate it records PURGED. Whether the journal can remove them at
    // all is known now, and the certificate says so (complete() is false if it cannot).
    var redacted = java.util.OptionalInt.empty();
    var redactable = current == null || current.canRedact();
    if (current != null) {
      current.record(
          excisionEntry(
              segment, requestId, begun.erasedAt(), begun.issuedBy(), erased, redactable));
    }
    // Hidden now; on disk until the purge pass (#317). Recorded durably before the certificate is
    // returned, so a crash cannot lose the obligation the certificate states.
    var certificate =
        ErasureCertificate.pending(
            segment,
            requestId,
            begun.erasedAt(),
            erased,
            ErasureMethod.PHYSICAL_DELETE,
            begun.issuedBy(),
            redacted,
            begun.purgeDeadline(),
            epoch,
            redactable);
    return complete ? completeErasure(certificate) : certificate;
  }

  /**
   * Freezes all historical and current records by this author and optional type, plus their
   * transitive derived copies. The requested records and copies remain separate in the ledger.
   * Unknown review/journal provenance still refuses before the durable write-ahead step. Also
   * selects {@code authoredTurns}: session turns stamped as the author's, which are the author's
   * own content whether or not a record was extracted from them (#460). A typed selection leaves
   * out an authored turn whose only retained citers are the author's own records, since the turn is
   * their evidence; a turn that any other retained record cites refuses the request. The assistant
   * turn {@code replies} names as directly answering a selected user turn is selected with it,
   * under the same rule.
   */
  public ErasureCertificate.Selection selectForErasure(
      MemoryScope scope,
      String author,
      Optional<String> typeId,
      java.util.Set<ErasureCertificate.SourceTurn> authoredTurns,
      java.util.Set<String> authoredStaged,
      WorkingMemorySessions.Replies replies) {
    Objects.requireNonNull(authoredTurns, "authoredTurns");
    Objects.requireNonNull(authoredStaged, "authoredStaged");
    Objects.requireNonNull(replies, "replies");
    synchronized (writeLock) {
      var validated = new ErasureCertificate.Selection(author, typeId, java.util.Set.of());
      var records = records(scope.segment());
      var ids = new java.util.HashSet<String>();
      records.stream()
          .filter(
              r ->
                  validated
                      .author()
                      .equals(
                          r.metadata()
                              .get(com.integrallis.memory.api.provenance.Authorship.AUTHOR)))
          .filter(r -> typeId.isEmpty() || typeId.get().equals(r.typeId()))
          .forEach(r -> ids.add(r.id()));
      // The author's staged notes (#460), selected by the sessions that hold them: their ids are
      // frozen with the author's records, so the purge drops every staged copy. An id that also
      // names another author's stored record would delete that record too (#460 review): refused.
      for (var staged : authoredStaged) {
        if (records.stream()
            .anyMatch(
                r ->
                    r.id().equals(staged)
                        && !validated
                            .author()
                            .equals(
                                r.metadata()
                                    .get(com.integrallis.memory.api.provenance.Authorship.AUTHOR))))
          throw new UnsupportedOperationException(
              "a staged note's id also names another author's stored record");
      }
      ids.addAll(authoredStaged);
      var allIds = selectedClosure(ids, records);
      var copies = new java.util.HashSet<>(allIds);
      copies.removeAll(ids);
      var sourceTurns = new java.util.HashSet<ErasureCertificate.SourceTurn>();
      records.stream()
          .filter(r -> ids.contains(r.id()))
          .forEach(r -> sourceTurns.addAll(SelectedSourceTurns.of(r)));
      if (!sourceTurns.isEmpty()
          && records.stream()
              .filter(r -> !allIds.contains(r.id()))
              .anyMatch(
                  r -> !java.util.Collections.disjoint(sourceTurns, SelectedSourceTurns.of(r)))) {
        throw new UnsupportedOperationException(
            "selected source turn also supports a retained record");
      }
      // Which retained records cite each turn, and whether every one of them is the author's own.
      var citedOnlyByOwn = new java.util.HashMap<ErasureCertificate.SourceTurn, Boolean>();
      if (!authoredTurns.isEmpty() || !replies.of().isEmpty()) {
        records.stream()
            .filter(r -> !allIds.contains(r.id()))
            .forEach(
                r -> {
                  var own =
                      validated
                          .author()
                          .equals(
                              r.metadata()
                                  .get(com.integrallis.memory.api.provenance.Authorship.AUTHOR));
                  for (var turn : SelectedSourceTurns.of(r)) {
                    citedOnlyByOwn.merge(turn, own, Boolean::logicalAnd);
                  }
                });
      }
      if (!authoredTurns.isEmpty()) {
        // An authored turn a retained record cites stays only as the evidence of the author's own
        // retained record (a typed request keeping the author's decision). Cited by anyone
        // else's record (a restatement merge adds the author's turn to another author's
        // record), deleting the turn would remove that record's evidence and keeping it would
        // leave the author's words: refused, as for a record's own source turn above.
        for (var turn : authoredTurns) {
          var own = citedOnlyByOwn.get(turn);
          if (own == null) {
            sourceTurns.add(turn);
          } else if (!own) {
            throw new UnsupportedOperationException(
                "the author's session turn also supports another author's retained record");
          }
        }
      }
      // The assistant turn that directly answers each selected user turn goes with it (#460): a
      // reply restates or quotes what it answers. It is frozen with the selection, as a source
      // turn, under the same retained-citation rule.
      for (var turn : java.util.List.copyOf(sourceTurns)) {
        if (replies.unresolved().contains(turn)) {
          throw new UnsupportedOperationException(
              "the answer to the author's turn cannot be told from the transcript");
        }
        for (var reply : replies.of().getOrDefault(turn, java.util.Set.of())) {
          if (sourceTurns.contains(reply)) continue;
          var own = citedOnlyByOwn.get(reply);
          if (own == null) {
            sourceTurns.add(reply);
          } else if (!own) {
            throw new UnsupportedOperationException(
                "the reply to the author's turn also supports another author's retained record");
          }
        }
      }
      if (!ids.isEmpty()) {
        for (var key :
            rawDocuments.keysWithPrefix(REVIEW_KEY_PREFIX + scope.segmentKey() + KEY_SEPARATOR)) {
          var item = rawDocuments.get(key).map(MemoryStore::unstamped).map(ReviewItemCodec::decode);
          if (item.isPresent() && item.get().namedIds().isEmpty()) {
            throw new UnsupportedOperationException(
                "review provenance is unknown for this partition");
          }
        }
      }
      if (journal != null && !journal.canRedactRecords(scope.segmentKey(), allIds)) {
        throw new UnsupportedOperationException("journal cannot cover this record selection");
      }
      return new ErasureCertificate.Selection(author, typeId, ids, copies, 0, sourceTurns);
    }
  }

  /**
   * Selected-record erasure: freezes IDs durably before deleting, without raising a segment epoch.
   */
  public ErasureCertificate eraseRecords(
      MemoryScope scope,
      String author,
      Optional<String> typeId,
      String requestId,
      Instant at,
      String issuedBy) {
    return eraseRecords(
        scope,
        author,
        typeId,
        requestId,
        at,
        issuedBy,
        java.util.Set.of(),
        java.util.Set.of(),
        WorkingMemorySessions.Replies.none(),
        selection -> {
          if (!selection.sourceTurns().isEmpty())
            throw new UnsupportedOperationException(
                "source turns require coordinated session erasure");
        });
  }

  /**
   * Freezes a selection, with {@code authoredTurns} (see {@link #selectForErasure}), only after its
   * coordinated session coverage passes under the write lock; nothing is deleted before then.
   */
  public ErasureCertificate eraseRecords(
      MemoryScope scope,
      String author,
      Optional<String> typeId,
      String requestId,
      Instant at,
      String issuedBy,
      java.util.Set<ErasureCertificate.SourceTurn> authoredTurns,
      java.util.Set<String> authoredStaged,
      WorkingMemorySessions.Replies replies,
      java.util.function.Consumer<ErasureCertificate.Selection> validateSources) {
    Objects.requireNonNull(validateSources, "validateSources");
    Objects.requireNonNull(authoredTurns, "authoredTurns");
    Objects.requireNonNull(authoredStaged, "authoredStaged");
    Objects.requireNonNull(replies, "replies");
    synchronized (writeLock) {
      var segment = scope.segment();
      var previous = erasureLedger.find(segment.tenantId(), requestId);
      if (previous.isPresent()) {
        var entry = previous.get();
        if (!entry.segment().equals(segment)
            || entry.selection().isEmpty()
            || !entry.selection().get().author().equals(author)
            || !entry.selection().get().typeId().equals(typeId)) {
          throw new DuplicateErasureRequestException(segment.tenantId(), requestId);
        }
        if (entry.purgeStatus() != com.integrallis.memory.api.erasure.PurgeStatus.BEGUN) {
          return entry; // retry never selects records written after the original request
        }
        return finishRecordErasure(entry);
      }
      var selection =
          selectForErasure(segment, author, typeId, authoredTurns, authoredStaged, replies);
      validateSources.accept(selection);
      var begun =
          new ErasureCertificate(
              segment,
              requestId,
              at,
              0,
              ErasureMethod.PHYSICAL_DELETE,
              issuedBy,
              java.util.OptionalInt.empty(),
              com.integrallis.memory.api.erasure.PurgeStatus.BEGUN,
              at.plus(purgeWindow),
              Optional.empty(),
              0,
              true,
              Optional.of(selection));
      erasureLedger.record(begun);
      return finishRecordErasure(begun);
    }
  }

  private ErasureCertificate finishRecordErasure(ErasureCertificate begun) {
    installSelection(begun);
    var redacted = reRedactJournal(begun);
    if (redacted.isEmpty()) {
      throw new IllegalStateException("selected journal redaction failed");
    }
    deleteCounting(begun.segment(), 0, false, begun.selection());
    if (journal != null) {
      journal.record(
          new AdmissionJournal.Entry(
                  nextSequence(begun.segment()),
                  begun.erasedAt(),
                  begun.segment().segmentKey(),
                  begun.requestId(),
                  AdmissionJournal.Outcome.EXCISED,
                  Optional.empty(),
                  Optional.empty(),
                  Optional.empty(),
                  "selected-record erasure for request "
                      + begun.requestId()
                      + " by "
                      + begun.issuedBy())
              .naming(List.of()));
    }
    return rolledForward(
        begun,
        begun.purgeDeadline(),
        begun.selection().orElseThrow().recordIds().size(),
        java.util.OptionalInt.empty());
  }

  /** Replays a frozen selection after a crash/restore, or a whole-segment epoch erasure. */
  public int eraseRestored(ErasureCertificate entry) {
    if (entry.selection().isEmpty()) {
      return eraseRestored(entry.segment(), entry.segmentEpoch());
    }
    rememberErasedCopies(entry.segment(), List.of());
    entry = erasureLedger.find(entry.segment().tenantId(), entry.requestId()).orElse(entry);
    installSelection(entry);
    return deleteCounting(entry.segment(), 0, true, entry.selection());
  }

  /**
   * Records an erasure whose every stage has succeeded as {@code PENDING}, the state a purge pass
   * snapshots (#317). An earlier erasure of the same segment that threw after its write-ahead entry
   * is still {@code BEGUN}; this one deleted everything in the segment, which covers it, so it
   * rolls forward too, with the counts of what this one actually removed.
   */
  public ErasureCertificate completeErasure(ErasureCertificate certificate) {
    Objects.requireNonNull(certificate, "certificate");
    var latest = erasureLedger.find(certificate.segment().tenantId(), certificate.requestId());
    if (certificate.selection().isPresent() && latest.isPresent()) {
      certificate =
          certificate.withCopies(
              latest.get().selection().orElseThrow().copyIds(),
              latest.get().selection().orElseThrow().copyRevision());
    }
    var pending =
        rolledForward(
            certificate,
            certificate.purgeDeadline(),
            certificate.recordsErased(),
            certificate.journalEntriesRedacted());
    erasureLedger.record(pending);
    var identity = com.integrallis.memory.api.erasure.ErasureLedger.identityOf(pending);
    for (var earlier : erasureLedger.entries()) {
      if (pending.selection().isEmpty()
          && earlier.selection().isEmpty()
          && earlier.segment().equals(pending.segment())
          && earlier.purgeStatus() == com.integrallis.memory.api.erasure.PurgeStatus.BEGUN
          && !com.integrallis.memory.api.erasure.ErasureLedger.identityOf(earlier)
              .equals(identity)) {
        erasureLedger.record(
            rolledForward(
                earlier,
                earlier.purgeDeadline(),
                pending.recordsErased(),
                pending.journalEntriesRedacted()));
      }
    }
    return pending;
  }

  /** {@code entry} as {@code PENDING} with {@code deadline} and its own counts. */
  public static ErasureCertificate pendingFrom(ErasureCertificate entry, Instant deadline) {
    return rolledForward(entry, deadline, entry.recordsErased(), entry.journalEntriesRedacted());
  }

  /**
   * {@code entry} as {@code PENDING} with {@code deadline}, its deletions done, saying what was
   * actually removed: {@code recordsErased} records and review items, and {@code journalRedacted}
   * journal lines, or empty when the journal could not be redacted ({@code complete()} is then
   * false, truthfully).
   */
  public static ErasureCertificate rolledForward(
      ErasureCertificate entry,
      Instant deadline,
      long recordsErased,
      java.util.OptionalInt journalRedacted) {
    return new ErasureCertificate(
        entry.segment(),
        entry.requestId(),
        entry.erasedAt(),
        recordsErased,
        entry.method(),
        entry.issuedBy(),
        journalRedacted,
        com.integrallis.memory.api.erasure.PurgeStatus.PENDING,
        deadline.isBefore(entry.erasedAt()) ? entry.erasedAt() : deadline,
        java.util.Optional.empty(),
        entry.segmentEpoch(),
        entry.journalRedactable(),
        entry.selection());
  }

  /**
   * The write-ahead half of an erasure (#317): moves the segment to a new erasure epoch and records
   * the erasure as pending in the ledger, durably, <em>before</em> anything is deleted. A crash
   * after this and before the deletions leaves the obligation recorded: on the next start the
   * restore guard deletes everything stamped below the new epoch and the purge removes its bytes.
   *
   * <p>Idempotent for one erasure: called again with the same segment and request id it returns the
   * entry already recorded, so the facade can begin an erasure before the other stores it erases
   * and this store's {@link #erase} still opens exactly one epoch.
   *
   * @throws DuplicateErasureRequestException if the tenant already used {@code requestId} for an
   *     erasure of another segment: request ids are unique within a tenant, so a status lookup by
   *     tenant and request id names one segment
   */
  public ErasureCertificate beginErasure(
      MemoryScope scope, String requestId, Instant at, String issuedBy) {
    Objects.requireNonNull(scope, "scope");
    Objects.requireNonNull(at, "at");
    var segment = scope.segment();
    synchronized (writeLock) {
      var existing = erasureLedger.find(segment.tenantId(), requestId);
      if (existing.isPresent()) {
        var entry = existing.orElseThrow();
        if (!entry.segment().equals(segment) || entry.selection().isPresent()) {
          throw new DuplicateErasureRequestException(segment.tenantId(), requestId);
        }
        // A crash may have persisted the write-ahead entry before advancing the store epoch.
        raiseEpoch(segment.segmentKey(), entry.segmentEpoch());
        return entry;
      }
      // The epoch is opened here, at the write-ahead step, before any deletion (#317): the BEGUN
      // entry is recorded first, then the epoch raised, both durably. A write that races the
      // erasure is stamped below it (erased everywhere) or at or above it (kept everywhere), and a
      // write after a failed erasure is at or above it and survives the roll-forward. BEGUN, not
      // PENDING: a pass must not snapshot an erasure whose deletions may yet fail.
      var epoch = epochOf(segment.segmentKey()) + 1;
      var begun =
          new ErasureCertificate(
              segment,
              requestId,
              at,
              0,
              ErasureMethod.PHYSICAL_DELETE,
              issuedBy,
              java.util.OptionalInt.empty(),
              com.integrallis.memory.api.erasure.PurgeStatus.BEGUN,
              at.plus(purgeWindow),
              java.util.Optional.empty(),
              epoch,
              journal == null || journal.canRedact());
      erasureLedger.record(begun);
      raiseEpoch(segment.segmentKey(), epoch);
      return begun;
    }
  }

  /** A request id a tenant already used for an erasure of another segment (#317). */
  public static final class DuplicateErasureRequestException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    DuplicateErasureRequestException(String tenantId, String requestId) {
      super(
          "request "
              + requestId
              + " already erased another segment of tenant "
              + tenantId
              + "; request ids are unique within a tenant");
    }
  }

  /**
   * The one entry that survives an erasure.
   *
   * <p>Written <em>after</em> redaction (in the same step, {@link #redactAndExcise}), or it would
   * be redacted by it. It carries no subject and no predicate: the fact of the erasure is what
   * stays auditable, and its content is what was erased.
   */
  private AdmissionJournal.Entry excisionEntry(
      MemoryScope segment,
      String requestId,
      Instant at,
      String issuedBy,
      long erased,
      boolean redactable) {
    // No count here: the erasure hides the segment's lines and the purge pass removes and counts
    // them, on the certificate. Claiming a number no one has computed would be false.
    var detail =
        "erased "
            + erased
            + " memories for request "
            + requestId
            + " by "
            + issuedBy
            + (redactable
                ? "; journal lines naming this segment hidden, removed by the purge pass"
                : "; JOURNAL CANNOT REDACT -- entries naming this segment remain");
    return new AdmissionJournal.Entry(
            nextSequence(segment),
            at,
            segment.segmentKey(),
            requestId,
            AdmissionJournal.Outcome.EXCISED,
            java.util.Optional.empty(),
            java.util.Optional.empty(),
            java.util.Optional.empty(),
            detail)
        .naming(List.of());
  }

  /** The number of memories stored. */
  public int size() {
    return index.size();
  }

  @Override
  public void close() {
    closed = true;
    index.close();
    textIndex.ifPresent(TextIndex::close);
    documents.close();
  }

  /**
   * Whether {@link #close} has been called. A closed store may answer reads with nothing rather
   * than fail, so a count taken over it (the server's trust audit, #537) asks this instead of
   * reading 0 as a result.
   */
  public boolean isClosed() {
    return closed;
  }

  private volatile boolean closed;

  /**
   * Refuses a record write made without {@link #writeLock} (#338). Erasure deletes a segment under
   * that lock, so a write outside it can land after the deletion and put the erased record back
   * after the certificate; this makes the rule a failure on the first unlocked write rather than a
   * race found later.
   */
  private void requireWriteLock() {
    if (!Thread.holdsLock(writeLock)) {
      throw new IllegalStateException("record write without the store's write lock");
    }
  }

  /** Publishes both indexes together, so neither can be searched ahead of the other. */
  private void commitIndexes() {
    index.commit();
    textIndex.ifPresent(TextIndex::commit);
  }

  /**
   * Counts one repetition on the stored memory {@code id} (#85): {@link
   * com.integrallis.memory.api.model.Repetitions#KEY} incremented, {@link
   * com.integrallis.memory.api.model.Repetitions#REPEATED_AT_KEY} set to {@code now}. Neither key
   * enters the content hash, so the memory keeps its identity. Under {@link #writeLock}.
   *
   * @return whether a stored memory was counted
   */
  private boolean countRepetition(
      MemoryScope scope, String id, Instant now, CandidateAccess access) {
    // Through the access view, like every other read on the admission path: a duplicate is
    // counted only on a memory the writer's admission could see.
    var stored = candidate(scope, id, access).orElse(null);
    if (stored == null) {
      return false;
    }
    var count = com.integrallis.memory.api.model.Repetitions.count(stored.metadata()) + 1;
    // Rewritten in place, embedding unchanged (it is the same memory), in every store.
    writeWithExistingEmbedding(
        stored
            .withMetadata(com.integrallis.memory.api.model.Repetitions.KEY, String.valueOf(count))
            .withMetadata(
                com.integrallis.memory.api.model.Repetitions.REPEATED_AT_KEY, now.toString()));
    return true;
  }

  /**
   * Records that {@code record} was read at {@code now}, in the document store and the text index,
   * if it is still stored. Applied to the stored version, not the one recall ranked: an erasure, a
   * forget or a claim that landed since the read is kept, not overwritten (#338).
   *
   * <p><b>Not in the vector index (#339).</b> A touch changes {@code lastAccessedAt} and {@code
   * accessCount} and nothing else, and no vector index stores either ({@link
   * VectorIndex#upsertRecord}). Re-publishing the record anyway staged an identical entry, and on
   * the persistent vectors collection staged work means a whole new generation at the next commit:
   * every touching recall rewrote the collection (E129). Recall reads access bookkeeping from the
   * document store, which this still writes.
   */
  private void touch(MemoryRecord record, Instant now) {
    get(record.scope(), record.id()).ifPresent(stored -> rewrite(stored.withAccess(now)));
  }

  /**
   * Rewrites a stored record whose embedding is unchanged, in every store. Under {@link #writeLock}
   * only, and only over a record still stored: a rewrite never creates one (#338).
   *
   * @throws IllegalStateException when the lock is not held or the record is not stored
   */
  private void writeWithExistingEmbedding(MemoryRecord record) {
    rewrite(record);
    index.upsertRecord(record);
  }

  /**
   * Rewrites a stored record in the document store, the lookups and the text index, under the same
   * rules as {@link #writeWithExistingEmbedding}.
   */
  private void rewrite(MemoryRecord record) {
    requireWriteLock();
    var key = keyOf(record.scope(), record.id());
    var stored = documents.get(key).orElse(null);
    if (stored == null) {
      throw new IllegalStateException(
          "rewrite of " + record.id() + ", which is not stored in " + record.scope().segmentKey());
    }
    requireWithinClaimLimit(record, stored);
    rewriteRecord(key, record, stored);
    reindexLookups(record);
    textIndex.ifPresent(text -> text.index(record));
    // Every path that closes a record rewrites it here, so this is where a closed source is noticed
    // (#267); the cascade itself runs when the operation has journalled its own lines.
    if (derivedSourcePolicy != com.integrallis.memory.api.model.DerivedSourcePolicy.OFF
        && !isCurrent(record)) {
      var sourceKey = record.scope().segmentKey() + KEY_SEPARATOR + record.id();
      var derived = idsByDerivedSource.get(sourceKey);
      var merged = idsByMergeSurvivor.get(sourceKey);
      if ((derived != null && !derived.isEmpty())
          || (merged != null && !merged.isEmpty())
          || record.metadata().containsKey(TaskRevertPlan.REINSTATES_KEY)) {
        retiredSources.add(record);
      }
    }
  }

  private void write(MemoryRecord record, float[] embedding, CandidateAccess access) {
    requireWriteLock();
    requireStorableId(record.id());
    // #613: every decision that writes for a caller refuses a hidden id first
    // (hiddenIdRefusal); a path that reaches here without doing so must fail, never overwrite.
    if (hiddenIdRefusal(record, access) != null) {
      throw new IllegalStateException(
          "a write for access view "
              + access.id()
              + " would replace a stored record it may not reach; refuse it first (#613)");
    }
    requireDerivationWithinSegment(record, access);
    requireOwnedSupersessionMarker(record);
    var key = keyOf(record.scope(), record.id());
    // #696: a new id may not hold the link separator, except one it inherits (requireMintableId).
    if (record.id().indexOf(LINK_SEPARATOR) >= 0 && documents.get(key).isEmpty()) {
      requireMintableId(record.scope(), record.id(), access);
    }
    // A write over a stored record meets the claim limit as a rewrite does (#503). A new record is
    // not checked: it brings its claims with it (an import), and adding none to a stored one.
    if (record.validity().invalidations().size() > maxClaimsPerRecord) {
      documents.get(key).ifPresent(stored -> requireWithinClaimLimit(record, stored));
    }
    putRecord(key, record);
    reindexLookups(record);
    index.upsert(record, embedding);
    textIndex.ifPresent(text -> text.index(record));
  }

  /**
   * The reason a write under an id the segment already holds is refused (#613): the same words
   * whether the writer may read the record or not, and whoever owns it, so the answer names no
   * owner and does not say the record is hidden.
   */
  public static String idInUse(String id) {
    return "the id '" + id + "' is already in use";
  }

  /**
   * The refusal of {@code candidate} when its id names a stored record of the segment, current or
   * closed, that {@code access} does not admit (#613), else null. The store keys a record by its
   * segment and id only, so such a write would replace a record the writer may not read or write:
   * another agent's private memory, another user's private one, one above the writer's clearance.
   * The engine's own writes ({@link CandidateAccess#system()}) are never refused here.
   */
  private AdmissionDecision.Refused hiddenIdRefusal(
      MemoryRecord candidate, CandidateAccess access) {
    if (access.system()) {
      return null;
    }
    var stored = get(candidate.scope(), candidate.id());
    if (stored.isEmpty() || access.admits().test(stored.get())) {
      return null;
    }
    return new AdmissionDecision.Refused(candidate, idInUse(candidate.id()));
  }

  /**
   * Refuses an id the store cannot key unambiguously (#317): the key separator (U+001F) or any
   * other control character. A key is {@code <prefix><tenant>SEP<scope>SEP<id>}, so a separator in
   * the id would make the record's segment, and so its erasure epoch, read wrong.
   */
  static void requireStorableId(String id) {
    for (int i = 0; i < id.length(); i++) {
      if (Character.isISOControl(id.charAt(i))) {
        throw new IllegalArgumentException(
            "a memory id may not contain control characters (U+"
                + String.format("%04X", (int) id.charAt(i))
                + " at "
                + i
                + "); the key separator is reserved");
      }
    }
  }

  /**
   * The separator between the ids a record link names ({@code derivedFrom}, {@code supersededBy},
   * {@code sourceId} and the rest of {@code SecuredMemoryStore.RECORD_ID_KEYS}).
   */
  public static final char LINK_SEPARATOR = ',';

  /**
   * Refuses an id no new record of {@code scope}'s segment may be stored under (#696): one {@link
   * #requireStorableId} refuses, or one holding {@link #LINK_SEPARATOR} that it does not inherit.
   * Every link key splits its value on that separator, so a link to such a record would read as
   * links to ids that name nothing, and a reader would be shown the id whatever it may read. A
   * separator is inherited only from a record the caller may reach that shares the id's text up to
   * its last separator: a version derived from it (a task revert's {@code <id>~<revert>}, a
   * projection edit's reading, a re-import of its concept). Such an id is then read whole in links,
   * as its original is ({@link #linkedIds}).
   */
  public void requireMintableId(MemoryScope scope, String id, CandidateAccess access) {
    Objects.requireNonNull(access, "access");
    requireStorableId(id);
    if (id.indexOf(LINK_SEPARATOR) < 0 || inheritsSeparator(scope, id, access)) {
      return;
    }
    refuseSeparator(id);
  }

  private static void refuseSeparator(String id) {
    var at = id.indexOf(LINK_SEPARATOR);
    if (at >= 0) {
      throw new IllegalArgumentException(
          "a memory id may not contain '"
              + LINK_SEPARATOR
              + "' (at "
              + at
              + "): it separates the ids a record link names");
    }
  }

  /**
   * Whether a stored id of {@code scope}'s segment holding {@link #LINK_SEPARATOR} shares {@code
   * id}'s text up to and including its last separator (#696).
   */
  private boolean inheritsSeparator(MemoryScope scope, String id, CandidateAccess access) {
    var stem = id.substring(0, id.lastIndexOf(LINK_SEPARATOR) + 1);
    for (var stored : separatorIdsOf(scope)) {
      if (stored.startsWith(stem) && candidate(scope, stored, access).isPresent()) {
        return true;
      }
    }
    return false;
  }

  /** The stored ids of {@code scope}'s segment that hold {@link #LINK_SEPARATOR} (#696). */
  private java.util.Set<String> separatorIdsOf(MemoryScope scope) {
    if (!separatorIdsLoaded) {
      synchronized (writeLock) {
        if (!separatorIdsLoaded) {
          for (var key : rawDocuments.keysWithPrefix(RECORD_KEY_PREFIX)) {
            var rest = key.substring(RECORD_KEY_PREFIX.length());
            var holder = segmentKeyOf(rest);
            if (holder != null && rest.indexOf(LINK_SEPARATOR, holder.length() + 1) >= 0) {
              separatorIdsBySegment
                  .computeIfAbsent(holder, k -> newIdSet())
                  .add(rest.substring(holder.length() + 1));
            }
          }
          separatorIdsLoaded = true;
        }
      }
    }
    return separatorIdsBySegment.getOrDefault(scope.segmentKey(), java.util.Set.of());
  }

  /**
   * The entries of a record link value in {@code scope} (#696), in order, each stripped and blanks
   * kept as empty strings: the value split on {@link #LINK_SEPARATOR}, except that a run of entries
   * that together spell a stored id holding the separator is that one id (the longest such run
   * wins). Without this a record stored under such an id before they were refused is read as ids
   * that name nothing.
   */
  public List<String> linkedIds(MemoryScope scope, String value) {
    Objects.requireNonNull(scope, "scope");
    var parts = Objects.requireNonNull(value, "value").split(String.valueOf(LINK_SEPARATOR), -1);
    var whole = parts.length > 1 ? separatorIdsOf(scope) : java.util.Set.<String>of();
    var out = new ArrayList<String>(parts.length);
    for (var i = 0; i < parts.length; ) {
      var end = i + 1;
      String joined = null;
      for (var stored : whole) {
        var span = stored.split(String.valueOf(LINK_SEPARATOR), -1).length;
        if (i + span > end
            && i + span <= parts.length
            && String.join(String.valueOf(LINK_SEPARATOR), List.of(parts).subList(i, i + span))
                .strip()
                .equals(stored)) {
          end = i + span;
          joined = stored;
        }
      }
      out.add(joined != null ? joined : parts[i].strip());
      i = end;
    }
    return List.copyOf(out);
  }

  /**
   * Refuses a derived memory whose sources live in another segment.
   *
   * <p><b>What this protects.</b> Erasure works by segment: it sweeps every key under the segment's
   * prefix. Summaries, arcs, globals, compactions and trunks are all caught by that today, but only
   * because each happens to be written into its sources' own scope — nothing made it so. The first
   * derived record written outside that scope (a tenant rollup, a cohort summary) would survive an
   * erasure while restating exactly what the erasure destroyed, and {@code ErasureCertificate}
   * would still report {@code complete}. Nothing would fail; the guarantee would just quietly stop
   * being true.
   *
   * <p>So the invariant is enforced rather than relied upon, and enforced <em>fatally</em>. A
   * warning here would be the failure {@code AblationTest} exists to prevent, arriving through a
   * feature instead of a bug: the system would keep working, keep reporting success, and be wrong.
   * While this holds, segment erasure is complete by construction and needs no derivation walk.
   *
   * <p><b>Why absent sources are allowed.</b> Three states are distinguishable and only one is a
   * violation: a source in this segment is fine; a source that resolves nowhere is a source that
   * was legitimately forgotten or erased, and refusing every absent source would break compaction
   * over retired memories; a source that exists but is <em>not</em> in this segment is the leak.
   * {@link #segmentsById} answers the middle question globally in constant time, so the
   * cross-segment check costs a lookup per source rather than a scan. (It was the vector index's
   * bare-id {@code contains}, until the index was keyed by segment and id, #500.)
   *
   * <p><b>Why all-absent sources are refused (#340).</b> A derivation whose <em>every</em> source
   * is absent was likely computed before an erasure removed them, or before a forget that cascaded.
   * Allowing it would let post-erasure restatement slip through whenever the caller did not pass a
   * readEpoch. A derivation whose evidence was all individually forgotten is also refused, which is
   * the intended semantic change: a decision with no surviving evidence must be recomputed from
   * current sources, not re-stored.
   *
   * <p>Applied on admission only, not on the rewrite paths that bound validity or touch access
   * times — admission is where a derivation enters the store, and re-checking an already-admitted
   * record would only add a way for an unrelated erasure to break an unrelated write.
   */
  private void requireDerivationWithinSegment(MemoryRecord record, CandidateAccess access) {
    var sources = com.integrallis.memory.api.model.Derivation.sourceIdsOf(record);
    // Only for the system's own writes (#469 review). For a caller's write the answer must be the
    // same whether a cited id exists in another segment or nowhere at all, or refusing it would
    // tell the caller that some other tenant or user holds that id; so a caller's write is treated
    // as citing an absent source, which is allowed (requireNotAllSourcesAbsent still refuses a
    // decision whose every source is absent, alike). A caller cannot read another segment, so it
    // cannot restate one; the engine's own derivations (consolidation, trunks, dreaming) read only
    // their segment and keep this check.
    if (sources.isEmpty() || !access.system()) {
      return;
    }
    for (var sourceId : sources) {
      // The raw store, since the index is unfiltered too (#317): a source an erasure hid is in
      // this segment, merely unreadable, never "another segment".
      if (rawDocuments.contains(keyOf(record.scope(), sourceId))
          || !heldInAnotherSegment(sourceId, record.scope().segmentKey())) {
        continue;
      }
      throw new IllegalArgumentException(
          "derived memory "
              + record.id()
              + " in segment "
              + record.scope().segmentKey()
              + " lists source "
              + sourceId
              + ", which exists in another segment; a derived memory must live in the same segment"
              + " as its sources, or erasing that segment would leave this one restating it");
    }
  }

  /**
   * Refuses a derived memory whose every source is absent from its segment (#340).
   *
   * <p>A safety net for paths that do not pass a {@code readEpoch}: when every source a derivation
   * names is gone, the derivation was likely computed before an erasure removed them, or before a
   * forget that cascaded. Allowing it would let post-erasure restatement slip through. A derivation
   * whose evidence was all individually forgotten is also refused, which is the intended semantic
   * change: a decision with no surviving evidence must be recomputed from current sources, not
   * re-stored.
   */
  private void requireNotAllSourcesAbsent(MemoryRecord record, CandidateAccess access) {
    var sources = com.integrallis.memory.api.model.Derivation.sourceIdsOf(record);
    if (sources.isEmpty()) {
      return;
    }
    // #340: only decision-log records (which cite evidence read beforehand) are refused when
    // all their sources are absent. External references (tickets, documents) that never lived in
    // the store are still allowed, because they are not erasure-sensitive in the same way.
    if (!record
        .metadata()
        .containsKey(com.integrallis.memory.core.types.DecisionLog.RATIONALE_KEY)) {
      return;
    }
    // Only among the sources the writer may see (#469 review): a source another agent keeps
    // private counts as absent, so whether a write is refused does not reveal that it exists.
    var anyPresent =
        sources.stream().anyMatch(id -> candidate(record.scope(), id, access).isPresent());
    if (!anyPresent) {
      throw new IllegalArgumentException(
          "derived memory "
              + record.id()
              + " in segment "
              + record.scope().segmentKey()
              + " cites only sources that are absent from that segment; every source it names"
              + " was erased, forgotten, or never stored, so the derivation cannot be admitted");
    }
  }

  /**
   * Re-orders results to reduce near-duplicates, preserving the ranking's own ordering as input.
   */
  private List<MemoryRecord> diversify(List<MemoryRecord> recalled) {
    var asRanked = new ArrayList<ScoredId>(recalled.size());
    for (var i = 0; i < recalled.size(); i++) {
      asRanked.add(new ScoredId(recalled.get(i).id(), recalled.size() - i));
    }
    var byId = new java.util.HashMap<String, MemoryRecord>(recalled.size());
    recalled.forEach(memory -> byId.put(memory.id(), memory));
    // Each vector from its own record's segment (#500): ids are unique within a segment only.
    var order =
        new MaximalMarginalRelevance(settings.diversityLambda())
            .select(
                asRanked,
                id ->
                    Optional.ofNullable(byId.get(id))
                        .flatMap(memory -> index.vectorOf(memory.scope(), id)),
                recalled.size());
    return order.stream().map(hit -> byId.get(hit.id())).filter(Objects::nonNull).toList();
  }

  /**
   * Records a written record in the admission lookups.
   *
   * <p>Rewrites are additive on purpose. A record's content hash changes when its metadata does —
   * adding a {@code supersededBy} pointer is exactly that — so removing the old entry would need
   * the previous version, which the caller no longer holds. A stale hash entry costs one extra
   * candidate that the exact-duplicate check then rejects on the decoded record; a missing entry
   * would cost a duplicate admitted as new. Over-inclusion is the safe direction.
   */
  private void reindexLookups(MemoryRecord record) {
    claimIndex.index(record);
    var segment = record.scope().segmentKey();
    idsByContentHash
        .computeIfAbsent(segment + KEY_SEPARATOR + record.contentHash(), k -> newIdSet())
        .add(record.id());
    var claimKey = claimKeyOf(record);
    if (claimKey != null) {
      idsByClaimKey
          .computeIfAbsent(segment + KEY_SEPARATOR + claimKey, k -> newIdSet())
          .add(record.id());
      ownerById.put(segment + KEY_SEPARATOR + record.id(), record.scope().agentId().orElse(""));
    }
    segmentsById.computeIfAbsent(record.id(), k -> newIdSet()).add(segment);
    if (record.id().indexOf(LINK_SEPARATOR) >= 0) {
      separatorIdsBySegment.computeIfAbsent(segment, k -> newIdSet()).add(record.id());
    }
    for (var sourceId : com.integrallis.memory.api.model.Derivation.sourceIdsOf(record)) {
      idsByDerivedSource
          .computeIfAbsent(segment + KEY_SEPARATOR + sourceId, k -> newIdSet())
          .add(record.id());
    }
    var survivor = record.metadata().get(MERGED_INTO_KEY);
    if (survivor != null) {
      idsByMergeSurvivor
          .computeIfAbsent(segment + KEY_SEPARATOR + survivor, k -> newIdSet())
          .add(record.id());
    }
    var successor = record.metadata().get(SUPERSEDED_BY_KEY);
    if (successor != null) {
      idsBySuccessor
          .computeIfAbsent(segment + KEY_SEPARATOR + successor, k -> newIdSet())
          .add(record.id());
    }
    var reinstates = record.metadata().get(TaskRevertPlan.REINSTATES_KEY);
    if (reinstates != null) {
      idsByRevertReinstated
          .computeIfAbsent(segment + KEY_SEPARATOR + reinstates, k -> newIdSet())
          .add(record.id());
    }
  }

  /**
   * Whether a segment other than {@code segmentKey} holds a record {@code id}. The first call fills
   * {@link #segmentsById} from the document store's record keys, which name segment and id without
   * a decode (review of #505): a store opened without a reindex, or one that reindexed only some
   * segments as the CLI does, must refuse a cross-segment derivation as a fully reindexed one does.
   * Called under the write lock, as erasure, the only path that deletes records, runs.
   */
  private boolean heldInAnotherSegment(String id, String segmentKey) {
    requireWriteLock();
    if (!segmentsByIdLoaded) {
      for (var key : rawDocuments.keysWithPrefix(RECORD_KEY_PREFIX)) {
        var rest = key.substring(RECORD_KEY_PREFIX.length());
        var holder = segmentKeyOf(rest);
        if (holder != null) {
          segmentsById
              .computeIfAbsent(rest.substring(holder.length() + 1), k -> newIdSet())
              .add(holder);
        }
      }
      segmentsByIdLoaded = true;
    }
    var holders = segmentsById.get(id);
    return holders != null && (holders.size() > 1 || !holders.contains(segmentKey));
  }

  private static java.util.Set<String> newIdSet() {
    return java.util.concurrent.ConcurrentHashMap.newKeySet();
  }

  /**
   * The relations of the claims in a scope a caller may read, and how many claims were withheld.
   *
   * @param predicates the relations, most frequent first among the claims {@code ownerVisible}
   *     admits, each with at least one claim {@code readable} admits
   * @param withheld the claims left out: those {@code ownerVisible} refused, plus those read and
   *     refused by {@code readable}
   */
  public record Vocabulary(List<String> predicates, int withheld) {
    public Vocabulary {
      predicates = List.copyOf(predicates);
    }
  }

  /**
   * The relations this scope already holds among the claims a caller may read, most frequent first:
   * the vocabulary a caller's fact extraction is offered (#489).
   *
   * <p>Cost, which is on every fact-extracting write: the claim-key index is walked in memory, and
   * claims are filtered by their owning agent through an index ({@code ownerVisible}) without being
   * read. Records are read only to confirm a relation: for each relation in order, its claims are
   * read until one {@code readable} admits, so a call reads about one record per relation offered
   * plus those {@code readable} refuses, never the segment.
   *
   * @param scope the scope to read
   * @param limit at most this many relations
   * @param ownerVisible whether a claim owned by this agent ({@code ""} for none) may count
   * @param readable whether a read claim may count (clearance, visibility, the owner again)
   */
  public Vocabulary knownPredicates(
      MemoryScope scope,
      int limit,
      java.util.function.Predicate<String> ownerVisible,
      java.util.function.Predicate<MemoryRecord> readable) {
    Objects.requireNonNull(ownerVisible, "ownerVisible");
    Objects.requireNonNull(readable, "readable");
    var segment = scope.segmentKey();
    var prefix = segment + KEY_SEPARATOR;
    var idsByPredicate = new java.util.HashMap<String, List<String>>();
    var withheld = 0;
    for (var entry : idsByClaimKey.entrySet()) {
      var key = entry.getKey();
      if (!key.startsWith(prefix)) {
        continue;
      }
      var claim = key.substring(prefix.length());
      var split = claim.lastIndexOf(KEY_SEPARATOR);
      if (split < 0) {
        continue;
      }
      var predicate = claim.substring(split + 1);
      if (predicate.isBlank()) {
        continue;
      }
      for (var id : entry.getValue()) {
        if (ownerVisible.test(ownerById.getOrDefault(prefix + id, ""))) {
          idsByPredicate.computeIfAbsent(predicate, k -> new ArrayList<>()).add(id);
        } else {
          withheld++;
        }
      }
    }
    var ordered =
        idsByPredicate.entrySet().stream()
            .sorted(
                java.util.Map.Entry.<String, List<String>>comparingByValue(
                        java.util.Comparator.comparingInt(List::size))
                    .reversed()
                    .thenComparing(java.util.Map.Entry::getKey))
            .toList();
    var out = new ArrayList<String>();
    for (var entry : ordered) {
      if (out.size() >= Math.max(0, limit)) {
        break;
      }
      for (var id : entry.getValue()) {
        var record = get(scope, id).orElse(null);
        if (record == null) {
          continue;
        }
        if (readable.test(record)) {
          out.add(entry.getKey());
          break;
        }
        withheld++;
      }
    }
    return new Vocabulary(out, withheld);
  }

  /**
   * {@link #knownPredicates} counting only the claims {@code access} admits, for admission's
   * equivalence widening (#475 review): a relation the view hides is not one the candidate's
   * relation can be widened to.
   */
  private List<String> knownPredicatesVisible(
      MemoryScope scope, int limit, CandidateAccess access) {
    var prefix = scope.segmentKey() + KEY_SEPARATOR;
    var counts = new java.util.HashMap<String, Integer>();
    for (var entry : idsByClaimKey.entrySet()) {
      var key = entry.getKey();
      if (!key.startsWith(prefix)) {
        continue;
      }
      var claim = key.substring(prefix.length());
      var split = claim.lastIndexOf(KEY_SEPARATOR);
      if (split < 0) {
        continue;
      }
      var predicate = claim.substring(split + 1);
      if (predicate.isBlank()) {
        continue;
      }
      var visible =
          access == CandidateAccess.ALL
              ? entry.getValue().size()
              : candidates(Lookup.CLAIM, scope, claim, access).size();
      if (visible > 0) {
        counts.merge(predicate, visible, Integer::sum);
      }
    }
    return counts.entrySet().stream()
        .sorted(java.util.Map.Entry.<String, Integer>comparingByValue().reversed())
        .limit(Math.max(0, limit))
        .map(java.util.Map.Entry::getKey)
        .toList();
  }

  /** The {@code (subject, predicate)} pair that identifies a claim, or null for a non-claim. */
  private static String claimKeyOf(MemoryRecord record) {
    var subject = record.metadata().get("subject");
    var predicate = record.metadata().get("predicate");
    return subject == null || predicate == null ? null : subject + KEY_SEPARATOR + predicate;
  }

  /**
   * The segment's records with {@code claim}'s subject and predicate, any state, {@code claim}
   * included, from the admission lookup rather than a scan (#267): a claim's history, where a claim
   * it closed is found. Empty for a record without claim shape.
   */
  public List<MemoryRecord> withClaimKeyOf(MemoryRecord claim) {
    Objects.requireNonNull(claim, "claim");
    var key = claimKeyOf(claim);
    return key == null ? List.of() : lookup(idsByClaimKey, claim.scope(), key);
  }

  /**
   * The segment's records stored under {@code contentHash}, any state, from the admission lookup
   * rather than a scan (#267). The lookup is additive within this process, so a record whose hash
   * later changed (a {@code supersededBy} pointer added) is still found by the hash it had; after a
   * reopen only current hashes are indexed. What a narration resolves a closing claim's cause by.
   */
  public List<MemoryRecord> withContentHash(MemoryScope scope, String contentHash) {
    Objects.requireNonNull(scope, "scope");
    Objects.requireNonNull(contentHash, "contentHash");
    return lookup(idsByContentHash, scope, contentHash);
  }

  /** The records a lookup names, decoded — a handful, not the segment. */
  private List<MemoryRecord> lookup(
      java.util.Map<String, java.util.Set<String>> from, MemoryScope scope, String key) {
    var ids = from.get(scope.segmentKey() + KEY_SEPARATOR + key);
    if (ids == null || ids.isEmpty()) {
      return List.of();
    }
    var found = new ArrayList<MemoryRecord>(ids.size());
    for (var id : ids) {
      get(scope, id).ifPresent(found::add);
    }
    return found;
  }

  /**
   * Composes the record key from the segment and the identifier.
   *
   * <p>Namespacing lives here, in the engine, rather than being left to each caller: two tenants
   * may legitimately use the same identifier, and nothing but this method decides they do not
   * collide.
   */
  private static String keyOf(MemoryScope scope, String id) {
    return keyPrefixOf(scope) + id;
  }

  /**
   * Every record in a segment shares this prefix, which is what makes segment-wide erasure a scan.
   */
  private static String keyPrefixOf(MemoryScope scope) {
    return RECORD_KEY_PREFIX + scope.segmentKey() + KEY_SEPARATOR;
  }

  /**
   * The epoch a journal line is stamped with (#317): the epoch of the record it describes, when
   * that record is stored, so a line written after the write lock was released (an inferred claim,
   * an invalidation event) cannot outlive an erasure of the record it names; otherwise its
   * segment's current epoch.
   */
  private long journalStampOf(AdmissionJournal.Entry entry) {
    var segmentKey = entry.scope();
    var current = epochOf(segmentKey);
    var sep = segmentKey.indexOf(KEY_SEPARATOR);
    if (sep < 0 || entry.recordId().isEmpty()) {
      return current;
    }
    var stored =
        rawDocuments.get(RECORD_KEY_PREFIX + segmentKey + KEY_SEPARATOR + entry.recordId());
    return stored.map(value -> Math.min(current, stampOf(value))).orElse(current);
  }

  /**
   * The documents with every record and review item stamped below its segment's current erasure
   * epoch left out of every read (#317). Writes pass through.
   */
  private final class BelowEpochHidden implements DocumentStore {
    private final DocumentStore raw;

    BelowEpochHidden(DocumentStore raw) {
      this.raw = raw;
    }

    /** The segment key of a record or review key; null for any other key. */
    private String segmentOf(String key) {
      String rest;
      if (key.startsWith(RECORD_KEY_PREFIX)) {
        rest = key.substring(RECORD_KEY_PREFIX.length());
      } else if (key.startsWith(REVIEW_KEY_PREFIX)) {
        rest = key.substring(REVIEW_KEY_PREFIX.length());
      } else {
        return null;
      }
      return segmentKeyOf(rest);
    }

    private boolean hidden(String key, String value) {
      var segmentKey = segmentOf(key);
      if (segmentKey == null) {
        return false;
      }
      if (stampOf(value) < epochOf(segmentKey)) {
        return true;
      }
      var ids = erasedRecordIds.get(segmentKey);
      if (ids == null || ids.isEmpty()) {
        return false;
      }
      if (key.startsWith(RECORD_KEY_PREFIX)) {
        return ids.contains(key.substring(RECORD_KEY_PREFIX.length() + segmentKey.length() + 1));
      }
      return reviewNames(ReviewItemCodec.decode(unstamped(value)), ids);
    }

    @Override
    public void put(String key, String value) {
      raw.put(key, value);
    }

    @Override
    public void put(String key, String value, java.time.Duration ttl) {
      raw.put(key, value, ttl);
    }

    @Override
    public boolean putIfAbsent(String key, String value) {
      return raw.putIfAbsent(key, value);
    }

    @Override
    public Optional<String> get(String key) {
      return raw.get(key).filter(value -> !hidden(key, value));
    }

    @Override
    public boolean contains(String key) {
      return get(key).isPresent();
    }

    @Override
    public boolean delete(String key) {
      return raw.delete(key);
    }

    @Override
    public List<String> keysWithPrefix(String prefix) {
      var keys = raw.keysWithPrefix(prefix);
      if (!prefix.startsWith(RECORD_KEY_PREFIX) && !prefix.startsWith(REVIEW_KEY_PREFIX)) {
        return keys;
      }
      var out = new ArrayList<String>(keys.size());
      for (var key : keys) {
        if (get(key).isPresent()) {
          out.add(key);
        }
      }
      return out;
    }

    @Override
    public int size() {
      return raw.size();
    }

    @Override
    public void clear() {
      raw.clear();
    }

    @Override
    public void compact() {
      raw.compact();
    }

    @Override
    public void close() {
      raw.close();
    }
  }
}
