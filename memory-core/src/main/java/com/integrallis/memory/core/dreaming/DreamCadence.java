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
package com.integrallis.memory.core.dreaming;

import com.integrallis.memory.api.admission.AdmissionDecision;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.core.MemoryStore;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/**
 * Runs a dreaming job when one of its {@link DreamTriggers} is met, and keeps what it proposed
 * (#30).
 *
 * <p><b>What a run is.</b> A run reads the segment's current {@link Generation} and the transcripts
 * of its live sessions, calls {@link Dream#propose}, and keeps the proposal in memory under its
 * {@link ProposedGeneration#id() id}. It applies nothing: the segment's records and journal are
 * read, never written, and acceptance is a separate act (#29). Unless a dream is configured, the
 * job is {@link #defaultDream} — the identity stage alone — so a triggered run produces a proposal
 * that lists {@code identity} as run and changes nothing.
 *
 * <p><b>Every proposal with changes is in the review queue (#84).</b> A run that proposes changes
 * opens a {@link com.integrallis.memory.api.review.ReviewItem.Kind#PROPOSAL PROPOSAL} review item
 * for it ({@link MemoryStore#queueProposal}), which writes the item and nothing the proposal's
 * state hash covers. An identity proposal has nothing to decide and opens none. A proposal dropped
 * to stay within {@link #RETAINED} has its item closed, and so does every open proposal item when a
 * cadence starts over a store, because proposals are kept in this process's memory only: an item
 * pointing at a proposal no one holds would wait forever.
 *
 * <p><b>Where each trigger is observed.</b> The owner of the paths calls in: {@link #turnAppended}
 * from the one working-memory append path, {@link #admitted} from the admission governor, {@link
 * #endSession} around discarding a session, and {@link #tick} from a {@link Ticker}. The facade
 * does that wiring; this class knows only the events.
 *
 * <p><b>Exactly once per condition.</b> Turn and admission counts are one {@link AtomicLong} per
 * segment, and a run fires when the incremented count is a multiple of the setting. The increment
 * is atomic, so of all the threads that admit concurrently exactly one observes each multiple: none
 * is lost and none fires twice. Ending one session concurrently is guarded by a per-session claim
 * that only one caller holds, and the liveness check is made under it. A scheduled period is
 * claimed by advancing the next due instant under a lock, so concurrent ticks fire it once.
 *
 * <p><b>Failures are contained and counted.</b> A triggered run runs on the thread whose action met
 * the condition. A job that throws is counted ({@link #failures()}, {@link #lastFailure()}) and
 * never propagates into the append, admission or session end that triggered it, because losing a
 * customer's write to a background consolidation is the wrong trade. {@link #fired} counts
 * conditions met and {@link #runs()} proposals produced, so fired minus runs is the failure count
 * and a broken job cannot pass for a quiet one. A manual run ({@link #runNow}) is the caller's own
 * request and does report its failure to the caller.
 */
public final class DreamCadence implements AutoCloseable {

  /** How many proposals are kept; the oldest is dropped first, and drops are counted. */
  public static final int RETAINED = 1024;

  /** The longest wait between two checks of the schedule. */
  static final Duration MAX_POLL = Duration.ofSeconds(1);

  private static final char SEP = (char) 0x1F;

  /** What made a run happen. */
  public enum Cause {
    TURNS("turns"),
    ADMISSIONS("admissions"),
    SESSION_END("session-end"),
    SCHEDULE("schedule"),
    MANUAL("manual");

    private final String label;

    Cause(String label) {
      this.label = label;
    }

    /** The cause as {@code /config} reports it. */
    public String label() {
      return label;
    }
  }

  /**
   * One completed run.
   *
   * @param proposalId the proposal's id, by which {@link #proposal(String)} returns it
   * @param cause what made it run
   * @param segment the segment it dreamed over
   * @param at when the proposal was made
   */
  public record Run(String proposalId, Cause cause, MemoryScope segment, Instant at) {

    public Run {
      Objects.requireNonNull(proposalId, "proposalId");
      Objects.requireNonNull(cause, "cause");
      segment = Objects.requireNonNull(segment, "segment").segment();
      Objects.requireNonNull(at, "at");
    }
  }

  /** The conversations a run may read for a segment: its live sessions' transcripts. */
  @FunctionalInterface
  public interface TranscriptSource {

    /** The transcripts of the segment's live sessions, one per session id. */
    List<Transcript> transcripts(MemoryScope segment);
  }

  /**
   * Calls a task at a fixed interval. The seam the schedule is driven through, so a test drives
   * time by calling the task itself after moving a clock, and never sleeps.
   */
  @FunctionalInterface
  public interface Ticker {

    /**
     * Starts calling {@code tick} every {@code interval}.
     *
     * @return what stops it
     */
    AutoCloseable every(Duration interval, Runnable tick);

    /** A single daemon thread calling the task at a fixed rate. */
    static Ticker daemon() {
      return (interval, tick) -> {
        var executor =
            Executors.newSingleThreadScheduledExecutor(
                runnable -> {
                  var thread = new Thread(runnable, "memory-dream-schedule");
                  thread.setDaemon(true);
                  return thread;
                });
        var nanos = interval.toNanos();
        executor.scheduleAtFixedRate(tick, nanos, nanos, TimeUnit.NANOSECONDS);
        return executor::shutdownNow;
      };
    }
  }

  private final DreamTriggers triggers;
  private final Dream dream;
  private final boolean defaultDream;
  private final MemoryStore store;
  private final TranscriptSource transcripts;
  private final Clock clock;

  private final Map<String, AtomicLong> turns = new ConcurrentHashMap<>();
  private final Map<String, AtomicLong> admissions = new ConcurrentHashMap<>();

  /** Sessions being ended, each with the claimant's completion, which concurrent ends wait on. */
  private final ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<Void>> ending =
      new ConcurrentHashMap<>();

  private final Map<Cause, AtomicLong> fired = new EnumMap<>(Cause.class);
  private final AtomicLong runs = new AtomicLong();
  private final AtomicLong failures = new AtomicLong();
  private final AtomicLong dropped = new AtomicLong();
  private final AtomicReference<String> lastFailure = new AtomicReference<>();
  private final AtomicReference<Run> lastRun = new AtomicReference<>();
  private final Map<String, ProposedGeneration> proposals;

  /** The erasure epoch each kept proposal was dreamed under (#317). */
  private final Map<String, Long> proposalEpochs = new ConcurrentHashMap<>();

  private final Map<String, Long> proposalRecordRevisions = new ConcurrentHashMap<>();

  /** Whether the proposal was dreamed before its segment's latest erasure. */
  private boolean erased(ProposedGeneration proposal) {
    return proposalEpochs.getOrDefault(proposal.id(), 0L)
            < store.erasureEpoch(proposal.scope().segment())
        || proposalRecordRevisions.getOrDefault(proposal.id(), 0L)
            != store.recordErasureRevision(proposal.scope());
  }

  /** Proposals the retention bound dropped, whose review items are closed after the next put. */
  private final java.util.Queue<ProposedGeneration> droppedProposals =
      new java.util.concurrent.ConcurrentLinkedQueue<>();

  private final Object scheduleLock = new Object();
  private Instant nextDue;
  private final AutoCloseable ticking;

  /**
   * A cadence over one store.
   *
   * @param triggers when to run
   * @param dream the job to run; {@code null} for {@link #defaultDream}
   * @param store the store whose segments are dreamed over; only its review queue is written
   * @param transcripts where a run reads a segment's live sessions
   * @param clock the time a run and the schedule read
   * @param ticker what drives the schedule; asked to start only when a schedule is set
   */
  public DreamCadence(
      DreamTriggers triggers,
      Dream dream,
      MemoryStore store,
      TranscriptSource transcripts,
      Clock clock,
      Ticker ticker) {
    this.triggers = Objects.requireNonNull(triggers, "triggers");
    this.clock = Objects.requireNonNull(clock, "clock");
    this.defaultDream = dream == null;
    this.dream = dream == null ? defaultDream(clock) : dream;
    this.store = Objects.requireNonNull(store, "store");
    this.transcripts = Objects.requireNonNull(transcripts, "transcripts");
    Objects.requireNonNull(ticker, "ticker");
    for (var cause : Cause.values()) {
      fired.put(cause, new AtomicLong());
    }
    this.proposals =
        java.util.Collections.synchronizedMap(
            new LinkedHashMap<>() {
              private static final long serialVersionUID = 1L;

              @Override
              protected boolean removeEldestEntry(Map.Entry<String, ProposedGeneration> eldest) {
                var drop = size() > RETAINED;
                if (drop) {
                  dropped.incrementAndGet();
                  // Not closed here: this runs holding the map's lock, and closing takes the
                  // store's write lock, which acceptance holds while it discards from this map.
                  droppedProposals.add(eldest.getValue());
                  // Evicted with it, so the epochs map is bounded by RETAINED too (#317).
                  proposalEpochs.remove(eldest.getKey());
                }
                return drop;
              }
            });
    // A new cadence holds no proposals: any proposal item still open in the store points at one
    // kept by a process that is gone.
    store.closeProposalReviewsNotHeld(
        proposals::containsKey,
        closedByDreaming("proposal no longer held: proposals are kept in memory only"));
    var period = triggers.schedule();
    if (period.isPresent()) {
      // The next due time survives a restart (#230): read it back, so a store restarted more
      // often than its period still dreams. A stored time later than one period from now can only
      // come from a longer period, and is brought forward to now plus this one.
      var fresh = clock.instant().plus(period.get());
      var stored = store.dreamScheduleNextDue().orElse(fresh);
      this.nextDue = stored.isAfter(fresh) ? fresh : stored;
      store.dreamScheduleNextDue(nextDue);
      var poll = period.get().compareTo(MAX_POLL) < 0 ? period.get() : MAX_POLL;
      this.ticking = ticker.every(poll, this::tickContained);
    } else {
      this.ticking = null;
    }
  }

  /** The job a triggered run calls when none is configured: the identity stage alone. */
  public static Dream defaultDream(Clock clock) {
    return Dream.staged(clock, List.of(DreamStage.identity()));
  }

  /** The triggers this cadence runs under. */
  public DreamTriggers triggers() {
    return triggers;
  }

  /** {@code identity (default)} when no dream was configured, otherwise {@code configured}. */
  public String dreamDescription() {
    return defaultDream ? "identity (default)" : "configured";
  }

  /**
   * The stages the job runs, in order, as {@link Dream#stageNames()} reports them: {@code
   * [identity]} for {@link #defaultDream}, empty for a configured job that does not say.
   */
  public Optional<List<String>> dreamStages() {
    return dream.stageNames();
  }

  // ------------------------------------------------------------------ events

  /** One turn was appended to {@code session}: counts toward its segment's every-N-turns. */
  public void turnAppended(MemoryScope session) {
    var every = triggers.everyTurns();
    if (every > 0 && count(turns, session) % every == 0) {
      fire(Cause.TURNS, session.segment());
    }
  }

  /**
   * Admission decided about a candidate: counts toward its segment's every-M-admissions when a new
   * record was written.
   *
   * <p>Written means the decision stored the candidate: admitted, near duplicate, or a
   * contradiction, adjudicated or left standing. An exact duplicate and a refusal store nothing new
   * and do not count. A write under {@link WriteAuthority#CONSOLIDATION} does not count either: it
   * is this system's own derivation, and a dream's accepted output must not schedule the next
   * dream.
   */
  public void admitted(AdmissionDecision decision) {
    var every = triggers.everyAdmissions();
    if (every <= 0 || !storedNew(decision)) {
      return;
    }
    if (decision.authority().filter(a -> a == WriteAuthority.CONSOLIDATION).isPresent()) {
      return;
    }
    var segment = decision.candidate().scope();
    if (count(admissions, segment) % every == 0) {
      fire(Cause.ADMISSIONS, segment.segment());
    }
  }

  /**
   * Ends a session: runs the job first when the session-end trigger is on and the session is live,
   * so the run still reads the ending session's transcript, then calls {@code end}.
   *
   * <p>Of concurrent calls for one session, one holds the claim and checks liveness; the others
   * wait for it, then end the session without a run. A session already gone is not a session end.
   *
   * @param session the session being ended
   * @param live whether the session exists now
   * @param end what discards it; always called
   */
  public void endSession(MemoryScope session, BooleanSupplier live, Runnable end) {
    Objects.requireNonNull(live, "live");
    Objects.requireNonNull(end, "end");
    if (!triggers.onSessionEnd() || session.sessionId().isEmpty()) {
      end.run();
      return;
    }
    var key = session.segmentKey() + SEP + session.sessionId().orElseThrow();
    var mine = new java.util.concurrent.CompletableFuture<Void>();
    var claimant = ending.putIfAbsent(key, mine);
    if (claimant != null) {
      // Wait for the claimant: ending the session now could discard it before the claimant has
      // read whether it is live, and the session would end without its run.
      claimant.join();
      end.run();
      return;
    }
    try {
      if (live.getAsBoolean()) {
        fire(Cause.SESSION_END, session.segment());
      }
      end.run();
    } finally {
      ending.remove(key, mine);
      mine.complete(null);
    }
  }

  /**
   * Fires the schedule if a period has elapsed: one run per segment the store holds. A clock that
   * moved several periods since the last tick fires once, not once per missed period.
   *
   * @return how many runs this tick started
   */
  public int tick() {
    var period = triggers.schedule();
    if (period.isEmpty()) {
      return 0;
    }
    var now = clock.instant();
    synchronized (scheduleLock) {
      if (now.isBefore(nextDue)) {
        return 0;
      }
      var missed = Duration.between(nextDue, now).dividedBy(period.get());
      nextDue = nextDue.plus(period.get().multipliedBy(missed + 1));
      store.dreamScheduleNextDue(nextDue);
    }
    var started = 0;
    for (var segment : store.segments()) {
      fire(Cause.SCHEDULE, segment);
      started++;
    }
    return started;
  }

  /**
   * Runs the job over the segment now, whatever the triggers say: the manual trigger tests and
   * benchmarks use.
   *
   * @throws RuntimeException whatever the job threw, after counting it as a failure
   */
  public ProposedGeneration runNow(MemoryScope scope) {
    var segment = Objects.requireNonNull(scope, "scope").segment();
    fired.get(Cause.MANUAL).incrementAndGet();
    try {
      return run(Cause.MANUAL, segment);
    } catch (RuntimeException e) {
      failed(Cause.MANUAL, e);
      throw e;
    }
  }

  // ------------------------------------------------------------------ what happened

  /** A kept proposal by id; empty when none was made under it or it has been dropped. */
  public Optional<ProposedGeneration> proposal(String id) {
    return Optional.ofNullable(proposals.get(Objects.requireNonNull(id, "id")))
        .filter(proposal -> !erased(proposal));
  }

  /** The kept proposals for a segment, oldest first; what a reviewer lists (#29). */
  public List<ProposedGeneration> proposals(MemoryScope segment) {
    Objects.requireNonNull(segment, "segment");
    synchronized (proposals) {
      return proposals.values().stream()
          .filter(p -> p.scope().sameSegment(segment))
          .filter(p -> !erased(p))
          .toList();
    }
  }

  /**
   * Discards every kept proposal of the segment dreamed under an erasure epoch below {@code epoch}:
   * an erasure's and a roll-forward's step for the proposals (#317). Reads already leave them out;
   * this drops them from memory.
   *
   * @return how many were discarded
   */
  public int discardBelow(MemoryScope segment, long epoch) {
    Objects.requireNonNull(segment, "segment");
    var gone = new java.util.ArrayList<String>();
    synchronized (proposals) {
      for (var proposal : proposals.values()) {
        if (proposal.scope().sameSegment(segment)
            && proposalEpochs.getOrDefault(proposal.id(), 0L) < epoch) {
          gone.add(proposal.id());
        }
      }
    }
    gone.forEach(this::discard);
    return gone.size();
  }

  /** Discards proposals computed before a selected-record erasure, including delayed jobs. */
  public int discardSelectedErasure(MemoryScope segment) {
    var gone = new java.util.ArrayList<String>();
    synchronized (proposals) {
      for (var proposal : proposals.values()) {
        if (proposal.scope().sameSegment(segment) && erased(proposal)) {
          gone.add(proposal.id());
        }
      }
    }
    gone.forEach(this::discard);
    return gone.size();
  }

  /**
   * Stops keeping a proposal (#29): what rejection does, and what acceptance does once it has
   * committed. Removal is atomic, so of two callers discarding one id exactly one receives it.
   *
   * @return the proposal that was kept under the id, or empty when none was
   */
  public Optional<ProposedGeneration> discard(String id) {
    Objects.requireNonNull(id, "id");
    proposalEpochs.remove(id);
    proposalRecordRevisions.remove(id);
    return Optional.ofNullable(proposals.remove(id));
  }

  /**
   * When the schedule is next due, empty when no schedule is set. Kept in the store, so it is the
   * same after a restart (#230).
   */
  public Optional<java.time.Instant> nextDue() {
    if (triggers.schedule().isEmpty()) {
      return Optional.empty();
    }
    synchronized (scheduleLock) {
      return Optional.of(nextDue);
    }
  }

  /** The most recently completed run, if any. */
  public Optional<Run> lastRun() {
    return Optional.ofNullable(lastRun.get());
  }

  /** How many times this cause's condition was met, whether or not the run then succeeded. */
  public long fired(Cause cause) {
    return fired.get(Objects.requireNonNull(cause, "cause")).get();
  }

  /** How many runs produced a proposal. */
  public long runs() {
    return runs.get();
  }

  /** How many runs threw instead of producing a proposal. */
  public long failures() {
    return failures.get();
  }

  /** The most recent failure, as cause and message. */
  public Optional<String> lastFailure() {
    return Optional.ofNullable(lastFailure.get());
  }

  /** How many proposals are kept now. */
  public int proposalsHeld() {
    return proposals.size();
  }

  /** How many proposals were dropped to stay within {@link #RETAINED}. */
  public long proposalsDropped() {
    return dropped.get();
  }

  /** How many proposal epochs are held (#317): bounded by {@link #RETAINED} like the proposals. */
  int epochsHeld() {
    return proposalEpochs.size();
  }

  /** Stops the schedule's ticker, if one was started. */
  @Override
  public void close() {
    if (ticking != null) {
      try {
        ticking.close();
      } catch (Exception e) {
        throw new IllegalStateException("could not stop the dreaming schedule", e);
      }
    }
  }

  // ------------------------------------------------------------------ internals

  private static long count(Map<String, AtomicLong> counters, MemoryScope scope) {
    return counters.computeIfAbsent(scope.segmentKey(), key -> new AtomicLong()).incrementAndGet();
  }

  /** Whether the decision wrote its candidate. Exhaustive, so a new decision must be classified. */
  private static boolean storedNew(AdmissionDecision decision) {
    return switch (decision) {
      case AdmissionDecision.Admitted admitted -> true;
      case AdmissionDecision.NearDuplicate near -> true;
      case AdmissionDecision.Contradicts contradicts -> true;
      case AdmissionDecision.ContradictsUntrusted untrusted -> true;
      case AdmissionDecision.SupersessionDenied denied -> true;
      case AdmissionDecision.SpeakerPrecedenceHeld held -> true;
      case AdmissionDecision.RoleOutranked held -> true;
      case AdmissionDecision.PossibleUpdate p -> true;
      case AdmissionDecision.ExactDuplicate duplicate -> false;
      case AdmissionDecision.Refused refused -> false;
    };
  }

  private void fire(Cause cause, MemoryScope segment) {
    fired.get(cause).incrementAndGet();
    try {
      run(cause, segment);
    } catch (RuntimeException e) {
      failed(cause, e);
    }
  }

  /** How often a run is redone from fresh reads when an erasure lands while it reads (#317). */
  static final int STALE_RETRIES = 3;

  private ProposedGeneration run(Cause cause, MemoryScope segment) {
    for (int attempt = 1; ; attempt++) {
      try {
        return runOnce(cause, segment);
      } catch (MemoryStore.StaleErasureEpochException erased) {
        // The run read data an erasure then removed (#317, #340): its proposal is never queued or
        // held. Redone from fresh reads, which no longer see the erased data.
        if (attempt == STALE_RETRIES) {
          System.getLogger(DreamCadence.class.getName())
              .log(
                  System.Logger.Level.WARNING,
                  "dream run over {0} gave up after {1} attempts: the segment was erased during"
                      + " each of them, so nothing was proposed",
                  segment.segmentKey(),
                  attempt);
          throw erased;
        }
      }
    }
  }

  /** The erasure epoch the proposal {@code id} was dreamed under, while it is kept (#317). */
  public java.util.OptionalLong epochOf(String id) {
    Objects.requireNonNull(id, "id");
    var epoch = proposalEpochs.get(id);
    return epoch == null ? java.util.OptionalLong.empty() : java.util.OptionalLong.of(epoch);
  }

  private ProposedGeneration runOnce(Cause cause, MemoryScope segment) {
    // The erasure epoch the run reads under, captured before it reads (#317, #340): queueing the
    // proposal is refused if an erasure ran since, and acceptance checks it again.
    var epoch = store.erasureEpoch(segment);
    var recordRevision = store.recordErasureRevision(segment);
    var generation = Generation.of(store, segment);
    var proposal = dream.propose(segment, generation, transcripts.transcripts(segment));
    var id = proposal.id();
    if (recordRevision != store.recordErasureRevision(segment)) {
      throw new IllegalStateException("selected records were erased while the dream ran");
    }
    if (!proposal.isIdentity()) {
      // Queued before it is held, so a reviewer never finds a held proposal missing its item.
      // Refused (StaleErasureEpochException) if an erasure ran since the run captured its epoch.
      store.queueProposal(
          segment, id, actsOn(proposal), evidenceOf(proposal), proposal.proposedAt(), epoch);
    }
    proposalEpochs.put(id, epoch);
    proposalRecordRevisions.put(id, recordRevision);
    proposals.put(id, proposal);
    if (erased(proposal)) {
      // An erasure's discardBelow ran before this proposal was held, and missed it.
      discard(id);
    }
    for (var gone = droppedProposals.poll(); gone != null; gone = droppedProposals.poll()) {
      store.closeProposalReview(
          gone.scope(),
          gone.id(),
          closedByDreaming("proposal dropped: more than " + RETAINED + " were held"));
    }
    runs.incrementAndGet();
    lastRun.set(new Run(id, cause, segment, proposal.proposedAt()));
    return proposal;
  }

  /** The records a proposal's changes act on, in order and without repeats. */
  private static List<String> actsOn(ProposedGeneration proposal) {
    var ids = new java.util.LinkedHashSet<String>();
    for (var change : proposal.changes()) {
      change.target().ifPresent(ids::add);
    }
    return List.copyOf(ids);
  }

  /** What a reviewer scanning the queue reads about a proposal before opening its diff. */
  private static String evidenceOf(ProposedGeneration proposal) {
    var counts = new EnumMap<Change.Operation, Integer>(Change.Operation.class);
    for (var change : proposal.changes()) {
      counts.merge(change.operation(), 1, Integer::sum);
    }
    var out = new StringBuilder(96).append("dreamed by ").append(proposal.stages()).append(": ");
    var first = true;
    for (var entry : counts.entrySet()) {
      out.append(first ? "" : ", ").append(entry.getValue()).append(' ').append(entry.getKey());
      first = false;
    }
    proposal.basis().state().ifPresent(state -> out.append("; basis state ").append(state));
    return out.toString();
  }

  private com.integrallis.memory.api.review.ReviewResolution closedByDreaming(String reason) {
    return new com.integrallis.memory.api.review.ReviewResolution(
        com.integrallis.memory.api.review.ReviewResolution.Action.DISMISS,
        "dreaming",
        WriteAuthority.CONSOLIDATION,
        clock.instant(),
        reason);
  }

  private void failed(Cause cause, RuntimeException e) {
    failures.incrementAndGet();
    lastFailure.set(cause.label() + ": " + e);
  }

  /** The ticker's task: a scheduled executor stops calling a task that throws, so none escapes. */
  private void tickContained() {
    try {
      tick();
    } catch (RuntimeException e) {
      failed(Cause.SCHEDULE, e);
    }
  }
}
