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
package com.integrallis.memory.facade;

import com.integrallis.memory.api.admission.AdmissionDecision;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.erasure.ErasureCertificate;
import com.integrallis.memory.api.extraction.MemoryExtractor;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.PromotionResult;
import com.integrallis.memory.api.model.WorkingMemory;
import com.integrallis.memory.api.provenance.Verification;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.store.DocumentStore;
import com.integrallis.memory.api.store.TextIndex;
import com.integrallis.memory.api.store.VectorIndex;
import com.integrallis.memory.core.Compaction;
import com.integrallis.memory.core.LifecycleMaintenance;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.WindowedEmbedder;
import com.integrallis.memory.core.WorkingMemorySessions;
import com.integrallis.memory.core.graph.ClaimTrunk;
import com.integrallis.memory.core.types.TypeRegistry;
import com.integrallis.memory.security.MemoryAccessEvaluator;
import com.integrallis.memory.security.PiiHandling;
import com.integrallis.memory.security.PiiProtector;
import com.integrallis.memory.security.PolicyAccessEvaluator;
import com.integrallis.memory.security.RegexPiiProtector;
import com.integrallis.memory.security.SecuredMemoryStore;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * The memory system as one object: stores, security, sessions, extraction, admission and lifecycle
 * assembled behind a builder whose only required argument is something that can embed.
 *
 * <p>Every operation takes a {@link Principal}; there is no unsecured path through the facade —
 * security is what the enterprise foundations made non-optional, and the facade is where that
 * promise is kept for plain-Java callers. Applications wanting the raw engine can still assemble
 * the parts themselves; this class is the paved road.
 *
 * <p>Defaults are the embedded in-JVM stores, the policy evaluator, pattern-based PII annotation,
 * hybrid retrieval at the measured settings, admission with dedup and contradiction detection, and
 * the discovered type registry. Everything is overridable before {@link Builder#build()}.
 */
public final class Memory implements AutoCloseable {

  private final MemoryStore engine;
  private final SecuredMemoryStore secured;

  /**
   * The secured store's engine token, claimed when the store is built and never handed out (review
   * of #467): only this facade's own derivations write the provenance only the engine stamps,
   * however the store is reached ({@link #secured()} included).
   */
  private final SecuredMemoryStore.EngineToken engineToken;

  private final WorkingMemorySessions sessions;

  /** The background purge that removes erased segments' bytes from the disk (#317). */
  private final ErasurePurge erasurePurge;

  private final LifecycleMaintenance lifecycle;
  private final Compaction curation;
  private final WindowedEmbedder embedder;
  private final TypeRegistry types;
  private final AdmissionSettings admission;
  private final MemoryGovernor governor;

  /** Builds a host's tier a removal must reach before it is handed to the tiers (#566). */
  private final java.util.function.Consumer<MemoryScope> tierBuilder;

  /** The wide compaction summaries a pin or the trust gate kept, already logged (#629). */
  private final java.util.Set<String> wideSummariesReportedKept =
      java.util.concurrent.ConcurrentHashMap.newKeySet();

  private final Clock clock;
  private final com.integrallis.memory.core.dreaming.DreamCadence dreaming;
  private final ProposalReview review;
  private final Map<String, Long> tornBytesDropped;
  private final DocumentStore attachmentStore;

  /**
   * The partition ACLs (#459 S3), kept beside the attachments in their store under their own
   * prefix, so they survive a restart wherever attachments do.
   */
  private final com.integrallis.memory.security.PartitionAcls partitionAcls;

  private final boolean taskOutcomeGate;
  private final com.integrallis.memory.core.projection.ProjectionPolicy projectionPolicy;

  /** The policy used by both served and on-disk projections. */
  public com.integrallis.memory.core.projection.ProjectionPolicy projectionPolicy() {
    return projectionPolicy;
  }

  private final java.util.function.BiFunction<
          Principal, MemoryScope, com.integrallis.memory.api.provenance.Trust>
      writerTrust;
  private final com.integrallis.memory.core.packing.ContextAssembler contextAssembler;
  private final com.integrallis.memory.api.packing.ContextTiers contextTiers;
  private final com.integrallis.memory.core.packing.TieredContextAssembler tieredAssembler;
  private final ContextWindows contextWindows;

  private final com.integrallis.memory.store.embedded.StoreDirectoryLock directoryLock;

  /** The durable storage the stores came from (#61), closed after them; {@code null} if none. */
  private final com.integrallis.memory.api.store.DurableStorage durableStorage;

  private final java.util.concurrent.atomic.AtomicBoolean closed =
      new java.util.concurrent.atomic.AtomicBoolean();

  /** Serializes every task scope's reads and writes of its session (#292). */
  private final Object taskLock = new Object();

  /**
   * The consolidation tiers built over this facade ({@link #consolidation}), by segment key (#267,
   * #309): a removal through {@link #invalidate} or {@link #forgetApply} is handed to them, and
   * {@link #erase} runs with them excluded and empties them. Held weakly, so a tier its owner drops
   * is not kept alive here.
   */
  private final Map<String, java.util.Set<com.integrallis.memory.core.consolidation.Consolidation>>
      tiers = new java.util.concurrent.ConcurrentHashMap<>();

  private Memory(
      Builder builder, com.integrallis.memory.store.embedded.StoreDirectoryLock directoryLock) {
    this.directoryLock = directoryLock;
    this.durableStorage = builder.durableStorage;
    // Embeds what fits: a text the model refuses for its length is split and pooled, never
    // refused by the store (#65).
    this.embedder = WindowedEmbedder.over(builder.embedder);
    this.engine =
        new MemoryStore(
            builder.documentStore,
            builder.vectorIndex,
            builder.textIndex,
            builder.retrieval,
            builder.reranker,
            builder.rerankOverFetch);
    engine.intentClassifier(builder.intentClassifier);
    this.attachmentStore = builder.attachmentStore;
    this.taskOutcomeGate = builder.taskOutcomeGate;
    this.projectionPolicy = builder.projectionPolicy;
    this.writerTrust = builder.writerTrust;
    this.contextAssembler =
        com.integrallis.memory.core.packing.ContextAssembler.builder()
            .strategy(builder.contextStrategy)
            .budgetTokens(builder.contextBudgetTokens)
            .slices(builder.contextSlices)
            .build();
    this.contextTiers = builder.contextTiers;
    this.tieredAssembler =
        contextTiers.enabled()
            ? new com.integrallis.memory.core.packing.TieredContextAssembler(
                contextTiers,
                builder.contextBudgetTokens,
                new com.integrallis.memory.api.text.CharactersPerTokenEstimator())
            : null;
    this.contextWindows =
        new ContextWindows(builder.contextWindowMaximum, builder.contextWindowLifetime);
    this.secured =
        new SecuredMemoryStore(
            engine,
            builder.evaluator,
            builder.pii,
            builder.piiHandling,
            attachmentStore == null
                ? new com.integrallis.memory.security.Attachments()
                : new com.integrallis.memory.security.Attachments(attachmentStore));
    this.partitionAcls =
        attachmentStore == null
            ? new com.integrallis.memory.security.PartitionAcls(null, engine::erasureEpoch)
            : new com.integrallis.memory.security.PartitionAcls(
                attachmentStore, engine::erasureEpoch);
    this.engineToken = secured.claimEngineToken();
    this.clock = builder.clock;
    this.pendingForgets =
        new com.integrallis.memory.core.PreviewRegistry<>(
            clock, java.time.Duration.ofMinutes(10), 1024, 128);
    // Dreaming's triggers (#30) are observed where the events happen: turns on the sessions
    // tier's one append path, admissions at the governor every admitting path reports to, session
    // ends in clearSession, and the schedule on the ticker. All off unless configured.
    this.dreaming =
        new com.integrallis.memory.core.dreaming.DreamCadence(
            builder.dreamTriggers,
            builder.dreamJob(),
            engine,
            this::transcriptsOf,
            builder.clock,
            builder.dreamTicker);
    var cadence = this.dreaming;
    var listener = builder.sessionListener;
    this.sessions =
        new WorkingMemorySessions(
            builder.sessionStore,
            engine,
            new com.integrallis.memory.api.extraction.WorkingMemoryListener() {
              @Override
              public void messageAppended(MemoryScope session, MemoryMessage message) {
                listener.messageAppended(session, message);
                cadence.turnAppended(session);
              }

              @Override
              public void sessionPromoted(
                  MemoryScope session, com.integrallis.memory.api.model.PromotionResult result) {
                listener.sessionPromoted(session, result);
              }

              @Override
              public void stagedDiscarded(
                  MemoryScope session,
                  com.integrallis.memory.api.extraction.WorkingMemoryListener.Discard reason,
                  List<MemoryRecord> discarded) {
                listener.stagedDiscarded(session, reason, discarded);
              }
            });
    // Secret redaction on write (#463): the secured store's switch and count, applied to every
    // turn and staged memory the sessions tier stores.
    secured.secretRedaction(builder.secretRedaction);
    // A task's structural session data names no one's words (#460).
    TaskScope.registerStructuralKeys(sessions);
    var securedStore = this.secured;
    sessions.turnRedactor(
        new WorkingMemorySessions.TurnRedactor() {
          @Override
          public Redacted redact(String text) {
            var redaction = securedStore.redactSecrets(text);
            return new Redacted(redaction.text(), redaction.findings().size());
          }

          @Override
          public Redacted redactValue(String key, String value) {
            return SecuredMemoryStore.redactsMetadataKey(key)
                ? redact(value)
                : new Redacted(value, 0);
          }

          @Override
          public void counted(int secrets) {
            securedStore.countRedacted(secrets);
          }
        });
    engine.erasureLedger(
        builder.erasureLedger != null
            ? builder.erasureLedger
            : com.integrallis.memory.api.erasure.ErasureLedger.inMemory());
    engine.purgeWindow(builder.purgeWindow);
    // A reader (a host that does not resume erasures here) hides re-applied erasures in a journal
    // but never rewrites it (#317); a journal is optional, none() when not given.
    engine.writer(builder.resumeErasuresOnBuild);
    engine.admissionJournal(
        builder.admissionJournal != null
            ? builder.admissionJournal
            : com.integrallis.memory.api.admission.AdmissionJournal.none());
    this.erasurePurge =
        new ErasurePurge(
            engine,
            sessions,
            builder.clock,
            builder.purgeMargin,
            builder.purgeBatch,
            builder.purgeScheduling);
    erasurePurge.addRestoreGuard(
        new ErasurePurge.RestoreGuard() {
          @Override
          public boolean supportsRecordErasure() {
            return true;
          }

          @Override
          public int eraseRestored(ErasureCertificate erasure) {
            return erasure.selection().isEmpty()
                    && partitionAcls.dropBelow(erasure.segment(), erasure.segmentEpoch())
                ? 1
                : 0;
          }
        });
    // Kept dreaming proposals are erased by epoch on the roll-forward path too (#317).
    erasurePurge.addRestoreGuard(
        new ErasurePurge.RestoreGuard() {
          @Override
          public boolean supportsRecordErasure() {
            return true;
          }

          @Override
          public int eraseRestored(ErasureCertificate erasure) {
            return erasure.selection().isPresent()
                ? dreaming.discardSelectedErasure(erasure.segment())
                : dreaming.discardBelow(erasure.segment(), erasure.segmentEpoch());
          }
        });
    // Durable storage that keeps older copies removes them in every pass, after the stores were
    // compacted and before anything is certified PURGED (#61). Registered before the resume below,
    // so a purge on build cannot certify over copies it never reached.
    if (durableStorage != null) {
      erasurePurge.addStep("durable storage history", durableStorage::purgeHistory);
    }
    this.lifecycle = new LifecycleMaintenance(builder.types, builder.maintenanceWriterId);
    this.curation = new Compaction(builder.maintenanceWriterId);
    this.types = builder.types;
    this.admission = builder.admission;
    this.tierBuilder = builder.tierBuilder;
    var observer = builder.governor;
    this.governor =
        decision -> {
          observer.onAdmission(decision);
          cadence.admitted(decision);
          noteSuperseded(decision);
        };
    // Acceptance writes through the same secured store, embedder, settings and governor as
    // remember and supersede (#29): a proposal is never applied around them.
    this.review =
        new ProposalReview(
            engine,
            secured,
            engineToken,
            dreaming,
            embedder::embed,
            admission,
            governor,
            builder.clock,
            // What an accepted proposal closed leaves every tier over the segment (#609), as a
            // deduplication's retirements do (#567).
            this::retireFromTiers);
    var dropped = new java.util.LinkedHashMap<String, Long>();
    if (builder.documentStore
        instanceof com.integrallis.memory.store.embedded.FileDocumentStore memories) {
      dropped.put("memories", memories.tornBytesDropped());
    }
    if (builder.sessionStore
        instanceof com.integrallis.memory.store.embedded.FileDocumentStore sessionLog) {
      dropped.put("sessions", sessionLog.tornBytesDropped());
    }
    if (builder.attachmentStore
        instanceof com.integrallis.memory.store.embedded.FileDocumentStore attachmentLog) {
      dropped.put("attachments", attachmentLog.tornBytesDropped());
    }
    this.tornBytesDropped = Map.copyOf(dropped);
    this.fileStores =
        java.util.stream.Stream.of(
                builder.documentStore, builder.sessionStore, builder.attachmentStore)
            .filter(com.integrallis.memory.store.embedded.FileDocumentStore.class::isInstance)
            .map(com.integrallis.memory.store.embedded.FileDocumentStore.class::cast)
            .toList();
    this.fileJournal =
        builder.admissionJournal
                instanceof com.integrallis.memory.api.admission.AdmissionJournal.FileJournal file
            ? file
            : null;
    // Stores beside the facade (#445 review): each erasure step runs inside every erasure, is the
    // store's restore guard (so a pass and a roll-forward re-run it; one that throws leaves the
    // erasure BEGUN, uncertified), and each purge step rewrites its store in every pass. Registered
    // before the resume below, so an erasure resumed on build reaches them too.
    // Each step is its store's restore guard (#871): whether it covers selected-record erasure,
    // and its pre-check, are the store's own.
    var steps = new java.util.ArrayList<java.util.function.Consumer<ErasureCertificate>>();
    for (var guard : builder.erasureSteps) {
      erasurePurge.addRestoreGuard(guard);
      steps.add(guard::eraseRestored);
    }
    this.erasureSteps = List.copyOf(steps);
    builder.purgeSteps.forEach(erasurePurge::addStep);
    // Before the resume below (fifth review): a store beside the facade binds to this memory's
    // erasure epochs first, so its restore guard can check its stamps against them on resume.
    for (var hook : builder.onBuilt) {
      hook.accept(this);
    }
    if (builder.resumeErasuresOnBuild) {
      repairAsWriter();
      erasurePurge.resume();
    }
  }

  // ------------------------------------------------------------------
  // Long-term memory
  // ------------------------------------------------------------------

  /**
   * How the embedder's window has been handled so far: the policy's name and how many texts were
   * longer than the window and were split and pooled rather than refused (#65).
   */
  public WindowedEmbedder.Stats longTexts() {
    return embedder.stats();
  }

  /** Admits a memory as the caller: embedded here, deduplicated, contradiction-checked. */
  public AdmissionDecision remember(Principal who, MemoryRecord record) {
    return remember(who, record, admission);
  }

  /**
   * Admits a memory the caller derived from what it read (#317, #340): {@code readEpoch} is the
   * segment's {@code engine().erasureEpoch(scope)}, captured before the caller read the sources. If
   * the segment was erased since, the write is refused with {@code
   * MemoryStore.StaleErasureEpochException}, so a decision or summary computed from erased data is
   * never written; the caller reads again (the erased data is gone) or drops it. The store cannot
   * see a caller's reads, so this is the way a client derivation is held to the same rule as the
   * system's own.
   */
  public AdmissionDecision remember(Principal who, MemoryRecord record, long readEpoch) {
    return superseding(
        who,
        () ->
            secured.admit(
                who,
                heldAsWriter(who, record),
                embedder::embed,
                admission,
                governor,
                clock.instant(),
                readEpoch));
  }

  /**
   * Admits a claim the document path's extractor found in text the caller stored (#269): checked as
   * the caller's own write (a key only the engine writes, {@code assertedBy} among them, is
   * refused), then, with extraction attribution on, stamped {@code assertedBy=document} by the
   * engine, and admitted under this facade's settings.
   */
  public AdmissionDecision rememberExtracted(Principal who, MemoryRecord fact) {
    return rememberExtracted(who, fact, null);
  }

  /**
   * As {@link #rememberExtracted(Principal, MemoryRecord)}, for a fact extracted from what the
   * caller read at erasure epoch {@code readEpoch} (#340).
   */
  public AdmissionDecision rememberExtracted(Principal who, MemoryRecord fact, long readEpoch) {
    return rememberExtracted(who, fact, Long.valueOf(readEpoch));
  }

  private AdmissionDecision rememberExtracted(Principal who, MemoryRecord fact, Long readEpoch) {
    // One admission pass, as remember's: the caller's checks and the PII policy on the record as
    // the caller sent it, then the engine's stamp on what they prepared (review of #672).
    var on =
        admission.extractionPolicy().attribution()
            != com.integrallis.memory.api.extraction.ExtractionAttribution.OFF;
    return superseding(
        who,
        () ->
            secured.admitStamped(
                engineToken,
                who,
                heldAsWriter(who, fact),
                prepared ->
                    on
                        ? prepared.withMetadata(
                            com.integrallis.memory.api.extraction.ExtractionAttribution
                                .ASSERTED_BY_KEY,
                            com.integrallis.memory.api.extraction.ExtractionAttribution.DOCUMENT)
                        : prepared,
                embedder::embed,
                admission,
                governor,
                clock.instant(),
                readEpoch));
  }

  /**
   * Admits under caller-chosen admission settings.
   *
   * <p>For records this system derived rather than received. A summary or a trunk is addressed by
   * what it was derived from, not by its text, and near-duplicate detection over it reports a
   * resemblance that is intended — while costing a vector search over the whole segment per write.
   */
  public AdmissionDecision remember(
      Principal who, MemoryRecord record, AdmissionSettings settings) {
    return superseding(
        who,
        () ->
            secured.admit(
                who,
                heldAsWriter(who, record),
                embedder::embed,
                settings,
                governor,
                clock.instant()));
  }

  /**
   * As {@link #remember(Principal, MemoryRecord, AdmissionSettings)}, for a record the caller
   * derived from what it read at erasure epoch {@code readEpoch} (#340): refused, writing nothing,
   * if the segment was erased since, checked under the store's lock at write time.
   */
  public AdmissionDecision remember(
      Principal who, MemoryRecord record, AdmissionSettings settings, long readEpoch) {
    return superseding(
        who,
        () ->
            secured.admit(
                who,
                heldAsWriter(who, record),
                embedder::embed,
                settings,
                governor,
                clock.instant(),
                readEpoch));
  }

  /**
   * {@code record} with the trust its writer's source earns ({@link Builder#writerTrust}) when it
   * states none and that trust is below {@link
   * com.integrallis.memory.api.provenance.Trust#REPORTED} (#651): the one place a caller's write is
   * held as its source is, whichever surface it came through. Never raises: a level at or above
   * REPORTED changes nothing, since raising is bound to a credential the surface checks
   * (memory-server's {@code X-Trust-Credential}). A record that states a trust is the surface's
   * assignment and is left as it is; no shipped surface lets a request state one.
   */
  MemoryRecord heldAsWriter(Principal who, MemoryRecord record) {
    if (record.metadata().containsKey(com.integrallis.memory.api.provenance.Trust.TRUST_KEY)) {
      return record;
    }
    var earned = writerTrustFor(who, record.scope());
    return earned.compareTo(com.integrallis.memory.api.provenance.Trust.REPORTED) < 0
        ? record.withMetadata(
            com.integrallis.memory.api.provenance.Trust.TRUST_KEY, earned.declared())
        : record;
  }

  /**
   * The trust {@code who}'s source earns writing into {@code scope}; REPORTED unless configured.
   */
  private com.integrallis.memory.api.provenance.Trust writerTrustFor(
      Principal who, MemoryScope scope) {
    return Objects.requireNonNull(writerTrust.apply(who, scope), "writerTrust answered null");
  }

  /** Hybrid recall (meaning and keywords) of what the caller may see. */
  public List<MemoryRecord> recall(Principal who, MemoryScope scope, String query, int k) {
    return recall(who, scope, query, k, MemoryFilter.any());
  }

  /**
   * Hybrid recall narrowed by a filter, evaluated <em>during</em> retrieval rather than after it.
   *
   * <p>The distinction is the whole point of this overload. Retrieving k records and then dropping
   * the ones that fail the filter does not return k filtered records — it returns however many of
   * an unfiltered top-k happened to match, which for a selective filter is usually none. Measured
   * here 2026-09-04: asking for 30 arc summaries over a novel stored as 440 chunks returned between
   * zero and four, because the summaries had to out-rank the chunks to survive a filter applied too
   * late. Three of ten novels answered with no context at all, and the failure reads as "retrieval
   * found nothing" rather than as the paging bug it is.
   */
  public List<MemoryRecord> recall(
      Principal who, MemoryScope scope, String query, int k, MemoryFilter filter) {
    return recall(who, scope, query, k, filter, true);
  }

  /**
   * Hybrid recall narrowed by a filter, with the access-time write-back chosen by the caller
   * (#128). Recall records each read by default, and that write-back changes later rankings; with
   * {@code touch} false the call is a pure read, so two recalls can be compared or diffed without
   * the first having moved the second.
   *
   * @param touch whether each returned memory records the read
   */
  public List<MemoryRecord> recall(
      Principal who, MemoryScope scope, String query, int k, MemoryFilter filter, boolean touch) {
    return secured.recall(
        who, scope, query, embedder.embed(query), k, filter, clock.instant(), touch);
  }

  /**
   * One recall over explicitly authorized partitions in encounter order: primary first, then
   * supplementary partitions backfill remaining ranked slots. The host binds each partition's
   * caller before invoking this method. Every result passes its partition's secured recall; no
   * score comparison across partitions is implied. Only the primary writes access times back.
   *
   * @param callers ordered partition/caller bindings within one tenant
   * @param query the query to embed once and apply to each selected partition
   * @param k maximum ranked results; current versions and additional graph evidence may follow, as
   *     in single-partition recall
   * @param filter the filter applied during each partition's retrieval
   * @param touch whether the primary partition records access times
   * @return the secured results in primary-first order
   */
  public List<MemoryRecord> recall(
      java.util.SequencedMap<MemoryScope, Principal> callers,
      String query,
      int k,
      MemoryFilter filter,
      boolean touch) {
    return secured.recall(callers, query, embedder.embed(query), k, filter, clock.instant(), touch);
  }

  /**
   * What a recall served, and the manifest that says what it served and why each other candidate
   * was left out (#519).
   *
   * @param records the records served, as {@link #recall} returns them
   * @param manifest the recall's manifest
   */
  public record Recalled(
      List<MemoryRecord> records, com.integrallis.memory.api.query.RecallManifest manifest) {
    public Recalled {
      records = List.copyOf(records);
      Objects.requireNonNull(manifest, "manifest");
    }
  }

  /**
   * Recall as {@link #recall(Principal, MemoryScope, String, int, MemoryFilter, boolean)}, with the
   * recall's manifest (#519): each record served with its type, owner, version and estimated
   * tokens; each readable candidate left out with the rule that left it out; how many candidates
   * the caller may not read, never which; and the request hash, policy version, instants and
   * erasure epoch it ran under. Nothing is stored: the manifest exists only in what this returns.
   *
   * <p>{@code context} is folded into the request hash: the canonical form of whatever a caller's
   * own stages add to the request (a REST page, post-retrieval filters), or empty for none.
   */
  public Recalled recallWithManifest(
      Principal who,
      MemoryScope scope,
      String query,
      int k,
      MemoryFilter filter,
      boolean touch,
      String context) {
    return recallWithManifest(
        who,
        scope,
        query,
        k,
        filter,
        touch,
        context,
        new com.integrallis.memory.core.RecallTrace());
  }

  /**
   * As {@link #recallWithManifest(Principal, MemoryScope, String, int, MemoryFilter, boolean,
   * String)}, recording into {@code trace}, which then also holds what each signal contributed
   * (#71's {@code explain}).
   *
   * @param trace a fresh trace the recall records into
   */
  public Recalled recallWithManifest(
      Principal who,
      MemoryScope scope,
      String query,
      int k,
      MemoryFilter filter,
      boolean touch,
      String context,
      com.integrallis.memory.core.RecallTrace trace) {
    Objects.requireNonNull(trace, "trace");
    return recallWithManifestAt(
        who,
        scope,
        query,
        k,
        filter,
        touch,
        requestHash(who, scope, query, k, filter, context),
        clock.instant(),
        trace);
  }

  /**
   * The recall a replay of {@code recorded} runs (#523): the same request, read at the recorded
   * valid-time and known-at instants, scored at the recorded evaluation instant, without touching,
   * as the caller may read now. Its manifest carries the recorded request hash. A caller with its
   * own stages after recall (a REST page) applies them and then calls {@link #compareReplay}.
   *
   * @throws IllegalArgumentException if the request hashes differently from {@code recorded}'s
   */
  public Recalled replayRecall(
      Principal who,
      MemoryScope scope,
      String query,
      int k,
      MemoryFilter filter,
      String context,
      com.integrallis.memory.api.query.RecallManifest recorded) {
    return replayRecall(
        who,
        scope,
        query,
        k,
        filter,
        context,
        recorded,
        new com.integrallis.memory.core.RecallTrace());
  }

  /**
   * As {@link #replayRecall(Principal, MemoryScope, String, int, MemoryFilter, String,
   * com.integrallis.memory.api.query.RecallManifest)}, recording into {@code trace}, which then
   * also holds what each signal contributed to the replay (#71's {@code explain}).
   *
   * @param trace a fresh trace the replay records into
   */
  public Recalled replayRecall(
      Principal who,
      MemoryScope scope,
      String query,
      int k,
      MemoryFilter filter,
      String context,
      com.integrallis.memory.api.query.RecallManifest recorded,
      com.integrallis.memory.core.RecallTrace trace) {
    Objects.requireNonNull(recorded, "recorded");
    Objects.requireNonNull(trace, "trace");
    var hash = requestHash(who, scope, query, k, filter, context);
    if (!hash.equals(recorded.requestHash())) {
      throw new IllegalArgumentException(
          "the request hash "
              + hash
              + " is not the manifest's "
              + recorded.requestHash()
              + ": a replay sends the request the manifest was recorded for");
    }
    requireReplayable(recorded);
    var ranAt = clock.instant();
    if (recorded.evaluatedAt().isAfter(ranAt)) {
      throw new IllegalArgumentException(
          "the manifest's evaluatedAt "
              + recorded.evaluatedAt()
              + " is in the future (now "
              + ranAt
              + "): no recall was evaluated then, so there is nothing to replay");
    }
    var pinned = filter.validAt(recorded.validAt()).knownAt(recorded.knownAt());
    return recallWithManifestAt(
        who, scope, query, k, pinned, false, hash, recorded.evaluatedAt(), ranAt, false, trace);
  }

  /** Refuses a manifest larger than a recall writes (review of #596), before anything reads it. */
  private static void requireReplayable(com.integrallis.memory.api.query.RecallManifest manifest) {
    var cap = com.integrallis.memory.api.query.RecallReplay.MAX_ENTRIES;
    if (manifest.admitted().size() > cap || manifest.excluded().size() > cap) {
      throw new IllegalArgumentException(
          "a replayed manifest holds at most "
              + cap
              + " admitted and "
              + cap
              + " excluded entries; this one holds "
              + manifest.admitted().size()
              + " and "
              + manifest.excluded().size());
    }
  }

  /**
   * Compares a replay's manifest with the recorded one (#523), naming each difference and its
   * cause: {@code ERASED} when the segment's erasure epoch moved since, {@code WRITTEN_IN_PLACE}
   * when the same record's content hash moved, {@code POLICY} when the recall policy version is not
   * the recorded one, {@code RANKING} when a record still readable now ranks differently, and
   * {@code GONE} for one this caller cannot read now or the store no longer holds (not told apart).
   */
  public com.integrallis.memory.api.query.RecallReplay compareReplay(
      Principal who,
      MemoryScope scope,
      com.integrallis.memory.api.query.RecallManifest recorded,
      com.integrallis.memory.api.query.RecallManifest replayed) {
    requireReplayable(recorded);
    requireReplayable(replayed);
    var erased = replayed.erasureEpoch() > recorded.erasureEpoch();
    var policy = !replayed.policyVersion().equals(recorded.policyVersion());
    var then = recorded.admitted().stream().map(each -> each.id()).toList();
    var now = replayed.admitted().stream().map(each -> each.id()).toList();
    // Positions by id, so the comparison is linear in the manifests' sizes (review of #596).
    var thenAt = new java.util.HashMap<String, Integer>();
    for (var i = 0; i < then.size(); i++) {
      thenAt.putIfAbsent(then.get(i), i);
    }
    var nowAt = new java.util.HashMap<String, Integer>();
    for (var j = 0; j < now.size(); j++) {
      nowAt.putIfAbsent(now.get(j), j);
    }
    var differences =
        new java.util.ArrayList<com.integrallis.memory.api.query.RecallReplay.Difference>();
    for (var i = 0; i < then.size(); i++) {
      var was = recorded.admitted().get(i);
      var at = nowAt.getOrDefault(was.id(), -1);
      if (at < 0) {
        com.integrallis.memory.api.query.RecallReplay.Cause cause;
        // Erased only if it is actually absent: a record still stored after the epoch moved
        // ranked out (review of #596).
        if (secured.get(who, scope, was.id()).isEmpty()) {
          cause =
              erased
                  ? com.integrallis.memory.api.query.RecallReplay.Cause.ERASED
                  : com.integrallis.memory.api.query.RecallReplay.Cause.GONE;
        } else {
          cause =
              policy
                  ? com.integrallis.memory.api.query.RecallReplay.Cause.POLICY
                  : com.integrallis.memory.api.query.RecallReplay.Cause.RANKING;
        }
        differences.add(
            new com.integrallis.memory.api.query.RecallReplay.Difference(
                was.id(),
                com.integrallis.memory.api.query.RecallReplay.Kind.MISSING,
                cause,
                "served at position "
                    + i
                    + (erased
                        ? "; erasure epoch "
                            + recorded.erasureEpoch()
                            + " -> "
                            + replayed.erasureEpoch()
                        : "")));
        continue;
      }
      var is = replayed.admitted().get(at);
      if (!is.version().equals(was.version())) {
        differences.add(
            new com.integrallis.memory.api.query.RecallReplay.Difference(
                was.id(),
                com.integrallis.memory.api.query.RecallReplay.Kind.VERSION_CHANGED,
                com.integrallis.memory.api.query.RecallReplay.Cause.WRITTEN_IN_PLACE,
                "version "
                    + was.version()
                    + " -> "
                    + is.version()
                    + ", position "
                    + i
                    + " -> "
                    + at));
      } else if (at != i) {
        differences.add(
            new com.integrallis.memory.api.query.RecallReplay.Difference(
                was.id(),
                com.integrallis.memory.api.query.RecallReplay.Kind.MOVED,
                policy
                    ? com.integrallis.memory.api.query.RecallReplay.Cause.POLICY
                    : com.integrallis.memory.api.query.RecallReplay.Cause.RANKING,
                "position " + i + " -> " + at));
      }
    }
    for (var j = 0; j < now.size(); j++) {
      if (!thenAt.containsKey(now.get(j))) {
        differences.add(
            new com.integrallis.memory.api.query.RecallReplay.Difference(
                now.get(j),
                com.integrallis.memory.api.query.RecallReplay.Kind.ADDED,
                policy
                    ? com.integrallis.memory.api.query.RecallReplay.Cause.POLICY
                    : com.integrallis.memory.api.query.RecallReplay.Cause.RANKING,
                "served at position " + j));
      }
    }
    return new com.integrallis.memory.api.query.RecallReplay(recorded, replayed, differences);
  }

  private Recalled recallWithManifestAt(
      Principal who,
      MemoryScope scope,
      String query,
      int k,
      MemoryFilter filter,
      boolean touch,
      String requestHash,
      Instant now,
      com.integrallis.memory.core.RecallTrace trace) {
    return recallWithManifestAt(
        who, scope, query, k, filter, touch, requestHash, now, now, true, trace);
  }

  /**
   * The manifested recall, scored at {@code now}, journalling at {@code journalAt}, and recording
   * the validator's verifications only when {@code recordVerifications} is set; the validator still
   * withholds what it refutes (a replay records none, review of #596).
   */
  private Recalled recallWithManifestAt(
      Principal who,
      MemoryScope scope,
      String query,
      int k,
      MemoryFilter filter,
      boolean touch,
      String requestHash,
      Instant now,
      Instant journalAt,
      boolean recordVerifications,
      com.integrallis.memory.core.RecallTrace trace) {
    var records =
        secured.recall(
            who,
            scope,
            query,
            embedder.embed(query),
            k,
            filter,
            now,
            touch,
            trace,
            journalAt,
            recordVerifications);
    var estimator = new com.integrallis.memory.api.text.CharactersPerTokenEstimator();
    var admitted =
        records.stream()
            .map(
                record ->
                    new com.integrallis.memory.api.query.RecallManifest.Admitted(
                        record.id(),
                        record.typeId(),
                        record.scope().agentId().orElse(""),
                        record.validity().recordedAt(),
                        record.contentHash(),
                        estimator.estimateTokens(record.content())))
            .toList();
    var manifest =
        new com.integrallis.memory.api.query.RecallManifest(
            requestHash,
            recallPolicyVersion(),
            k,
            now,
            filter.validAt().orElse(now),
            filter.knownAt().orElse(now),
            engine.erasureEpoch(scope.segment()),
            admitted,
            trace.excluded(),
            // Users and operators are told how many candidates they may not read; an agent is
            // not, or it could probe whether other agents hold matching memories (owner
            // decision 2026-12-06).
            who.type() == com.integrallis.memory.api.security.PrincipalType.AGENT
                ? java.util.OptionalInt.empty()
                : java.util.OptionalInt.of(trace.unreadable()));
    return new Recalled(records, manifest);
  }

  /**
   * The digest of the recall policy in force (#519), as a manifest records it: the engine's {@link
   * MemoryStore#recallPolicy()}, the isolation policy and the validator's id.
   */
  public String recallPolicyVersion() {
    return com.integrallis.memory.api.query.RecallManifest.digest(
        List.of(
            engine.recallPolicy(),
            String.valueOf(secured.isolation()),
            secured.validator().map(v -> v.id()).orElse("")));
  }

  /**
   * The canonical hash of a recall request (#519): the principal, the scope, the query, the budget,
   * the filter with its sets and map sorted (an immutable set's order differs between JVM runs),
   * and the caller's {@code context}.
   */
  private static String requestHash(
      Principal who, MemoryScope scope, String query, int k, MemoryFilter filter, String context) {
    return com.integrallis.memory.api.query.RecallManifest.digest(
        List.of(
            who.type().name(),
            who.id(),
            who.tenantId(),
            String.valueOf(who.clearance()),
            scope.segmentKey(),
            scope.agentId().orElse(""),
            scope.sessionId().orElse(""),
            query,
            String.valueOf(k),
            filter.scope().map(MemoryScope::toString).orElse(""),
            new java.util.TreeSet<>(filter.typeIds()).toString(),
            filter.validAt().map(Instant::toString).orElse(""),
            filter.knownAt().map(Instant::toString).orElse(""),
            String.valueOf(filter.minImportance()),
            new java.util.TreeMap<>(filter.metadataEquals()).toString(),
            new java.util.TreeSet<>(filter.excludedTypeIds()).toString(),
            new java.util.TreeSet<>(filter.ownerAgents()).toString(),
            context == null ? "" : context));
  }

  /**
   * Hybrid recall as {@link #recall(Principal, MemoryScope, String, int, MemoryFilter, boolean)},
   * recording into {@code trace} what each signal contributed (#71's {@code explain}): each
   * channel's rank and score for a result, and its place in the fused order, read afterwards with
   * {@link com.integrallis.memory.core.RecallTrace#explain(String)}. The same trace records the
   * manifest's exclusions (#519). Recording changes nothing about what is recalled.
   *
   * @param trace where the contributions are recorded
   */
  public List<MemoryRecord> recall(
      Principal who,
      MemoryScope scope,
      String query,
      int k,
      MemoryFilter filter,
      boolean touch,
      com.integrallis.memory.core.RecallTrace trace) {
    Objects.requireNonNull(trace, "trace");
    return secured.recall(
        who, scope, query, embedder.embed(query), k, filter, clock.instant(), touch, trace);
  }

  public Optional<MemoryRecord> get(Principal who, MemoryScope scope, String id) {
    return secured.get(who, scope, id);
  }

  /**
   * Every version a claim ever had, oldest first — <em>"what have you ever believed about
   * this?"</em>
   *
   * <p>Nothing is filtered by validity: superseded, expired and invalidated versions are all
   * present, because a history with the retracted parts removed is a view of the present wearing
   * the word history. What <em>is</em> filtered is what the caller may read, per version.
   */
  public List<MemoryRecord> history(
      Principal who, MemoryScope scope, String subject, String predicate) {
    return secured.history(who, scope, subject, predicate);
  }

  /**
   * Every version of the memory {@code id} belongs to, oldest first by transaction time: the
   * versions it replaced and the versions that replaced it, followed along {@link
   * MemoryStore#SUPERSEDED_BY_KEY} in both directions (#128). Unlike {@link #history}, which needs
   * a claim's subject and predicate, this needs only an id, so it covers a plain memory edited by
   * {@link #supersede}.
   *
   * <p>Read as the caller: the memory itself is read first, so a memory the caller may not read is
   * refused exactly as {@link #get} refuses it, and every other version comes through {@link
   * #since}, so a version the caller may not read is left out rather than leaked.
   *
   * @return the versions, empty when no memory has this id in the scope
   */
  public List<MemoryRecord> versions(Principal who, MemoryScope scope, String id) {
    if (secured.get(who, scope, id).isEmpty()) {
      return List.of();
    }
    var readable = new java.util.LinkedHashMap<String, MemoryRecord>();
    for (var record : secured.since(who, scope, Instant.MIN)) {
      readable.put(record.id(), record);
    }
    var predecessors = new java.util.HashMap<String, List<String>>();
    for (var record : readable.values()) {
      var next = record.metadata().get(MemoryStore.SUPERSEDED_BY_KEY);
      if (next != null) {
        predecessors.computeIfAbsent(next, key -> new java.util.ArrayList<>()).add(record.id());
      }
    }
    var lineage = new java.util.LinkedHashSet<String>();
    var pending = new java.util.ArrayDeque<String>();
    pending.add(id);
    while (!pending.isEmpty()) {
      var at = pending.poll();
      if (!readable.containsKey(at) || !lineage.add(at)) {
        continue;
      }
      var next = readable.get(at).metadata().get(MemoryStore.SUPERSEDED_BY_KEY);
      if (next != null) {
        pending.add(next);
      }
      pending.addAll(predecessors.getOrDefault(at, List.of()));
    }
    return lineage.stream()
        .map(readable::get)
        .sorted(
            java.util.Comparator.comparing((MemoryRecord r) -> r.validity().recordedAt())
                .thenComparing(MemoryRecord::id))
        .toList();
  }

  /**
   * The segment's journal as the caller may read it (#128, #307), in sequence order.
   *
   * <p>The visibility rule, one line at a time:
   *
   * <ul>
   *   <li>A line about a memory that is stored in the segment, current or closed, is visible
   *       exactly when the caller may read that memory, as the projection's log shows it (#17).
   *   <li>A line naming no stored memory (a staged memory discarded unpromoted, a settled task, a
   *       forget, an accepted proposal, an erasure, a refused candidate, the construction record, a
   *       read-side line) is visible to every principal that may act for the segment, except that
   *       while agent memories are private an agent sees only the lines it produced: those whose
   *       {@link com.integrallis.memory.api.admission.AdmissionJournal.Entry#agent() agent} is its
   *       own id. Another agent's such lines, and lines no agent produced, are left out whole, so
   *       an excluded agent learns neither a discarded memory's claim nor that it existed.
   * </ul>
   *
   * <p>Empty when no readable journal is installed, which a caller must report rather than render
   * as "nothing happened".
   */
  public Optional<List<com.integrallis.memory.api.admission.AdmissionJournal.Entry>> journal(
      Principal who, MemoryScope scope) {
    requireActsFor(who, scope, "read the journal of");
    var readable = new java.util.HashSet<String>();
    secured.since(who, scope, Instant.MIN).forEach(record -> readable.add(record.id()));
    return engine.journalEntries(scope).map(entries -> visibleLines(who, scope, entries, readable));
  }

  /**
   * The journal lines {@code who} may read (#307), given the ids of the memories it may read: the
   * rule {@link #journal} documents, shared with the projection's log so both say the same.
   */
  private List<com.integrallis.memory.api.admission.AdmissionJournal.Entry> visibleLines(
      Principal who,
      MemoryScope scope,
      List<com.integrallis.memory.api.admission.AdmissionJournal.Entry> entries,
      java.util.Set<String> readable) {
    var stored = new java.util.HashSet<String>();
    engine.records(scope.segment()).forEach(record -> stored.add(record.id()));
    return visibleLines(
        who,
        entries,
        stored::contains,
        readable::contains,
        readers(who, scope, () -> readable.containsAll(stored)));
  }

  /**
   * Who a journal read is for, beyond the ids it may read.
   *
   * @param readsAll whether the reader may read every stored record of the segment: what a line
   *     written before #686, which does not say what its detail names, is shown to as written
   * @param full whether the reader is a full reader of the segment (owner decision on #684): the
   *     segment's own subject user, or one that reads every record. A record agent privacy hides
   *     from the subject user does not make it a partial reader. A line naming a record no longer
   *     stored is shown only to a full reader
   * @param subjectUser whether the reader is the segment's own subject user: the only reader shown
   *     a refused never-stored candidate's claim key (owner decision on #683), since an agent or a
   *     service that reads every stored record says nothing about the clearance a candidate that
   *     was never stored would have needed
   */
  private record Readers(
      java.util.function.BooleanSupplier readsAll,
      java.util.function.BooleanSupplier full,
      boolean subjectUser) {}

  /**
   * The {@link Readers} for {@code who} reading {@code scope}'s journal, {@code readsAll} asked at
   * most once per read and only when a line needs it (#701): it is O(segment), and asked per line
   * it made a journal read O(lines x segment). The subject user is a full reader without it.
   */
  private static Readers readers(
      Principal who, MemoryScope scope, java.util.function.BooleanSupplier readsAll) {
    var all = once(readsAll);
    var subjectUser =
        who.type() == com.integrallis.memory.api.security.PrincipalType.USER
            && who.tenantId().equals(scope.tenantId())
            && who.id().equals(scope.scopeId());
    return new Readers(all, () -> subjectUser || all.getAsBoolean(), subjectUser);
  }

  /** {@code answer}, asked at most once. */
  private static java.util.function.BooleanSupplier once(
      java.util.function.BooleanSupplier answer) {
    var known = new boolean[2];
    return () -> {
      if (!known[0]) {
        known[1] = answer.getAsBoolean();
        known[0] = true;
      }
      return known[1];
    };
  }

  /**
   * The rule {@link #journal} documents, with stored and readable answered per record id, so a path
   * that names few records (a record's history) need not list the segment.
   *
   * @param readers whether the reader reads every record, or is a full reader ({@link Readers}),
   *     asked only for a line that needs it
   */
  private List<com.integrallis.memory.api.admission.AdmissionJournal.Entry> visibleLines(
      Principal who,
      List<com.integrallis.memory.api.admission.AdmissionJournal.Entry> entries,
      java.util.function.Predicate<String> stored,
      java.util.function.Predicate<String> readable,
      Readers readers) {
    var isolatedAgent =
        secured.isolation().agentPrivate()
            && who.type() == com.integrallis.memory.api.security.PrincipalType.AGENT;
    var agent = who.type() == com.integrallis.memory.api.security.PrincipalType.AGENT;
    return entries.stream()
        // An agent never reads a refusal line (#469 review): refusals name what was refused, and
        // that would tell the agent another agent's memory exists. Operators read them in the
        // audit file; the user the segment belongs to reads them here.
        .filter(
            entry ->
                !agent
                    || entry.outcome()
                        != com.integrallis.memory.api.admission.AdmissionJournal.Outcome
                            .ACCESS_DENIED)
        .filter(
            entry ->
                stored.test(entry.recordId())
                    ? readable.test(entry.recordId()) || ownRefusedIdInUse(who, agent, entry)
                    : !isolatedAgent || entry.agent().filter(who.id()::equals).isPresent())
        .filter(entry -> !refusalOfUnreadable(entry, stored, readable))
        .filter(entry -> !aboutUnreadableOther(entry, stored, readable, readers.full()))
        .filter(entry -> clearedFor(who, entry))
        .map(entry -> withoutUnreadableOther(entry, stored, readable, readers))
        .toList();
  }

  /**
   * Whether {@code entry} is {@code who}'s own refusal of a candidate whose id the segment already
   * held (#613). The line names that id, so it follows the record holding it and is shown to those
   * who may read the record (review of #617: shown to every principal of the segment, it told one
   * that may not read the record that the id exists). It is also shown to the agent that wrote the
   * candidate, which the line names, so an agent sees its own refusal whether it may read the
   * record or not. A line written for a user or a service names no writer, so only the record's
   * readers see it; the writer's own answer already said the id was taken.
   */
  private static boolean ownRefusedIdInUse(
      Principal who,
      boolean agent,
      com.integrallis.memory.api.admission.AdmissionJournal.Entry entry) {
    return agent
        && entry.agent().filter(who.id()::equals).isPresent()
        && entry.outcome() == com.integrallis.memory.api.admission.AdmissionJournal.Outcome.REFUSED
        && entry.otherId().isEmpty()
        && entry
            .detail()
            .startsWith(com.integrallis.memory.core.MemoryStore.idInUse(entry.recordId()));
  }

  /**
   * Whether {@code entry} is a refusal naming a record its reader may not read (#614): a direct
   * read or a write answered as "not found" because the record was hidden from its caller journals
   * the record as the line's other id. Such a line is shown only to a reader of that record, and to
   * nobody once the record is no longer stored, so the refused caller's journal grows by nothing,
   * exactly as for an id nothing holds.
   */
  private static boolean refusalOfUnreadable(
      com.integrallis.memory.api.admission.AdmissionJournal.Entry entry,
      java.util.function.Predicate<String> stored,
      java.util.function.Predicate<String> readable) {
    if (entry.outcome()
            != com.integrallis.memory.api.admission.AdmissionJournal.Outcome.ACCESS_DENIED
        || !com.integrallis.memory.core.dreaming.Generation.READ_LINE.equals(entry.recordId())) {
      return false;
    }
    var named = entry.otherId().filter(id -> !id.isBlank());
    return named.isPresent() && !(stored.test(named.get()) && readable.test(named.get()));
  }

  /**
   * Whether {@code entry} describes a record its reader may not read through its other id (review
   * of #669): a line whose own record is not one the reader reads (a candidate that was not stored,
   * an exact or near duplicate, a refused supersession), and whose other id names a stored record
   * the reader may not read. Such a line's subject, predicate, outcome and detail all describe that
   * hidden record (a duplicate carries its claim), so it is not shown at all; the reader sees only
   * the gap in sequence it leaves (#653). A line about a record the reader does read keeps the #493
   * rendering instead: shown, with the other id withheld ({@link #withoutUnreadableOther}).
   *
   * <p>A record no longer stored (purged by erasure) counts as one the reader may not read, unless
   * the reader is a full reader of the segment ({@link Readers#full}, #684): an id in {@code
   * namedIds}, which lists only ids stored when the line was written; and the {@code otherId} of a
   * line about a candidate that was not stored, which names the record the candidate duplicated,
   * superseded or left standing. A line whose record id is not a record ({@link
   * MemoryStore#NON_RECORD_LINES}) carries a task, proposal or preview id as its other id, which is
   * never stored, so its other id alone does not withhold it.
   */
  private static boolean aboutUnreadableOther(
      com.integrallis.memory.api.admission.AdmissionJournal.Entry entry,
      java.util.function.Predicate<String> stored,
      java.util.function.Predicate<String> readable,
      java.util.function.BooleanSupplier full) {
    if (stored.test(entry.recordId()) && readable.test(entry.recordId())) {
      return false;
    }
    var hidden = unreadableIn(entry, stored, readable);
    var other = entry.otherId().filter(id -> !id.isBlank());
    if (other.filter(hidden).isPresent()) {
      return true;
    }
    if (other.isPresent()
        && !stored.test(entry.recordId())
        && !MemoryStore.NON_RECORD_LINES.contains(entry.recordId())
        && !stored.test(other.get())
        && !full.getAsBoolean()) {
      return true;
    }
    return entry.namedIds().orElse(List.of()).stream()
        .anyMatch(namedUnreadable(entry, stored, readable, full));
  }

  /**
   * Whether an id a line's {@code namedIds} lists is one its reader may not read: a stored record
   * it may not read ({@link #unreadableIn}), or one no longer stored, unless the reader is a full
   * reader ({@link Readers#full}, #684). {@code namedIds} lists only ids stored when the line was
   * written, so an id in it that is not stored now names a purged record.
   */
  private static java.util.function.Predicate<String> namedUnreadable(
      com.integrallis.memory.api.admission.AdmissionJournal.Entry entry,
      java.util.function.Predicate<String> stored,
      java.util.function.Predicate<String> readable,
      java.util.function.BooleanSupplier full) {
    var hidden = unreadableIn(entry, stored, readable);
    return id ->
        hidden.test(id)
            || (!id.equals(entry.recordId()) && !stored.test(id) && !full.getAsBoolean());
  }

  /**
   * Whether an id a line names is a stored record, other than the line's own, that the reader may
   * not read (review of #669). The writer of every line states, in {@code namedIds}, the records
   * its detail names (#686), so this is a lookup per id; the detail text is never read.
   */
  private static java.util.function.Predicate<String> unreadableIn(
      com.integrallis.memory.api.admission.AdmissionJournal.Entry entry,
      java.util.function.Predicate<String> stored,
      java.util.function.Predicate<String> readable) {
    return id -> !id.equals(entry.recordId()) && stored.test(id) && !readable.test(id);
  }

  /** What a journal line's detail says when it names a record its reader may not read (#686). */
  static final String WITHHELD_DETAIL = "detail withheld: names a record you cannot read";

  /**
   * What a detail says to a reader who may not read every record of the segment, on a line written
   * before {@code namedIds} (#686), which does not say what its detail names (#701): worded as a
   * review item stored before {@code namedIds} is.
   */
  static final String WITHHELD_LEGACY_DETAIL = "detail withheld: line predates namedIds";

  /**
   * A visible line naming a stored record its reader may not read (#493): the line about U says U
   * was superseded by P, and P is another agent's private memory. The other id is left out, and
   * when the detail names P ({@code namedIds}, #686) the detail is replaced whole by {@link
   * #WITHHELD_DETAIL}, so the line still says what happened to U without naming P. A line written
   * before #686 does not say what its detail names, so its detail is shown as written only to a
   * reader of every record in the segment, and replaced by {@link #WITHHELD_LEGACY_DETAIL} for any
   * other reader (#701). An id in {@code namedIds} that is no longer stored counts as one the
   * reader may not read, unless it is a full reader (#684). A {@code REFUSED} line about a
   * candidate that was never stored loses its subject and predicate for every reader but the
   * segment's own subject user (#683): the candidate's claim key, whatever clearance its content
   * would have needed; operators read both in the audit file. A line naming nothing the reader may
   * not read is unchanged.
   */
  private static com.integrallis.memory.api.admission.AdmissionJournal.Entry withoutUnreadableOther(
      com.integrallis.memory.api.admission.AdmissionJournal.Entry entry,
      java.util.function.Predicate<String> stored,
      java.util.function.Predicate<String> readable,
      Readers readers) {
    var unreadable = namedUnreadable(entry, stored, readable, readers.full());
    var other = entry.otherId().filter(id -> !id.isBlank());
    // A stored other id the reader may not read is withheld; one not stored is shown, as it may be
    // a session turn (#701) on this line about a record the reader reads.
    var unreadableOther = other.filter(unreadableIn(entry, stored, readable)).isPresent();
    var legacy = entry.namedIds().isEmpty();
    var withheld =
        legacy
            ? !readers.readsAll().getAsBoolean()
            : entry.namedIds().get().stream().anyMatch(unreadable);
    var claimKeyWithheld =
        entry.outcome() == com.integrallis.memory.api.admission.AdmissionJournal.Outcome.REFUSED
            && (entry.subject().isPresent() || entry.predicate().isPresent())
            && !stored.test(entry.recordId())
            && !MemoryStore.NON_RECORD_LINES.contains(entry.recordId())
            && !readers.subjectUser();
    if (!unreadableOther && !withheld && !claimKeyWithheld) {
      return entry;
    }
    return new com.integrallis.memory.api.admission.AdmissionJournal.Entry(
        entry.sequence(),
        entry.at(),
        entry.scope(),
        entry.recordId(),
        entry.outcome(),
        claimKeyWithheld ? Optional.empty() : entry.subject(),
        claimKeyWithheld ? Optional.empty() : entry.predicate(),
        unreadableOther ? Optional.empty() : entry.otherId(),
        !withheld ? entry.detail() : legacy ? WITHHELD_LEGACY_DETAIL : WITHHELD_DETAIL,
        entry.authority(),
        entry.agent(),
        entry.epoch(),
        entry.namedIds().map(ids -> ids.stream().filter(unreadable.negate()).toList()));
  }

  /**
   * Whether {@code who} may see a journal line by clearance: a withheld-by-clearance line (#462) is
   * an operator's, shown only to a reader cleared for the level it counts, so the uncleared caller
   * never learns its own count or whether CONFIDENTIAL records matched (review of #477).
   */
  private static boolean clearedFor(
      Principal who, com.integrallis.memory.api.admission.AdmissionJournal.Entry entry) {
    return SecuredMemoryStore.withheldLevel(entry).map(who.clearance()::admits).orElse(true);
  }

  /**
   * Everything whose transaction time moved at or after an instant — <em>"what changed after the
   * migration?"</em>
   *
   * <p>Transaction time, not validity: a record counts if it was recorded then, stopped being
   * current then, or was invalidated then. Asking by validity instead would return facts that
   * became true after the cutoff while missing the ones the migration itself rewrote.
   */
  public List<MemoryRecord> since(Principal who, MemoryScope scope, Instant transactionTime) {
    return secured.since(who, scope, transactionTime);
  }

  /**
   * Records that someone checked a memory, lifting its trust if the check earned it.
   *
   * <p>The event is appended to the record and mirrored into the audit trail, so <em>"who last
   * verified this and when"</em> is answerable from the memory itself rather than only from a
   * journal a deployment might not have enabled.
   *
   * @throws IllegalArgumentException if the verification predates the memory it describes
   */
  public Optional<MemoryRecord> verify(
      Principal who, MemoryScope scope, String id, Verification verification) {
    return secured.verify(who, scope, id, verification);
  }

  /**
   * The attachments that concern the caller (#489 review): its own, and those onto its own segment;
   * never another principal's attachment to another segment.
   */
  public String attachments(Principal who) {
    return secured.attachments().describeFor(who);
  }

  /**
   * The relations of the claims in {@code scope} the caller may read, most frequent first: the
   * vocabulary fact extraction is offered on the caller's behalf. Another agent's private claims
   * contribute no relation.
   */
  public List<String> knownPredicates(Principal who, MemoryScope scope, int limit) {
    return secured.knownPredicates(who, scope, limit);
  }

  /**
   * Retires a memory as the caller: its real-world validity closes now, under a claim naming the
   * reason and the caller as writer. The record and its history remain — retirement is a relevance
   * operation, not a deletion; only {@link #erase} removes bytes.
   *
   * @return {@code true} if a memory was found and retired
   */
  public boolean invalidate(
      Principal who,
      MemoryScope scope,
      String id,
      com.integrallis.memory.api.temporal.InvalidationReason reason) {
    return invalidate(who, scope, id, reason, null);
  }

  /**
   * As {@link #supersede(Principal, MemoryScope, String, String, MemoryRecord)}, for a replacement
   * the caller derived from what it read at erasure epoch {@code readEpoch} (#340): refused with
   * {@code MemoryStore.StaleErasureEpochException}, writing nothing, if the segment was erased
   * since, checked under the store's lock at write time.
   *
   * @param who the caller
   * @param scope the segment holding the memory
   * @param id the memory to replace
   * @param expectedHash the content hash the caller expects to replace, or null to replace
   *     unconditionally
   * @param replacement the new version
   * @param readEpoch the erasure epoch the replacement was derived at
   * @return the admission decision for the replacement
   */
  public AdmissionDecision supersede(
      Principal who,
      MemoryScope scope,
      String id,
      String expectedHash,
      MemoryRecord replacement,
      long readEpoch) {
    return superseding(
        who,
        () -> {
          noteClosed(scope, id);
          return secured.supersede(
              who,
              scope,
              id,
              expectedHash,
              heldAsWriter(who, replacement),
              embedder::embed,
              admission,
              governor,
              clock.instant(),
              readEpoch);
        });
  }

  /**
   * Replaces a memory with a new version only if it is still at {@code expectedHash} (#24):
   * optimistic concurrency for many agents on one store. Of two callers holding the same hash,
   * exactly one succeeds; the other gets {@link
   * com.integrallis.memory.api.admission.StaleWriteException} naming the winner's hash. A null hash
   * replaces unconditionally (still atomically).
   *
   * @param who the caller
   * @param scope the segment holding the memory
   * @param id the memory to replace
   * @param expectedHash the content hash the caller expects to replace, or null
   * @param replacement the new version
   * @return the admission decision for the replacement
   */
  public AdmissionDecision supersede(
      Principal who, MemoryScope scope, String id, String expectedHash, MemoryRecord replacement) {
    return superseding(
        who,
        () -> {
          noteClosed(scope, id);
          return secured.supersede(
              who,
              scope,
              id,
              expectedHash,
              heldAsWriter(who, replacement),
              embedder::embed,
              admission,
              governor,
              clock.instant());
        });
  }

  /**
   * The claims closed by a supersession on this thread while a write runs ({@link #superseding}),
   * by scope: a contradiction the governor saw, or the version a {@link #supersede} replaced. Null
   * when no write is collecting.
   */
  private final ThreadLocal<java.util.Map<MemoryScope, java.util.Set<String>>> closedByWrite =
      new ThreadLocal<>();

  /**
   * Claims admitted on this thread while a write runs ({@link #superseding}), by scope: after the
   * write, a claim of the same subject and predicate that names one as its {@code supersededBy} was
   * closed by it, whichever path closed it (an accepted dreaming proposal or a promotion supersedes
   * through the engine, not through {@link #supersede}).
   */
  private final ThreadLocal<java.util.Map<MemoryScope, java.util.Set<String>>> admittedByWrite =
      new ThreadLocal<>();

  /** Notes what an admission closed, or may have closed, for {@link #superseding} (#267). */
  private void noteSuperseded(AdmissionDecision decision) {
    if (decision instanceof AdmissionDecision.Contradicts contradicts) {
      contradicts.closedIds().forEach(id -> noteClosed(contradicts.candidate().scope(), id));
    }
    var admitted = admittedByWrite.get();
    var candidate = decision.candidate();
    if (admitted != null
        && !(decision instanceof AdmissionDecision.Refused)
        && candidate
            .metadata()
            .containsKey(com.integrallis.memory.core.graph.ClaimGraph.SUBJECT_KEY)
        && candidate
            .metadata()
            .containsKey(com.integrallis.memory.core.graph.ClaimGraph.PREDICATE_KEY)) {
      admitted
          .computeIfAbsent(candidate.scope(), s -> new java.util.LinkedHashSet<>())
          .add(candidate.id());
    }
  }

  /** The claims of {@code scope} closed in favour of one of {@code admitted}. */
  private java.util.Set<String> closedInFavourOf(
      MemoryScope scope, java.util.Set<String> admitted) {
    var closed = new java.util.LinkedHashSet<String>();
    try {
      for (var id : admitted) {
        engine
            .get(scope, id)
            .ifPresent(
                claim -> {
                  for (var earlier : engine.withClaimKeyOf(claim)) {
                    if (!earlier.id().equals(id)
                        && id.equals(earlier.metadata().get(MemoryStore.SUPERSEDED_BY_KEY))
                        && !(earlier.validity().isOpenValidity()
                            && earlier.validity().isCurrentRecord())) {
                      closed.add(earlier.id());
                    }
                  }
                });
      }
    } catch (RuntimeException failed) {
      // Read after a write that already happened, possibly in a finally: never thrown over it.
      trunkDerivationFailures.incrementAndGet();
      System.getLogger(Memory.class.getName())
          .log(
              System.Logger.Level.WARNING,
              "finding the claims a write superseded in "
                  + scope.segmentKey()
                  + " failed: "
                  + failed);
    }
    return closed;
  }

  private void noteClosed(MemoryScope scope, String id) {
    var closed = closedByWrite.get();
    if (closed != null) {
      closed.computeIfAbsent(scope, s -> new java.util.LinkedHashSet<>()).add(id);
    }
  }

  /**
   * Runs {@code write} as {@code who}, then makes current again every trunk citing a claim the
   * write superseded (#267, {@link ClaimTrunk#rederiveSuperseded}): re-derived after the write
   * returns, holding no lock of the store, admitted as the caller like a removal's re-derived
   * trunks. A nested write leaves the work to the outermost one. A version the write did not in
   * fact close (a refusal, an unchanged text) is skipped there.
   */
  private <T> T superseding(Principal who, java.util.function.Supplier<T> write) {
    if (closedByWrite.get() != null) {
      return write.get();
    }
    var closed = new java.util.LinkedHashMap<MemoryScope, java.util.Set<String>>();
    var admitted = new java.util.LinkedHashMap<MemoryScope, java.util.Set<String>>();
    closedByWrite.set(closed);
    admittedByWrite.set(admitted);
    try {
      return write.get();
    } finally {
      closedByWrite.remove();
      admittedByWrite.remove();
      // In a finally (review of #645): a multi-step write that throws part way (an accepted
      // proposal, a projection sync) has committed its earlier steps, and the trunks citing what
      // those closed are re-derived before the failure reaches the caller. A version noted but not
      // in fact closed is skipped there; the re-derivation itself never throws (deriveTrunks).
      admitted.forEach(
          (scope, ids) ->
              closed
                  .computeIfAbsent(scope, s -> new java.util.LinkedHashSet<>())
                  .addAll(closedInFavourOf(scope, ids)));
      closed.forEach((scope, ids) -> trunksSuperseded(who, scope, List.copyOf(ids)));
    }
  }

  /** {@link ClaimTrunk#rederiveSuperseded} for {@code ids}, as the caller (#267). */
  private void trunksSuperseded(Principal who, MemoryScope scope, List<String> ids) {
    var now = clock.instant();
    // The question admission asks, whole (#633): access, attachment, ownership, PII.
    java.util.function.Predicate<MemoryRecord> mayWrite =
        trunk -> secured.mayAdmitDerived(engineToken, who, trunk);
    deriveTrunks(
        scope,
        "a supersession",
        readEpoch ->
            optimistically(
                who,
                () -> ClaimTrunk.planSuperseded(engine, scope, ids, laterOf(now), mayWrite),
                (ready, embed) ->
                    // Noted again under the lock once committed (review of #856): a rebuild that
                    // prepared before this re-derivation ran then defers what it rewrote.
                    ClaimTrunk.underSegmentLock(
                        scope,
                        () -> {
                          var done =
                              ClaimTrunk.rederiveSuperseded(
                                  engine,
                                  scope,
                                  ids,
                                  () -> laterOf(now),
                                  MemoryStore.DERIVATION_WRITER,
                                  mayWrite,
                                  trunk -> admitTrunk(who, trunk, now, readEpoch, embed),
                                  ready);
                          if (done != ClaimTrunk.Rederived.NOT_READY) {
                            trunkChanges(scope).record(rewrote(ids, done));
                          }
                          return done;
                        })));
  }

  /** A re-derived trunk, admitted on the engine's path for the caller (CONSOLIDATION, #22). */
  private AdmissionDecision admitTrunk(
      Principal who,
      MemoryRecord trunk,
      java.time.Instant now,
      long readEpoch,
      java.util.function.Function<String, float[]> embed) {
    return secured.admitDerived(
        engineToken, who, trunk, embed, DERIVED_RECORDS, governor, now, readEpoch);
  }

  /**
   * A trunk re-derivation with its embeddings prepared outside the segment's trunk lock (#656,
   * owner decision 2026-12-31). {@code plan} reads, without the lock, the replacements the
   * re-derivation would admit; each is prepared as admission would store it and embedded here. The
   * re-derivation then runs under the lock with a {@code ready} check that its own plan's texts are
   * all embedded: a write that changed a trunk meanwhile makes them differ, nothing is changed, and
   * the work is prepared again, at most {@link #MAX_TRUNK_EMBEDDING_ATTEMPTS} times. After that it
   * runs under the lock embedding what is missing there, as before #656.
   *
   * <p>An embedding is looked up by the exact text admission embeds, so the one stored with a trunk
   * is always the embedding of the text stored, whenever it was computed; and what is committed is
   * decided under the lock from the store as it is then, so no write is lost.
   */
  private ClaimTrunk.Rederived optimistically(
      Principal who,
      java.util.function.Supplier<List<MemoryRecord>> plan,
      java.util.function.BiFunction<
              java.util.function.Predicate<List<MemoryRecord>>,
              java.util.function.Function<String, float[]>,
              ClaimTrunk.Rederived>
          locked) {
    var prepared = new java.util.concurrent.ConcurrentHashMap<String, float[]>();
    var unprepared = false;
    for (var attempt = 1; attempt <= MAX_TRUNK_EMBEDDING_ATTEMPTS; attempt++) {
      try {
        for (var record : plan.get()) {
          var text = textToEmbed(who, record);
          if (text != null) {
            prepared.computeIfAbsent(text, embedder::embed);
          }
        }
      } catch (RuntimeException failedPreparation) {
        // A preparation that fails (the embedder down, say) changes nothing; the work runs under
        // the lock as before #656, so a removal still retires the trunk narrating what was removed
        // before the same failure reaches deriveTrunks.
        unprepared = true;
        break;
      }
      var done =
          locked.apply(
              planned ->
                  planned.stream()
                      .map(record -> textToEmbed(who, record))
                      .allMatch(text -> text == null || prepared.containsKey(text)),
              text -> preparedOrEmbedded(prepared, text));
      if (done != ClaimTrunk.Rederived.NOT_READY) {
        return done;
      }
      trunkEmbeddingRetries.incrementAndGet();
    }
    if (!unprepared) {
      trunkEmbeddingLockFallbacks.incrementAndGet();
    }
    return locked.apply(planned -> true, text -> preparedOrEmbedded(prepared, text));
  }

  /**
   * The embedding prepared for {@code text}, or one computed now. Checked plans find every text
   * prepared; this only embeds under the lock on the fallback after the last attempt, or if
   * admission asks for a text its plan did not name, and then the embedding is still of that text.
   */
  private float[] preparedOrEmbedded(java.util.Map<String, float[]> prepared, String text) {
    var ready = prepared.get(text);
    return ready != null ? ready : embedder.embed(text);
  }

  /**
   * The later of {@code requested} and this facade's clock: the instant a trunk is narrated and
   * retired as of, read when the work is prepared and again under the lock, so a trunk committed
   * after a concurrent write is never narrated as of an instant before it (#656).
   */
  private Instant laterOf(Instant requested) {
    var clockNow = clock.instant();
    return clockNow.isAfter(requested) ? clockNow : requested;
  }

  /**
   * The text admission will embed for a derived trunk: its content as admission would store it (the
   * PII policy may redact it); null when admission would refuse it, and then nothing is embedded
   * for it.
   */
  private String textToEmbed(Principal who, MemoryRecord trunk) {
    try {
      return secured.admissibleDerived(engineToken, who, trunk).content();
    } catch (RuntimeException refused) {
      return null;
    }
  }

  private final java.util.concurrent.atomic.AtomicLong trunkDerivationFailures =
      new java.util.concurrent.atomic.AtomicLong();

  /**
   * How many times a trunk operation (a rebuild, or the re-derivation after a write) prepares its
   * embeddings outside the segment's trunk lock before it commits under the lock, embedding there,
   * as before #656 (owner decision 2026-12-31).
   */
  public static final int MAX_TRUNK_EMBEDDING_ATTEMPTS = 3;

  /**
   * How many rebuilds in a row may leave an anchor a write touched to that write's re-derivation
   * (#656, option B): the next rebuild takes it under the segment's trunk lock.
   */
  public static final int MAX_TRUNK_DEFERRALS = 3;

  private final java.util.concurrent.atomic.AtomicLong trunkRebuildDeferrals =
      new java.util.concurrent.atomic.AtomicLong();
  private final java.util.concurrent.atomic.AtomicLong trunkRebuildForcedAnchors =
      new java.util.concurrent.atomic.AtomicLong();

  /**
   * Anchors a rebuild left to the writes' own re-derivations since start, because a write touched
   * them while it prepared (#656).
   */
  public long trunkRebuildDeferrals() {
    return trunkRebuildDeferrals.get();
  }

  /**
   * Anchors a rebuild took under the lock since start, because {@link #MAX_TRUNK_DEFERRALS}
   * rebuilds in a row had deferred them (#656).
   */
  public long trunkRebuildForcedAnchors() {
    return trunkRebuildForcedAnchors.get();
  }

  private final java.util.concurrent.atomic.AtomicLong trunkEmbeddingRetries =
      new java.util.concurrent.atomic.AtomicLong();
  private final java.util.concurrent.atomic.AtomicLong trunkEmbeddingLockFallbacks =
      new java.util.concurrent.atomic.AtomicLong();

  /**
   * Optimistic trunk preparations found stale under the lock and prepared again since start (#656):
   * a write changed what the trunk must say while its embedding ran outside the lock.
   */
  public long trunkEmbeddingRetries() {
    return trunkEmbeddingRetries.get();
  }

  /**
   * Trunk operations that committed under the lock, embedding there, after {@link
   * #MAX_TRUNK_EMBEDDING_ATTEMPTS} stale preparations (#656). A preparation that threw (the
   * embedder down) also runs under the lock, but is not counted here: it is no lost race.
   */
  public long trunkEmbeddingLockFallbacks() {
    return trunkEmbeddingLockFallbacks.get();
  }

  /** Trunk re-derivations that failed after the write that caused them (review of #645). */
  long trunkDerivationFailures() {
    return trunkDerivationFailures.get();
  }

  /**
   * Runs a trunk re-derivation that follows a write which already succeeded, the one place both the
   * removal and the supersede paths contain it (review of #645). The segment's erasure epoch is
   * captured before the trunks' claims are read (#317, #340); an erasure in between drops the
   * derivation ({@link #followOnDropped}). Any other failure (the embedder, an admission refusal)
   * is counted ({@link #trunkDerivationFailures}) and logged at WARN, never thrown at the caller of
   * the write: on the supersede path the trunk stays current, on the removal path it was retired
   * first ({@link ClaimTrunk#rederiveCiting}). Trunks the caller may not write are logged at WARN.
   */
  private void deriveTrunks(
      MemoryScope scope,
      String after,
      java.util.function.LongFunction<ClaimTrunk.Rederived> derive) {
    var log = System.getLogger(Memory.class.getName());
    var readEpoch = engine.erasureEpoch(scope);
    try {
      var done = derive.apply(readEpoch);
      // What the caller may not write got no trunk (review 3 of #630): said, not dropped.
      for (var line : done.leftOut()) {
        log.log(
            System.Logger.Level.WARNING,
            "trunk re-derivation in {0}: {1}",
            scope.segmentKey(),
            line);
      }
    } catch (MemoryStore.StaleErasureEpochException erased) {
      followOnDropped.incrementAndGet();
      log.log(
          System.Logger.Level.DEBUG,
          "trunk re-derivation for {0} dropped: the segment was erased while it ran",
          scope.segmentKey());
    } catch (RuntimeException failed) {
      trunkDerivationFailures.incrementAndGet();
      log.log(
          System.Logger.Level.WARNING,
          "trunk re-derivation after "
              + after
              + " in "
              + scope.segmentKey()
              + " failed; the write stands: "
              + failed);
    }
  }

  /**
   * Retires a memory only if it is still at {@code expectedHash} (#24).
   *
   * @param who the caller
   * @param scope the segment holding the memory
   * @param id the memory to retire
   * @param reason why it is retired
   * @param provenanceRef a reference recorded with the retirement, or null
   * @param expectedHash the content hash the caller expects to retire, or null to retire
   *     unconditionally
   * @return whether the memory was retired; false for a missing id, or one the caller may not read
   */
  public boolean invalidate(
      Principal who,
      MemoryScope scope,
      String id,
      com.integrallis.memory.api.temporal.InvalidationReason reason,
      String provenanceRef,
      String expectedHash) {
    if (expectedHash == null) {
      return invalidate(who, scope, id, reason, provenanceRef);
    }
    var retired = secured.invalidate(who, scope, id, expectedHash, reason, clock.instant());
    if (retired) {
      sourcesRemoved(who, scope, List.of(id));
    }
    return retired;
  }

  /**
   * Retirement whose claim carries a provenance reference — the opaque id of whatever record
   * explains how the decision was reached. This is the paved road for curation pipelines: the claim
   * names the caller as writer and the deliberation as evidence.
   */
  public boolean invalidate(
      Principal who,
      MemoryScope scope,
      String id,
      com.integrallis.memory.api.temporal.InvalidationReason reason,
      String provenanceRef) {
    var now = clock.instant();
    var claim =
        com.integrallis.memory.api.temporal.InvalidationClaim.of(now, reason, who.id(), now);
    if (provenanceRef != null && !provenanceRef.isBlank()) {
      claim = claim.withProvenance(provenanceRef);
    }
    var retired = secured.invalidate(who, scope, id, claim);
    if (retired) {
      sourcesRemoved(who, scope, List.of(id));
    }
    return retired;
  }

  /**
   * Hands memories this facade just retired (a deletion through {@link #invalidate}, a forget
   * through {@link #forgetApply}, or an event through {@link #applyEvent}) to what was derived from
   * them (#267), under every derived-source policy: each consolidation tier built over the segment
   * ({@link #consolidation}) re-derives the sections, arcs and global that condensed one, closing
   * the old versions, and drops one still pending. Every trunk citing one that was removed ({@code
   * RETRACTED} or {@code FORGOTTEN}) is retired and written again from its remaining claims under
   * the same anchor ({@link ClaimTrunk#rederiveCiting}, E128 arm d), admitted as the caller like a
   * rebuild's trunks. Called after the retirement, holding no lock of the store or the sessions.
   */
  private void sourcesRemoved(Principal who, MemoryScope scope, List<String> ids) {
    if (ids.isEmpty()) {
      return;
    }
    var now = clock.instant();
    retireFromTiers(scope, ids);
    // The question admission asks, whole (#633): access, attachment, ownership, PII.
    java.util.function.Predicate<MemoryRecord> mayWrite =
        trunk -> secured.mayAdmitDerived(engineToken, who, trunk);
    deriveTrunks(
        scope,
        "a removal",
        readEpoch ->
            optimistically(
                who,
                () -> ClaimTrunk.planCiting(engine, scope, ids, laterOf(now), mayWrite),
                (ready, embed) ->
                    // Noted again under the lock once committed (review of #856): a rebuild that
                    // prepared before this re-derivation ran then defers what it rewrote.
                    ClaimTrunk.underSegmentLock(
                        scope,
                        () -> {
                          var done =
                              ClaimTrunk.rederiveCiting(
                                  engine,
                                  scope,
                                  ids,
                                  () -> laterOf(now),
                                  MemoryStore.DERIVATION_WRITER,
                                  mayWrite,
                                  trunk -> admitTrunk(who, trunk, now, readEpoch, embed),
                                  ready);
                          if (done != ClaimTrunk.Rederived.NOT_READY) {
                            trunkChanges(scope).record(rewrote(ids, done));
                          }
                          return done;
                        })));
  }

  private final List<com.integrallis.memory.store.embedded.FileDocumentStore> fileStores;
  private final com.integrallis.memory.api.admission.AdmissionJournal.FileJournal fileJournal;

  /**
   * Repairs what a crash left in this facade's file stores (#317): deletes the temporary files of a
   * crashed compaction or journal rewrite, and cuts a torn final record or line. Only the process
   * holding the store as its writer calls it: it runs on build when erasures are resumed there
   * ({@link Builder#resumeErasuresOnBuild}), and a host that resumes later (memory-server) calls it
   * first. A reader never modifies a file: it skips an unfinished final line in memory, since it
   * may be another process's line still being written.
   */
  public void repairAsWriter() {
    for (var store : fileStores) {
      store.deleteStaleTemporaryFile();
      store.cutTornTail();
    }
    if (fileJournal != null) {
      fileJournal.deleteStaleRewrite();
      fileJournal.cutTornTail();
    }
    // Lines a reader's attach could only hide (#317) leave the file now.
    engine.writer(true);
    engine.purgeJournalRedactions();
  }

  private volatile Runnable tierBuilt = () -> {};

  /**
   * Test seam (#317): runs between a consolidation tier's construction (its first read of the
   * store) and its registration where erasures reach it.
   */
  void tierBuiltHook(Runnable hook) {
    this.tierBuilt = Objects.requireNonNull(hook, "hook");
  }

  /** Follow-on derivations (trunk re-derivation on removal) an erasure refused and dropped. */
  private final java.util.concurrent.atomic.AtomicLong followOnDropped =
      new java.util.concurrent.atomic.AtomicLong();

  /**
   * How many follow-on derivations (a trunk re-derivation after a removal) were dropped because the
   * segment was erased while they ran (#317); the removal itself succeeded each time.
   */
  public long followOnDerivationsDroppedByErasure() {
    return followOnDropped.get();
  }

  /**
   * How many derivations the live consolidation tiers dropped because an erasure refused them
   * (#317), summed over every tier this facade has built and still holds.
   */
  public long tierDerivationsDroppedByErasure() {
    var total = 0L;
    for (var registered : tiers.values()) {
      synchronized (registered) {
        for (var tier : registered) {
          total += tier.derivationsDroppedByErasure();
        }
      }
    }
    return total;
  }

  /**
   * Admission for a record this system derived itself, a trunk: still deduplicated exactly, never
   * fuzzily. A trunk is addressed by its anchor, not by its text, and two trunks over overlapping
   * neighbourhoods are meant to resemble each other; near-duplicate detection would report that, at
   * the cost of a vector search over the whole segment per trunk.
   */
  private static final AdmissionSettings DERIVED_RECORDS =
      AdmissionSettings.defaults().withoutSemanticDedup();

  /**
   * Rebuilds the segment's trunks as the caller and answers with the ids written ({@code POST
   * /trunks}).
   *
   * <p>A current trunk whose re-derivation is the same memory is kept (#840); every other current
   * trunk is retired, by supersession, so a stale rendering does not compete with the fresh one and
   * an earlier compaction stays answerable as of when it was believed. Stored trunk versions so
   * grow with changes to the claims, not with the number of rebuilds. The segment is then compacted
   * under {@link ClaimTrunk#notRemoved}, the filter a removal re-derives under, so a rebuild never
   * narrates a deleted, forgotten or erased claim again (#267). While agent memories are private,
   * only claims no agent owns are compacted (#233): a trunk is written under the user's scope,
   * which every agent acting for the user may read. A segment-wide operation, so the user's to run
   * while agent memories are private, as curation is.
   *
   * @param now when the rebuild happens: the retirement's time and the narration's "now"
   */
  public List<String> rebuildTrunks(
      Principal who,
      MemoryScope scope,
      com.integrallis.memory.core.graph.TrunkStrategy strategy,
      int maxHops,
      int maxClaims,
      Instant now) {
    requireCurates(who, scope, "rebuild trunks");
    // #656, owner decision 2027-01-01 (option B): the rebuild plans and embeds outside the
    // segment's trunk lock once. Under the lock it reads only the change log of claims the writes
    // closed meanwhile, commits every candidate whose anchor no change touched, and leaves a
    // touched anchor to those writes' own re-derivations, which keep it current; an anchor deferred
    // MAX_TRUNK_DEFERRALS times in a row is taken under the lock. Under the lock as every
    // re-derivation is (review of #645), so no rebuilt trunk narrates a superseded claim as
    // current.
    // Captured before any claim is read (#317, #340): a trunk is refused if the segment is erased
    // while the rebuild runs, its preparation included.
    var changes = trunkChanges(scope);
    var readEpoch = engine.erasureEpoch(scope);
    var since = changes.watch();
    var timing = new RebuildTiming(scope);
    try {
      var started = System.nanoTime();
      var prepared = new java.util.HashMap<String, float[]>();
      RebuildPlan plan;
      try {
        plan = rebuildPlan(who, scope, strategy, maxHops, maxClaims, now);
        // An anchor a change has touched will be deferred (the change log only grows), or forced
        // and re-derived under the lock, so its candidate is not embedded here. The log is read
        // again before each embedding, since writes keep touching anchors while the rebuild
        // embeds; with a claim cited by many trunks, that is most of the changed candidates.
        var touchedSoFar =
            touchedAnchors(scope, plan, changes.since(since), new java.util.HashMap<>());
        var read = changes.sequence();
        var anchorsCiting = new java.util.HashMap<String, java.util.Set<String>>();
        for (var candidate : plan.candidates()) {
          for (var source : com.integrallis.memory.api.model.Derivation.sourceIdsOf(candidate)) {
            anchorsCiting
                .computeIfAbsent(source, k -> new java.util.HashSet<>())
                .add(anchorOf(candidate));
          }
        }
        for (var candidate : plan.candidates()) {
          if (plan.keptFor().containsKey(candidate)) {
            continue;
          }
          var latest = changes.sequence();
          if (latest != read) {
            for (var id : changes.since(read)) {
              touchedSoFar.addAll(anchorsCiting.getOrDefault(id, java.util.Set.of()));
              engine
                  .get(scope, id)
                  .filter(r -> ClaimTrunk.TRUNK_TYPE.equals(r.typeId()))
                  .ifPresent(trunk -> touchedSoFar.add(anchorOf(trunk)));
            }
            read = latest;
          }
          if (touchedSoFar.contains(anchorOf(candidate))) {
            continue;
          }
          var text = plan.asAdmitted().get(candidate).content();
          if (!prepared.containsKey(text)) {
            prepared.put(text, embedder.embed(text));
            timing.embedded++;
          }
        }
      } catch (RuntimeException failedPreparation) {
        // A preparation that fails (the embedder down, say) changes nothing: the rebuild runs
        // under the lock as before #656, and meets the same failure there.
        timing.prepareNs = System.nanoTime() - started;
        timing.outcome = "underLock";
        return timedUnderLock(
            scope,
            timing,
            () ->
                commitRebuild(
                    who,
                    scope,
                    now,
                    rebuildPlan(who, scope, strategy, maxHops, maxClaims, now),
                    readEpoch,
                    text -> preparedOrEmbedded(prepared, text, timing)));
      }
      timing.prepareNs = System.nanoTime() - started;
      timing.outcome = "prepared";
      var ready = plan;
      return timedUnderLock(
          scope,
          timing,
          () ->
              commitPrepared(who, scope, now, ready, readEpoch, prepared, changes, since, timing));
    } finally {
      changes.unwatch();
      timing.log();
    }
  }

  /**
   * What changed in a segment while a rebuild prepared (#656): every supersession's and removal's
   * re-derivation notes, under the segment's lock as it commits, the claims it was asked about and
   * the trunks it retired and wrote. A rebuild that takes the lock after a re-derivation committed
   * therefore sees what it changed. One that commits first is corrected by that re-derivation,
   * which runs after it and re-derives the trunks citing its claims, the rebuild's included. A
   * rebuild's own retirements reach the log the same way, through {@link #sourcesRemoved}. Entries
   * are kept only while a rebuild of the segment is in flight. The deferral counts are read and
   * written only under the segment's lock.
   */
  private static final class TrunkChanges {
    private long sequence;
    private int watching;
    private final java.util.ArrayList<java.util.Map.Entry<Long, List<String>>> entries =
        new java.util.ArrayList<>();
    final java.util.Map<String, Integer> deferrals = new java.util.HashMap<>();

    synchronized void record(java.util.Collection<String> ids) {
      sequence++;
      if (watching > 0 && !ids.isEmpty()) {
        entries.add(java.util.Map.entry(sequence, List.copyOf(ids)));
      }
    }

    synchronized long sequence() {
      return sequence;
    }

    synchronized long watch() {
      watching++;
      return sequence;
    }

    synchronized java.util.Set<String> since(long from) {
      var ids = new java.util.HashSet<String>();
      for (var entry : entries) {
        if (entry.getKey() > from) {
          ids.addAll(entry.getValue());
        }
      }
      return ids;
    }

    synchronized void unwatch() {
      if (--watching == 0) {
        entries.clear();
      }
    }
  }

  private final java.util.concurrent.ConcurrentHashMap<String, TrunkChanges> trunkChanges =
      new java.util.concurrent.ConcurrentHashMap<>();

  private TrunkChanges trunkChanges(MemoryScope scope) {
    return trunkChanges.computeIfAbsent(scope.segment().segmentKey(), key -> new TrunkChanges());
  }

  /**
   * One rebuild's phases (#656 diagnostics), logged at INFO once per rebuild so a benchmark's
   * server log carries them beside its request intervals: how it ended, anchors deferred and
   * forced, texts embedded while preparing and under the lock, and the milliseconds preparing,
   * waiting for the lock and holding it.
   */
  private static final class RebuildTiming {
    private final MemoryScope scope;
    String outcome = "failed";
    int deferred;
    int forced;
    int embedded;
    int embeddedUnderLock;
    long prepareNs;
    long waitNs;
    long holdNs;

    RebuildTiming(MemoryScope scope) {
      this.scope = scope;
    }

    void log() {
      System.getLogger(Memory.class.getName())
          .log(
              System.Logger.Level.INFO,
              "trunk rebuild {0}: outcome={1} deferred={2} forced={3} embedded={4}"
                  + " embeddedUnderLock={5} prepareMs={6} lockWaitMs={7} lockHoldMs={8}",
              scope.segmentKey(),
              outcome,
              String.valueOf(deferred),
              String.valueOf(forced),
              String.valueOf(embedded),
              String.valueOf(embeddedUnderLock),
              String.valueOf(prepareNs / 1_000_000),
              String.valueOf(waitNs / 1_000_000),
              String.valueOf(holdNs / 1_000_000));
    }
  }

  /** Runs {@code work} under the segment's trunk lock, timing the wait and the hold. */
  private <T> T timedUnderLock(
      MemoryScope scope, RebuildTiming timing, java.util.function.Supplier<T> work) {
    var waiting = System.nanoTime();
    var held = new long[1];
    try {
      return ClaimTrunk.underSegmentLock(
          scope,
          () -> {
            held[0] = System.nanoTime();
            return work.get();
          });
    } finally {
      var done = System.nanoTime();
      timing.waitNs = (held[0] == 0 ? done : held[0]) - waiting;
      timing.holdNs = held[0] == 0 ? 0 : done - held[0];
    }
  }

  private float[] preparedOrEmbedded(
      java.util.Map<String, float[]> prepared, String text, RebuildTiming timing) {
    var ready = prepared.get(text);
    if (ready != null) {
      return ready;
    }
    timing.embeddedUnderLock++;
    return embedder.embed(text);
  }

  /**
   * What a committed re-derivation changed, for the change log: the claims it was asked about and
   * the trunks it retired and wrote, which an end-time re-derivation can name without citing those
   * claims.
   */
  private static List<String> rewrote(List<String> ids, ClaimTrunk.Rederived done) {
    var all = new java.util.ArrayList<String>(ids);
    all.addAll(done.retired());
    all.addAll(done.written());
    return all;
  }

  private static String anchorOf(MemoryRecord trunk) {
    return trunk.metadata().getOrDefault(ClaimTrunk.ANCHOR_KEY, "");
  }

  private boolean currentTrunk(MemoryScope scope, String id) {
    return engine
        .get(scope, id)
        .map(r -> r.validity().isOpenValidity() && r.validity().isCurrentRecord())
        .orElse(false);
  }

  /**
   * The anchors a rebuild must not commit from its plan (#656): those with a candidate citing, or a
   * current trunk citing, something in {@code changed}; those whose kept trunk is no longer
   * current; and those whose candidate narrates a claim changed after the rebuild's instant. {@code
   * live} receives, per anchor, the current trunks the change log names or that cite a changed
   * claim.
   */
  private java.util.Set<String> touchedAnchors(
      MemoryScope scope,
      RebuildPlan plan,
      java.util.Set<String> changed,
      java.util.Map<String, java.util.List<MemoryRecord>> live) {
    var touched = new java.util.HashSet<String>();
    for (var id : changed) {
      // A trunk a re-derivation wrote or retired names its anchor directly; a claim names the
      // anchors of the current trunks that cite it.
      var record = engine.get(scope, id);
      if (record.isPresent() && ClaimTrunk.TRUNK_TYPE.equals(record.get().typeId())) {
        var trunk = record.get();
        touched.add(anchorOf(trunk));
        if (currentTrunk(scope, trunk.id())) {
          live.computeIfAbsent(anchorOf(trunk), k -> new java.util.ArrayList<>()).add(trunk);
        }
        continue;
      }
      for (var derived : engine.currentDerivedOf(scope, id)) {
        if (ClaimTrunk.TRUNK_TYPE.equals(derived.typeId())) {
          touched.add(anchorOf(derived));
          live.computeIfAbsent(anchorOf(derived), k -> new java.util.ArrayList<>()).add(derived);
        }
      }
    }
    for (var candidate : plan.candidates()) {
      var anchor = anchorOf(candidate);
      if (com.integrallis.memory.api.model.Derivation.sourceIdsOf(candidate).stream()
          .anyMatch(changed::contains)) {
        touched.add(anchor);
      }
      var kept = plan.keptFor().get(candidate);
      if (kept != null && !currentTrunk(scope, kept)) {
        touched.add(anchor);
      }
      // A claim changed after the instant the rebuild narrates: that write's re-derivation,
      // narrated at its own later instant, is the trunk to keep (review of #856's stress probe).
      if (plan.changedAfterNow().contains(candidate)) {
        touched.add(anchor);
      }
    }
    return touched;
  }

  /**
   * The prepared rebuild, under the lock (#656, option B). An anchor is touched when a claim one of
   * its candidates cites, or one a current trunk of it cites, was closed since the rebuild began,
   * or when the trunk its candidate keeps is no longer current. An untouched anchor is committed as
   * prepared. A touched one is deferred: its current trunks, which the writes' re-derivations keep,
   * stay, and nothing of the rebuild is written for it, unless {@link #MAX_TRUNK_DEFERRALS}
   * rebuilds in a row deferred it; then it is taken here: re-derived from its candidate and the
   * claims its current trunks cite, as the store stands now, and those trunks are retired.
   */
  private List<String> commitPrepared(
      Principal who,
      MemoryScope scope,
      Instant now,
      RebuildPlan plan,
      long readEpoch,
      java.util.Map<String, float[]> prepared,
      TrunkChanges changes,
      long since,
      RebuildTiming timing) {
    engine.requireEpoch(scope, readEpoch);
    var changed = changes.since(since);
    var live = new java.util.HashMap<String, java.util.List<MemoryRecord>>();
    var touched = touchedAnchors(scope, plan, changed, live);
    var anchorsWithCandidates = new java.util.HashSet<String>();
    for (var candidate : plan.candidates()) {
      anchorsWithCandidates.add(anchorOf(candidate));
    }
    var forced = new java.util.HashSet<String>();
    var deferred = new java.util.HashSet<String>();
    for (var anchor : touched) {
      if (anchorsWithCandidates.contains(anchor)
          && changes.deferrals.getOrDefault(anchor, 0) >= MAX_TRUNK_DEFERRALS) {
        forced.add(anchor);
      } else {
        deferred.add(anchor);
      }
    }
    // Retired at `now`, the instant the new trunks start at, not at the clock's later reading: a
    // trunk still valid at its successor's start is that successor's exact duplicate, so a rebuild
    // would admit nothing and leave no trunk current.
    var keptIds = new java.util.HashSet<String>();
    for (var candidate : plan.candidates()) {
      var kept = plan.keptFor().get(candidate);
      if (kept != null && !touched.contains(anchorOf(candidate))) {
        keptIds.add(kept);
      }
    }
    var retiring = new java.util.LinkedHashSet<String>();
    for (var existing : plan.replaceable()) {
      var anchor = anchorOf(existing);
      if (!deferred.contains(anchor)
          && !keptIds.contains(existing.id())
          && currentTrunk(scope, existing.id())) {
        retiring.add(existing.id());
      }
    }
    for (var anchor : forced) {
      for (var trunk : live.getOrDefault(anchor, List.of())) {
        if (currentTrunk(scope, trunk.id())) {
          retiring.add(trunk.id());
        }
      }
    }
    var retired = new java.util.ArrayList<String>();
    for (var id : retiring) {
      // A trunk a write's re-derivation wrote after the instant this rebuild narrates is retired
      // at its own start, never before it (review of #856's stress probe).
      var from = engine.get(scope, id).map(r -> r.validity().validFrom()).orElse(now);
      var at = from.isAfter(now) ? from : now;
      var claim =
          com.integrallis.memory.api.temporal.InvalidationClaim.of(
              at, com.integrallis.memory.api.temporal.InvalidationReason.SUPERSEDED, who.id(), at);
      if (secured.invalidate(who, scope, id, claim)) {
        retired.add(id);
      }
    }
    sourcesRemoved(who, scope, retired);
    java.util.function.Function<String, float[]> embed =
        text -> preparedOrEmbedded(prepared, text, timing);
    java.util.function.Predicate<MemoryRecord> mayWrite =
        trunk -> secured.mayAdmitDerived(engineToken, who, trunk);
    var written = new java.util.ArrayList<String>();
    for (var candidate : plan.candidates()) {
      var anchor = anchorOf(candidate);
      if (deferred.contains(anchor)) {
        continue;
      }
      var records = List.of(candidate);
      if (forced.contains(anchor)) {
        // Taken under the lock: the candidate's claims and those the anchor's current trunks
        // cite, re-derived as the store stands now (successors in, removed claims out).
        var sources =
            new java.util.LinkedHashSet<>(
                com.integrallis.memory.api.model.Derivation.sourceIdsOf(candidate));
        for (var trunk : live.getOrDefault(anchor, List.of())) {
          sources.addAll(com.integrallis.memory.api.model.Derivation.sourceIdsOf(trunk));
        }
        // Narrated as of no earlier than the writes it now includes (laterOf), as a write's own
        // re-derivation is.
        records =
            ClaimTrunk.rederivedFrom(
                engine,
                candidate.withMetadata(
                    com.integrallis.memory.api.model.Derivation.DERIVED_FROM_KEY,
                    String.join(",", sources)),
                laterOf(now),
                mayWrite);
      } else {
        var kept = plan.keptFor().get(candidate);
        if (kept != null) {
          written.add(kept);
          continue;
        }
      }
      for (var record : records) {
        var decision =
            secured.admitDerived(
                engineToken,
                who,
                record,
                embed,
                DERIVED_RECORDS,
                governor,
                clock.instant(),
                readEpoch);
        written.add(
            decision instanceof AdmissionDecision.ExactDuplicate duplicate
                ? duplicate.existingId()
                : record.id());
      }
    }
    for (var anchor : anchorsWithCandidates) {
      if (deferred.contains(anchor)) {
        changes.deferrals.merge(anchor, 1, Integer::sum);
      } else {
        changes.deferrals.remove(anchor);
      }
    }
    // The trunks this rebuild wrote or kept, for a rebuild that prepared beside it (review of
    // #856): its retirements reach the log through sourcesRemoved, but a trunk it wrote for an
    // anchor that had none would otherwise be invisible to the other, which would commit its
    // older candidate beside it.
    changes.record(written);
    timing.deferred = deferred.size();
    timing.forced = forced.size();
    timing.outcome = "committed";
    trunkRebuildDeferrals.addAndGet(deferred.size());
    trunkRebuildForcedAnchors.addAndGet(forced.size());
    return List.copyOf(written);
  }

  /**
   * What a rebuild would do as the segment stands now, changing nothing: the current trunks it may
   * replace, its candidates with each as admission would store it, and which candidate keeps which
   * current trunk (#840).
   */
  private record RebuildPlan(
      List<MemoryRecord> replaceable,
      List<MemoryRecord> candidates,
      java.util.IdentityHashMap<MemoryRecord, MemoryRecord> asAdmitted,
      java.util.IdentityHashMap<MemoryRecord, String> keptFor,
      java.util.Map<String, java.util.ArrayDeque<MemoryRecord>> unchanged,
      java.util.Set<MemoryRecord> changedAfterNow) {

    /**
     * The texts admission will embed: each candidate that keeps no trunk, as admission stores it.
     */
    List<String> textsToEmbed() {
      var texts = new java.util.ArrayList<String>();
      for (var candidate : candidates) {
        if (!keptFor.containsKey(candidate)) {
          texts.add(asAdmitted.get(candidate).content());
        }
      }
      return texts;
    }
  }

  private RebuildPlan rebuildPlan(
      Principal who,
      MemoryScope scope,
      com.integrallis.memory.core.graph.TrunkStrategy strategy,
      int maxHops,
      int maxClaims,
      Instant now) {
    // The current trunks a rebuild may replace. A trunk the curator may not write is not among
    // them (review 2 of #630): retiring it threw part way, and a rebuild writes no replacement the
    // curator may not write either, so it stays current rather than leaving its claims with no
    // trunk.
    var replaceable = new java.util.ArrayList<MemoryRecord>();
    for (var existing : engine.records(scope)) {
      // Current as a record, not only valid at `now` (review of #856's stress probe): a trunk a
      // re-derivation wrote after the instant this rebuild narrates is still one it replaces, or
      // the anchor would be left with two current trunks.
      if (ClaimTrunk.TRUNK_TYPE.equals(existing.typeId())
          && existing.validity().isOpenValidity()
          && existing.validity().isCurrentRecord()
          && secured.permits(who, existing, com.integrallis.memory.api.security.Permission.WRITE)) {
        replaceable.add(existing);
      }
    }
    var agentPrivate = secured.isolation().agentPrivate();
    java.util.function.Predicate<MemoryRecord> shared =
        record -> !agentPrivate || record.scope().agentId().isEmpty();
    // Claims are narrated per access group (review of #630), as the consolidation tier condenses
    // per group: one restricted claim gets a trunk of its own and never takes its entity's open
    // claims out of theirs. A trunk restates its claims, so it carries their access (the meet of
    // one group's policy, #477, #628).
    var eligible = shared.and(ClaimTrunk::notRemoved);
    var groups = new java.util.LinkedHashSet<com.integrallis.memory.api.security.AccessPolicy>();
    for (var record : engine.records(scope)) {
      if (!ClaimTrunk.TRUNK_TYPE.equals(record.typeId()) && eligible.test(record)) {
        groups.add(accessGroupOf(record, scope));
      }
    }
    var trunks = new java.util.ArrayList<ClaimTrunk.Trunk>();
    for (var group : groups) {
      trunks.addAll(
          ClaimTrunk.compact(
              engine,
              scope,
              strategy,
              maxHops,
              maxClaims,
              now,
              eligible.and(record -> accessGroupOf(record, scope).equals(group))));
    }
    // A current trunk whose re-derivation is the same memory (#840), by sameTrunkKey, is kept
    // rather than retired and written again:
    // it already says what the rebuild would write, so the stored version that holds is the one
    // that held, and an unchanged segment stores no new version however often it is rebuilt.
    // Without this every rebuild wrote a copy of every trunk and kept the old ones as history, so
    // stored versions grew with rebuilds, not with changes.
    var candidates = new java.util.ArrayList<MemoryRecord>();
    // Each candidate as admission would store it now (authorship, restated agents, the PII
    // policy's redaction, annotation and sensitivity raise): a stored trunk is kept only when it
    // equals that, so a policy or detector change re-admits it rather than keeping it unchanged.
    var asAdmitted = new java.util.IdentityHashMap<MemoryRecord, MemoryRecord>();
    var changedAfterNow =
        java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<MemoryRecord, Boolean>());
    for (var trunk : trunks) {
      var access =
          com.integrallis.memory.api.security.AccessPolicy.narrowest(
              trunk.claims().stream().map(MemoryRecord::access).toList(), scope.scopeId());
      if (access.admitsNoOne()) {
        // A group no one can read (a PRIVATE policy with no owner): a trunk of it would be
        // invisible to everyone.
        continue;
      }
      var record =
          ClaimTrunk.toRecord(trunk, scope, "trunk-" + java.util.UUID.randomUUID(), now)
              .withMetadata(ClaimTrunk.MAX_CLAIMS_KEY, String.valueOf(maxClaims))
              .withAccess(access);
      if (!secured.mayAdmitDerived(engineToken, who, record)) {
        // A trunk the curator may not write (all of an entity's claims private to another owner,
        // or a narration PII REJECT refuses, #633) is skipped, never refused part way through the
        // rebuild (review of #630): the refusal threw after other trunks were retired and left
        // them with no replacement.
        continue;
      }
      candidates.add(record);
      asAdmitted.put(record, secured.admissibleDerived(engineToken, who, record));
      if (trunk.claims().stream().anyMatch(claim -> changedAfter(claim, now))) {
        changedAfterNow.add(record);
      }
    }
    var unchanged = new java.util.HashMap<String, java.util.ArrayDeque<MemoryRecord>>();
    for (var existing : replaceable) {
      unchanged
          .computeIfAbsent(sameTrunkKey(existing), k -> new java.util.ArrayDeque<>())
          .add(existing);
    }
    var keptFor = new java.util.IdentityHashMap<MemoryRecord, String>();
    for (var record : candidates) {
      var same = unchanged.get(sameTrunkKey(asAdmitted.get(record)));
      if (same != null && !same.isEmpty()) {
        keptFor.put(record, same.poll().id());
      }
    }
    return new RebuildPlan(
        List.copyOf(replaceable),
        List.copyOf(candidates),
        asAdmitted,
        keptFor,
        unchanged,
        changedAfterNow);
  }

  /**
   * Whether a claim was recorded, stopped being current or was invalidated after {@code now}: a
   * candidate narrating it as of {@code now} would show it as it was, not as it is, and the write
   * that changed it re-derives its trunks itself (#656).
   */
  private static boolean changedAfter(MemoryRecord claim, Instant now) {
    var validity = claim.validity();
    return validity.recordedAt().isAfter(now)
        || (!validity.isCurrentRecord() && validity.expiredAt().isAfter(now))
        || validity.invalidations().stream().anyMatch(c -> c.recordedAt().isAfter(now));
  }

  /** Retires what the plan replaces and admits its new trunks, embedding through {@code embed}. */
  private List<String> commitRebuild(
      Principal who,
      MemoryScope scope,
      Instant now,
      RebuildPlan plan,
      long readEpoch,
      java.util.function.Function<String, float[]> embed) {
    // An erasure while the rebuild prepared refuses it, as one while it admits does (#317): the
    // plan was read after the erasure, but its preparation may not have been.
    engine.requireEpoch(scope, readEpoch);
    var written = new java.util.ArrayList<String>();
    var unchanged = plan.unchanged();
    var keptFor = plan.keptFor();
    var candidates = plan.candidates();
    // Retired at `now`, the instant the new trunks start at, not at the clock's later reading: a
    // trunk still valid at its successor's start is that successor's exact duplicate, so a rebuild
    // would admit nothing and leave no trunk current.
    var retired = new java.util.ArrayList<String>();
    for (var stale : unchanged.values()) {
      for (var existing : stale) {
        var claim =
            com.integrallis.memory.api.temporal.InvalidationClaim.of(
                now,
                com.integrallis.memory.api.temporal.InvalidationReason.SUPERSEDED,
                who.id(),
                now);
        if (secured.invalidate(who, scope, existing.id(), claim)) {
          retired.add(existing.id());
        }
      }
    }
    sourcesRemoved(who, scope, retired);
    for (var record : candidates) {
      var kept = keptFor.get(record);
      if (kept != null) {
        written.add(kept);
        continue;
      }
      var decision =
          secured.admitDerived(
              engineToken,
              who,
              record,
              embed,
              DERIVED_RECORDS,
              governor,
              clock.instant(),
              readEpoch);
      written.add(
          decision instanceof AdmissionDecision.ExactDuplicate duplicate
              ? duplicate.existingId()
              : record.id());
    }
    // As for a prepared rebuild (review of #856): what this one wrote reaches the change log.
    trunkChanges(scope).record(written);
    return List.copyOf(written);
  }

  /**
   * What makes a stored trunk the same memory a rebuild would store now (#840), comparing the
   * stored record with the candidate as admission would store it ({@code admissibleDerived}): the
   * same segment, type, narration, access and every metadata key, {@code derivedFrom}, authorship,
   * restated agents and PII notes included. Only what differs between two writes of one memory is
   * left out: the writer (who ran the rebuild) and the record's id, validity and vector, none of
   * which this key reads.
   */
  static String sameTrunkKey(MemoryRecord trunk) {
    var metadata = new java.util.TreeMap<>(trunk.metadata());
    metadata.remove(com.integrallis.memory.api.provenance.Authorship.WRITER);
    return String.join(
        "\u001f",
        trunk.scope().segmentKey(),
        trunk.typeId(),
        trunk.content(),
        metadata.toString(),
        trunk.access().toString());
  }

  /**
   * A record's access group ({@link com.integrallis.memory.api.security.AccessPolicy#group}): the
   * same for two records exactly when the same principals may read them (#633).
   */
  private static com.integrallis.memory.api.security.AccessPolicy accessGroupOf(
      MemoryRecord record, MemoryScope scope) {
    return com.integrallis.memory.api.security.AccessPolicy.group(record.access(), scope.scopeId());
  }

  /**
   * Hands memories retired by curation or by a removal to every consolidation tier over the segment
   * ({@link com.integrallis.memory.core.consolidation.Consolidation#onSourcesRetired}): a section
   * that condensed one is re-derived without it, and a merged copy's current survivor stands in for
   * it (#532, #567). The tiers a removal reaches are built first; see {@link #eachRemovalTier} for
   * what a failure does.
   */
  private void retireFromTiers(MemoryScope scope, java.util.Collection<String> ids) {
    if (ids.isEmpty()) {
      return;
    }
    var now = clock.instant();
    eachRemovalTier(scope, ids, tier -> tier.onSourcesRetired(ids, now));
  }

  /**
   * Runs {@code step} on each live tier over the scope's segment that a removal of {@code ids} must
   * reach, after the host has built the tier of each removed record's scope ({@link
   * Builder#tierBuilder}, #566). A tier is built lazily, so after a restart a removal arriving
   * before any write found none, and a section kept condensing what was removed. Built after the
   * removal, the tier still reads the section as condensing the removed record and re-derives it
   * when the removal reaches it.
   *
   * <p>The removal has committed by the time this runs. When a tier's step fails (the summariser
   * failing while a section, arc or global is re-derived), the failure is counted ({@link
   * #tierRemovalFailures()}) and logged, and the tier closes every current summary that still
   * restates a removed record and rebuilds its state from the store ({@link
   * com.integrallis.memory.core.consolidation.Consolidation#retireCiting}), which calls no
   * summariser. Nothing then serves the removed text, so the failure does not become the call's
   * answer and the curation stages after it still run (#609); what the closed summaries held is
   * condensed again by the tier's next derivation. The other tiers are still told.
   *
   * <p>After the tiers, every current tier summary still restating a removed record is closed over
   * the store ({@link #retireUntold}, #657). When the host fails to build a tier the removal must
   * reach (a server tier backing off after failed builds, #633), the failure is counted and logged,
   * and the call still answers success once that store-level close has succeeded: no current
   * summary then serves the removed text, whichever tier would have held it.
   *
   * <p>When the removed text cannot be shown gone, the call fails as it did before #609, after
   * every tier has been told: when a tier's own retirement fails, or when the store-level close
   * fails. The first such failure is thrown, the others (a failed tier build among them) added to
   * it as suppressed.
   */
  private void eachRemovalTier(
      MemoryScope scope,
      java.util.Collection<String> ids,
      java.util.function.Consumer<com.integrallis.memory.core.consolidation.Consolidation> step) {
    var segment = scope.segment();
    // Nothing to build and nothing to tell: no per-id record lookups (#609). The summaries a tier
    // this facade no longer holds condensed are still closed (#657).
    if (tierBuilder == Builder.NO_TIER_BUILDER && tiersOf(segment).isEmpty()) {
      try {
        retireUntold(segment, ids);
      } catch (RuntimeException failed) {
        tierRemovalFailed(segment, "closing the summaries no live tier was told of", failed);
        throw failed;
      }
      return;
    }
    var scopes = new java.util.LinkedHashSet<MemoryScope>();
    for (var id : ids) {
      // The writing agent's tier under agent privacy; the host keys its tiers by the scope it gets.
      engine
          .get(segment, id)
          .ifPresent(
              record ->
                  scopes.add(record.scope().agentId().map(segment::withAgent).orElse(segment)));
    }
    RuntimeException unresolved = null;
    // A failed build is resolved by the store-level close below, which needs no tier (#657).
    RuntimeException unbuilt = null;
    for (var built : scopes) {
      try {
        tierBuilder.accept(built);
      } catch (RuntimeException failed) {
        tierRemovalFailed(segment, "building the tier of " + built.segmentKey(), failed);
        unbuilt = firstOf(unbuilt, failed);
      }
    }
    for (var tier : tiersOf(segment)) {
      try {
        step.accept(tier);
      } catch (RuntimeException failed) {
        tierRemovalFailed(segment, "re-deriving after a removal", failed);
        try {
          tier.retireCiting(ids, clock.instant());
        } catch (RuntimeException retireFailed) {
          retireFailed.addSuppressed(failed);
          tierRemovalFailed(segment, "closing the summaries over the removal", retireFailed);
          unresolved = firstOf(unresolved, retireFailed);
        }
      }
    }
    try {
      retireUntold(segment, ids);
    } catch (RuntimeException failed) {
      tierRemovalFailed(segment, "closing the summaries no live tier was told of", failed);
      unresolved = firstOf(unresolved, failed);
    }
    if (unresolved != null) {
      if (unbuilt != null) {
        unresolved.addSuppressed(unbuilt);
      }
      throw unresolved;
    }
  }

  /**
   * Closes, over the store, every current tier summary of the segment still restating a removed
   * record after the live tiers have been told (#657), as {@link
   * com.integrallis.memory.core.consolidation.Consolidation#retireCiting(MemoryStore, MemoryScope,
   * java.util.Collection, Instant, String)} defines it. This facade holds its tiers weakly, so a
   * library embedder that drops its reference to a tier lets it be collected; a removal then finds
   * no tier to tell, and under the default derived-source policy nothing else closes the sections,
   * arcs and global it condensed. A live tier that was told has already re-derived or closed every
   * summary over the removal, so this closes only what a collected (or never rebuilt) tier left;
   * when it closes anything while tiers are live, they are rebuilt from the store so none of them
   * still counts a closed summary as current.
   */
  private void retireUntold(MemoryScope segment, java.util.Collection<String> ids) {
    var closed =
        com.integrallis.memory.core.consolidation.Consolidation.retireCiting(
            engine, segment, ids, clock.instant(), MemoryStore.DERIVATION_WRITER);
    if (!closed.isEmpty()) {
      for (var tier : tiersOf(segment)) {
        tier.resync();
      }
    }
  }

  private static RuntimeException firstOf(RuntimeException first, RuntimeException next) {
    if (first == null) {
      return next;
    }
    first.addSuppressed(next);
    return first;
  }

  /** Counts and logs a tier step that failed after the removal it followed had committed. */
  private void tierRemovalFailed(MemoryScope segment, String what, RuntimeException failed) {
    tierRemovalFailures.incrementAndGet();
    System.getLogger(Memory.class.getName())
        .log(
            System.Logger.Level.WARNING,
            "consolidation failed for {0} while {1}; the removal stands: {2}",
            segment.segmentKey(),
            what,
            failed.toString());
  }

  /** Tier steps that failed after the removal they followed had committed (#609). */
  private final java.util.concurrent.atomic.AtomicLong tierRemovalFailures =
      new java.util.concurrent.atomic.AtomicLong();

  /**
   * How many consolidation tier steps failed after the removal they followed had committed (#609):
   * a re-derivation after a deletion, a forget, a deduplication, a maintenance retirement, a
   * compaction fold or an accepted proposal's closure, or the host building the tier such a removal
   * must reach. The removal stood each time. A tier whose step failed closed every summary still
   * restating the removal and the call went on; when that could not be done, or the tier could not
   * be built, the call failed.
   *
   * <p>Package-private: whether and how a deployment reports this count (on {@code /config} or
   * through a public accessor) is held for an owner decision (#609).
   */
  long tierRemovalFailures() {
    return tierRemovalFailures.get();
  }

  /** The live tiers registered for the scope's segment, in no particular order. */
  private List<com.integrallis.memory.core.consolidation.Consolidation> tiersOf(MemoryScope scope) {
    var registered = tiers.get(scope.segmentKey());
    if (registered == null) {
      return List.of();
    }
    synchronized (registered) {
      return List.copyOf(registered);
    }
  }

  /**
   * Segment erasure with a certificate — the one operation that removes bytes.
   *
   * <p>It reaches every per-segment store this facade holds (#300): the long-term records, their
   * indexes and lookups, the review queue and the journal (redacted, then one content-free {@code
   * EXCISED} line), as {@link MemoryStore#erase} documents; and here, the segment's working-memory
   * sessions, with their turns, staged memories, task state and the records of settled tasks
   * ({@link WorkingMemorySessions#eraseRestored}, each staged memory counted and announced as
   * {@code ERASED} and none journalled), and the dreaming proposals kept for the segment. A forget
   * preview taken before the erasure is refused by its state hash.
   *
   * <p>It runs with the segment's sessions excluded (#305): a promotion from one of them either
   * finishes before the erasure, which then removes what it wrote, or starts after it and finds no
   * session. The caller is checked before anything is touched.
   *
   * <p>Two steps (#317). This call hides the segment from every read at once and records a pending
   * purge in the erasure ledger; the certificate it returns is {@code PENDING} with a {@code
   * purgeDeadline} of now plus the purge window. The bytes stay in file-backed stores until the
   * {@linkplain #erasurePurge() purge pass}, which rewrites each store once for every erasure
   * pending and records each {@code PURGED}; {@link #erasureStatus} reads that back.
   */
  public ErasureCertificate erase(Principal who, MemoryScope scope, String requestId) {
    return erase(who, scope, requestId, begun -> {});
  }

  /**
   * Stores outside the facade that every erasure reaches ({@link Builder#erasureStep}), run inside
   * each erasure; registered as restore guards too, so a pass re-runs them.
   */
  private final java.util.List<java.util.function.Consumer<ErasureCertificate>> erasureSteps;

  /**
   * Erases the segment as {@link #erase(Principal, MemoryScope, String)} does, and runs {@code
   * alsoErase} inside the same erasure, before this facade's own stores are erased: the place for a
   * deployment's stores that live outside the facade (memory-server's structured and guarded
   * sessions, its model receipts), so that one erasure covers them under one write-ahead entry and
   * one lock order (#317). {@code alsoErase} is given the write-ahead certificate, whose {@code
   * segmentEpoch} such a store records for the restore guard. A retry of a completed request skips
   * this callback. An interrupted request may run it again with its original certificate; the
   * callback must be idempotent by epoch and retain anything written afterward.
   *
   * <p>Lock order: the purge lock, then the segment's session exclusion, then the store's write
   * lock. Calling this while holding the segment's exclusion would reverse it, so it is refused.
   *
   * @throws IllegalStateException if this thread holds the segment's session exclusion
   * @throws MemoryStore.DuplicateErasureRequestException if the tenant already used {@code
   *     requestId} to erase another segment
   */
  public ErasureCertificate erase(
      Principal who,
      MemoryScope scope,
      String requestId,
      java.util.function.Consumer<ErasureCertificate> alsoErase) {
    Objects.requireNonNull(alsoErase, "alsoErase");
    requireActsFor(who, scope, "erase segment");
    secured.requireNotIsolatedAgent(who, scope, "erase segment " + scope.segmentKey());
    var segment = scope.segment();
    if (sessions.holdsExclusive(segment)) {
      throw new IllegalStateException(
          "erasure lock order: erase must not be called while holding the segment's session"
              + " exclusion; pass the extra work as alsoErase instead");
    }
    var certificate =
        erasurePurge.erasing(
            () ->
                sessions.exclusive(
                    segment,
                    () -> {
                      var now = clock.instant();
                      // Write-ahead (#317): the new epoch and the pending ledger entry are durable
                      // before anything is deleted, so a crash from here on leaves the obligation.
                      var begun = engine.beginErasure(segment, requestId, now, who.id());
                      if (begun.purgeStatus()
                          != com.integrallis.memory.api.erasure.PurgeStatus.BEGUN) {
                        return begun;
                      }
                      alsoErase.accept(begun);
                      for (var step : erasureSteps) {
                        step.accept(begun);
                      }
                      // Erasing a segment removes its ACL with it (#459 S3, proposal section 6.2).
                      partitionAcls.dropBelow(segment, begun.segmentEpoch());
                      java.util.function.Supplier<ErasureCertificate> erasure =
                          () -> {
                            sessions.eraseRestored(begun);
                            dreaming.discardBelow(segment, begun.segmentEpoch());
                            // BEGUN still: the tiers below run after this, and the erasure
                            // is complete only once they have (#317).
                            return secured.erase(who, scope, requestId, now, false);
                          };
                      // Each consolidation tier over the segment excludes itself for the erasure
                      // and is emptied after it (#309), so no summary is derived from what is being
                      // erased meanwhile and the tier names nothing of it afterwards. Tier locks
                      // are taken inside the session exclusion, the order every other path takes
                      // them in.
                      for (var tier : tiersOf(segment)) {
                        var inner = erasure;
                        erasure = () -> tier.erase(inner);
                      }
                      // PENDING only after every stage, the tiers included, has succeeded: an
                      // erasure that throws anywhere stays BEGUN, which no pass certifies.
                      return engine.completeErasure(erasure.get());
                    }));
    erasurePurge.erased();
    return certificate;
  }

  /**
   * Previews the exact author/type selection, including history. Auxiliary stores whose selective
   * coverage is not implemented refuse before mutation; a preview is advisory, not a reservation.
   */
  public ErasureCertificate.Selection previewRecordErasure(
      Principal who, MemoryScope scope, String author, java.util.Optional<String> typeId) {
    requireRecordErasureAuthority(who, scope, typeId);
    erasurePurge.requireRecordErasureSupport();
    var selection =
        engine.selectForErasure(
            scope,
            author,
            typeId,
            sessions.authoredTurns(scope, author),
            sessions.authoredStaged(scope, author, typeId),
            sessions.replies(scope));
    sessions.requireSelectedErasureSupport(scope, selection);
    erasurePurge.requireRecordErasure(scope, selection);
    return selection;
  }

  private void requireRecordErasureAuthority(
      Principal who, MemoryScope scope, java.util.Optional<String> typeId) {
    requireActsFor(who, scope, "erase selected records");
    secured.requireNotIsolatedAgent(who, scope, "erase selected records");
    typeId.ifPresent(
        type -> {
          if (types.spec(type).isEmpty()) {
            throw new IllegalArgumentException("unknown memory type");
          }
        });
  }

  /**
   * Erases a frozen author/type selection while retaining partition membership and other records.
   */
  public ErasureCertificate eraseRecords(
      Principal who,
      MemoryScope scope,
      String author,
      java.util.Optional<String> typeId,
      String requestId) {
    if (sessions.holdsExclusive(scope.segment())) {
      throw new IllegalStateException(
          "record erasure must acquire the purge lock before session exclusion");
    }
    var result =
        erasurePurge.erasing(
            () ->
                sessions.exclusive(
                    scope.segment(),
                    () -> {
                      requireRecordErasureAuthority(who, scope, typeId);
                      var fresh =
                          engine.erasureLedger().find(scope.tenantId(), requestId).isEmpty();
                      if (fresh) {
                        previewRecordErasure(who, scope, author, typeId);
                      } else {
                        erasurePurge.requireRecordErasureSupport();
                      }
                      // A retry resumes the frozen selection; only a new request reads turns.
                      var authoredTurns =
                          fresh
                              ? sessions.authoredTurns(scope, author)
                              : java.util.Set.<ErasureCertificate.SourceTurn>of();
                      var authoredStaged =
                          fresh
                              ? sessions.authoredStaged(scope, author, typeId)
                              : java.util.Set.<String>of();
                      var replies =
                          fresh
                              ? sessions.replies(scope)
                              : com.integrallis.memory.core.WorkingMemorySessions.Replies.none();
                      java.util.function.Supplier<ErasureCertificate> erasure =
                          () -> {
                            var certificate =
                                engine.eraseRecords(
                                    scope,
                                    author,
                                    typeId,
                                    requestId,
                                    clock.instant(),
                                    who.id(),
                                    authoredTurns,
                                    authoredStaged,
                                    replies,
                                    selection -> {
                                      sessions.requireSelectedErasureSupport(scope, selection);
                                      erasurePurge.requireRecordErasure(scope, selection);
                                    });
                            if (certificate.purgeStatus()
                                == com.integrallis.memory.api.erasure.PurgeStatus.PURGED) {
                              return certificate;
                            }
                            // Before any store's guard runs (#873): a store records where the
                            // frozen
                            // selection stands in it, so a guard that fails first cannot leave it
                            // only in memory.
                            erasurePurge.freezeRecordErasure(certificate);
                            sessions.eraseRestored(certificate);
                            erasurePurge.eraseRecordGuards(certificate);
                            return certificate;
                          };
                      // In-flight derivations are refused by the permanent source-ID barrier.
                      // Rebuild tier state from the surviving records without waiting on a model.
                      for (var tier : tiersOf(scope)) {
                        var inner = erasure;
                        erasure = () -> tier.erase(inner);
                      }
                      var certificate = erasure.get();
                      return certificate.purgeStatus()
                              == com.integrallis.memory.api.erasure.PurgeStatus.PURGED
                          ? certificate
                          : engine.completeErasure(certificate);
                    }));
    erasurePurge.erased();
    return result;
  }

  /**
   * The state of the erasure tenant {@code tenantId} made under {@code requestId} (#317): {@code
   * PENDING} with its {@code purgeDeadline} until the purge pass has removed its bytes from the
   * disk, then {@code PURGED} with {@code purgedAt}. Empty when that tenant made no such erasure.
   * The certificate names the segment, never its content.
   */
  public java.util.Optional<ErasureCertificate> erasureStatus(String tenantId, String requestId) {
    return erasurePurge.status(tenantId, requestId);
  }

  /**
   * Runs the erasure purge pass now (#317), as the scheduler would at a deadline: every file-backed
   * store is rewritten once without every pending erasure, then each is recorded {@code PURGED}.
   * Writes continue while it runs. Callable directly, for an operator and for the timing harness.
   *
   * @return the certificates it purged, now {@code PURGED}; empty when nothing was pending
   */
  public List<ErasureCertificate> purgePending() {
    return erasurePurge.runNow();
  }

  /** The background purge (#317): its pending erasures, a pass on demand, deployment steps. */
  public ErasurePurge erasurePurge() {
    return erasurePurge;
  }

  /**
   * What opening the durable logs had to repair (#229): for each file-backed store, {@code
   * memories}, {@code sessions} and {@code attachments}, the bytes of a torn final record the open
   * cut off, 0 when the log ended at a complete record. Empty when neither store is a file-backed
   * log.
   */
  public Map<String, Long> tornBytesDropped() {
    return tornBytesDropped;
  }

  /**
   * Rebuilds retrieval indexes for everything a durable store restored, re-embedding as it goes. A
   * no-op for a fresh store; the count says how many records were re-indexed, which is worth
   * logging at startup because it is the difference between a server that recalls and one that only
   * gets.
   *
   * <p>It also migrates a vector index written before #500, embedding again every record held under
   * a bare id, whose stored vector may be another tenant's (see {@link MemoryStore#reindex}). If
   * embedding fails the exception propagates: a caller that catches it and keeps serving keeps
   * serving those documents, whose vectors may belong to another tenant, until a reindex completes.
   * The server, the MCP server and the Spring AI autoconfiguration let it fail their startup
   * instead.
   */
  public int reindexAll() {
    return engine.reindex(engine.segments(), embedder::embed);
  }

  /**
   * Retires restatements in favour of the copy {@link
   * com.integrallis.memory.core.MemoryStore#duplicateSurvivor} elects — post-hoc curation,
   * expressed as claims. The highest-trust copy survives, the earliest among equals; a pinned copy
   * is never retired, and copies of different scopes or access policies are never compared. A
   * retired copy names its survivor; nothing is deleted.
   */
  public Compaction.CompactionStats deduplicate(MemoryScope scope, double similarity) {
    var retired = new java.util.ArrayList<String>();
    var stats = curation.deduplicate(engine, scope, similarity, clock.instant(), retired::add);
    // The copies leave every consolidation tier over the segment (#567), the survivor standing in
    // for each (#532): no section keeps condensing a restatement beside its survivor.
    retireFromTiers(scope, retired);
    return stats;
  }

  /**
   * Folds episodic memories older than {@code olderThan} into a summary that names its sources,
   * retiring the originals. Summarization loses detail by construction, so this folds episodic
   * clutter only (#277): {@code typeId} must be {@code episodic}.
   *
   * <p>Each summary is written directly, past admission. Once the episodes it folds are retired,
   * they are handed to every consolidation tier built over the segment ({@link #consolidation}) as
   * a removal's are, a tier that held all of them is offered the summary in their place ({@link
   * com.integrallis.memory.core.consolidation.Consolidation#onFolded}), and the summary is then
   * reported to the governor as {@link AdmissionDecision.Admitted} (#561), as every other record
   * this facade writes is: what observes admissions, such as a host's consolidation tier, sees it,
   * and no tier condenses it beside the episodes it restates. It carries {@code CONSOLIDATION}
   * authority, so it does not count toward the dreaming admissions trigger.
   *
   * <p>While agent memories are private the pass folds per owner (#574): each agent's episodes into
   * a summary that agent owns, carrying their scope and access policy, and the episodes no agent
   * wrote into a summary of their own; an owner with fewer than {@code minimumToFold} episodes is
   * not folded.
   *
   * @throws IllegalArgumentException when {@code typeId} is not {@code episodic}
   */
  public Compaction.CompactionStats consolidate(
      MemoryScope scope,
      String typeId,
      java.time.Duration olderThan,
      int minimumToFold,
      com.integrallis.memory.api.inference.Summarizer summarizer) {
    java.util.function.Consumer<MemoryRecord> written =
        summary -> {
          // The episodes it folds leave every tier first (review of #565), as a removal's do
          // (sourcesRemoved): a section that condensed one is re-derived without it and a pending
          // one is dropped, and a tier that held all of them is offered the summary in their place
          // (Consolidation.onFolded), so nothing is condensed twice and nothing a tier covered is
          // lost. A source compaction kept (pinned, or above the summary's trust) is still current
          // and the tier leaves it alone.
          var folded =
              java.util.Arrays.stream(
                      summary.metadata().getOrDefault(Compaction.DERIVED_FROM_KEY, "").split(","))
                  .filter(id -> !id.isBlank())
                  .toList();
          var now = clock.instant();
          eachRemovalTier(scope, folded, tier -> tier.onFolded(folded, summary.id(), now));
          governor.onAdmission(new AdmissionDecision.Admitted(summary));
        };
    // A summary a pass before #627 folded wider than its episodes is re-derived per access group
    // first (#629), so this pass never folds it again under its wide policy. Its retirement reaches
    // the tiers as a removal's does; its replacements reach them as a fold's summary does.
    var narrowed =
        curation.narrowWideSummaries(
            engine, scope, typeId, summarizer, embedder::embed, clock.instant());
    retireFromTiers(scope, narrowed.retired());
    narrowed.written().forEach(written);
    // Said once per summary (review of #648): a kept one is found again by every later pass.
    var newlyKept = narrowed.kept().stream().filter(wideSummariesReportedKept::add).toList();
    if (!narrowed.retired().isEmpty() || !newlyKept.isEmpty()) {
      System.getLogger(Memory.class.getName())
          .log(
              System.Logger.Level.INFO,
              "compaction summaries in {0} readable more widely than what they fold (#629):"
                  + " retired {1}, written {2}; kept by a pin or the trust gate, and still readable"
                  + " at their wide access, {3}",
              scope.segmentKey(),
              narrowed.retired(),
              narrowed.written().stream().map(MemoryRecord::id).toList(),
              newlyKept);
    }
    return curation.consolidateOlderThan(
        engine,
        scope,
        typeId,
        olderThan,
        minimumToFold,
        summarizer,
        embedder::embed,
        clock.instant(),
        0,
        written,
        // Under agent privacy each agent's episodes fold into a summary that agent owns, and
        // those no agent wrote into one no agent owns (#574): a user-level pass must not restate
        // several agents' private memories in one record none of them owns.
        secured.isolation().agentPrivate());
  }

  /** Runs each type's lifecycle over the segment; outcomes are claims, never deletions. */
  public LifecycleMaintenance.MaintenanceStats maintain(MemoryScope scope) {
    var retired = new java.util.ArrayList<String>();
    var stats = lifecycle.maintain(engine, scope, clock.instant(), retired::add);
    // What expired, went stale or was forgotten leaves every consolidation tier over the segment
    // (#567): a section that condensed it is re-derived without it.
    retireFromTiers(scope, retired);
    return stats;
  }

  /**
   * Deduplicates as the caller: refused unless the caller acts for the segment and may write it,
   * and refused to an agent while agent memories are private, since curation retires across every
   * agent's memories at once. The path a server request takes; the scope-only form is the
   * operator's.
   */
  public Compaction.CompactionStats deduplicate(
      Principal who, MemoryScope scope, double similarity) {
    requireCurates(who, scope, "deduplicate");
    return deduplicate(scope, similarity);
  }

  /**
   * Consolidates as the caller, refused as {@link #deduplicate(Principal, MemoryScope, double)}.
   */
  public Compaction.CompactionStats consolidate(
      Principal who,
      MemoryScope scope,
      String typeId,
      java.time.Duration olderThan,
      int minimumToFold,
      com.integrallis.memory.api.inference.Summarizer summarizer) {
    requireCurates(who, scope, "consolidate");
    return consolidate(scope, typeId, olderThan, minimumToFold, summarizer);
  }

  /**
   * Runs maintenance as the caller, refused as {@link #deduplicate(Principal, MemoryScope,
   * double)}.
   */
  public LifecycleMaintenance.MaintenanceStats maintain(Principal who, MemoryScope scope) {
    requireCurates(who, scope, "maintain");
    return maintain(scope);
  }

  /**
   * What a predicate consolidation pass would do to the segment under the installed equivalence
   * (#54), computed without writing anything: the dry run, never the apply.
   *
   * <p>Segment-wide, so it is refused to an agent while agent memories are private, as reading a
   * proposal is: the plan names claims across every agent's records.
   */
  public com.integrallis.memory.core.consolidation.PredicateConsolidationPlan
      previewPredicateConsolidation(Principal who, MemoryScope scope) {
    requireActsFor(who, scope, "preview predicate consolidation of");
    secured.requireNotIsolatedAgent(
        who, scope, "preview predicate consolidation of " + scope.segmentKey());
    return engine.proposePredicateConsolidation(scope);
  }

  /**
   * The dry run under #53's object-domain signal at {@code threshold} instead of the installed
   * equivalence ({@link MemoryStore#proposePredicateConsolidationByDomainAgreement}): writes
   * nothing, installs nothing, refused as {@link #previewPredicateConsolidation(Principal,
   * MemoryScope)} is.
   */
  public com.integrallis.memory.core.consolidation.PredicateConsolidationPlan
      previewPredicateConsolidationByDomainAgreement(
          Principal who, MemoryScope scope, double threshold) {
    requireActsFor(who, scope, "preview predicate consolidation of");
    secured.requireNotIsolatedAgent(
        who, scope, "preview predicate consolidation of " + scope.segmentKey());
    return engine.proposePredicateConsolidationByDomainAgreement(scope, threshold);
  }

  /**
   * Queues a dry-run plan for review (#54): a {@link
   * com.integrallis.memory.api.review.ReviewItem.Kind#PREDICATE_CONSOLIDATION
   * PREDICATE_CONSOLIDATION} item in the segment's queue, applied only when someone accepts it
   * through {@link #resolve}. Queueing writes no record; it is refused as applying would be: unless
   * the caller acts for the segment, never to an agent while agent memories are private, and never
   * through a read-only attachment.
   *
   * @throws IllegalArgumentException when the plan proposes nothing, or is for another segment
   */
  public com.integrallis.memory.api.review.ReviewItem queuePredicateConsolidation(
      Principal who,
      MemoryScope scope,
      com.integrallis.memory.core.consolidation.PredicateConsolidationPlan plan) {
    Objects.requireNonNull(plan, "plan");
    requireCurates(who, scope, "queue predicate consolidation of");
    if (!plan.scope().sameSegment(scope)) {
      throw new IllegalArgumentException(
          "plan " + plan.id() + " is for another segment than " + scope.segmentKey());
    }
    return engine.queuePredicateConsolidation(plan, clock.instant());
  }

  /**
   * Reverts an applied predicate consolidation plan as the caller (#54): {@link
   * MemoryStore#revertPredicateConsolidation}, refused as queueing one is and, like accepting one,
   * refused to any agent (owner decision 2026-12-06). The authority is the principal's ({@link
   * #consolidationAuthority}), which the scope's write policy judges as on applying.
   *
   * @throws java.util.NoSuchElementException when no record in the segment carries the plan
   */
  public com.integrallis.memory.core.consolidation.PredicateConsolidationPlan.Outcome
      revertPredicateConsolidation(Principal who, MemoryScope scope, String planId) {
    requireCurates(who, scope, "revert predicate consolidation of");
    secured.requireNotAgent(who, scope, "revert predicate consolidation of");
    return engine.revertPredicateConsolidation(
        scope, planId, who.id(), consolidationAuthority(), clock.instant());
  }

  /**
   * The authority a predicate consolidation is decided under: the principal's, never a request's. A
   * user is {@code HUMAN}; so is an operator (a service principal the deployment credentialed),
   * which acts for a person. Agents never get here ({@link SecuredMemoryStore#requireNotAgent}).
   */
  private static com.integrallis.memory.api.provenance.WriteAuthority consolidationAuthority() {
    return com.integrallis.memory.api.provenance.WriteAuthority.HUMAN;
  }

  /**
   * The task board of the caller's segment as believed at {@code at} (#40): {@code task} records,
   * their dependency edges and the readiness frontier ({@link
   * com.integrallis.memory.core.types.TaskGraph#ready()}). Assembled from the records the caller
   * may read, so a task another agent keeps private is on no other agent's board.
   */
  public com.integrallis.memory.core.types.TaskGraph taskGraph(
      Principal who, MemoryScope scope, Instant at) {
    return com.integrallis.memory.core.types.TaskGraph.of(
        readableHistory(who, scope, "read the task board of"), at);
  }

  /** The skill index of the caller's segment as believed at {@code at} (#40), as it may read it. */
  public com.integrallis.memory.core.types.SkillIndex skillIndex(
      Principal who, MemoryScope scope, Instant at) {
    return com.integrallis.memory.core.types.SkillIndex.of(
        readableHistory(who, scope, "read the skills of"), at);
  }

  /**
   * The decision log of the caller's segment as believed at {@code at} (#40), as it may read it:
   * evidence it may not read is left out of each decision's evidence ids (#493), never shown or
   * named, so a decision citing only such evidence is reported as citing none its reader may read
   * (#614).
   */
  public com.integrallis.memory.core.types.DecisionLog decisionLog(
      Principal who, MemoryScope scope, Instant at) {
    return com.integrallis.memory.core.types.DecisionLog.of(
        readableHistory(who, scope, "read the decisions of"), at);
  }

  /**
   * The identity statements of the caller's segment as believed at {@code at} (#40), each with
   * whether it may be used; as it may read them.
   */
  public com.integrallis.memory.core.types.IdentityProfile identityProfile(
      Principal who, MemoryScope scope, Instant at) {
    return com.integrallis.memory.core.types.IdentityProfile.of(
        readableHistory(who, scope, "read the identity of"), at);
  }

  /** Every version of the segment's records the caller may read, closed ones included. */
  private List<MemoryRecord> readableHistory(Principal who, MemoryScope scope, String what) {
    Objects.requireNonNull(who, "who");
    Objects.requireNonNull(scope, "scope");
    requireActsFor(who, scope, what);
    return secured.since(who, scope, Instant.MIN);
  }

  /**
   * Refuses {@code who} running consolidation over {@code scope} exactly as maintenance is refused:
   * unless the caller acts for the segment, never to an agent while agent memories are private, and
   * never through a read-only attachment, since consolidation writes derived summaries into the
   * segment. The server's consolidate route calls this with the caller before flushing (part of
   * #473); the tier itself then writes as consolidation's own principal.
   */
  public void requireMayConsolidate(Principal who, MemoryScope scope) {
    requireCurates(who, scope, "consolidate");
  }

  private void requireCurates(Principal who, MemoryScope scope, String what) {
    requireActsFor(who, scope, what);
    secured.requireNotIsolatedAgent(who, scope, what + " " + scope.segmentKey());
    if (secured.attachments().modeFor(who, scope).orElse(null)
        == com.integrallis.memory.api.security.AccessMode.READ_ONLY) {
      throw new SecuredMemoryStore.ReadOnlyAttachmentException(who, scope);
    }
  }

  // ------------------------------------------------------------------
  // Working memory
  // ------------------------------------------------------------------

  /**
   * Appends a turn as the caller, refused when the caller may not write the session (#157): the
   * path for a caller that does not own the session, such as a tool call.
   */
  public void append(Principal who, MemoryScope session, MemoryMessage message) {
    append(who, session, message, Map.of());
  }

  /**
   * As {@link #append(Principal, MemoryScope, MemoryMessage)}, keeping {@code turnData} with the
   * turn (#871): what a framework adapter needs to rebuild it or to bind it (a tool call's id).
   * Each key is a prefix the adapter registered ({@link WorkingMemorySessions#registerTurnData});
   * the value is stored under that prefix followed by the stored turn's id, and goes with the turn.
   *
   * @throws IllegalArgumentException when a key is not a registered turn-data prefix
   */
  public void append(
      Principal who, MemoryScope session, MemoryMessage message, Map<String, String> turnData) {
    Objects.requireNonNull(turnData, "turnData");
    requireWritable(who, session, "append to session");
    secured.requireComponents(
        ownerOf(session, sessions.get(session, clock.instant())),
        "session " + session.sessionId().orElse("?"));
    // The turn keeps its writer's trust (#651 review): what is extracted from it is held as its
    // author was, whoever promotes it. It keeps who said it too (#460), which promotion copies.
    sessions.append(
        session,
        message,
        clock.instant(),
        writerTrustFor(who, session),
        com.integrallis.memory.api.provenance.Authorship.of(who),
        null,
        turnData);
  }

  /**
   * The session as the caller may read it (#83): the caller must act for the session's subject, and
   * under agent privacy an agent reads only a session no agent owns, or its own. No grant opens
   * another agent's working memory: grants cap reads of long-term memories, not of transcripts.
   */
  public Optional<WorkingMemory> session(Principal who, MemoryScope session) {
    requireActsForSession(who, session, "read session");
    var found = sessions.get(session, clock.instant());
    secured.requireOwnsOrShared(
        who, ownerOf(session, found), "read session " + session.sessionId().orElse("?"));
    return found;
  }

  public Optional<WorkingMemory> session(MemoryScope session) {
    return sessions.get(session, clock.instant());
  }

  /**
   * Bounds a session's transcript when it has outgrown its budget: the oldest turns extraction has
   * already consumed fold into the session summary, the recent window stays raw, and turns nothing
   * has extracted yet are never touched.
   *
   * @return how many turns were folded; zero when within budget or nothing is foldable
   */
  public int compactSession(
      MemoryScope session,
      com.integrallis.memory.api.inference.Summarizer summarizer,
      int keepRecent) {
    return sessions.compact(session, summarizer, keepRecent, clock.instant());
  }

  /**
   * Compacts the session as the caller, refused as {@link #append(Principal, MemoryScope,
   * MemoryMessage)} is: folding rewrites the transcript.
   */
  public int compactSession(
      Principal who,
      MemoryScope session,
      com.integrallis.memory.api.inference.Summarizer summarizer,
      int keepRecent) {
    requireWritable(who, session, "compact session");
    return compactSession(session, summarizer, keepRecent);
  }

  /**
   * Removes every expired session in the segment (#294), journalling each staged memory it held as
   * {@code RETIRED} and telling the session listener. A session is also removed when a read finds
   * it expired; this is the path for one nobody reads again, such as an abandoned task's. Long-term
   * memories are untouched.
   */
  public WorkingMemorySessions.Sweep expireSessions(MemoryScope scope) {
    return sessions.expireIdle(scope, clock.instant());
  }

  /** Removes the segment's expired sessions as the caller, refused as maintenance is. */
  public WorkingMemorySessions.Sweep expireSessions(Principal who, MemoryScope scope) {
    requireCurates(who, scope, "expire sessions of");
    return expireSessions(scope);
  }

  /**
   * Removes every expired session in every segment: the operator's form of {@link
   * #expireSessions(MemoryScope)}.
   */
  public WorkingMemorySessions.Sweep expireSessions() {
    return sessions.expireIdle(clock.instant());
  }

  /**
   * What working memory has dropped without promoting since start (#294): sessions expired, and
   * staged memories lost to expiry, to a clear and to a save that replaced them.
   */
  public WorkingMemorySessions.Discards sessionDiscards() {
    return sessions.discards();
  }

  /**
   * Discards a session's working memory. Long-term memories are untouched; staged memories it held
   * are journalled {@code RETIRED} and reported to the session listener (#294).
   *
   * <p>With the session-end dreaming trigger on (#30), a live session is dreamed over first, so the
   * run still reads its transcript; the proposal is kept, never applied.
   */
  public void clearSession(MemoryScope session) {
    dreaming.endSession(
        session,
        () -> sessions.exists(session, clock.instant()),
        () -> sessions.delete(session, clock.instant()));
  }

  /**
   * Forgets one turn of a session as the caller, refused as {@link #append(Principal, MemoryScope,
   * MemoryMessage)} is (#278). The cascade reaches what the session owner's agent promoted from the
   * turn and what the caller's own agent promoted from it, never another agent's (owner decision
   * 2026-12-05). The answer names only memories the caller may read (#512 review): what the usual
   * cascade then retires may be another agent's. What the forget retired, a compaction summary it
   * un-folded included (#530), is handed to every consolidation tier over the segment with the
   * versions folded into that summary and their reinstated versions ({@link
   * com.integrallis.memory.core.consolidation.Consolidation#onUnfolded}, #553), so a section that
   * condensed the summary, or a folded episode directly, is re-derived without the forgotten turn
   * and keeps what the un-fold reinstated.
   */
  public WorkingMemorySessions.TurnForgotten forgetTurn(
      Principal who, MemoryScope session, String turnId) {
    requireWritable(who, session, "forget a turn");
    var segment = session.segment();
    // The caller's own agent is the principal's, never the one the scope names (owner decision
    // 2026-12-05: the owner's facts and the caller's own, never another agent's).
    var callerAgent =
        who.type() == com.integrallis.memory.api.security.PrincipalType.AGENT
            ? Optional.of(who.id())
            : Optional.<String>empty();
    var result = sessions.forgetTurn(session, turnId, callerAgent, clock.instant());
    // What the forget retired (an un-folded compaction summary among it, #530) reaches each
    // consolidation tier over the segment, with the versions folded into the summary and their
    // reinstated versions (#553): a tier re-derives the sections that condensed any of them. Under
    // off nothing was retired or un-folded, so no tier is told.
    var retired = new java.util.ArrayList<>(result.retired());
    retired.addAll(result.downstreamRetired());
    if (!retired.isEmpty() || !result.unfolded().isEmpty()) {
      var now = clock.instant();
      var removed = new java.util.ArrayList<>(retired);
      removed.addAll(result.unfolded());
      eachRemovalTier(
          segment,
          removed,
          tier -> tier.onUnfolded(retired, result.unfolded(), result.reinstated(), now));
    }
    return result.readableOnly(
        id -> engine.get(segment, id).filter(record -> secured.mayRead(who, record)).isPresent());
  }

  /**
   * Discards a session's working memory as the caller, refused as {@link #append(Principal,
   * MemoryScope, MemoryMessage)} is.
   */
  public void clearSession(Principal who, MemoryScope session) {
    requireWritable(who, session, "clear session");
    clearSession(session);
  }

  // ------------------------------------------------------------------
  // Dreaming (#30)
  // ------------------------------------------------------------------

  /**
   * The dreaming cadence: its triggers, what each has fired, the last run and the proposals it
   * kept. An operator's view for {@code /config}; callers acting for a segment use {@link #dream}
   * and {@link #proposal}.
   */
  public com.integrallis.memory.core.dreaming.DreamCadence dreaming() {
    return dreaming;
  }

  /**
   * Runs the dreaming job over the caller's segment now, whatever the triggers say: the manual
   * trigger for tests and benchmarks. The proposal is kept and returned, never applied.
   *
   * @throws SecuredMemoryStore.AccessDeniedException when the caller does not act for the segment
   */
  public com.integrallis.memory.core.dreaming.ProposedGeneration dream(
      Principal who, MemoryScope scope) {
    requireActsFor(who, scope, "dream over");
    secured.requireNotIsolatedAgent(who, scope, "dream over " + scope.segmentKey());
    return dreaming.runNow(scope);
  }

  /**
   * A proposal a run kept, by id, when it is for this segment; empty otherwise, so an id from
   * another segment reads as absent rather than as someone else's proposal.
   *
   * @throws SecuredMemoryStore.AccessDeniedException when the caller does not act for the segment
   */
  public Optional<com.integrallis.memory.core.dreaming.ProposedGeneration> proposal(
      Principal who, MemoryScope scope, String id) {
    requireActsFor(who, scope, "read proposals of");
    secured.requireNotIsolatedAgent(who, scope, "read proposals of " + scope.segmentKey());
    return dreaming.proposal(id).filter(proposal -> proposal.scope().sameSegment(scope));
  }

  /**
   * The proposals kept for the caller's segment, oldest first (#29); see {@link ProposalReview}.
   */
  public List<com.integrallis.memory.core.dreaming.ProposedGeneration> proposals(
      Principal who, MemoryScope scope) {
    return review.list(who, scope);
  }

  /**
   * A kept proposal as a diff against the segment now (#29): each change's target as the segment
   * holds it, what the change would write, and its deliberation. Empty when there is none under the
   * id for this segment. A read.
   */
  public Optional<com.integrallis.memory.core.dreaming.ProposalDiff> proposalDiff(
      Principal who, MemoryScope scope, String id) {
    return review.diff(who, scope, id);
  }

  /**
   * Accepts a kept proposal as the segment's next generation (#29), a compare-and-set against the
   * proposal's basis: a segment that moved since refuses it with {@link
   * com.integrallis.memory.core.dreaming.StaleProposalException}, naming what changed, and nothing
   * is applied. Each change is written through the path a direct write takes, as the caller.
   */
  public ProposalReview.Acceptance acceptProposal(Principal who, MemoryScope scope, String id) {
    return superseding(who, () -> review.accept(who, scope, id));
  }

  /**
   * Rejects a kept proposal (#29): it is no longer kept and nothing is written, the journal
   * included.
   *
   * @return whether a proposal was kept under the id for this segment
   */
  public boolean rejectProposal(Principal who, MemoryScope scope, String id) {
    return review.reject(who, scope, id);
  }

  /** The live sessions of a segment, as a dreaming run reads them, ordered by session id. */
  private List<com.integrallis.memory.core.dreaming.Transcript> transcriptsOf(MemoryScope segment) {
    var now = clock.instant();
    var out = new java.util.ArrayList<com.integrallis.memory.core.dreaming.Transcript>();
    for (var id : sessions.listSessions(segment).stream().sorted().toList()) {
      sessions
          .get(segment.withSession(id), now)
          .ifPresent(
              session ->
                  out.add(
                      // Failed turns (#296) are not conversation to consolidate.
                      new com.integrallis.memory.core.dreaming.Transcript(
                          id,
                          session.scope().agentId(),
                          session.contextMessages(),
                          // Which incarnation these turns belong to (#527).
                          Optional.ofNullable(
                              session
                                  .data()
                                  .get(
                                      com.integrallis.memory.core.WorkingMemorySessions
                                          .INCARNATION_KEY)))));
    }
    return out;
  }

  /**
   * The admission configuration this facade applies by default.
   *
   * <p>Exposed so {@code /config} can report the arm from the object that will actually be used,
   * rather than from the property that asked for it.
   */
  public AdmissionSettings admissionSettings() {
    return admission;
  }

  /**
   * The engine beneath the facade, for curation and analysis that reads the whole segment — the
   * claim-graph assembler, chiefly. Not a way around access control for ordinary reads: callers
   * doing user-facing retrieval use {@link #recall}, which enforces it.
   */
  public MemoryStore engine() {
    return engine;
  }

  /**
   * The working-memory sessions, for adapters that feed a framework's conversations into them
   * (Spring AI's capture advisor, LangChain4j's ChatMemoryStore).
   */
  public WorkingMemorySessions sessions() {
    return sessions;
  }

  /**
   * Dry runs expire after ten minutes; at most 128 per principal/tenant and 1024 overall (#744).
   */
  private final com.integrallis.memory.core.PreviewRegistry<PendingForget> pendingForgets;

  /** A dry run as an apply checks it: who took it, where, under which selector, at which state. */
  private record PendingForget(
      String principalId,
      String segmentKey,
      String selector,
      List<String> ids,
      int total,
      String state) {}

  /** What a dry run read under one hold of the write lock: the current matches and the state. */
  private record ForgetRead(List<MemoryRecord> selected, String state) {}

  /**
   * A forget's dry run (#85): the current memories the selector matches in the scope's segment, at
   * most {@link com.integrallis.memory.api.erasure.ForgetSelector#CAP} of them listed, nothing
   * retired. A selector with a query matches what {@link #recall} answers the caller for it (its
   * first {@code queryLimit} memories, read without recording an access), intersected with the
   * selector's other conditions. The matches and the segment's state hash ({@link
   * com.integrallis.memory.core.dreaming.Generation#stateHash()}) are read under one hold of the
   * store's write lock, so the preview describes one state, and the preview id that {@link
   * #forgetApply} must cite is bound to it. Journalled as a read-side {@code FORGET_PREVIEWED}
   * line, which does not move the state it is bound to. Previews expire after ten minutes; the
   * facade retains at most 128 per principal and tenant, and 1024 overall. Capacity is refused
   * without evicting another caller's plan.
   */
  public com.integrallis.memory.api.erasure.ForgetPreview forgetPreview(
      Principal who,
      MemoryScope scope,
      com.integrallis.memory.api.erasure.ForgetSelector selector) {
    requireActsFor(who, scope, "preview a forget in");
    var segment = scope.segment();
    var owner = new com.integrallis.memory.core.PreviewRegistry.Owner(scope.tenantId(), who.id());
    pendingForgets.checkCapacity(owner);
    // A query (#85) selects what recall answers for it, as the caller, read without touching, so
    // the dry run moves no access count. Narrowed by type in retrieval when a type is named, as a
    // search narrows; the other conditions are applied below with the rest of the selector.
    var answered =
        selector
            .query()
            .map(
                query ->
                    recall(
                            who,
                            scope,
                            query,
                            selector.queryLimit(),
                            selector
                                .typeId()
                                .map(
                                    type ->
                                        com.integrallis.memory.api.query.MemoryFilter.any()
                                            .withTypeIds(type))
                                .orElse(com.integrallis.memory.api.query.MemoryFilter.any()),
                            false)
                        .stream()
                        .map(MemoryRecord::id)
                        .collect(java.util.stream.Collectors.toUnmodifiableSet()))
            .orElse(null);
    var read =
        engine.atomically(
            segment,
            snapshot -> {
              var generation =
                  new com.integrallis.memory.core.dreaming.Generation(
                      segment, snapshot.records(), snapshot.journal());
              var current =
                  snapshot.records().stream()
                      .filter(record -> record.validity().isOpenValidity())
                      .filter(record -> record.validity().isCurrentRecord())
                      .filter(selector::matches)
                      .filter(record -> answered == null || answered.contains(record.id()))
                      .toList();
              return new ForgetRead(current, generation.stateHash());
            });
    // An agent forgets only what it may write (#83); another agent's memories are not listed.
    var matched =
        read.selected().stream()
            .filter(record -> secured.ownsOrShared(who, record.scope()))
            .map(MemoryRecord::id)
            .sorted()
            .toList();
    secured.journalWithheld(who, scope, "forget preview", read.selected().size() - matched.size());
    var listed =
        matched.subList(
            0, Math.min(matched.size(), com.integrallis.memory.api.erasure.ForgetSelector.CAP));
    var previewId = "forget-" + java.util.UUID.randomUUID();
    var now = clock.instant();
    // What the apply would also do to summaries and trunks citing the listed memories (#267), so
    // the preview is the whole effect.
    var derived = engine.derivedAffectedBy(segment, listed);
    pendingForgets.put(
        previewId,
        owner,
        new PendingForget(
            who.id(),
            segment.segmentKey(),
            selector.describe(),
            List.copyOf(listed),
            matched.size(),
            read.state()));
    engine.journalRead(
        segment,
        com.integrallis.memory.api.admission.AdmissionJournal.Outcome.FORGET_PREVIEWED,
        "forget preview "
            + previewId
            + " by "
            + who.id()
            + " ("
            + selector.describe()
            + "): "
            + matched.size()
            + " matched, "
            + listed.size()
            + " listed, "
            + derived.size()
            + " derived affected, state "
            + read.state(),
        null,
        now);
    return new com.integrallis.memory.api.erasure.ForgetPreview(
        previewId,
        segment,
        selector.describe(),
        listed,
        matched.size(),
        read.state(),
        now,
        derived);
  }

  /**
   * Discards the caller's pending dry run, for a cancelled composite or a partition with no match.
   * A missing, expired, wrong-owner or wrong-segment id is a no-op; no record or journal changes.
   */
  public void discardForgetPreview(Principal who, MemoryScope scope, String previewId) {
    requireActsFor(who, scope, "discard a forget preview in");
    var owner = new com.integrallis.memory.core.PreviewRegistry.Owner(scope.tenantId(), who.id());
    var pending = pendingForgets.get(previewId, owner);
    if (pending != null && pending.segmentKey().equals(scope.segment().segmentKey())) {
      pendingForgets.remove(previewId, owner, pending);
    }
  }

  /**
   * Applies a dry run (#85): retires the given ids, which must all be ids that dry run listed, or
   * every listed id when {@code ids} is null, and certifies it. Retirement, not deletion: each
   * memory's validity is closed by a {@code FORGOTTEN} claim naming the caller as writer and the
   * preview id as provenance, journalled RETIRED with the caller, the reason and the authority, and
   * one {@code FORGET_APPLIED} line ties them together. {@link #erase} is what removes bytes.
   *
   * <p>Refused, with nothing retired: by a read-only attachment ({@link
   * SecuredMemoryStore.ReadOnlyAttachmentException}); without a dry run taken by the same caller on
   * the same segment ({@link IllegalStateException}); when any id falls outside the dry run ({@link
   * IllegalArgumentException}; the preview stays usable); when an agent names another agent's
   * memory ({@link SecuredMemoryStore.AccessDeniedException}); when the segment's write policy does
   * not let the authority supersede ({@link
   * com.integrallis.memory.api.erasure.ForgetRefusedException}, journalled REFUSED); and when the
   * segment moved since the dry run ({@link
   * com.integrallis.memory.api.erasure.StaleForgetException}, journalled CONFLICT), checked as a
   * compare-and-set of the state hash under the store's write lock, as proposal acceptance is. A
   * preview is spent by an apply that retires, and by one refused for policy or staleness.
   *
   * @param ids the ids to retire, a subset of the preview's; null for all of them
   * @param reason why the caller asks, journalled and certified; null or blank for none
   */
  public com.integrallis.memory.api.erasure.ForgetCertificate forgetApply(
      Principal who,
      MemoryScope scope,
      String previewId,
      List<String> ids,
      com.integrallis.memory.api.provenance.WriteAuthority authority,
      String reason) {
    requireActsFor(who, scope, "forget in");
    if (secured.attachments().modeFor(who, scope).orElse(null)
        == com.integrallis.memory.api.security.AccessMode.READ_ONLY) {
      throw new SecuredMemoryStore.ReadOnlyAttachmentException(who, scope);
    }
    var segment = scope.segment();
    var owner = new com.integrallis.memory.core.PreviewRegistry.Owner(scope.tenantId(), who.id());
    var pending = previewId == null ? null : pendingForgets.get(previewId, owner);
    if (pending == null
        || !pending.principalId().equals(who.id())
        || !pending.segmentKey().equals(segment.segmentKey())) {
      throw new IllegalStateException(
          "no dry run "
              + previewId
              + " by "
              + who.id()
              + " for this segment: preview the forget first");
    }
    if (ids == null && pending.total() > pending.ids().size()) {
      // #454 review: the dry run listed only part of what matched. Retiring the listed part
      // without saying so would leave a caller who read the total believing all of it went.
      throw new IllegalArgumentException(
          "dry run "
              + previewId
              + " listed "
              + pending.ids().size()
              + " of "
              + pending.total()
              + " matches; name the ids to retire, or narrow the selector; nothing was forgotten");
    }
    var chosen = ids == null ? pending.ids() : List.copyOf(ids);
    for (var id : chosen) {
      var record = engine.get(segment, id);
      if (record.isPresent()) {
        secured.requireOwnsOrShared(who, record.get().scope(), "forget memory " + id);
      }
    }
    var outside = chosen.stream().filter(id -> !pending.ids().contains(id)).toList();
    if (!outside.isEmpty()) {
      throw new IllegalArgumentException(
          "ids not in dry run " + previewId + ": " + outside + "; nothing was forgotten");
    }
    if (!pendingForgets.remove(previewId, owner, pending)) {
      throw new IllegalStateException(
          "dry run " + previewId + " was already applied: preview the forget again");
    }
    var why = reason == null ? "" : reason.strip();
    var now = clock.instant();
    engine.requireMayForget(segment, previewId, authority, who.id(), now);
    var detail =
        "forgotten by "
            + previewId
            + " ("
            + pending.selector()
            + ") by "
            + who.id()
            + (why.isEmpty() ? "" : ": " + why);
    var forgotten =
        engine.atomically(
            segment,
            snapshot -> {
              var current =
                  new com.integrallis.memory.core.dreaming.Generation(
                          segment, snapshot.records(), snapshot.journal())
                      .stateHash();
              if (!current.equals(pending.state())) {
                engine.journalForget(
                    segment,
                    com.integrallis.memory.api.admission.AdmissionJournal.Outcome.CONFLICT,
                    previewId,
                    "forget by "
                        + who.id()
                        + " refused: segment moved since the dry run (previewed at "
                        + pending.state()
                        + ", now "
                        + current
                        + ")",
                    authority,
                    now);
                throw new com.integrallis.memory.api.erasure.StaleForgetException(
                    previewId, pending.state(), current);
              }
              return engine.collectingDerived(
                  () -> retireAll(segment, chosen, previewId, who, authority, detail, now));
            });
    engine.journalForget(
        segment,
        com.integrallis.memory.api.admission.AdmissionJournal.Outcome.FORGET_APPLIED,
        previewId,
        detail
            + "; retired "
            + forgotten.result().size()
            + " of "
            + pending.ids().size()
            + " listed at state "
            + pending.state()
            + (forgotten.derived().isEmpty()
                ? ""
                : "; derived flagged or retired " + forgotten.derived()),
        authority,
        now);
    sourcesRemoved(who, segment, forgotten.result());
    return new com.integrallis.memory.api.erasure.ForgetCertificate(
        previewId,
        segment,
        pending.selector(),
        authority,
        who.id(),
        why,
        pending.state(),
        forgotten.result(),
        now,
        forgotten.derived());
  }

  /**
   * The dry run of reverting one task's direct writes (#293): what {@link #applyTaskRevert} would
   * retire, reinstate, hold for review and leave alone. Writes nothing. The task is named by its
   * writer ({@code writer}'s agent, none for the user writing directly, and its session when named)
   * and its window; see {@link com.integrallis.memory.core.TaskRevertPlan}.
   *
   * <p>Held to the same per-record checks as {@link #invalidate}: a record the caller may not read
   * and write (another owner's private record, one above its clearance, under agent privacy another
   * agent's) is not seen, so it is neither listed nor retired. Refused unless the caller acts for
   * the segment; an agent reverts only its own writes, whatever the isolation policy, so the user's
   * direct writes and another agent's task are the user's to revert (refused with an ACCESS_DENIED
   * line).
   *
   * @param until the end of the task's window, exclusive; null for none
   */
  public com.integrallis.memory.core.TaskRevertPlan previewTaskRevert(
      Principal who, MemoryScope writer, Instant since, Instant until) {
    requireMayRevert(who, writer, "preview a task revert in");
    return engine.planTaskRevert(writer, since, until, revertView(who));
  }

  /**
   * Applies a task revert's dry run (#293), bound to its {@code fingerprint}, over the same view as
   * {@link #previewTaskRevert}. Refused as that is, and by a read-only attachment; the engine
   * refuses a stale dry run ({@link com.integrallis.memory.core.TaskRevertPlan.StaleException}),
   * and an authority the scope's policy does not let admit and supersede, or a non-HUMAN authority
   * retiring a HUMAN-authored record ({@link
   * com.integrallis.memory.core.TaskRevertPlan.RefusedException}). The retired records reach the
   * consolidation tiers and claim trunks as any other removal does.
   */
  public com.integrallis.memory.core.TaskRevertPlan.Outcome applyTaskRevert(
      Principal who,
      MemoryScope writer,
      Instant since,
      Instant until,
      String fingerprint,
      com.integrallis.memory.api.provenance.WriteAuthority authority) {
    requireMayRevert(who, writer, "revert a task in");
    if (secured.attachments().modeFor(who, writer).orElse(null)
        == com.integrallis.memory.api.security.AccessMode.READ_ONLY) {
      throw new SecuredMemoryStore.ReadOnlyAttachmentException(who, writer);
    }
    var outcome =
        engine.applyTaskRevert(
            writer,
            since,
            until,
            fingerprint,
            who.id(),
            authority,
            admission,
            clock.instant(),
            revertView(who));
    sourcesRemoved(who, writer.segment(), outcome.retired());
    return outcome;
  }

  /**
   * What a task revert by {@code who} may see and touch: the records it may read and may write, the
   * checks {@code invalidate} applies one record at a time (review B2).
   */
  private MemoryStore.CandidateAccess revertView(Principal who) {
    var touch = secured.viewOf(who);
    return MemoryStore.CandidateAccess.of(
        touch.id() + "; readable",
        record -> secured.mayRead(who, record) && touch.admits().test(record));
  }

  private void requireMayRevert(Principal who, MemoryScope writer, String what) {
    requireActsFor(who, writer, what);
    if (who.type() == com.integrallis.memory.api.security.PrincipalType.AGENT
        && !writer.agentId().equals(Optional.of(who.id()))) {
      var detail =
          what
              + " "
              + writer.segmentKey()
              + " for writer "
              + writer.agentId().orElse("(the user)")
              + ": an agent reverts only its own writes";
      engine.journalRead(
          writer.segment(),
          com.integrallis.memory.api.admission.AdmissionJournal.Outcome.ACCESS_DENIED,
          "agent " + who.id() + " refused: " + detail,
          com.integrallis.memory.api.provenance.WriteAuthority.AGENT,
          clock.instant());
      throw new SecuredMemoryStore.AccessDeniedException(who, detail);
    }
  }

  /** Retires each id under a FORGOTTEN claim citing the dry run; called under the write lock. */
  private List<String> retireAll(
      MemoryScope segment,
      List<String> ids,
      String previewId,
      Principal who,
      com.integrallis.memory.api.provenance.WriteAuthority authority,
      String detail,
      Instant now) {
    var retired = new java.util.ArrayList<String>();
    for (var id : ids) {
      var record = engine.get(segment, id);
      if (record.isEmpty()) {
        continue;
      }
      var from = record.get().validity().validFrom();
      var claim =
          com.integrallis.memory.api.temporal.InvalidationClaim.of(
                  now.isBefore(from) ? from : now,
                  com.integrallis.memory.api.temporal.InvalidationReason.FORGOTTEN,
                  who.id(),
                  now)
              .withProvenance(previewId);
      if (engine.retireSelected(record.get().scope(), id, claim, detail, authority)) {
        retired.add(id);
      }
    }
    return List.copyOf(retired);
  }

  /**
   * The review items in the caller's segment with this status, oldest first (#84): conflicts,
   * inferred records and dreamed proposals (#29) in one list. A read: a read-only attachment lists.
   * A proposal is segment-wide, so an agent while agent memories are private is not shown one, as
   * it may not read one on the proposal paths; the withholding is journalled.
   */
  public List<com.integrallis.memory.api.review.ReviewItem> reviewItems(
      Principal who,
      MemoryScope scope,
      com.integrallis.memory.api.review.ReviewItem.Status status) {
    requireActsFor(who, scope, "list review items in");
    var all = engine.reviewItems(scope, status);
    // An item is as private as the memories it weighs (#83).
    var visible = all.stream().filter(item -> reviewable(who, scope, item)).toList();
    secured.journalWithheld(who, scope, "review items", all.size() - visible.size());
    var readsAll = readsAll(who, scope);
    return visible.stream().map(item -> shownItem(who, scope, item, readsAll)).toList();
  }

  /**
   * The review items with this status that have waited at least {@code minAge} by this memory's
   * clock, oldest first (#84).
   */
  public List<com.integrallis.memory.api.review.ReviewItem> reviewItems(
      Principal who,
      MemoryScope scope,
      com.integrallis.memory.api.review.ReviewItem.Status status,
      java.time.Duration minAge) {
    Objects.requireNonNull(minAge, "minAge");
    if (minAge.isNegative()) {
      throw new IllegalArgumentException("minAge must not be negative: " + minAge);
    }
    requireActsFor(who, scope, "list review items in");
    var all = engine.reviewItems(scope, status, clock.instant().minus(minAge));
    // An item is as private as the memories it weighs (#83), on this listing as on the other.
    var visible = all.stream().filter(item -> reviewable(who, scope, item)).toList();
    secured.journalWithheld(who, scope, "review items", all.size() - visible.size());
    var readsAll = readsAll(who, scope);
    return visible.stream().map(item -> shownItem(who, scope, item, readsAll)).toList();
  }

  /**
   * Settles a review item (#84) as the caller, under an authority: a journalled admission naming
   * the caller, the action and the reason. Only a caller that may write the segment resolves: one
   * that does not act for it is denied and a read-only attachment is refused, as on every other
   * write path; the segment's write policy then judges the authority (see {@link
   * MemoryStore#resolve}).
   *
   * <p>A {@link com.integrallis.memory.api.review.ReviewItem.Kind#PROPOSAL PROPOSAL} item is
   * settled by deciding its proposal (#29): ACCEPT_CANDIDATE accepts it as a compare-and-set,
   * KEEP_INCUMBENT and DISMISS reject it, KEEP_BOTH is refused; see {@link ProposalReview}. A stale
   * or refused acceptance throws as {@link #acceptProposal} does and leaves the item open.
   *
   * <p>Accepting a conflict's candidate over an incumbent more trusted than both the candidate and
   * {@code vouched} is refused ({@link
   * com.integrallis.memory.api.review.ResolutionRefusedException}, journalled REFUSED, the item
   * stays open; #518). Pass more than {@link com.integrallis.memory.api.provenance.Trust#REPORTED}
   * only for a resolver the calling surface authenticated, never for a level a request names.
   *
   * @param vouched the most trust the resolver may vouch for
   */
  public com.integrallis.memory.api.review.ReviewItem resolve(
      Principal who,
      MemoryScope scope,
      String itemId,
      com.integrallis.memory.api.review.ReviewResolution.Action action,
      com.integrallis.memory.api.provenance.WriteAuthority authority,
      com.integrallis.memory.api.provenance.Trust vouched,
      String reason) {
    requireActsFor(who, scope, "resolve review items in");
    if (secured.attachments().modeFor(who, scope).orElse(null)
        == com.integrallis.memory.api.security.AccessMode.READ_ONLY) {
      throw new SecuredMemoryStore.ReadOnlyAttachmentException(who, scope);
    }
    for (var item :
        engine.reviewItems(scope, com.integrallis.memory.api.review.ReviewItem.Status.OPEN)) {
      if (item.id().equals(itemId)
          && item.kind() == com.integrallis.memory.api.review.ReviewItem.Kind.PROPOSAL) {
        return superseding(who, () -> review.resolve(who, scope, item, action, authority, reason));
      }
      if (item.id().equals(itemId)
          && item.kind()
              == com.integrallis.memory.api.review.ReviewItem.Kind.PREDICATE_CONSOLIDATION) {
        // Segment-wide like the dry run it came from (#54): applying re-keys claims across every
        // agent's records, so it is refused as curating the segment is.
        requireCurates(who, scope, "resolve predicate consolidation in");
        // Only a user or an operator decides a plan (owner decision 2026-12-06), and the
        // authority recorded is the principal's, never the one the caller names.
        secured.requireNotAgent(who, scope, "resolve predicate consolidation in");
        var decided = consolidationAuthority();
        if (authority != decided) {
          throw new IllegalArgumentException(
              "a predicate consolidation is decided under the principal's own authority, "
                  + decided
                  + "; the request named "
                  + authority);
        }
        try {
          return engine.resolvePredicateConsolidation(
              scope, itemId, action, who.id(), decided, reason, clock.instant());
        } catch (IllegalStateException refused) {
          // The scope's write policy does not let this authority re-key (journalled REFUSED).
          throw new com.integrallis.memory.api.review.ResolutionRefusedException(
              refused.getMessage());
        }
      }
      if (item.id().equals(itemId)) {
        for (var id : reviewedIds(item)) {
          var record = engine.get(scope, id);
          if (record.isPresent()) {
            secured.requireOwnsOrShared(who, record.get().scope(), "resolve review item " + itemId);
          }
        }
      }
    }
    var resolved =
        who.credentialed()
            ? engine.resolve(
                scope,
                itemId,
                action,
                who.id(),
                authority,
                vouched,
                who.authorRoles(),
                reason,
                clock.instant())
            : engine.resolve(
                scope, itemId, action, who.id(), authority, vouched, reason, clock.instant());
    return shownItem(who, scope, resolved, readsAll(who, scope));
  }

  /**
   * Whether {@code who} may read every stored record of the segment, listed once and only when
   * asked: what a review item raised before #685 is shown to as written.
   */
  private java.util.function.BooleanSupplier readsAll(Principal who, MemoryScope scope) {
    return new java.util.function.BooleanSupplier() {
      private Boolean all;

      @Override
      public boolean getAsBoolean() {
        if (all == null) {
          all = engine.records(scope.segment()).stream().allMatch(r -> secured.mayRead(who, r));
        }
        return all;
      }
    };
  }

  /** What a review item's evidence says when it names a record its reader may not read. */
  static final String WITHHELD_EVIDENCE = "evidence withheld: names a record you cannot read";

  /**
   * What the evidence of an item raised before {@code namedIds} says to a reader who may not read
   * the whole segment: whether it names a hidden record cannot be told.
   */
  static final String WITHHELD_LEGACY_EVIDENCE = "evidence withheld: item predates namedIds";

  /**
   * What a resolved item's reason says to a reader the item is redacted for (#703): the reason is
   * its resolver's own words, which may name any record the resolver reads.
   */
  static final String WITHHELD_REASON = "reason withheld: item names a record you cannot read";

  /** Segment-wide decisions can discuss records outside the item's listed inputs (#724). */
  static final String WITHHELD_SEGMENT_REASON =
      "reason withheld: you cannot read every record in the segment";

  /**
   * A review item as {@code who} may be shown it (#685): the ids in its {@code derivedFrom} that
   * name a stored record the caller may not read are left out, as {@link
   * SecuredMemoryStore#shownTo} leaves them out of a record's id-valued metadata, and when its
   * evidence names such a record ({@code namedIds}, which every writer states) the evidence is
   * replaced whole by {@link #WITHHELD_EVIDENCE}. The evidence text is never read. An item raised
   * before {@code namedIds} existed does not say what its evidence names, so its evidence is shown
   * as written only to a reader of every record in the segment, and replaced by {@link
   * #WITHHELD_LEGACY_EVIDENCE} for any other. A resolved item redacted either way shows its
   * resolution's reason as {@link #WITHHELD_REASON} (#703). A segment-wide proposal or predicate
   * decision requires full-segment visibility for its reason even when its listed inputs are all
   * readable; otherwise it shows {@link #WITHHELD_SEGMENT_REASON} (#724).
   */
  private com.integrallis.memory.api.review.ReviewItem shownItem(
      Principal who,
      MemoryScope scope,
      com.integrallis.memory.api.review.ReviewItem item,
      java.util.function.BooleanSupplier readsAll) {
    var known = new java.util.HashMap<String, Optional<Boolean>>();
    java.util.function.Function<String, Optional<Boolean>> readableIfStored =
        id ->
            known.computeIfAbsent(
                id, unseen -> engine.get(scope, unseen).map(r -> secured.mayRead(who, r)));
    java.util.function.Predicate<String> hidden =
        id -> readableIfStored.apply(id).map(readable -> !readable).orElse(false);
    var derivedFrom = item.derivedFrom().stream().filter(hidden.negate()).toList();
    var legacy = item.namedIds().isEmpty();
    var withheld =
        legacy ? !readsAll.getAsBoolean() : item.namedIds().get().stream().anyMatch(hidden);
    var segmentReason =
        (item.kind() == com.integrallis.memory.api.review.ReviewItem.Kind.PROPOSAL
                || item.kind()
                    == com.integrallis.memory.api.review.ReviewItem.Kind.PREDICATE_CONSOLIDATION)
            && item.resolution().filter(r -> !r.reason().isBlank()).isPresent()
            && !readsAll.getAsBoolean();
    if (derivedFrom.size() == item.derivedFrom().size() && !withheld && !segmentReason) {
      return item;
    }
    // The resolver's reason is its own words and may name what the item names (#703), so it is
    // withheld from every reader the item is redacted for. A segment-wide decision can discuss
    // records outside the plan's listed inputs (#724); its reason needs full-segment visibility.
    var resolution =
        item.resolution()
            .map(
                r ->
                    r.reason().isBlank()
                        ? r
                        : new com.integrallis.memory.api.review.ReviewResolution(
                            r.action(),
                            r.by(),
                            r.authority(),
                            r.at(),
                            segmentReason ? WITHHELD_SEGMENT_REASON : WITHHELD_REASON));
    return new com.integrallis.memory.api.review.ReviewItem(
        item.id(),
        item.segment(),
        item.kind(),
        item.candidateId(),
        item.incumbentId(),
        derivedFrom,
        !withheld ? item.evidence() : legacy ? WITHHELD_LEGACY_EVIDENCE : WITHHELD_EVIDENCE,
        item.status(),
        item.createdAt(),
        resolution,
        item.namedIds().map(ids -> ids.stream().filter(hidden.negate()).toList()));
  }

  /**
   * Whether every memory a review item weighs is one the caller may reach (#83) and read (#685):
   * its candidate and incumbent are stored records the caller may read, not merely in a scope it
   * acts for, so an item about a record above the caller's clearance, or another agent's under
   * agent privacy, is not shown.
   */
  private boolean reviewable(
      Principal who, MemoryScope scope, com.integrallis.memory.api.review.ReviewItem item) {
    if (item.kind() == com.integrallis.memory.api.review.ReviewItem.Kind.PROPOSAL
        || item.kind()
            == com.integrallis.memory.api.review.ReviewItem.Kind.PREDICATE_CONSOLIDATION) {
      // Segment-wide, like reading a proposal (ProposalReview's requireReader) or the dry run.
      return !(secured.isolation().agentPrivate()
          && who.type() == com.integrallis.memory.api.security.PrincipalType.AGENT);
    }
    for (var id : reviewedIds(item)) {
      var record = engine.get(scope, id);
      if (record.isPresent()
          && !(secured.ownsOrShared(who, record.get().scope())
              && secured.mayRead(who, record.get()))) {
        return false;
      }
    }
    return true;
  }

  private static List<String> reviewedIds(com.integrallis.memory.api.review.ReviewItem item) {
    var ids = new java.util.ArrayList<String>();
    ids.add(item.candidateId());
    item.incumbentId().ifPresent(ids::add);
    return ids;
  }

  /**
   * A record's decision history from the journal (#50): every journal line naming it, following
   * supersession forward, in sequence order. Empty when no readable journal is installed.
   */
  public Optional<List<com.integrallis.memory.api.admission.AdmissionJournal.Entry>> journalHistory(
      Principal who, MemoryScope scope, String id) {
    requireActsFor(who, scope, "read the journal of");
    // A record's decisions are as private as the record (#83): read it as the caller first, and
    // answer one it may not read as one that was never stored (#469 review). An id no record holds
    // (an erased one, or a pseudo-id such as "(read)") keeps its lines, filtered as below.
    if (engine.get(scope, id).isPresent() && secured.get(who, scope, id).isEmpty()) {
      return engine.journalHistory(scope, id).map(entries -> List.of());
    }
    // The history follows supersession forward and includes lines naming the record as otherId, so
    // it reaches other records' lines: each is filtered as the journal itself is (#307), or a
    // private superseding record's line would come back (#293 re-review).
    // Readability is decided per record the lines name, not by listing the segment.
    return engine
        .journalHistory(scope, id)
        .map(
            entries -> {
              // Looked up on demand and remembered, absent ids too: a line's record, its other
              // record (a refusal line, #614, and a withheld other id, #493), and the ids its
              // detail's format names (#686).
              var stored = new java.util.HashMap<String, Optional<Boolean>>();
              java.util.function.Function<String, Optional<Boolean>> readableIfStored =
                  lineId ->
                      stored.computeIfAbsent(
                          lineId,
                          unseen ->
                              engine
                                  .get(scope.segment(), unseen)
                                  .map(r -> secured.mayRead(who, r)));
              return visibleLines(
                  who,
                  entries,
                  lineId -> readableIfStored.apply(lineId).isPresent(),
                  lineId -> readableIfStored.apply(lineId).orElse(false),
                  // Listed only when a line asks (see visibleLines), and once per read.
                  readers(
                      who,
                      scope,
                      () ->
                          engine.records(scope.segment()).stream()
                              .allMatch(r -> secured.mayRead(who, r))));
            });
  }

  /**
   * The scope rendered as a projection (#14), as {@code who} may read it (#17): the records come
   * through access control, and the log keeps the journal lines {@link #journal} would return
   * (#307), so a principal isolated from another agent's memories does not learn of them from the
   * log either.
   *
   * @return relative path to file content, in path order
   */
  public java.util.SortedMap<String, String> projection(Principal who, MemoryScope scope) {
    requireActsFor(who, scope, "render the projection of");
    var records = secured.since(who, scope, java.time.Instant.MIN);
    var readable = new java.util.HashSet<String>();
    records.forEach(record -> readable.add(record.id()));
    var journal =
        engine.journalEntries(scope).map(entries -> visibleLines(who, scope, entries, readable));
    // With the scope's construction (#55), so this served index equals the one render writes.
    return com.integrallis.memory.core.projection.Projection.renderTree(
        records, journal, projectionPolicy, engine.constructionOf(scope));
  }

  /**
   * Syncs the projection directory {@code dir} with the scope (#15), as {@code who}: every change
   * an editor made to the files since they were rendered becomes an admission with the authority
   * {@code FILE_EDIT} and the file's path as its writer, and the directory is then rendered again
   * as {@code who} may read the scope. A directory holding no projection yet (absent or empty) is
   * rendered, with nothing read from it. See {@link
   * com.integrallis.memory.core.projection.ProjectionWriteBack} for what an edit, a new file and a
   * deleted file do.
   *
   * <p>Held to the checks a {@code remember} is: each new or edited reading passes {@link
   * SecuredMemoryStore#admissible} (write permission, agent ownership, a read-only attachment, the
   * PII policy), and a refusal is that file's {@code REFUSED} outcome while the others apply.
   * Admission compares, supersedes and retires only what {@link SecuredMemoryStore#viewOf} lets
   * {@code who} touch, and the files compared with and rendered are the records and journal lines
   * {@link #projection} would show {@code who}: a record outside them is never written into the
   * directory, and its file's absence is never read as a deletion. A deletion under a read-only
   * attachment is refused and the file restored. Retired records reach what was derived from them
   * as any other removal does.
   *
   * <p>A missing file counts as deleted only when this machine's last render of {@code dir} wrote
   * it and the {@code index.md} on disk lists it (#623; {@code
   * ProjectionWriteBack.DeletionEvidence.RENDER_STATE}): a committed {@code index.md} line alone,
   * or a file a git checkout removed, is not a deletion; a directory with no render state yet
   * counts no deletion.
   *
   * @param scope the scope to sync; with an agent, new files become that agent's memories
   * @param dir the projection directory
   * @return each changed file's outcome, and the render that followed
   * @throws SecuredMemoryStore.AccessDeniedException when {@code who} may not act for the scope
   */
  public com.integrallis.memory.core.projection.ProjectionWriteBack.Report syncProjection(
      Principal who, MemoryScope scope, java.nio.file.Path dir) throws java.io.IOException {
    return syncProjection(
        who,
        scope,
        dir,
        com.integrallis.memory.core.projection.ProjectionWriteBack.DeletionEvidence.RENDER_STATE);
  }

  /**
   * As {@link #syncProjection(Principal, MemoryScope, java.nio.file.Path)}, with a missing file
   * checked against {@code evidence} before it counts as deleted: memory-server passes {@code
   * INDEX} for the temporary copy of the caller's directory it syncs (#623).
   */
  public com.integrallis.memory.core.projection.ProjectionWriteBack.Report syncProjection(
      Principal who,
      MemoryScope scope,
      java.nio.file.Path dir,
      com.integrallis.memory.core.projection.ProjectionWriteBack.DeletionEvidence evidence)
      throws java.io.IOException {
    Objects.requireNonNull(dir, "dir");
    Objects.requireNonNull(evidence, "evidence");
    requireActsFor(who, scope, "sync the projection of");
    var segment = scope.segment();
    var readOnly =
        secured.attachments().modeFor(who, scope).orElse(null)
            == com.integrallis.memory.api.security.AccessMode.READ_ONLY;
    var caller =
        new com.integrallis.memory.core.projection.ProjectionWriteBack.Caller(
            // A file edit is the editor's write, held as the editor's source is (#651).
            record -> secured.admissible(who, heldAsWriter(who, record)),
            record -> {
              if (readOnly) {
                throw new SecuredMemoryStore.ReadOnlyAttachmentException(who, scope);
              }
            },
            secured.viewOf(who),
            () -> {
              var records = secured.since(who, segment, java.time.Instant.MIN);
              var readable = new java.util.HashSet<String>();
              records.forEach(record -> readable.add(record.id()));
              return new com.integrallis.memory.core.projection.ProjectionWriteBack.Snapshot(
                  records,
                  engine
                      .journalEntries(segment)
                      .map(entries -> visibleLines(who, segment, entries, readable)),
                  // As projection(who, scope) renders it (#55, #135), so both write the same
                  // index.md and the same MEMORY.md.
                  engine.constructionOf(segment),
                  projectionPolicy);
            },
            // Every edit and new file reaches the governor as any admission does (#561), so a
            // host's tier sees a contradicting file, and a contradiction is noted for the trunks.
            governor);
    var supersededBefore = new java.util.ArrayList<String>();
    com.integrallis.memory.core.projection.ProjectionWriteBack.Report report;
    try {
      report =
          superseding(
              who,
              () -> {
                com.integrallis.memory.core.projection.ProjectionWriteBack.Report applied;
                try {
                  applied =
                      com.integrallis.memory.core.projection.ProjectionWriteBack.apply(
                          engine,
                          scope,
                          dir,
                          embedder,
                          admission,
                          clock.instant(),
                          com.integrallis.memory.api.provenance.WriteAuthority.FILE_EDIT,
                          caller,
                          evidence);
                } catch (java.io.IOException failed) {
                  throw new java.io.UncheckedIOException(failed);
                }
                // An edited file superseded the record it rendered (#267): its trunks are
                // re-derived after the write, as a supersede's are.
                for (var change :
                    applied.of(
                        com.integrallis.memory.core.projection.ProjectionWriteBack.Kind
                            .SUPERSEDED)) {
                  noteClosed(segment, change.recordId());
                  supersededBefore.add(change.recordId());
                }
                return applied;
              });
    } catch (java.io.UncheckedIOException failed) {
      throw failed.getCause();
    }
    // The version an edit replaced leaves every tier over the segment, as an update's does on the
    // server (#276): no section keeps condensing it beside its new reading.
    retireFromTiers(segment, supersededBefore);
    sourcesRemoved(
        who,
        segment,
        report
            .of(com.integrallis.memory.core.projection.ProjectionWriteBack.Kind.RETRACTED)
            .stream()
            .map(com.integrallis.memory.core.projection.ProjectionWriteBack.Change::recordId)
            .toList());
    return report;
  }

  /**
   * The scope exported as an OKF v0.2 bundle (#20), as {@code who} may read it: the records come
   * through access control, as {@link #projection} reads them, so a principal isolated from another
   * agent's memories exports none of them. A concept that came from an OKF import goes back to its
   * own path with its own keys, so importing the export into an empty store reproduces the same
   * records; this library's keys follow under {@code memory.} ({@link
   * com.integrallis.memory.core.okf.OkfExport}).
   *
   * @return relative path to file content, in path order
   */
  public java.util.SortedMap<String, String> exportOkf(Principal who, MemoryScope scope) {
    requireActsFor(who, scope, "export");
    return com.integrallis.memory.core.okf.OkfExport.renderTree(
        secured.since(who, scope, Instant.MIN));
  }

  /**
   * Imports the OKF bundle at {@code bundle} into {@code scope} as {@code who} (#19): each concept
   * is admitted with the authority {@code IMPORT}, so deduplication, contradiction and the write
   * policy apply as to any write, and each record first passes the secured store's own checks
   * ({@link SecuredMemoryStore#admissible}: attachments, access policy, agent ownership, the PII
   * policy), so an import reaches nothing a {@code remember} by the same principal could not. A
   * second import of the same bundle is a no-op.
   *
   * @throws SecuredMemoryStore.AccessDeniedException when {@code who} may not act for the scope, or
   *     the scope's write policy does not admit {@code IMPORT} (checked before anything is read)
   * @throws com.integrallis.memory.core.okf.OkfValidator.InvalidBundleException when the validator
   *     finds errors in the bundle (nothing is written)
   * @throws IllegalArgumentException when {@code bundle} is not a directory
   */
  public com.integrallis.memory.core.okf.OkfImport.Report importOkf(
      Principal who, MemoryScope scope, java.nio.file.Path bundle) {
    return importOkf(who, scope, bundle, com.integrallis.memory.api.provenance.Trust.REPORTED);
  }

  /**
   * As {@link #importOkf(Principal, MemoryScope, java.nio.file.Path)}, with the trust the receiver
   * gives this import (memory-server asks its TrustPolicy for the source {@code okf-import}): what
   * every verification the bundle carries confers, and the records' own trust. A level the bundle
   * declares is never used (#454 review).
   *
   * <p>Everything the import compares with or acts on passes {@link SecuredMemoryStore#mayTouch}
   * for {@code who}: a concept's earlier readings, the records admission deduplicates against or
   * supersedes. Under agent privacy one agent's import therefore never closes, re-verifies or names
   * another agent's reading.
   *
   * <p>Admission and supersession decisions reach the host's governor after each concept releases
   * the store lock, so host consolidation observes imports and corrected readings (#656).
   */
  public com.integrallis.memory.core.okf.OkfImport.Report importOkf(
      Principal who,
      MemoryScope scope,
      java.nio.file.Path bundle,
      com.integrallis.memory.api.provenance.Trust trust) {
    Objects.requireNonNull(trust, "trust");
    requireActsFor(who, scope, "import into");
    var policy = engine.writePolicies().forScope(scope);
    if (!policy.mayAdmit(com.integrallis.memory.api.provenance.WriteAuthority.IMPORT)) {
      throw new SecuredMemoryStore.AccessDeniedException(
          who,
          "import into "
              + scope.tenantId()
              + "/"
              + scope.scopeId()
              + ": the write policy ("
              + policy.describe()
              + ") does not admit IMPORT");
    }
    if (bundle == null || !java.nio.file.Files.isDirectory(bundle)) {
      throw new IllegalArgumentException("no OKF bundle directory at " + bundle);
    }
    // Validated first (#19): a bundle with errors (a concept with no front matter or no type) is
    // refused whole, with the validator's findings, before anything of it is written.
    var validation = com.integrallis.memory.core.okf.OkfValidator.validate(bundle, clock.instant());
    if (!validation.errors().isEmpty()) {
      throw new com.integrallis.memory.core.okf.OkfValidator.InvalidBundleException(validation);
    }
    // The import's own level is the ceiling (#454 review); an importer whose source is held below
    // REPORTED lowers it to its own (#651 review), so a bundle is no way around the hold.
    var held = writerTrustFor(who, scope);
    var admitted =
        held.compareTo(com.integrallis.memory.api.provenance.Trust.REPORTED) < 0
            ? trust.and(held)
            : trust;
    return superseding(
        who,
        () ->
            com.integrallis.memory.core.okf.OkfImport.importBundle(
                engine,
                scope,
                bundle,
                embedder,
                admission,
                clock.instant(),
                new com.integrallis.memory.core.okf.OkfImport.Access(
                    record -> secured.admissible(who, record),
                    secured.viewOf(who),
                    admitted,
                    governor)));
  }

  /** A record's verification events, oldest first (#51), read as the caller. */
  public List<com.integrallis.memory.api.provenance.Verification> verifications(
      Principal who, MemoryScope scope, String id) {
    return get(who, scope, id)
        .map(record -> com.integrallis.memory.api.provenance.Verification.allOf(record.metadata()))
        .orElse(List.of());
  }

  private static void requireActsFor(Principal who, MemoryScope scope, String what) {
    var self =
        who.type() == com.integrallis.memory.api.security.PrincipalType.USER
            && who.id().equals(scope.scopeId());
    if (!who.tenantId().equals(scope.tenantId()) || !(self || who.canActFor(scope.scopeId()))) {
      throw new SecuredMemoryStore.AccessDeniedException(who, what + " " + scope.segmentKey());
    }
  }

  /**
   * Applies an invalidation event (#26): the claims of its subject whose predicate matches its
   * pattern are closed with its reason, never deleted, and journalled with the event as cause. Host
   * consolidation tiers and claim trunks are refreshed after retirement, outside the store lock.
   */
  public List<String> applyEvent(
      Principal who,
      MemoryScope scope,
      com.integrallis.memory.api.temporal.InvalidationEvent event) {
    var retired = secured.applyEvent(who, scope, event);
    sourcesRemoved(who, scope, retired);
    // Events can remove a claim or close it into history. Each trunk path filters for its case.
    trunksSuperseded(who, scope, retired);
    return retired;
  }

  /**
   * Previews one event across partitions under the store's write lock. Every matching claim must be
   * writable by its partition's caller. A successful preview changes no claim or journal entry.
   */
  public com.integrallis.memory.api.temporal.EventPreview previewEvent(
      java.util.Map<MemoryScope, Principal> callers,
      com.integrallis.memory.api.temporal.InvalidationEvent event) {
    var selected = java.util.Map.copyOf(callers);
    if (selected.isEmpty()) throw new IllegalArgumentException("an event needs a partition");
    return engine.atomically(
        selected.keySet().iterator().next(),
        ignored -> {
          var partitions =
              new java.util.LinkedHashMap<
                  MemoryScope, com.integrallis.memory.api.temporal.EventPreview.Partition>();
          selected.forEach(
              (scope, who) -> {
                var ids = secured.previewEvent(who, scope, event);
                partitions.put(
                    scope,
                    new com.integrallis.memory.api.temporal.EventPreview.Partition(
                        ids, eventState(scope), engine.erasureEpoch(scope)));
              });
          return new com.integrallis.memory.api.temporal.EventPreview(event, partitions);
        });
  }

  /**
   * Applies a host-retained event plan. State and all permissions are checked under one write-lock
   * hold before any partition is changed. A permission or stale-plan refusal closes nothing.
   * Storage failures are not a cross-partition transaction; derived maintenance follows committed
   * partitions even when a later storage operation fails.
   */
  public java.util.Map<MemoryScope, List<String>> applyEvent(
      java.util.Map<MemoryScope, Principal> callers,
      com.integrallis.memory.api.temporal.EventPreview preview) {
    var selected = java.util.Map.copyOf(callers);
    if (!selected.keySet().equals(preview.partitions().keySet())) {
      throw new IllegalArgumentException("event apply must name exactly the previewed partitions");
    }
    var closed = new java.util.LinkedHashMap<MemoryScope, List<String>>();
    try {
      engine.atomically(
          selected.keySet().iterator().next(),
          ignored -> {
            // No mutations until the last partition has passed both state and permission checks.
            preview
                .partitions()
                .forEach(
                    (scope, part) -> {
                      var ids = secured.previewEvent(selected.get(scope), scope, preview.event());
                      if (engine.erasureEpoch(scope) != part.erasureEpoch()
                          || !eventState(scope).equals(part.state())
                          || !new java.util.HashSet<>(ids)
                              .equals(new java.util.HashSet<>(part.ids()))) {
                        throw new com.integrallis.memory.api.temporal.StaleEventException();
                      }
                    });
            // Valid time belongs to the event; transaction time belongs to this apply, not its
            // preview.
            var planned = preview.event();
            var applied =
                new com.integrallis.memory.api.temporal.InvalidationEvent(
                    planned.source(),
                    planned.subject(),
                    planned.predicatePattern(),
                    planned.reason(),
                    planned.occurredAt(),
                    clock.instant(),
                    planned.authority(),
                    planned.reference());
            preview
                .partitions()
                .keySet()
                .forEach(
                    scope ->
                        closed.put(
                            scope,
                            engine.applyEvent(
                                scope,
                                applied,
                                selected.get(scope).id(),
                                record -> {
                                  /* Every match was authorized above under this same lock. */
                                })));
            return null;
          });
      return java.util.Map.copyOf(closed);
    } finally {
      closed.forEach(
          (scope, ids) -> {
            sourcesRemoved(selected.get(scope), scope, ids);
            trunksSuperseded(selected.get(scope), scope, ids);
          });
    }
  }

  /** Called under the event's write-lock hold; read touches do not invalidate a preview. */
  private String eventState(MemoryScope scope) {
    var snapshot = engine.snapshot(scope);
    return new com.integrallis.memory.core.dreaming.Generation(
            scope, snapshot.records(), snapshot.journal())
        .stateHash();
  }

  /**
   * The partition ACLs (#459 S3): who may reach each shared partition, and how. Kept in the
   * attachment store when one is configured, so a restart neither widens nor drops one; the
   * server's request gate consults them, the library's own calls do not.
   */
  public com.integrallis.memory.security.PartitionAcls partitionAcls() {
    return partitionAcls;
  }

  /**
   * Attaches a principal to a scope in a mode (#23): a read-only attachment refuses that
   * principal's writes to the scope on every path, and can be narrowed but never widened.
   */
  public void attach(
      Principal who, MemoryScope scope, com.integrallis.memory.api.security.AccessMode mode) {
    secured.attach(who, scope, mode);
  }

  /**
   * The secured store, for adapters that must recall as a principal the facade cannot know — a
   * request-scoped user, say. Everything reachable here still enforces access control; this is a
   * narrower entry point, not a wider one.
   */
  public SecuredMemoryStore secured() {
    return secured;
  }

  /** The memory types this system knows — the built-ins plus whatever the classpath contributed. */
  public TypeRegistry types() {
    return types;
  }

  /** Runs an extractor over the session's unconsumed turns and stages what it finds. */
  public List<MemoryRecord> extract(MemoryScope session, MemoryExtractor extractor) {
    return sessions.extractAndStage(session, extractor, clock.instant());
  }

  /**
   * Extracts as the caller, refused as {@link #append(Principal, MemoryScope, MemoryMessage)} is:
   * extraction marks turns consumed and stages memories, so it writes the session.
   */
  public List<MemoryRecord> extract(Principal who, MemoryScope session, MemoryExtractor extractor) {
    requireWritable(who, session, "extract from session");
    return extract(session, extractor);
  }

  /**
   * Promotes the session's staged memories into long-term storage through admission, as the caller.
   * The caller must act for the session's subject — promotion writes on their behalf.
   */
  public PromotionResult promote(Principal who, MemoryScope session) {
    return promote(who, session, com.integrallis.memory.api.provenance.WriteAuthority.AGENT);
  }

  /**
   * Promotes as {@link #promote(Principal, MemoryScope)} does, stamping {@code unstated} on each
   * staged memory that declares no authority (#292): a task scope's success commit.
   */
  PromotionResult promote(
      Principal who,
      MemoryScope session,
      com.integrallis.memory.api.provenance.WriteAuthority unstated) {
    requireWritable(who, session, "promote session");
    // The checks and the promotion are one step on the session (#305), so a memory staged after
    // the checks cannot be promoted without them. A trunk citing a claim the promotion superseded
    // is re-derived after it, outside the session's lock (#267).
    return superseding(
        who,
        () ->
            sessions.serialized(
                session,
                () -> {
                  // Promotion admits through the engine, so the isolation policy is applied here to
                  // each
                  // staged memory (#83): its components, and whose it is.
                  for (var staged :
                      sessions
                          .get(session, clock.instant())
                          .map(WorkingMemory::staged)
                          .orElse(List.of())) {
                    secured.requireComponents(staged.scope(), staged.id());
                    secured.requireOwnsOrShared(
                        who, staged.scope(), "promote memory " + staged.id());
                  }
                  // Admitted as the caller (#469 review): a promoted memory is compared only with
                  // what
                  // the caller may write, so a coder's promotion never closes the planner's claim.
                  return sessions.promote(
                      session,
                      embedder,
                      admission,
                      governor,
                      clock.instant(),
                      true,
                      unstated,
                      // Held as the writer's source is (#651), as a remember is.
                      writerTrustFor(who, session),
                      secured.viewOf(who),
                      // A memory its turns do not attribute is the promoter's (#460).
                      com.integrallis.memory.api.provenance.Authorship.of(who));
                }));
  }

  // ------------------------------------------------------------------
  // Task scopes (#292)
  // ------------------------------------------------------------------

  /**
   * Opens a task scope for a coding agent's task (#292): a working-memory session whose notes are
   * staged until the task settles, promoted through admission on success and discarded, journalled,
   * on failure or abandonment. Use it in try-with-resources; see {@link TaskScope}.
   *
   * @param scope where the task's notes belong: the caller's segment, narrowed to its agent when
   *     the caller is one; without a session id, since the task is its own session
   * @throws SecuredMemoryStore.AccessDeniedException when the caller may not write {@code scope}
   */
  public TaskScope openTask(Principal who, MemoryScope scope, TaskOptions options) {
    return TaskScope.open(this, who, scope, options, Optional.empty());
  }

  /**
   * A handle on the open task {@code taskId} in {@code scope}'s segment, as the caller (#292): how
   * a surface that serves one call at a time (REST, MCP, the CLI) reaches a task opened by an
   * earlier call. Empty when no open task has that id; a plain session is not a task.
   *
   * @throws SecuredMemoryStore.AccessDeniedException when the task is one the caller may not write,
   *     such as another agent's under agent privacy
   */
  public Optional<TaskScope> task(Principal who, MemoryScope scope, String taskId) {
    return TaskScope.resume(this, who, scope, taskId);
  }

  /**
   * The state of task {@code taskId} in {@code scope}'s segment, read without changing it: open or
   * settled, its notes, its children and, once settled, its outcome. A settled task is reported for
   * {@link TaskScope#SETTLED_RETENTION} after it settles. Empty when no task has that id, it
   * expired unsettled, or it settled longer ago than that.
   *
   * <p>Read under the task's session lock, so a task settling at this moment is reported open or
   * settled, never as absent.
   *
   * @throws SecuredMemoryStore.AccessDeniedException when the task is one the caller may not read,
   *     such as another agent's under agent privacy
   */
  public Optional<TaskStatus> taskStatus(Principal who, MemoryScope scope, String taskId) {
    Objects.requireNonNull(who, "who");
    Objects.requireNonNull(scope, "scope");
    Objects.requireNonNull(taskId, "taskId");
    var named = scope.withSession(taskId);
    requireActsForSession(who, named, "read task");
    return sessions.serialized(
        named,
        () -> {
          var open = sessions.get(named, clock.instant()).filter(TaskScope::isTask);
          var found = open.isPresent() ? open : sessions.settled(named);
          if (found.isEmpty() || (open.isEmpty() && !TaskScope.isSettledTask(found.get()))) {
            return Optional.<TaskStatus>empty();
          }
          // Agent isolation (#83): the task is the agent's that opened it, whatever scope names it.
          secured.requireOwnsOrShared(who, ownerOf(named, found), "read task " + taskId);
          return Optional.of(TaskScope.statusOf(this, found.get(), open.isPresent()));
        });
  }

  /**
   * Whether the task outcome gate is on (#292): a root task then promotes only a success reported
   * by a {@code VERIFIER} or {@code HOOK}. Off unless the builder turned it on.
   */
  public boolean taskOutcomeGate() {
    return taskOutcomeGate;
  }

  /**
   * Packs ranked memories into the context {@code who} reads, under the builder's {@link
   * Builder#contextPacking} (#73). The ceiling is enforced here, by the declared rule of {@link
   * com.integrallis.memory.core.packing.ContextAssembler}: memories past the budget are dropped
   * from the tail and listed in {@link com.integrallis.memory.api.packing.PackedContext#dropped()}.
   *
   * <p>A memory {@code who} may not read ({@link SecuredMemoryStore#mayRead}, the predicate every
   * read that restates records applies) is left out before packing and is not listed as dropped, so
   * packing never restates a record the caller could not have recalled, and does not reveal it. As
   * on every path that filters rather than refuses, the count left out is journalled for operators,
   * per segment, with no record id ({@link SecuredMemoryStore#journalWithheld}).
   *
   * @param ranked memories best first, as {@link #recall} returned them to {@code who}
   */
  public com.integrallis.memory.api.packing.PackedContext packContext(
      Principal who, List<MemoryRecord> ranked) {
    return packContext(who, ranked, "");
  }

  /** Pack readable results, reserving the unchanged question when intent slices are configured. */
  public com.integrallis.memory.api.packing.PackedContext packContext(
      Principal who, List<MemoryRecord> ranked, String question) {
    Objects.requireNonNull(who, "who");
    var readable = new java.util.ArrayList<MemoryRecord>(ranked.size());
    var withheld = new java.util.LinkedHashMap<MemoryScope, Integer>();
    for (var record : ranked) {
      if (secured.mayRead(who, record)) {
        readable.add(record);
      } else {
        withheld.merge(record.scope(), 1, Integer::sum);
      }
    }
    withheld.forEach((scope, n) -> secured.journalWithheld(who, scope, "packed context", n));
    return contextAssembler.assemble(
        readable,
        "",
        contextSlices().isPresent()
            ? new com.integrallis.memory.core.inference.HeuristicIntentClassifier()
                .classify(question)
            : com.integrallis.memory.api.inference.Intent.GENERAL,
        question);
  }

  /** Exact opt-in context allocation exposed by the server configuration. */
  public java.util.Optional<com.integrallis.memory.api.packing.BudgetSlices> contextSlices() {
    return contextAssembler.slices();
  }

  /** Tier policy exposed by the server; disabled unless configured explicitly. */
  public com.integrallis.memory.api.packing.ContextTiers contextTiers() {
    return contextTiers;
  }

  /** Configured bounds, never active grants or caller identifiers. */
  public record ContextWindowLimits(int maximum, java.time.Duration lifetime) {}

  /** Effective expansion-window limits for configuration inspection. */
  public ContextWindowLimits contextWindowLimits() {
    return contextWindows.limits();
  }

  /** A packed context with an optional short-lived, caller-bound expansion grant. */
  public record IssuedContext(
      String windowId,
      java.time.Instant expiresAt,
      com.integrallis.memory.api.packing.TieredContext context) {}

  /**
   * Pack current readable stored versions, never caller-supplied candidate text. Required IDs must
   * be in this readable candidate set and fit at full size. One new window replaces this caller's
   * previous window in the same scope. Summaries carry asserted producer provenance, not authority.
   */
  public IssuedContext tieredContext(
      Principal who, MemoryScope scope, List<MemoryRecord> ranked, java.util.Set<String> required) {
    if (tieredAssembler == null) throw new IllegalStateException("tiered context is disabled");
    Objects.requireNonNull(who, "who");
    Objects.requireNonNull(scope, "scope");
    var readable = new java.util.LinkedHashMap<String, MemoryRecord>();
    for (var candidate : ranked) {
      if (!candidate.scope().segmentKey().equals(scope.segmentKey())) continue;
      try {
        get(who, scope, candidate.id())
            .ifPresent(record -> readable.putIfAbsent(record.id(), record));
      } catch (SecuredMemoryStore.AccessDeniedException denied) {
        /* No candidate identifiers escape. */
      }
    }
    // Recompute engine-owned marks from current storage, not from caller-supplied metadata.
    // Only name heads already in the readable candidate set, preserving recall's grant caps.
    if (engine.appendCurrentVersion()) {
      var eligibleIds = java.util.Set.copyOf(readable.keySet());
      readable.replaceAll((id, record) -> tieredVersionMarks(who, record, eligibleIds));
    }
    var token = contextTiers.expand() ? java.util.UUID.randomUUID().toString() : "";
    var packed = tieredAssembler.assemble(List.copyOf(readable.values()), required, token);
    contextWindows.clear(who, scope);
    if (!contextTiers.expand() || packed.entries().isEmpty())
      return new IssuedContext(null, null, packed);
    var issuedAt = clock.instant();
    var hashes = new java.util.LinkedHashMap<String, ContextWindows.Version>();
    for (var entry : packed.entries())
      hashes.put(entry.id(), ContextWindows.Version.of(readable.get(entry.id()), issuedAt));
    var window = contextWindows.issue(who, scope, token, hashes, issuedAt);
    return new IssuedContext(window.id(), window.expiresAt(), packed);
  }

  private MemoryRecord tieredVersionMarks(
      Principal who, MemoryRecord record, java.util.Set<String> eligibleIds) {
    var heads = new java.util.ArrayList<String>();
    var sources = new java.util.ArrayList<String>();
    var sourceHeads = new java.util.ArrayList<String>();
    for (var version :
        engine.currentVersionsOf(
            record,
            candidate -> secured.mayRead(who, candidate),
            clock.instant(),
            Optional.empty())) {
      if (!eligibleIds.contains(version.head().id())) continue;
      if (version.retiredSource().isEmpty()) heads.add(version.head().id());
      else {
        sources.add(version.retiredSource().get());
        sourceHeads.add(version.head().id());
      }
    }
    var marked = record;
    if (!heads.isEmpty())
      marked = marked.withMetadata(MemoryStore.CURRENT_VERSION_KEY, String.join(",", heads));
    if (!sources.isEmpty())
      marked =
          marked
              .withMetadata(MemoryStore.STALE_SOURCE_RETIRED_KEY, String.join(",", sources))
              .withMetadata(MemoryStore.STALE_SOURCE_CURRENT_KEY, String.join(",", sourceHeads));
    return marked;
  }

  /**
   * Return only an issued version that is still readable; all misses share the same empty result.
   */
  public Optional<MemoryRecord> expandContext(
      Principal who, MemoryScope scope, String windowId, String id) {
    if (!contextTiers.enabled() || !contextTiers.expand()) return Optional.empty();
    var now = clock.instant();
    var expected = contextWindows.expectedVersion(who, scope, windowId, id, now);
    if (expected.isEmpty()) return Optional.empty();
    try {
      return get(who, scope, id)
          .filter(record -> ContextWindows.Version.of(record, now).equals(expected.get()));
    } catch (SecuredMemoryStore.AccessDeniedException denied) {
      return Optional.empty();
    }
  }

  Object taskLock() {
    return taskLock;
  }

  java.time.Instant now() {
    return clock.instant();
  }

  /**
   * Refuses a write to a session or segment the caller may not change: another tenant, a subject
   * the caller cannot act for, or a read-only attachment (#23). Working memory, promotion and
   * review resolution (#84) write through the engine rather than the secured store, so the check is
   * made here on each such path (#157).
   */
  void requireWritable(Principal who, MemoryScope session, String action) {
    if (!who.tenantId().equals(session.tenantId()) || !who.canActFor(session.scopeId())) {
      throw new SecuredMemoryStore.AccessDeniedException(
          who, action + " " + session.sessionId().orElse(session.segmentKey()));
    }
    if (secured.attachments().modeFor(who, session).orElse(null)
        == com.integrallis.memory.api.security.AccessMode.READ_ONLY) {
      throw new SecuredMemoryStore.ReadOnlyAttachmentException(who, session);
    }
    // Agent isolation (#83): the session is the agent's that opened it, whatever scope names it
    // now.
    secured.requireOwnsOrShared(
        who,
        ownerOf(session, sessions.get(session, clock.instant())),
        action + " " + session.sessionId().orElse("?"));
  }

  private static void requireActsForSession(Principal who, MemoryScope session, String action) {
    if (!who.tenantId().equals(session.tenantId()) || !who.canActFor(session.scopeId())) {
      throw new SecuredMemoryStore.AccessDeniedException(
          who, action + " " + session.sessionId().orElse("?"));
    }
  }

  /**
   * The scope a session belongs to: the one it was opened under when it exists, since the session
   * key does not include the agent and a caller could otherwise name a session without its owner.
   */
  private static MemoryScope ownerOf(MemoryScope session, Optional<WorkingMemory> stored) {
    return stored.map(WorkingMemory::scope).orElse(session);
  }

  /**
   * What {@link #rebuildLegacySummaries} did (#488).
   *
   * @param retired the legacy summaries retired, kept in history
   * @param kept the legacy summaries a pin or the trust gate kept current
   * @param derived the summaries the owners' tiers derived in their place
   * @param refused why the scope's write policy refused the rebuild, when it did; nothing changed
   */
  public record LegacySummaryRebuild(
      List<String> retired, List<String> kept, List<String> derived, Optional<String> refused) {

    public LegacySummaryRebuild {
      retired = List.copyOf(retired);
      kept = List.copyOf(kept);
      derived = List.copyOf(derived);
      Objects.requireNonNull(refused, "refused");
    }
  }

  /**
   * Retires the summaries a consolidation tier wrote over several agents' records while agent
   * privacy was off, and re-derives them per owner (#488). Under agent privacy each agent's tier
   * reads only that agent's records and the segment's tier only records no agent owns, so a
   * segment-scope summary (section, arc or global) that restates any agent's record was written
   * before privacy was on. Such a summary is hidden from every agent but the one it restates (#487)
   * and stays readable by the user; this replaces it:
   *
   * <ol>
   *   <li>refused, changing nothing, unless agent privacy is on and {@code who} may curate the
   *       segment ({@link #requireMayConsolidate}); a write policy that does not let consolidation
   *       retire memories here is answered in {@link LegacySummaryRebuild#refused()}, journalled;
   *   <li>nothing to do, and nothing written, when no such summary is current: a second run retires
   *       and writes nothing;
   *   <li>the tier of each agent the summaries restate, and the segment's own, is read back from
   *       the store and derives what it finds pending ({@link
   *       com.integrallis.memory.core.consolidation.Consolidation#rebuildPending}): none of them
   *       can read a legacy summary, so its sources are pending in their owners' tiers;
   *   <li>each legacy summary is retired under a SUPERSEDED claim naming the rebuild, journalled
   *       with that reason, unless it is pinned or its trust is above its sources' (what a rebuilt
   *       summary carries; compaction's gates, #268), in which case it is kept and a REFUSED line
   *       says why, once: a later run reports it kept without journalling the same refusal again
   *       until the summary changes (#551). Nothing is deleted: the user's history keeps it.
   * </ol>
   *
   * @param tierFor the consolidation tier for an owner: an agent's id, or empty for the segment's
   *     own tier; the server passes the tiers it feeds
   * @throws IllegalStateException when agent privacy is off
   */
  public LegacySummaryRebuild rebuildLegacySummaries(
      Principal who,
      MemoryScope scope,
      java.util.function.Function<
              Optional<String>, com.integrallis.memory.core.consolidation.Consolidation>
          tierFor) {
    Objects.requireNonNull(tierFor, "tierFor");
    requireMayConsolidate(who, scope);
    if (!secured.isolation().agentPrivate()) {
      throw new IllegalStateException(
          "agent privacy is off: a segment summary restating several agents is how this segment"
              + " is consolidated, so there is nothing to rebuild");
    }
    var segment = scope.segment();
    var now = clock.instant();
    var legacy = new java.util.ArrayList<MemoryRecord>();
    var owners = new java.util.TreeSet<String>();
    for (var record : engine.records(segment)) {
      if (!record.typeId().startsWith("summary.")
          || !record.validity().isOpenValidity()
          || !record.validity().isCurrentRecord()) {
        continue;
      }
      var restated = secured.restatedAgents(record);
      if (!restated.isEmpty()) {
        legacy.add(record);
        owners.addAll(restated);
      }
    }
    if (legacy.isEmpty()) {
      return new LegacySummaryRebuild(List.of(), List.of(), List.of(), Optional.empty());
    }
    var refusal = engine.compactionRefusal(segment, "rebuild legacy summaries", true, now);
    if (refusal != null) {
      return new LegacySummaryRebuild(List.of(), List.of(), List.of(), Optional.of(refusal));
    }
    var derived = new java.util.ArrayList<String>();
    var tierOwners = new java.util.ArrayList<Optional<String>>();
    // An owner that is no agent's id (a trail too long to walk) has no tier of its own.
    owners.stream()
        .filter(owner -> !owner.startsWith("("))
        .forEach(owner -> tierOwners.add(Optional.of(owner)));
    tierOwners.add(Optional.empty());
    for (var owner : tierOwners) {
      derived.addAll(tierFor.apply(owner).rebuildPending(now));
    }
    var retired = new java.util.ArrayList<String>();
    var kept = new java.util.ArrayList<String>();
    var claim =
        com.integrallis.memory.api.temporal.InvalidationClaim.of(
            now,
            com.integrallis.memory.api.temporal.InvalidationReason.SUPERSEDED,
            "agent privacy rebuild (#488): restated agents' records in the segment's scope",
            now);
    var trust = new java.util.LinkedHashMap<String, com.integrallis.memory.api.provenance.Trust>();
    for (var summary : legacy) {
      trust.put(summary.id(), rebuiltTrust(segment, summary));
    }
    // One batch: one write-lock hold and one journal read however many summaries it keeps (#581).
    var outcomes =
        engine.retireByCompactionOnce(
            segment,
            List.copyOf(trust.keySet()),
            claim,
            trust,
            derived.isEmpty() ? "(none re-derived)" : String.join(",", derived),
            !derived.isEmpty());
    outcomes.forEach(
        (id, outcome) -> {
          switch (outcome) {
            case RETIRED -> retired.add(id);
            case KEPT_PINNED, KEPT_BY_TRUST -> kept.add(id);
            case NOT_CURRENT -> {}
          }
        });
    return new LegacySummaryRebuild(retired, kept, derived, Optional.empty());
  }

  /**
   * The trust a summary rebuilt over {@code summary}'s sources carries: the weakest of theirs, as
   * consolidation writes it; REPORTED when none is left. The trust gate compares a legacy summary
   * with this, so a summary raised above its sources is kept, on every run alike.
   */
  private com.integrallis.memory.api.provenance.Trust rebuiltTrust(
      MemoryScope segment, MemoryRecord summary) {
    return com.integrallis.memory.api.model.Derivation.sourceIdsOf(summary).stream()
        .map(id -> engine.get(segment, id))
        .flatMap(Optional::stream)
        .map(r -> com.integrallis.memory.api.provenance.Trust.of(r.metadata()))
        .min(java.util.Comparator.naturalOrder())
        .orElse(com.integrallis.memory.api.provenance.Trust.REPORTED);
  }

  /**
   * A consolidation tier over this memory, acting as the given principal: sources stream in via
   * {@link com.integrallis.memory.core.consolidation.Consolidation#onSourceStored}, and derived
   * summaries land through the same secured admission path as everything else — embedded here,
   * deduplicated, access-checked as the principal.
   */
  public com.integrallis.memory.core.consolidation.Consolidation consolidation(
      Principal who,
      MemoryScope scope,
      com.integrallis.memory.api.inference.Summarizer summarizer,
      int sectionSize,
      int arcSize) {
    var backend =
        new com.integrallis.memory.core.consolidation.Consolidation.Backend() {
          @Override
          public Optional<MemoryRecord> get(String id) {
            return Memory.this.get(who, scope, id);
          }

          @Override
          public long erasureEpoch() {
            return engine.erasureEpoch(scope);
          }

          /**
           * Under the system's view of the whole segment (the engine, keyed by segment), never as
           * {@code who}: another owner's summary holding an id is not a refusal (review of #477).
           */
          @Override
          public boolean idTaken(String id) {
            return engine.isRecordIdErased(scope, id)
                || engine.get(scope.segment(), id).isPresent();
          }

          @Override
          public String admit(MemoryRecord record, long readEpoch) {
            // Summaries are this system's derivation (#22): consolidation's authority, always.
            var decision =
                secured.admitDerived(
                    engineToken,
                    who,
                    record.withMetadata(
                        com.integrallis.memory.api.provenance.WriteAuthority.KEY,
                        com.integrallis.memory.api.provenance.WriteAuthority.CONSOLIDATION.name()),
                    embedder::embed,
                    admission,
                    governor,
                    clock.instant(),
                    readEpoch);
            return switch (decision) {
              case AdmissionDecision.Admitted admitted -> admitted.candidate().id();
              case AdmissionDecision.NearDuplicate near -> near.candidate().id();
              // Byte-identical content already lives under another id; that id is the summary.
              case AdmissionDecision.ExactDuplicate duplicate -> duplicate.existingId();
              default ->
                  throw new IllegalStateException(
                      "summary was not admitted: " + record.id() + " -> " + decision);
            };
          }

          @Override
          public void invalidate(
              String id, com.integrallis.memory.api.temporal.InvalidationClaim claim) {
            // The tier writes as `who`, through the secured store, which refuses a cause hash
            // (review of #564): the replacement a superseded summary names by hash is dropped from
            // the claim, which keeps its reason, times and provenance.
            secured.invalidate(
                who,
                scope,
                id,
                new com.integrallis.memory.api.temporal.InvalidationClaim(
                    claim.at(),
                    claim.reason(),
                    Optional.empty(),
                    claim.writerId(),
                    claim.recordedAt(),
                    claim.provenanceRef()));
          }

          @Override
          public List<MemoryRecord> records() {
            // Read when the tier is built, to rebuild its progress from the derivation trail
            // (#228). Governance records (forge.*) and claim trunks, which restate claims the tier
            // already condenses (review of #565), are never offered to a tier (the server's
            // ConsolidationService skips them), so they are never pending sources either. Only
            // what the principal may read (#469 review): a tier summarizes its pending sources from
            // this list, so an unfiltered read would derive a summary of memories the principal
            // reads as missing.
            //
            // A tier over its own principal's records (the server's per-agent tiers, and the
            // segment's tier, whose scope names no agent) reads without journalling (#581): through
            // since() it wrote an ACCESS_DENIED line per other owner withinTier drops anyway, on
            // every tier rebuild, so each legacy summary rebuild wrote them again although it found
            // nothing new. Any other tier (this method is public: an agent may build one over
            // another agent's scope, review of #637) reads through since(), which keeps the grant's
            // cap and journals the grant used, so its summarizer never sees more than the cap.
            if (!readsOwnRecords()) {
              return offered(secured.since(who, scope, Instant.MIN).stream());
            }
            if (!who.tenantId().equals(scope.tenantId())) {
              throw new SecuredMemoryStore.AccessDeniedException(
                  who, "operate on tenant " + scope.tenantId());
            }
            return offered(
                engine.since(scope, Instant.MIN).stream()
                    .filter(record -> secured.mayRead(who, record))
                    .map(record -> secured.shownTo(who, record)));
          }

          private List<MemoryRecord> offered(java.util.stream.Stream<MemoryRecord> records) {
            return records
                .filter(record -> !record.typeId().startsWith("forge."))
                .filter(record -> !ClaimTrunk.TRUNK_TYPE.equals(record.typeId()))
                .filter(record -> withinTier(record))
                .toList();
          }

          /**
           * Whether no grant can decide this tier's read: isolation does not apply to the
           * principal, or the tier's scope names no agent or names the principal itself. Then
           * withinTier leaves only records the principal owns or no agent owns, which no grant
           * governs.
           */
          private boolean readsOwnRecords() {
            return !secured.isolation().agentPrivate()
                || who.type() != com.integrallis.memory.api.security.PrincipalType.AGENT
                || scope.agentId().isEmpty()
                || scope.agentId().get().equals(who.id());
          }

          /**
           * Under agent privacy a tier holds one owner's records only: its agent's, or, for a tier
           * naming no agent, those no agent owns. A summary must not restate a record its readers
           * could not read.
           */
          private boolean withinTier(MemoryRecord record) {
            return !secured.isolation().agentPrivate()
                || record.scope().agentId().equals(scope.agentId());
          }
        };
    var tier =
        new com.integrallis.memory.core.consolidation.Consolidation(
            backend, summarizer, scope, sectionSize, arcSize, who.id());
    tierBuilt.run();
    var registered =
        tiers.computeIfAbsent(
            scope.segmentKey(),
            key -> java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>()));
    synchronized (registered) {
      registered.add(tier);
    }
    // Rebuilt once more now that it is registered (#317): an erasure between its construction and
    // its registration iterated the tiers without it and never reset it. From here on every
    // erasure resets it, so this read of the store is current.
    tier.resync();
    return tier;
  }

  @Override
  public void close() {
    if (!closed.compareAndSet(false, true)) {
      return;
    }
    closeResources(
        erasurePurge,
        dreaming,
        engine,
        sessions::close,
        attachmentStore,
        engine.erasureLedger(),
        durableStorage,
        directoryLock);
  }

  /**
   * The durable storage this memory's stores were opened from ({@code
   * Builder.persistentIn(DurableStorage)}), or empty (#61).
   */
  public java.util.Optional<com.integrallis.memory.api.store.DurableStorage> durableStorage() {
    return java.util.Optional.ofNullable(durableStorage);
  }

  private static void closeResources(AutoCloseable... resources) {
    Throwable failure = null;
    for (var resource : resources) {
      if (resource == null) {
        continue;
      }
      try {
        resource.close();
      } catch (Throwable e) {
        if (failure == null) {
          failure = e;
        } else if (failure != e) {
          failure.addSuppressed(e);
        }
      }
    }
    if (failure instanceof Error error) {
      throw error;
    }
    if (failure instanceof RuntimeException runtime) {
      throw runtime;
    }
    if (failure != null) {
      throw new IllegalStateException(failure);
    }
  }

  // ------------------------------------------------------------------

  public static Builder builder() {
    return new Builder();
  }

  /** Assembly; every default is overridable, only the embedder is required. */
  public static final class Builder {
    private Embedder embedder;
    private java.nio.file.Path directory;
    private boolean persistentDocuments;
    private boolean persistentSessions;
    private boolean persistentLedger;
    private DocumentStore documentStore;
    private DocumentStore sessionStore;
    private DocumentStore attachmentStore;
    private com.integrallis.memory.api.erasure.ErasureLedger erasureLedger;
    private com.integrallis.memory.api.store.DurableStorage durableStorage;
    private java.time.Duration purgeWindow = MemoryStore.DEFAULT_PURGE_WINDOW;
    private java.time.Duration purgeMargin = java.time.Duration.ofHours(1);
    private int purgeBatch = 100;
    private boolean purgeScheduling = true;
    private boolean resumeErasuresOnBuild = true;
    private com.integrallis.memory.api.admission.AdmissionJournal admissionJournal;
    private VectorIndex vectorIndex;
    private TextIndex textIndex;
    private RetrievalSettings retrieval = RetrievalSettings.defaults();
    private AdmissionSettings admission = AdmissionSettings.defaults();
    private MemoryGovernor governor = MemoryGovernor.none();

    /** The default tier builder, which builds nothing. */
    static final java.util.function.Consumer<MemoryScope> NO_TIER_BUILDER = scope -> {};

    private java.util.function.Consumer<MemoryScope> tierBuilder = NO_TIER_BUILDER;
    private TypeRegistry types = TypeRegistry.discover();
    private MemoryAccessEvaluator evaluator = new PolicyAccessEvaluator();
    private PiiProtector pii = new RegexPiiProtector();
    private PiiHandling piiHandling = PiiHandling.ANNOTATE;
    private boolean secretRedaction = true;
    private String maintenanceWriterId = "maintenance";
    private com.integrallis.memory.api.inference.Reranker reranker;
    private int rerankOverFetch = 3;
    private com.integrallis.memory.api.extraction.WorkingMemoryListener sessionListener =
        com.integrallis.memory.api.extraction.WorkingMemoryListener.NONE;
    private Clock clock = Clock.systemUTC();
    private com.integrallis.memory.core.dreaming.DreamTriggers dreamTriggers =
        com.integrallis.memory.core.dreaming.DreamTriggers.off();
    private com.integrallis.memory.core.dreaming.Dream dream;
    private java.util.List<String> dreamStages = java.util.List.of();
    private com.integrallis.memory.core.dreaming.DreamCadence.Ticker dreamTicker =
        com.integrallis.memory.core.dreaming.DreamCadence.Ticker.daemon();
    private boolean taskOutcomeGate;
    private com.integrallis.memory.core.projection.ProjectionPolicy projectionPolicy =
        com.integrallis.memory.core.projection.ProjectionPolicy.unlimited();
    private java.util.function.BiFunction<
            Principal, MemoryScope, com.integrallis.memory.api.provenance.Trust>
        writerTrust = (who, scope) -> com.integrallis.memory.api.provenance.Trust.REPORTED;
    private com.integrallis.memory.api.packing.PackingStrategy contextStrategy =
        com.integrallis.memory.api.packing.PackingStrategy.GREEDY;
    private int contextBudgetTokens;
    private com.integrallis.memory.api.packing.BudgetSlices contextSlices;

    /** Explicit, versioned allocations; null keeps the existing single-budget context. */
    public Builder contextSlices(com.integrallis.memory.api.packing.BudgetSlices slices) {
      this.contextSlices = slices;
      return this;
    }

    private com.integrallis.memory.api.packing.ContextTiers contextTiers =
        com.integrallis.memory.api.packing.ContextTiers.off();
    private int contextWindowMaximum = 1000;
    private java.time.Duration contextWindowLifetime = java.time.Duration.ofMinutes(5);

    public Builder contextTiers(com.integrallis.memory.api.packing.ContextTiers policy) {
      this.contextTiers = Objects.requireNonNull(policy, "policy");
      return this;
    }

    public Builder contextWindows(int maximum, java.time.Duration lifetime) {
      new ContextWindows(maximum, lifetime);
      this.contextWindowMaximum = maximum;
      this.contextWindowLifetime = lifetime;
      return this;
    }

    private com.integrallis.memory.api.inference.IntentClassifier intentClassifier;

    public Builder embedder(Embedder embedder) {
      this.embedder = embedder;
      return this;
    }

    /**
     * The admission journal, installed before {@link #build()} resumes the erasures (#317), so a
     * purge on build also rewrites the journal without the erased segments. Optional: without one
     * the memory keeps no journal ({@link
     * com.integrallis.memory.api.admission.AdmissionJournal#none()}) and purges normally. A journal
     * attached later through {@code engine().admissionJournal} has every recorded erasure
     * re-applied as it is attached, before it serves a read, so it never keeps an erased segment's
     * lines, whichever order the wiring ran in.
     */
    public Builder admissionJournal(com.integrallis.memory.api.admission.AdmissionJournal journal) {
      this.admissionJournal = Objects.requireNonNull(journal, "journal");
      return this;
    }

    public Builder documentStore(DocumentStore store) {
      this.documentStore = store;
      this.persistentDocuments = false;
      return this;
    }

    public Builder sessionStore(DocumentStore store) {
      this.sessionStore = store;
      this.persistentSessions = false;
      return this;
    }

    /**
     * Where attachments (#23) are kept so that they survive a restart (#222); in memory, for the
     * life of the instance, unless given. Closed with the memory.
     */
    public Builder attachmentStore(DocumentStore store) {
      this.attachmentStore = store;
      return this;
    }

    public Builder vectorIndex(VectorIndex index) {
      this.vectorIndex = index;
      return this;
    }

    public Builder textIndex(TextIndex index) {
      this.textIndex = index;
      return this;
    }

    public Builder retrieval(RetrievalSettings settings) {
      this.retrieval = settings;
      return this;
    }

    public Builder admission(AdmissionSettings settings) {
      this.admission = settings;
      return this;
    }

    public Builder governor(MemoryGovernor governor) {
      this.governor = governor;
      return this;
    }

    /**
     * How a host that builds its consolidation tiers lazily, on a segment's first admission, builds
     * the tier a removal must reach (#566). Called before a removal (a deletion, a forget, a
     * compaction fold, a deduplication or a maintenance retirement) is handed to the tiers, with
     * the scope of each record it removed, so a tier not yet built since a restart is built ({@link
     * #consolidation}) and re-derives what it condensed from the removed record. Without it, such a
     * tier was built only by a later write and kept serving the removed text until then. Optional:
     * a host that builds its tiers up front, or none, needs none.
     */
    public Builder tierBuilder(java.util.function.Consumer<MemoryScope> tierBuilder) {
      this.tierBuilder = Objects.requireNonNull(tierBuilder, "tierBuilder");
      return this;
    }

    public Builder types(TypeRegistry registry) {
      this.types = registry;
      return this;
    }

    public Builder accessEvaluator(MemoryAccessEvaluator evaluator) {
      this.evaluator = evaluator;
      return this;
    }

    public Builder piiProtector(PiiProtector protector) {
      this.pii = protector;
      return this;
    }

    public Builder piiHandling(PiiHandling handling) {
      this.piiHandling = handling;
      return this;
    }

    /**
     * Secret redaction on write (#463), on by default: each secret found in a memory or a
     * conversation turn is replaced by a typed placeholder, such as {@code [REDACTED:aws-key]},
     * before it is stored. {@code false} stores text as written.
     */
    public Builder secretRedaction(boolean on) {
      this.secretRedaction = on;
      return this;
    }

    /**
     * A precision stage after hybrid fusion: fetch {@code overFetch * k} candidates, let the
     * reranker order them, return the top k. Off unless given — whether it earns its latency is the
     * reranking A/B's question, measured against the recorded no-reranker baseline.
     */
    public Builder reranker(com.integrallis.memory.api.inference.Reranker reranker, int overFetch) {
      this.reranker = reranker;
      this.rerankOverFetch = overFetch;
      return this;
    }

    /** Observer on the working-memory boundary — where a curation pipeline listens. */
    public Builder sessionListener(
        com.integrallis.memory.api.extraction.WorkingMemoryListener listener) {
      this.sessionListener = listener;
      return this;
    }

    /**
     * Persists memories and sessions under {@code directory}, surviving restarts: two append-only
     * logs (records, sessions) replayed on open. Only the records survive: the vector and text
     * indexes, and the lookups exact-duplicate and contradiction detection use, are not rebuilt by
     * opening. The caller rebuilds them with {@link Memory#reindexAll()} after {@link #build()},
     * which re-embeds every record the vector index lacks; until then search finds nothing restored
     * and a restored memory stored again is admitted as new (#217). With the default in-memory
     * index that is every record. A persistent vector index is a separate choice: memory-store-
     * vectors' {@code VectorCollectionIndex.persistentIn}, given to {@link #vectorIndex}, as
     * memory-server (with a data directory) and the CLI's embedded store (#199) do; reindexing then
     * embeds only the records it lacks.
     *
     * <p>The erasure ledger is persisted beside the logs unless {@link #erasureLedger} overrides
     * it. An optional {@link #admissionJournal} receives recorded erasures when attached.
     *
     * <p>Build acquires the directory's {@code writer.lock} before opening either log or running
     * restart maintenance. A second writer is refused immediately; {@link Memory#close()} releases
     * the lock. An abandoned builder opens nothing. Concurrent clients should use memory-server.
     */
    public Builder persistentIn(java.nio.file.Path directory) {
      this.directory = Objects.requireNonNull(directory, "directory");
      this.durableStorage = null;
      this.persistentDocuments = true;
      this.persistentSessions = true;
      this.persistentLedger = true;
      return this;
    }

    /**
     * Persists every store in {@code storage} (#61): the records, sessions, attachments and erasure
     * ledger it hands out, and, unless {@link #vectorIndex} was given, the vector index it keeps
     * for the embedder (when it keeps one). memory-store-vectors' {@code ObjectStoreFloor} is the
     * implementation over an object store:
     *
     * <pre>{@code
     * Memory.builder()
     *     .embedder(embedder)
     *     .persistentIn(ObjectStoreFloor.open(S3StorageBackend.create(bucket, region),
     *         "scopes/acme/", Path.of("/var/lib/memory")))
     *     .build();
     * }</pre>
     *
     * <p>Every erasure purge pass runs {@link
     * com.integrallis.memory.api.store.DurableStorage#purgeHistory()} after compacting the stores.
     * The memory closes the stores and then the storage. Replaces a {@code persistentIn(Path)}
     * directory; the storage locks its own medium. As with a directory, records restored are
     * reindexed with {@link Memory#reindexAll()} for any the vector index lacks.
     */
    public Builder persistentIn(com.integrallis.memory.api.store.DurableStorage storage) {
      this.durableStorage = Objects.requireNonNull(storage, "storage");
      this.directory = null;
      this.persistentDocuments = false;
      this.persistentSessions = false;
      this.persistentLedger = false;
      return this;
    }

    /**
     * Where erasures are recorded (#317): the pending set of the background purge, the status read
     * back by request id, and the restore guard. In memory unless given or {@link #persistentIn}
     * set one; keep it out of whatever a backup restore overwrites, or the guard forgets.
     */
    public Builder erasureLedger(com.integrallis.memory.api.erasure.ErasureLedger ledger) {
      this.erasureLedger = Objects.requireNonNull(ledger, "ledger");
      this.persistentLedger = false;
      return this;
    }

    /**
     * How long an erased segment's bytes may stay on primary storage (#317): 24 hours unless given,
     * never more than 30 days.
     */
    public Builder purgeWindow(java.time.Duration window) {
      Objects.requireNonNull(window, "window");
      if (window.isZero()
          || window.isNegative()
          || window.compareTo(MemoryStore.MAX_PURGE_WINDOW) > 0) {
        throw new IllegalArgumentException(
            "the purge window must be positive and at most "
                + MemoryStore.MAX_PURGE_WINDOW
                + ": "
                + window);
      }
      this.purgeWindow = window;
      return this;
    }

    /**
     * When the purge pass runs (#317): {@code margin} before the oldest pending deadline (1 hour
     * unless given), or at once when {@code batch} erasures are pending (100 unless given).
     */
    public Builder purgeSchedule(java.time.Duration margin, int batch) {
      this.purgeMargin = Objects.requireNonNull(margin, "margin");
      this.purgeBatch = batch;
      return this;
    }

    /**
     * Whether a daemon thread runs the purge pass on its schedule; on unless turned off. Off, the
     * pass runs only through {@link ErasurePurge#runNow()} and {@link ErasurePurge#resume()}, which
     * is for tests that move a clock themselves.
     */
    public Builder purgeScheduling(boolean scheduled) {
      this.purgeScheduling = scheduled;
      return this;
    }

    private final java.util.List<ErasurePurge.RestoreGuard> erasureSteps =
        new java.util.ArrayList<>();

    private final java.util.Map<String, Runnable> purgeSteps = new java.util.LinkedHashMap<>();

    /**
     * A store beside the facade that every erasure must reach (#445 review), such as
     * memory-spring-ai-session's Spring AI session log: {@code step} deletes what the store holds
     * for the erasure's segment. It runs inside every erasure, through any surface, where {@code
     * alsoErase} runs for one; and it is the store's restore guard, so every purge pass re-runs it
     * before anything is compacted, a roll-forward of a {@code BEGUN} erasure re-runs it, and an
     * erasure resumed on build reaches it. A step that throws fails its erasure, which stays {@code
     * BEGUN}, never certified, until a pass re-runs the step successfully. It must be idempotent,
     * and as a restore guard it runs for every erasure the ledger holds, old certified ones
     * included, so it must remove only what the store held before {@code erasure.erasedAt()} (or
     * below its epoch), never what was written after. One that fails on start is logged and counted
     * ({@link ErasurePurge#guardFailures}) and does not stop the build.
     *
     * <p>A step receives selected-record (author) certificates only when it says it supports them
     * ({@link ErasurePurge.RestoreGuard#supportsRecordErasure}, #871); it then refuses, before
     * anything is mutated, what it cannot cover ({@link
     * ErasurePurge.RestoreGuard#requireRecordErasure}) and removes exactly what a selection names,
     * never what was written after it was frozen. A step that does not makes every author erasure
     * refuse, naming its {@link ErasurePurge.RestoreGuard#recordErasureRefusal}.
     */
    public Builder erasureStep(ErasurePurge.RestoreGuard step) {
      this.erasureSteps.add(Objects.requireNonNull(step, "step"));
      return this;
    }

    private final java.util.List<java.util.function.Consumer<Memory>> onBuilt =
        new java.util.ArrayList<>();

    /**
     * Called with the memory as it is built, before the build resumes erasures (fourth and fifth
     * review): how a store beside the facade that registered an {@link #erasureStep} learns the
     * memory whose erasure epochs it stamps its records with, so that it erases by epoch, as the
     * facade's own stores do, never by a clock. Its stores are open and its engine is ready; it
     * must not erase, recall or write through the memory.
     */
    public Builder onBuilt(java.util.function.Consumer<Memory> hook) {
      this.onBuilt.add(Objects.requireNonNull(hook, "hook"));
      return this;
    }

    /**
     * A rewrite every purge pass runs (#445 review), which must physically remove what erasure
     * steps deleted from its store and throw if it cannot: the pass then certifies nothing {@code
     * PURGED} and retries. {@link ErasurePurge#addStep}, registered before the build resumes
     * erasures.
     */
    public Builder purgeStep(String name, Runnable compaction) {
      this.purgeSteps.put(
          Objects.requireNonNull(name, "name"), Objects.requireNonNull(compaction, "compaction"));
      return this;
    }

    /**
     * Whether {@link #build()} resumes the erasures the ledger holds (the restore guard, and a
     * purge at once of anything past its deadline); on unless turned off. memory-server turns it
     * off and resumes once its own stores have registered their purge steps.
     */
    public Builder resumeErasuresOnBuild(boolean resume) {
      this.resumeErasuresOnBuild = resume;
      return this;
    }

    public Builder clock(Clock clock) {
      this.clock = clock;
      return this;
    }

    /** When dreaming runs without being asked (#30). All off unless given. */
    public Builder dreaming(com.integrallis.memory.core.dreaming.DreamTriggers triggers) {
      this.dreamTriggers = Objects.requireNonNull(triggers, "triggers");
      return this;
    }

    /**
     * The job a dreaming run calls. Unless given, the identity stage alone, so a run produces a
     * proposal that changes nothing and says that it ran.
     */
    public Builder dream(com.integrallis.memory.core.dreaming.Dream dream) {
      this.dream = Objects.requireNonNull(dream, "dream");
      return this;
    }

    /**
     * The built-in dreaming stages a run calls (#28), by name: any of {@link
     * com.integrallis.memory.core.dreaming.DreamStages#NAMES}, run in that order. None unless
     * given, which leaves the identity stage alone. No stage needs a model. Giving stages and a
     * {@link #dream} both is refused at {@link #build}, since only one of them could run.
     *
     * @throws IllegalArgumentException at {@link #build} when a name is not a stage
     */
    public Builder dreamStages(java.util.Collection<String> names) {
      this.dreamStages = java.util.List.copyOf(names);
      return this;
    }

    /** The job a run calls: the given dream, the named stages, or null for the default. */
    private com.integrallis.memory.core.dreaming.Dream dreamJob() {
      if (dreamStages.isEmpty()) {
        return dream;
      }
      if (dream != null) {
        throw new IllegalStateException(
            "both a dream and dreaming stages "
                + dreamStages
                + " were given; a run calls one job, so give one of them");
      }
      return com.integrallis.memory.core.dreaming.DreamStages.of(clock).dream(dreamStages);
    }

    /**
     * What drives the dreaming schedule; a daemon thread unless given. Tests give one they call
     * themselves, with a {@link #clock} they move, so a schedule is tested without sleeping.
     */
    public Builder dreamTicker(com.integrallis.memory.core.dreaming.DreamCadence.Ticker ticker) {
      this.dreamTicker = Objects.requireNonNull(ticker, "ticker");
      return this;
    }

    /**
     * Turns the task outcome gate on or off (#292); off unless given. With it on, a root {@link
     * TaskScope} promotes only a success reported by a {@code VERIFIER} or {@code HOOK}, and
     * discards any other would-be promotion as unverified. Off, every success promotes, which is
     * the scope as hygiene; whether gating improves later tasks is unmeasured.
     */
    public Builder taskOutcomeGate(boolean on) {
      this.taskOutcomeGate = on;
      return this;
    }

    /**
     * The trust a caller's write earns from where it came from (#651): asked for each {@code
     * remember}, {@code supersede}, promotion (a session's, a task's success) and projection edit
     * whose record states no trust, with the writer and the scope written. A level below {@link
     * com.integrallis.memory.api.provenance.Trust#REPORTED} is recorded, so an untrusted source is
     * held on every write path; a level at or above it records nothing, since raising trust is a
     * surface's decision bound to a credential. REPORTED for everyone unless given; memory-server
     * gives its {@code TrustPolicy}'s answer for the request's source.
     */
    public Builder writerTrust(
        java.util.function.BiFunction<
                Principal, MemoryScope, com.integrallis.memory.api.provenance.Trust>
            trust) {
      this.writerTrust = Objects.requireNonNull(trust, "trust");
      return this;
    }

    /**
     * How the projection caps MEMORY.md (#135): {@link Memory#projection} serves, and {@link
     * Memory#syncProjection} writes, an index of at most the policy's entries and within its line
     * and byte ceilings, with the rest on linked overflow pages and every memory in its own file.
     * Unlimited unless given: which entries a capped index should keep has not been measured.
     */
    public Builder projectionPolicy(
        com.integrallis.memory.core.projection.ProjectionPolicy policy) {
      this.projectionPolicy = Objects.requireNonNull(policy, "policy");
      return this;
    }

    /**
     * How {@link Memory#packContext} packs recalled memories, and its ceiling in tokens (#73).
     * Greedy with no ceiling (0) unless given. Which strategy answers better, and at what budget,
     * is unmeasured.
     *
     * @throws IllegalArgumentException if the budget is negative
     */
    public Builder contextPacking(
        com.integrallis.memory.api.packing.PackingStrategy strategy, int budgetTokens) {
      if (budgetTokens < 0) {
        throw new IllegalArgumentException("budgetTokens must not be negative: " + budgetTokens);
      }
      this.contextStrategy = Objects.requireNonNull(strategy, "strategy");
      this.contextBudgetTokens = budgetTokens;
      return this;
    }

    /**
     * The intent gate (#391): classifies each recall query and routes it, off unless given. A
     * temporal or contradiction query skips the reranker; nothing else changes, expansion depth
     * included. Whether routing helps is unmeasured, so nothing installs one by default.
     *
     * @param classifier the classifier, or {@code null} for none
     */
    public Builder intentClassifier(
        com.integrallis.memory.api.inference.IntentClassifier classifier) {
      this.intentClassifier = classifier;
      return this;
    }

    public Memory build() {
      // Refused here, before any store is opened, rather than on the first run.
      dreamJob();
      if (embedder == null) {
        throw new IllegalStateException(
            "an embedder is the one thing the facade cannot default: give it a"
                + " com.integrallis.memory.api.inference.Embedder (memory-inference wraps"
                + " modeljars models into one)");
      }
      Objects.requireNonNull(retrieval, "retrieval");
      if (documentStore == null) {
        documentStore = new com.integrallis.memory.store.embedded.InMemoryDocumentStore();
      }
      if (sessionStore == null) {
        sessionStore = new com.integrallis.memory.store.embedded.InMemoryDocumentStore();
      }
      if (durableStorage != null) {
        documentStore = durableStorage.documentStore();
        sessionStore = durableStorage.sessionStore();
        attachmentStore = durableStorage.attachmentStore();
        erasureLedger = durableStorage.erasureLedger();
        if (vectorIndex == null) {
          vectorIndex = durableStorage.vectorIndex(embedder).orElse(null);
        }
      }
      if (vectorIndex == null) {
        vectorIndex =
            new com.integrallis.memory.store.embedded.BruteForceVectorIndex(embedder.dimension());
      }
      if (textIndex == null) {
        textIndex = new com.integrallis.memory.store.embedded.Bm25TextIndex();
      }
      com.integrallis.memory.store.embedded.StoreDirectoryLock lock = null;
      DocumentStore openedDocuments = null;
      DocumentStore openedSessions = null;
      com.integrallis.memory.api.erasure.ErasureLedger openedLedger = null;
      try {
        if (directory != null) {
          lock = com.integrallis.memory.store.embedded.StoreDirectoryLock.acquire(directory);
          if (persistentLedger) {
            openedLedger =
                new com.integrallis.memory.store.embedded.FileErasureLedger(
                    directory.resolve("erasures.log"));
            erasureLedger = openedLedger;
          }
          if (persistentDocuments) {
            openedDocuments =
                new com.integrallis.memory.store.embedded.FileDocumentStore(
                    directory.resolve("memories.log"));
            documentStore = openedDocuments;
          }
          if (persistentSessions) {
            openedSessions =
                new com.integrallis.memory.store.embedded.FileDocumentStore(
                    directory.resolve("sessions.log"));
            sessionStore = openedSessions;
          }
        }
        return new Memory(this, lock);
      } catch (RuntimeException | Error failure) {
        try {
          closeResources(openedSessions, openedDocuments, openedLedger, lock);
        } catch (RuntimeException | Error cleanup) {
          failure.addSuppressed(cleanup);
        }
        throw failure;
      }
    }
  }
}
