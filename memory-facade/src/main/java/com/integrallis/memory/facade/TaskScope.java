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

import com.integrallis.memory.api.extraction.WorkingMemoryListener.Discard;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.model.PromotionResult;
import com.integrallis.memory.api.model.WorkingMemory;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.security.Principal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * A coding agent's task, as a scope over working memory (#292): opened from {@link
 * Memory#openTask}, used in try-with-resources, settled exactly once on {@link #close()}.
 *
 * <pre>{@code
 * try (var task = memory.openTask(agent, scope, TaskOptions.defaults().withContext(issue, 10))) {
 *   prompt(task.context());
 *   task.note("The flaky test is PaymentsIT; it needs the clock fixed.");
 *   if (runTests() == 0) {
 *     task.succeed(TaskEvidence.by(WriteAuthority.VERIFIER).withCommand("./gradlew test", 0));
 *   } else {
 *     task.fail("tests red");
 *   }
 * } // settled here, whatever the body did
 * }</pre>
 *
 * <p><b>Built on the session staging path, not a new transaction layer.</b> A task is a
 * working-memory session whose id is the task id. {@link #note} stages a candidate there, as
 * extraction does; nothing reaches long-term memory before the task settles. On settlement:
 *
 * <ul>
 *   <li>a success is promoted through {@link Memory#promote}'s path: every note meets admission
 *       (dedup, contradiction, trust), the scope's write policy and the review queue, exactly as a
 *       promoted session does; notes that declare no authority carry the success's ({@link
 *       TaskEvidence#authority()});
 *   <li>a failure, or a close with no outcome under the default {@link
 *       TaskOptions.OnUnsettled#DISCARD}, discards the notes through the session tier's discard
 *       chokepoint (#294): each one a {@code RETIRED} journal line, a listener event and a count;
 *   <li>either way, one {@code TASK_SETTLED} journal line names the task, the outcome and the
 *       counts, and {@link #result()} reports them.
 * </ul>
 *
 * <p><b>The error path.</b> {@link #close()} cannot see an exception the body threw, so a body that
 * throws, returns early or forgets settles as a task with no outcome ({@link
 * TaskOutcome#ABANDONED}), and {@link TaskOptions#onUnsettled()} decides: discard unless told to
 * promote. A task nobody closes at all (a killed process) is left to its session's inactivity
 * expiry, which #294 journals as {@code EXPIRED}.
 *
 * <p><b>Nesting.</b> {@link #child} opens a task whose success moves its notes into this task's,
 * not into long-term memory; they settle with this task. When this task settles it first settles
 * every child still open, newest first, each by its own reported outcome or its own unsettled rule,
 * so no child outlives its parent.
 *
 * <p><b>What isolation this is.</b> Staged notes are in the task's own session, so no recall by
 * anyone returns them before promotion, and a sibling task's {@link #context()} cannot contain
 * them. After promotion they are ordinary memories of the segment; sessions and agents are filters
 * within a segment, not partitions ({@link MemoryScope}), so every reader of the segment sees them.
 * Agent isolation (#83) applies to the task's session like any other: under agent privacy another
 * agent can neither resume nor note into it.
 *
 * <p><b>The outcome gate.</b> With {@link Memory.Builder#taskOutcomeGate} on (off by default), a
 * root task promotes only a success reported by a {@code VERIFIER} or {@code HOOK}; any other
 * would-be promotion is discarded as {@link Discard#UNVERIFIED} and the result says so.
 *
 * <p>A handle is safe to share between threads: every operation on any task of one {@link Memory}
 * runs under one lock.
 */
public final class TaskScope implements AutoCloseable {

  /** Session data marking a working-memory session as an open task. */
  static final String KIND_KEY = "task";

  private static final String OPEN = "open";
  private static final String SETTLED = "settled";
  private static final String OUTCOME_KEY = "task.outcome";
  private static final String SETTLEMENT_KEY = "task.settlement";
  private static final String STAGED_KEY = "task.staged";
  private static final String REASON_KEY = "task.reason";

  /**
   * How long a settled task's status stays readable ({@link Memory#taskStatus}) after it settles:
   * 24 hours. The journal's {@code TASK_SETTLED} line is the durable record; this is the window in
   * which a hook or an agent can ask how a task ended without reading the journal.
   */
  public static final java.time.Duration SETTLED_RETENTION = java.time.Duration.ofHours(24);

  private static final String PARENT_KEY = "task.parent";
  private static final String ON_UNSETTLED_KEY = "task.onUnsettled";
  private static final String CHILDREN_KEY = "task.children";
  private static final String CONTEXT_KEY = "task.context";

  /** A task id as {@link #open} makes one. */
  private static final java.util.regex.Pattern TASK_ID =
      java.util.regex.Pattern.compile(
          "task-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

  /**
   * A record id as the engine mints one ({@code mem-} and a random UUID): any other value, a
   * caller's own id included, may be words, so a context listing it is not structural (#460
   * review).
   */
  private static final java.util.regex.Pattern RECORD_ID =
      java.util.regex.Pattern.compile(
          "mem-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

  /**
   * Declares the session data a task's session holds as structural (#460): its kind, its unsettled
   * rule, and the ids of its parent, children and context records. None of it is anyone's words, so
   * author erasure is not refused for it; a value of another shape still refuses.
   */
  static void registerStructuralKeys(com.integrallis.memory.core.WorkingMemorySessions sessions) {
    sessions.registerSessionData(KIND_KEY, value -> value.equals(OPEN) || value.equals(SETTLED));
    sessions.registerSessionData(
        ON_UNSETTLED_KEY,
        value ->
            java.util.Arrays.stream(TaskOptions.OnUnsettled.values())
                .anyMatch(rule -> rule.name().equals(value)));
    sessions.registerSessionData(PARENT_KEY, value -> TASK_ID.matcher(value).matches());
    sessions.registerSessionData(CHILDREN_KEY, value -> idList(value, TASK_ID));
    sessions.registerSessionData(CONTEXT_KEY, value -> idList(value, RECORD_ID));
  }

  private static boolean idList(String value, java.util.regex.Pattern id) {
    return value.isEmpty()
        || java.util.Arrays.stream(value.split(",", -1)).allMatch(one -> id.matcher(one).matches());
  }

  private final Memory memory;
  private final Principal who;
  private final MemoryScope owner;
  private final MemoryScope session;
  private final String id;
  private final Optional<String> parentId;
  private final TaskOptions.OnUnsettled onUnsettled;
  private final List<MemoryRecord> context;

  /** Children opened through this handle, so their reported outcomes count when this settles. */
  private final Map<String, TaskScope> children = new LinkedHashMap<>();

  private TaskOutcome reported;
  private TaskEvidence evidence;
  private String failure;
  private TaskResult result;

  private TaskScope(
      Memory memory,
      Principal who,
      MemoryScope owner,
      String id,
      Optional<String> parentId,
      TaskOptions.OnUnsettled onUnsettled,
      List<MemoryRecord> context) {
    this.memory = memory;
    this.who = who;
    this.owner = owner;
    this.session = owner.withSession(id);
    this.id = id;
    this.parentId = parentId;
    this.onUnsettled = onUnsettled;
    this.context = List.copyOf(context);
  }

  /** Opens a new task under {@code owner}, a scope with no session id; see Memory#openTask. */
  static TaskScope open(
      Memory memory,
      Principal who,
      MemoryScope owner,
      TaskOptions options,
      Optional<String> parentId) {
    Objects.requireNonNull(who, "who");
    Objects.requireNonNull(owner, "owner");
    Objects.requireNonNull(options, "options");
    if (owner.sessionId().isPresent()) {
      throw new IllegalArgumentException(
          "a task is its own session: open it on a scope without a session id, not session "
              + owner.sessionId().get());
    }
    var id = "task-" + UUID.randomUUID();
    var session = owner.withSession(id);
    memory.requireWritable(who, session, "open task");
    memory.secured().requireComponents(session, "task " + id);
    var recalled =
        options
            .contextQuery()
            .map(
                query ->
                    // A pure read (#128): opening a task must not move the rankings a sibling sees.
                    memory.recall(
                        who,
                        owner.segment(),
                        query,
                        options.contextLimit(),
                        MemoryFilter.any(),
                        false))
            .orElse(List.of());
    var now = memory.now();
    var stored =
        WorkingMemory.create(session, now)
            .withData(KIND_KEY, OPEN)
            .withData(ON_UNSETTLED_KEY, options.onUnsettled().name())
            .withData(
                CONTEXT_KEY, String.join(",", recalled.stream().map(MemoryRecord::id).toList()));
    if (parentId.isPresent()) {
      stored = stored.withData(PARENT_KEY, parentId.get());
    }
    memory.sessions().save(stored);
    return new TaskScope(memory, who, owner, id, parentId, options.onUnsettled(), recalled);
  }

  /**
   * A handle on an open task, rebuilt from its session: how REST, MCP and the CLI reach a task
   * across calls. Empty when no open task has that id.
   */
  static Optional<TaskScope> resume(Memory memory, Principal who, MemoryScope scope, String id) {
    Objects.requireNonNull(who, "who");
    Objects.requireNonNull(scope, "scope");
    Objects.requireNonNull(id, "id");
    var named = scope.withSession(id);
    memory.requireWritable(who, named, "resume task");
    var stored = memory.sessions().get(named, memory.now()).filter(TaskScope::isTask);
    if (stored.isEmpty()) {
      return Optional.empty();
    }
    var data = stored.get().data();
    // The scope the task was opened under, which carries its agent, whatever scope names it now.
    var opened = stored.get().scope();
    var owner = opened.agentId().map(opened.segment()::withAgent).orElse(opened.segment());
    var recalled = new ArrayList<MemoryRecord>();
    for (var contextId : ids(data.get(CONTEXT_KEY))) {
      memory.get(who, owner.segment(), contextId).ifPresent(recalled::add);
    }
    return Optional.of(
        new TaskScope(
            memory,
            who,
            owner,
            id,
            Optional.ofNullable(data.get(PARENT_KEY)),
            TaskOptions.OnUnsettled.parse(
                data.getOrDefault(ON_UNSETTLED_KEY, TaskOptions.OnUnsettled.DISCARD.name())),
            recalled));
  }

  static boolean isTask(WorkingMemory stored) {
    return OPEN.equals(stored.data().get(KIND_KEY));
  }

  private static List<String> ids(String joined) {
    if (joined == null || joined.isBlank()) {
      return List.of();
    }
    return Arrays.stream(joined.split(",")).filter(part -> !part.isBlank()).toList();
  }

  // ------------------------------------------------------------------ what a task is

  /** The task's id, which is also its working-memory session id. */
  public String id() {
    return id;
  }

  /** The task this one was opened under, when it is a child. */
  public Optional<String> parentId() {
    return parentId;
  }

  /** The task's working-memory session: the scope it was opened under, with the task id. */
  public MemoryScope scope() {
    return session;
  }

  /**
   * What was recalled for {@link TaskOptions#contextQuery()} when the task was opened, best first:
   * computed once and stable for the task, however long-term memory moves meanwhile. A handle
   * rebuilt by {@link Memory#task} reads the same memories back by id. Empty without a query.
   */
  public List<MemoryRecord> context() {
    return context;
  }

  /**
   * The task's state as stored, with the outcome this handle has reported if it has not settled
   * yet; see {@link Memory#taskStatus}. Empty once a settled task is older than {@link
   * #SETTLED_RETENTION}, or when its session expired unsettled.
   */
  public Optional<TaskStatus> status() {
    synchronized (memory.taskLock()) {
      return memory
          .taskStatus(who, owner, id)
          .map(
              status ->
                  status.state() == TaskStatus.State.OPEN && reported != null
                      ? status.withOutcome(reported)
                      : status);
    }
  }

  /**
   * The status a stored task session or settlement record describes. Its children are read without
   * their locks, so a child settling at this moment may be reported either way.
   */
  static TaskStatus statusOf(Memory memory, WorkingMemory stored, boolean open) {
    var data = stored.data();
    var id = stored.scope().sessionId().orElseThrow();
    var children = new ArrayList<TaskStatus.Child>();
    for (var childId : ids(data.get(CHILDREN_KEY))) {
      var child = stored.scope().withSession(childId);
      if (memory.sessions().get(child, memory.now()).filter(TaskScope::isTask).isPresent()) {
        children.add(new TaskStatus.Child(childId, TaskStatus.State.OPEN, Optional.empty()));
      } else {
        children.add(
            memory
                .sessions()
                .settled(child)
                .map(
                    record ->
                        new TaskStatus.Child(
                            childId,
                            TaskStatus.State.SETTLED,
                            Optional.ofNullable(record.data().get(OUTCOME_KEY))
                                .map(TaskOutcome::valueOf)))
                .orElseGet(
                    () ->
                        new TaskStatus.Child(childId, TaskStatus.State.UNKNOWN, Optional.empty())));
      }
    }
    if (open) {
      return new TaskStatus(
          id,
          Optional.ofNullable(data.get(PARENT_KEY)),
          TaskStatus.State.OPEN,
          stored.staged().size(),
          children,
          Optional.empty(),
          Optional.empty(),
          Optional.empty());
    }
    return new TaskStatus(
        id,
        Optional.ofNullable(data.get(PARENT_KEY)),
        TaskStatus.State.SETTLED,
        Integer.parseInt(data.getOrDefault(STAGED_KEY, "0")),
        children,
        Optional.ofNullable(data.get(OUTCOME_KEY)).map(TaskOutcome::valueOf),
        Optional.ofNullable(data.get(SETTLEMENT_KEY)).map(TaskResult.Settlement::valueOf),
        Optional.ofNullable(data.get(REASON_KEY)));
  }

  /** Whether a stored record is a settled task's. */
  static boolean isSettledTask(WorkingMemory stored) {
    return SETTLED.equals(stored.data().get(KIND_KEY));
  }

  /** What settling did; empty until {@link #close()} has run. */
  public Optional<TaskResult> result() {
    synchronized (memory.taskLock()) {
      return Optional.ofNullable(result);
    }
  }

  // ------------------------------------------------------------------ notes

  /** Stages a semantic note; see {@link #note(String, String)}. */
  public MemoryRecord note(String text) {
    return note(text, MemoryType.SEMANTIC.id());
  }

  /**
   * Stages a note in the task. It is not long-term memory until the task succeeds, and is
   * discarded, journalled, if it does not. Promotion's categorization applies when it is promoted:
   * an episodic note, or one carrying an {@code eventDate}, lands episodic, and anything else
   * semantic.
   *
   * @return the staged record
   * @throws IllegalStateException when the task has an outcome or has settled
   */
  public MemoryRecord note(String text, String typeId) {
    Objects.requireNonNull(text, "text");
    Objects.requireNonNull(typeId, "typeId");
    if (text.isBlank()) {
      throw new IllegalArgumentException("a note needs text");
    }
    if (memory.types().spec(typeId).isEmpty()) {
      throw new IllegalArgumentException(
          "unknown memory type '"
              + typeId
              + "'; known: "
              + memory.types().all().stream().map(spec -> spec.typeId()).toList());
    }
    return stage(
        MemoryRecord.create(
            "mem-" + UUID.randomUUID(), session, typeId, text, Map.of(), memory.now()));
  }

  /**
   * Stages a note built by the caller, keeping its id, type, content and metadata (a claim's {@code
   * subject} and {@code predicate}, say), placed in the task's session.
   */
  public MemoryRecord note(MemoryRecord record) {
    Objects.requireNonNull(record, "record");
    // Author erasure selects a note by its id (#460 review): one naming a stored record, or
    // another note of this task, would take that one with it.
    if (memory.engine().get(owner.segment(), record.id()).isPresent()
        || live()
            .map(held -> held.staged().stream().anyMatch(s -> s.id().equals(record.id())))
            .orElse(false)) {
      throw new IllegalArgumentException(
          "a note's id " + record.id() + " already names a stored record or another note");
    }
    return stage(
        MemoryRecord.create(
            record.id(),
            session,
            record.typeId(),
            record.content(),
            record.metadata(),
            memory.now()));
  }

  private MemoryRecord stage(MemoryRecord record) {
    synchronized (memory.taskLock()) {
      requireNoOutcome("note in");
      memory.requireWritable(who, session, "note in task");
      // Held as its writer's source is (#651 review): a note keeps its author's trust, whoever
      // reports the task's outcome.
      var held = memory.heldAsWriter(who, record);
      // Stamped with its writer (#460): promotion attributes it to them, and author erasure
      // selects it, whoever settles the task.
      memory
          .sessions()
          .stage(
              session,
              held,
              memory.now(),
              com.integrallis.memory.api.provenance.Authorship.of(who));
      return held;
    }
  }

  // ------------------------------------------------------------------ outcome

  /** Reports success under the agent's authority; see {@link #succeed(TaskEvidence)}. */
  public void succeed() {
    succeed(TaskEvidence.by(WriteAuthority.AGENT));
  }

  /**
   * Reports that the task succeeded. Nothing is written until {@link #close()}; the outcome is
   * reported once.
   *
   * @throws IllegalStateException when an outcome was already reported or the task has settled
   */
  public void succeed(TaskEvidence reportedBy) {
    Objects.requireNonNull(reportedBy, "reportedBy");
    synchronized (memory.taskLock()) {
      requireNoOutcome("report success for");
      this.reported = TaskOutcome.SUCCEEDED;
      this.evidence = reportedBy;
    }
  }

  /**
   * Reports that the task failed; its notes are discarded on {@link #close()}, each journalled with
   * {@code reason}.
   *
   * @throws IllegalStateException when an outcome was already reported or the task has settled
   */
  public void fail(String reason) {
    synchronized (memory.taskLock()) {
      requireNoOutcome("report failure for");
      this.reported = TaskOutcome.FAILED;
      this.failure = reason == null || reason.isBlank() ? "no reason given" : reason.strip();
    }
  }

  private void requireNoOutcome(String action) {
    if (result != null) {
      throw new IllegalStateException(
          "cannot " + action + " task " + id + ": it has settled (" + result.settlement() + ")");
    }
    if (reported != null) {
      throw new IllegalStateException(
          "cannot "
              + action
              + " task "
              + id
              + ": its outcome was already reported ("
              + reported
              + ")");
    }
  }

  // ------------------------------------------------------------------ nesting

  /** Opens a child task with the default options; see {@link #child(TaskOptions)}. */
  public TaskScope child() {
    return child(TaskOptions.defaults());
  }

  /**
   * Opens a task nested in this one. Its success moves its notes into this task's, to settle with
   * this task; its failure discards them. This task settles every open child before itself.
   *
   * @throws IllegalStateException when this task has an outcome, has settled, or is no longer live
   */
  public TaskScope child(TaskOptions options) {
    synchronized (memory.taskLock()) {
      requireNoOutcome("open a child of");
      var now = memory.now();
      live().orElseThrow(() -> notLiveException("open a child of"));
      var opened = open(memory, who, owner, options, Optional.of(id));
      // One step on the session (#305): a note staged meanwhile is kept, not overwritten.
      memory
          .sessions()
          .update(
              session,
              now,
              stored -> {
                var listed = new ArrayList<>(ids(stored.data().get(CHILDREN_KEY)));
                listed.add(opened.id());
                return stored.withData(CHILDREN_KEY, String.join(",", listed)).touched(now);
              })
          .orElseThrow(() -> notLiveException("open a child of"));
      children.put(opened.id(), opened);
      return opened;
    }
  }

  // ------------------------------------------------------------------ settlement

  /**
   * Settles the task, once: open children first, newest first; then this task's notes by its
   * outcome. Later calls do nothing. {@link #result()} reports what happened.
   */
  @Override
  public void close() {
    synchronized (memory.taskLock()) {
      if (result == null) {
        result = settle();
      }
    }
  }

  private Optional<WorkingMemory> live() {
    return memory.sessions().get(session, memory.now()).filter(TaskScope::isTask);
  }

  private IllegalStateException notLiveException(String action) {
    return new IllegalStateException(
        "cannot " + action + " task " + id + ": its session is no longer live");
  }

  private TaskResult settle() {
    var stored = live();
    if (stored.isEmpty()) {
      return notLive();
    }
    memory.requireWritable(who, session, "settle task");
    var childIds = new ArrayList<>(ids(stored.get().data().get(CHILDREN_KEY)));
    Collections.reverse(childIds);
    for (var childId : childIds) {
      var handle = children.get(childId);
      if (handle == null) {
        handle = resume(memory, who, owner, childId).orElse(null);
      }
      if (handle != null) {
        handle.close();
      }
    }
    // The commit is one step on the task's session, and its parent's when it merges (#305): the
    // staged notes it settles are exactly those it read, and a note arriving concurrently through
    // any path is either among them or refused because the session is gone, never dropped between
    // the promotion and the removal.
    var involved =
        parentId.isPresent()
            ? List.of(session, owner.withSession(parentId.get()))
            : List.of(session);
    return memory.sessions().serialized(involved, this::commit);
  }

  /**
   * Settles the notes, then keeps the settlement record a status reads, in the same step: a status
   * read waits on the session's lock, so it sees the task open or settled, never neither.
   */
  private TaskResult commit() {
    var before = live();
    var result = settleNotes();
    if (before.isPresent() && result.settlement() != TaskResult.Settlement.NOT_LIVE) {
      var record =
          WorkingMemory.create(before.get().scope(), memory.now())
              .withData(KIND_KEY, SETTLED)
              .withData(OUTCOME_KEY, result.outcome().name())
              .withData(SETTLEMENT_KEY, result.settlement().name())
              .withData(STAGED_KEY, Integer.toString(result.staged()))
              .withData(REASON_KEY, result.reason())
              .withData(CHILDREN_KEY, before.get().data().getOrDefault(CHILDREN_KEY, ""));
      if (parentId.isPresent()) {
        record = record.withData(PARENT_KEY, parentId.get());
      }
      // Its words (a failure reason) are the settling principal's (#460).
      memory
          .sessions()
          .recordSettled(
              record, SETTLED_RETENTION, com.integrallis.memory.api.provenance.Authorship.of(who));
    }
    return result;
  }

  private TaskResult settleNotes() {
    var stored = live();
    if (stored.isEmpty()) {
      return notLive();
    }
    var now = memory.now();
    var outcome = reported == null ? TaskOutcome.ABANDONED : reported;
    var notes = stored.get().staged().size();
    var promote =
        outcome == TaskOutcome.SUCCEEDED
            || (outcome == TaskOutcome.ABANDONED && onUnsettled == TaskOptions.OnUnsettled.PROMOTE);
    var authority = outcome == TaskOutcome.SUCCEEDED ? evidence.authority() : WriteAuthority.AGENT;
    var gate = memory.taskOutcomeGate();

    if (promote && parentId.isPresent()) {
      var parentSession = owner.withSession(parentId.get());
      if (memory.sessions().exists(parentSession, now)) {
        var moved = memory.sessions().moveStaged(session, parentSession, now);
        var detail =
            "child task "
                + id
                + " "
                + said(outcome)
                + ": merged "
                + moved
                + " staged into parent task "
                + parentId.get();
        journal(detail, authority, now);
        return new TaskResult(
            id,
            parentId,
            outcome,
            TaskResult.Settlement.MERGED_INTO_PARENT,
            notes,
            0,
            0,
            0,
            0,
            0,
            moved,
            0,
            Optional.of(authority),
            gate,
            false,
            detail,
            Optional.empty());
      }
      return discard(
          outcome,
          notes,
          Discard.ABANDONED,
          "task "
              + id
              + " "
              + said(outcome)
              + ", but its parent task "
              + parentId.get()
              + " is no longer live",
          false,
          gate,
          now);
    }

    if (promote) {
      var verified = outcome == TaskOutcome.SUCCEEDED && evidence.passesOutcomeGate();
      if (gate && !verified) {
        return discard(
            outcome,
            notes,
            Discard.UNVERIFIED,
            "task "
                + id
                + " "
                + said(outcome)
                + ", but the outcome gate refused it: a promotion needs a success reported by"
                + " VERIFIER or HOOK, and this one "
                + (outcome == TaskOutcome.SUCCEEDED
                    ? "was reported by " + authority
                    : "had no reported outcome"),
            true,
            gate,
            now);
      }
      var promotion = memory.promote(who, session, authority);
      // The staging area is empty now, so this removes the session without reporting a discard.
      memory.sessions().delete(session, now);
      var detail = promotedDetail(outcome, authority, notes, promotion, gate);
      journal(detail, authority, now);
      return new TaskResult(
          id,
          parentId,
          outcome,
          TaskResult.Settlement.PROMOTED,
          notes,
          promotion.written(),
          promotion.duplicates(),
          promotion.refused(),
          promotion.leftStanding(),
          promotion.queuedForReview(),
          0,
          0,
          Optional.of(authority),
          gate,
          false,
          detail,
          Optional.of(promotion));
    }

    return outcome == TaskOutcome.FAILED
        ? discard(
            outcome, notes, Discard.FAILED, "task " + id + " failed: " + failure, false, gate, now)
        : discard(
            outcome,
            notes,
            Discard.ABANDONED,
            "task " + id + " closed without an outcome",
            false,
            gate,
            now);
  }

  private TaskResult discard(
      TaskOutcome outcome,
      int notes,
      Discard reason,
      String why,
      boolean gateRefused,
      boolean gate,
      java.time.Instant now) {
    memory.sessions().delete(session, reason, why, now);
    var detail = why + ": discarded " + notes + " staged";
    var authority =
        outcome == TaskOutcome.SUCCEEDED
            ? Optional.of(evidence.authority())
            : Optional.<WriteAuthority>empty();
    journal(detail, authority.orElse(null), now);
    return new TaskResult(
        id,
        parentId,
        outcome,
        TaskResult.Settlement.DISCARDED,
        notes,
        0,
        0,
        0,
        0,
        0,
        0,
        notes,
        authority,
        gate,
        gateRefused,
        detail,
        Optional.empty());
  }

  private TaskResult notLive() {
    return new TaskResult(
        id,
        parentId,
        reported == null ? TaskOutcome.ABANDONED : reported,
        TaskResult.Settlement.NOT_LIVE,
        0,
        0,
        0,
        0,
        0,
        0,
        0,
        0,
        Optional.empty(),
        memory.taskOutcomeGate(),
        false,
        "the task's session is no longer live: it was settled through another handle or by its"
            + " parent, or it expired",
        Optional.empty());
  }

  private String promotedDetail(
      TaskOutcome outcome,
      WriteAuthority authority,
      int notes,
      PromotionResult promotion,
      boolean gate) {
    var detail = new StringBuilder("task ").append(id).append(' ');
    if (outcome == TaskOutcome.SUCCEEDED) {
      detail.append("succeeded, reported by ").append(authority);
    } else {
      detail
          .append("closed without an outcome, promoted as ")
          .append(authority)
          .append(" (onUnsettled PROMOTE)");
    }
    detail
        .append(": promoted ")
        .append(promotion.written())
        .append(" of ")
        .append(notes)
        .append(" staged (")
        .append(promotion.duplicates())
        .append(" duplicate, ")
        .append(promotion.refused())
        .append(" refused, ")
        .append(promotion.leftStanding())
        .append(" left standing, ")
        .append(promotion.queuedForReview())
        .append(" queued for review)");
    if (outcome == TaskOutcome.SUCCEEDED && !evidence.describe().isEmpty()) {
      detail.append("; declared evidence: ").append(evidence.describe());
    }
    if (gate) {
      detail.append("; outcome gate on");
    }
    return detail.toString();
  }

  private void journal(String detail, WriteAuthority authority, java.time.Instant now) {
    // The owner scope, not its segment: its agent component names the line's agent (#307).
    memory.engine().journalTaskSettled(owner, id, detail, authority, now);
  }

  private static String said(TaskOutcome outcome) {
    return switch (outcome) {
      case SUCCEEDED -> "succeeded";
      case FAILED -> "failed";
      case ABANDONED -> "closed without an outcome";
    };
  }
}
