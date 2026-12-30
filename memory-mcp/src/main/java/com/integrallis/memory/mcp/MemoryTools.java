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
package com.integrallis.memory.mcp;

import com.integrallis.memory.api.admission.AdmissionDecision;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.WorkingMemory;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.mcp.MemoryToolSpec.Parameter;
import com.integrallis.memory.security.SecuredMemoryStore;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * The memory system as agent-callable tools.
 *
 * <p>This is the surface an agent host consumes — the eight operations the reference system
 * exposed, plus the task verbs ({@code task_begin}, {@code task_note}, {@code task_end}, #292, and
 * the read-only {@code task_status}) over {@link com.integrallis.memory.facade.TaskScope}, all over
 * this library's secured facade. Every call carries a {@code userId} that becomes a {@link
 * Principal}, so tool calls are subject to exactly the access rules everything else is: a tool is
 * not a way around security, it is another caller.
 *
 * <p>Results are concise text rather than a serialization format, for three reasons: it is what
 * models read best, it keeps the module free of a JSON dependency, and it lets an error say what
 * went wrong in the same channel as a success. Tools never throw at the host — a denied or
 * malformed call answers with a message an agent can act on, because an exception crossing the tool
 * boundary tells the model nothing and often kills the turn.
 */
public final class MemoryTools {

  /**
   * The tools that read and write nothing: the one list every surface classifies a call by. A
   * read-only MCP server answers only these (#46 review), and memory-server's partition gate lets a
   * {@code READER} call them and admits none of them to a service's {@code ingest} (#459 S3). Every
   * other tool, catalog or host-bound, one added later included, is a write until it is listed
   * here.
   */
  public static final java.util.Set<String> READ_TOOLS =
      java.util.Set.of(
          "memory_search",
          "memory_source_search",
          "memory_get",
          "memory_context",
          "memory_expand",
          "working_memory_get",
          "task_status",
          "memory_types_list");

  private final Memory memory;
  private final String tenant;
  private final Clock clock;
  private final boolean touch;
  private final ToolCallers callers;

  public MemoryTools(Memory memory, String tenant) {
    this(memory, tenant, Clock.systemUTC());
  }

  public MemoryTools(Memory memory, String tenant, Clock clock) {
    this(memory, tenant, clock, ToolCallers.ASSERTED, true);
  }

  /**
   * A catalog whose calls act as {@code callers} says (#458 S1): {@link ToolCallers#ASSERTED} over
   * MCP stdio, the server's credential resolver on its HTTP route.
   */
  public MemoryTools(Memory memory, String tenant, Clock clock, ToolCallers callers) {
    this(memory, tenant, clock, callers, true);
  }

  private MemoryTools(
      Memory memory, String tenant, Clock clock, ToolCallers callers, boolean touch) {
    this.memory = Objects.requireNonNull(memory, "memory");
    this.tenant = requireText(tenant, "tenant");
    this.clock = Objects.requireNonNull(clock, "clock");
    this.callers = Objects.requireNonNull(callers, "callers");
    this.touch = touch;
  }

  /**
   * These tools with searches that record no read (#46 review): {@code memory_search} and {@code
   * memory_source_search} recall with {@code touch} false, so a read-only host writes nothing to
   * the store, not even the access-time write-back that recall otherwise makes. The callers stay
   * the same (#458 S1).
   */
  public MemoryTools withoutReadWriteBack() {
    return new MemoryTools(memory, tenant, clock, callers, false);
  }

  /**
   * The tenant a call of this catalog acts in: the configured one, unless the {@link ToolCallers}
   * bind the call to another (the server's credential resolver answers the credential's tenant).
   */
  public String tenant() {
    return callers.tenant(tenant);
  }

  /**
   * Every tool, in a stable order — hosts register these as-is. Each refuses an argument it does
   * not declare (#237): a tool answering as though an argument had applied when it was dropped
   * tells the agent something false about its memory.
   */
  public List<MemoryToolSpec> specs() {
    return catalog().stream().map(MemoryTools::declaredArgumentsOnly).toList();
  }

  private static MemoryToolSpec declaredArgumentsOnly(MemoryToolSpec spec) {
    var declared =
        spec.parameters().stream()
            .map(Parameter::name)
            .collect(java.util.stream.Collectors.toUnmodifiableSet());
    return new MemoryToolSpec(
        spec.name(),
        spec.description(),
        spec.parameters(),
        args -> {
          var unknown = new java.util.TreeSet<>(args.keySet());
          unknown.removeAll(declared);
          if (!unknown.isEmpty()) {
            return ToolAnswers.CANNOT
                + spec.name()
                + " does not take "
                + unknown
                + "; it takes "
                + new java.util.TreeSet<>(declared);
          }
          return spec.call(args);
        });
  }

  private List<MemoryToolSpec> catalog() {
    return List.of(
        new MemoryToolSpec(
            "memory_store",
            "Store information in long-term memory. Use this to remember facts, preferences,"
                + " decisions or events that should survive this conversation. Always use it when"
                + " the user asks you to remember something.",
            List.of(
                Parameter.required("text", "string", "The information to remember"),
                Parameter.required("userId", "string", "Who this memory is about"),
                Parameter.optional(
                    "memoryType",
                    "string",
                    "semantic (facts), episodic (events), procedural, entity, persona, toolbox,"
                        + " workflow. Defaults to semantic."),
                Parameter.optional("topics", "array", "Topic labels for later filtering"),
                Parameter.optional("sessionId", "string", "Conversation this came from"),
                Parameter.optional(
                    "agentId",
                    "string",
                    "The agent making the call, when an agent acts for the user (#83)"),
                Parameter.optional(
                    "readEpoch",
                    "string",
                    "For a memory worked out from earlier reads: the segment's erasure epoch when"
                        + " they were read (REST reads carry it as Memory-Erasure-Epoch). If the"
                        + " user's data was erased since, nothing is stored (#340).")),
            this::store),
        new MemoryToolSpec(
            "memory_search",
            "Search long-term memory for anything relevant to a question. Use this before"
                + " answering questions about the user, past decisions, or prior conversations —"
                + " what you remember may be older than this conversation.",
            List.of(
                Parameter.required("query", "string", "What to look for, in natural language"),
                Parameter.required("userId", "string", "Whose memories to search"),
                Parameter.optional("memoryType", "string", "Restrict to one memory type"),
                Parameter.optional("limit", "integer", "How many memories to return (default 5)"),
                Parameter.optional(
                    "agentId",
                    "string",
                    "The agent making the call, when an agent acts for the user (#83)"),
                Parameter.optional(
                    "explain",
                    "boolean",
                    "true ends each result with what each signal contributed to its rank: every"
                        + " ranking that placed it, then fusion, as rank and score (default"
                        + " false)")),
            this::search),
        new MemoryToolSpec(
            "memory_source_search",
            "Search the raw text that facts were extracted from (the source layer, #266), to"
                + " verify or supplement a remembered fact. Read-only. Source text is never"
                + " returned by memory_search; it is kept beside the facts and erased with them.",
            List.of(
                Parameter.required("query", "string", "What to look for, in natural language"),
                Parameter.required("userId", "string", "Whose sources to search"),
                Parameter.optional("limit", "integer", "How many sources to return (default 3)"),
                Parameter.optional(
                    "agentId",
                    "string",
                    "The agent making the call, when an agent acts for the user (#83)")),
            this::sourceSearch),
        new MemoryToolSpec(
            "memory_context",
            "Recall a bounded context using full records, current stored summaries, or pointers. The returned expansion window authorizes memory_expand only for issued records. Requires tiered context to be enabled.",
            List.of(
                Parameter.required("query", "string", "What to recall"),
                Parameter.required("userId", "string", "Whose memories to search"),
                Parameter.optional("agentId", "string", "The agent acting for the user"),
                Parameter.optional("limit", "integer", "Candidate count, 1..1000 (default 10)"),
                Parameter.optional(
                    "requiredIds", "array", "Recalled IDs that must fit at full size")),
            this::context),
        new MemoryToolSpec(
            "memory_expand",
            "Open full content for an ID issued in your current context window. Expired, replaced, unreadable, changed and unissued records all answer No such memory.",
            List.of(
                Parameter.required("userId", "string", "Whose memory to read"),
                Parameter.optional("agentId", "string", "The agent acting for the user"),
                Parameter.required("windowId", "string", "Expansion window from memory_context"),
                Parameter.required("memoryId", "string", "An ID issued in that window")),
            this::expand),
        new MemoryToolSpec(
            "memory_get",
            "Fetch one memory by its identifier, including memories that have been retired —"
                + " use this to inspect a specific memory a search surfaced earlier.",
            List.of(
                Parameter.required("memoryId", "string", "The memory's identifier"),
                Parameter.required("userId", "string", "Whose memory it is"),
                Parameter.optional(
                    "agentId",
                    "string",
                    "The agent making the call, when an agent acts for the user (#83)")),
            this::get),
        new MemoryToolSpec(
            "memory_delete",
            "Retire a memory so it stops surfacing in searches. The memory is not destroyed: its"
                + " history stays answerable as of earlier times, and the retirement records who"
                + " asked for it.",
            List.of(
                Parameter.required("memoryId", "string", "The memory to retire"),
                Parameter.required("userId", "string", "Whose memory it is"),
                Parameter.optional(
                    "agentId",
                    "string",
                    "The agent making the call, when an agent acts for the user (#83)")),
            this::delete),
        new MemoryToolSpec(
            "working_memory_add",
            "Append a message to the current conversation's working memory. Working memory is"
                + " short-lived scratch space; use memory_store for anything that should last.",
            List.of(
                Parameter.required("sessionId", "string", "The conversation identifier"),
                Parameter.required("userId", "string", "Who is talking"),
                Parameter.required("content", "string", "What was said"),
                Parameter.optional("role", "string", "user, assistant, system or tool"),
                Parameter.optional(
                    "agentId",
                    "string",
                    "The agent making the call, when an agent acts for the user (#83)")),
            this::workingAdd),
        new MemoryToolSpec(
            "working_memory_get",
            "Read back the current conversation's working memory.",
            List.of(
                Parameter.required("sessionId", "string", "The conversation identifier"),
                Parameter.required("userId", "string", "Whose session it is"),
                Parameter.optional(
                    "agentId",
                    "string",
                    "The agent making the call, when an agent acts for the user (#83)")),
            this::workingGet),
        new MemoryToolSpec(
            "working_memory_clear",
            "Discard the current conversation's working memory. Long-term memories are"
                + " unaffected.",
            List.of(
                Parameter.required("sessionId", "string", "The conversation identifier"),
                Parameter.required("userId", "string", "Whose session it is"),
                Parameter.optional(
                    "agentId",
                    "string",
                    "The agent making the call, when an agent acts for the user (#83)")),
            this::workingClear),
        new MemoryToolSpec(
            "task_begin",
            "Begin a task (a fix, a feature, an investigation) before working on it. Returns a"
                + " task id and what memory already holds that is relevant. Record what you learn"
                + " with task_note, and finish with task_end: notes become long-term memory only"
                + " if the task succeeds, and are discarded if it fails.",
            List.of(
                Parameter.required("userId", "string", "Whose memory the task works in"),
                Parameter.optional(
                    "contextQuery", "string", "What to recall for the task, once, now"),
                Parameter.optional(
                    "contextLimit", "integer", "How many memories to recall (default 10)"),
                Parameter.optional(
                    "parentTaskId",
                    "string",
                    "Begin a subtask of this open task: its notes join the parent's on success"),
                Parameter.optional(
                    "onUnsettled",
                    "string",
                    "discard (default) or promote: what task_end with no outcome does with the"
                        + " notes"),
                Parameter.optional(
                    "agentId",
                    "string",
                    "The agent making the call, when an agent acts for the user (#83)")),
            this::taskBegin),
        new MemoryToolSpec(
            "task_note",
            "Note something learned during a task. The note is staged in the task, not stored in"
                + " long-term memory: it is promoted only if task_end reports success.",
            List.of(
                Parameter.required("taskId", "string", "The task, from task_begin"),
                Parameter.required("userId", "string", "Whose memory the task works in"),
                Parameter.required("text", "string", "What was learned"),
                Parameter.optional(
                    "memoryType", "string", "semantic (default) or episodic, as promoted"),
                Parameter.optional(
                    "agentId",
                    "string",
                    "The agent making the call, when an agent acts for the user (#83)")),
            this::taskNote),
        new MemoryToolSpec(
            "task_end",
            "End a task with its outcome. succeeded promotes the task's notes into long-term"
                + " memory through the usual checks (duplicates, contradictions, policy); failed"
                + " discards them. Without an outcome, the task's onUnsettled rule applies.",
            List.of(
                Parameter.required("taskId", "string", "The task, from task_begin"),
                Parameter.required("userId", "string", "Whose memory the task works in"),
                Parameter.optional("outcome", "string", "succeeded or failed"),
                Parameter.optional("reason", "string", "Why it failed"),
                Parameter.optional(
                    "agentId",
                    "string",
                    "The agent making the call, when an agent acts for the user (#83)")),
            this::taskEnd),
        new MemoryToolSpec(
            "task_status",
            "Check a task without changing it: whether it is open or settled, how many notes it"
                + " holds, its subtasks, and how it ended. Use it before task_note or task_end when"
                + " unsure whether a task is still open.",
            List.of(
                Parameter.required("taskId", "string", "The task, from task_begin"),
                Parameter.required("userId", "string", "Whose memory the task works in"),
                Parameter.optional(
                    "agentId",
                    "string",
                    "The agent making the call, when an agent acts for the user (#83)")),
            this::taskStatus),
        new MemoryToolSpec(
            "memory_types_list",
            "List the memory types this server knows and what each is for.",
            List.of(),
            this::listTypes));
  }

  /** Looks a tool up by name — how a host dispatches an incoming call. */
  public java.util.Optional<MemoryToolSpec> tool(String name) {
    return specs().stream().filter(spec -> spec.name().equals(name)).findFirst();
  }

  // ------------------------------------------------------------------

  private String store(Map<String, Object> args) {
    return guarded(
        () -> {
          var userId = text(args, "userId", null);
          var scope = scopeOf(args);
          var metadata = new LinkedHashMap<String, String>();
          var topics = list(args, "topics");
          if (!topics.isEmpty()) {
            metadata.put("topics", String.join(",", topics));
          }
          var sessionId = text(args, "sessionId", "");
          if (!sessionId.isEmpty()) {
            metadata.put("sessionId", sessionId);
            // In the scope too, so an isolation policy requiring a session can be met (#232).
            scope = scope.withSession(sessionId);
          }
          var record =
              MemoryRecord.create(
                  "mem-" + UUID.randomUUID(),
                  scope,
                  knownType(text(args, "memoryType", "semantic")),
                  text(args, "text", null),
                  metadata,
                  clock.instant());
          // The MCP surface stamps its own authority (#22): a write here is the agent calling a
          // tool.
          var stamped =
              record.withMetadata(
                  com.integrallis.memory.api.provenance.WriteAuthority.KEY,
                  com.integrallis.memory.api.provenance.WriteAuthority.AGENT_TOOL.name());
          var readEpoch = text(args, "readEpoch", "").trim();
          AdmissionDecision decision;
          try {
            // A client derivation (#340): refused when the segment was erased since it was read.
            decision =
                readEpoch.isEmpty()
                    ? memory.remember(principal(args), stamped)
                    : memory.remember(principal(args), stamped, Long.parseLong(readEpoch));
          } catch (com.integrallis.memory.core.MemoryStore.StaleErasureEpochException erased) {
            return ToolAnswers.NOT_STORED
                + "the user's memory was erased after it was read (erasure epoch "
                + readEpoch
                + "); nothing worked out from the erased data is kept. Read again and retry.";
          }
          return switch (decision) {
            case AdmissionDecision.Admitted admitted ->
                "Stored memory " + admitted.candidate().id();
            case AdmissionDecision.ExactDuplicate duplicate ->
                "Already remembered — this is identical to memory " + duplicate.existingId();
            case AdmissionDecision.NearDuplicate near ->
                "Stored memory "
                    + near.candidate().id()
                    + " (very similar to existing memory "
                    + near.existingId()
                    + ")";
            // Said plainly to the agent, because it is the one outcome where what it just wrote
            // is NOT what the system now believes. Reporting this as an ordinary store would let
            // an agent carry on as though it had corrected the record.
            case AdmissionDecision.ContradictsUntrusted unseated ->
                "Stored memory "
                    + unseated.candidate().id()
                    + " — it contradicts memory "
                    + unseated.unseatedId()
                    + ", which still stands: this claim is "
                    + unseated.candidateTrust()
                    + " and that one is "
                    + unseated.incumbentTrust()
                    + ". Both are readable; the earlier belief was not replaced.";
            case AdmissionDecision.Contradicts contradicts ->
                "Stored memory "
                    + contradicts.candidate().id()
                    + " — it contradicts memory "
                    + contradicts.invalidatedId()
                    + ", which has been retired as no longer true";
            // Like the untrusted case, said plainly: the agent's write did not move the belief
            // (#22).
            case AdmissionDecision.SupersessionDenied denied ->
                "Stored memory "
                    + denied.candidate().id()
                    + " — it contradicts memory "
                    + denied.unseatedId()
                    + ", which still stands: this scope does not let "
                    + denied.deniedAuthority()
                    + " writes replace an existing memory. Both are readable.";
            case AdmissionDecision.RoleOutranked held ->
                "Stored memory "
                    + held.candidate().id()
                    + " for review; lower-role author did not supersede "
                    + held.incumbentId()
                    + ". The incumbent still stands.";
            // #269 speaker-precedence: the assistant's claim did not override the user's.
            case AdmissionDecision.SpeakerPrecedenceHeld held ->
                "Stored memory "
                    + held.candidate().id()
                    + " — it contradicts memory "
                    + held.unseatedId()
                    + ", which still stands: an assistant claim does not override a user claim."
                    + " Both are readable; the contradiction is held for review.";
            case AdmissionDecision.PossibleUpdate pu ->
                "Stored memory "
                    + pu.candidate().id()
                    + " as a possible update to memory "
                    + pu.incumbentId()
                    + " (similarity "
                    + String.format("%.2f", pu.similarity())
                    + "): "
                    + pu.reason()
                    + ". Both are readable.";
            case AdmissionDecision.Refused refused -> ToolAnswers.NOT_STORED + refused.reason();
          };
        });
  }

  /** The source layer, read by naming its type: recall hides it from every other search. */
  private String sourceSearch(Map<String, Object> args) {
    return guarded(
        () -> {
          var userId = text(args, "userId", null);
          var limit = Math.max(1, integer(args, "limit", 3));
          var filter =
              com.integrallis.memory.api.query.MemoryFilter.any()
                  .withTypeIds(com.integrallis.memory.api.model.SourceLayer.TYPE_ID);
          var results =
              memory.recall(
                  principal(args),
                  MemoryScope.of(tenant(), userId),
                  text(args, "query", null),
                  limit,
                  filter,
                  touch);
          if (results.isEmpty()) {
            return "No sources found.";
          }
          var out = new StringBuilder("Found ").append(results.size()).append(" sources:\n");
          for (var record : results) {
            out.append("- (id ")
                .append(record.id())
                .append(") ")
                .append(record.content())
                .append('\n');
          }
          return out.toString().stripTrailing();
        });
  }

  private String search(Map<String, Object> args) {
    return guarded(
        () -> {
          var userId = text(args, "userId", null);
          var limit = integer(args, "limit", 5);
          // The type narrows retrieval, as on REST (#236): trimming an unfiltered top-k answers a
          // typed search with whatever of that type out-ranked everything else, often nothing.
          // A type's retrieveNum bounds its page on every path, as REST applies it.
          var filter = com.integrallis.memory.api.query.MemoryFilter.any();
          var type = text(args, "memoryType", "");
          if (!type.isEmpty()) {
            filter = filter.withTypeIds(knownType(type));
            var retrieveNum =
                memory.types().spec(type).flatMap(spec -> spec.policy().retrieveNum());
            if (retrieveNum.isPresent()) {
              limit = retrieveNum.get();
            }
          }
          // #71: explain records what each signal contributed, for the results served only.
          var trace = bool(args, "explain") ? new com.integrallis.memory.core.RecallTrace() : null;
          var results =
              trace == null
                  ? memory.recall(
                      principal(args),
                      MemoryScope.of(tenant(), userId),
                      text(args, "query", null),
                      Math.max(1, limit),
                      filter,
                      touch)
                  : memory.recall(
                      principal(args),
                      MemoryScope.of(tenant(), userId),
                      text(args, "query", null),
                      Math.max(1, limit),
                      filter,
                      touch,
                      trace);
          if (results.isEmpty()) {
            return "No memories found.";
          }
          // #520: a current record recall appended is not a ranked result. It is counted apart,
          // so the count stays within the limit, and named for what it is: the current version of
          // a historical record, or the current version of a derived record's retired source (a
          // corrected source). Each line is annotated as the packed context annotates it.
          var corrected =
              results.stream()
                  .filter(
                      com.integrallis.memory.core.packing.ContextAssembler::appendedCorrectedSource)
                  .count();
          var versions =
              results.stream()
                      .filter(
                          com.integrallis.memory.core.packing.ContextAssembler
                              ::appendedCurrentVersion)
                      .count()
                  - corrected;
          var out =
              new StringBuilder("Found ")
                  .append(results.size() - versions - corrected)
                  .append(" memories");
          var appendedParts = new ArrayList<String>();
          if (versions > 0) {
            appendedParts.add(counted(versions, "current version", "current versions"));
          }
          if (corrected > 0) {
            appendedParts.add(counted(corrected, "corrected source", "corrected sources"));
          }
          if (!appendedParts.isEmpty()) {
            out.append(", and ").append(String.join(" and ", appendedParts)).append(" appended");
          }
          out.append(":\n");
          for (var record : results) {
            out.append("- [")
                .append(record.typeId())
                .append("] ")
                .append(record.content())
                .append(" (id ")
                .append(record.id())
                .append(")")
                .append(provenance(record))
                .append(
                    com.integrallis.memory.core.packing.ContextAssembler.currentVersionNote(
                        record));
            if (trace != null) {
              out.append(" explain ").append(json(trace.explanation(record.id())));
            }
            out.append('\n');
          }
          return out.toString().stripTrailing();
        });
  }

  private String get(Map<String, Object> args) {
    return guarded(
        () -> {
          var userId = text(args, "userId", null);
          var found =
              memory.get(
                  principal(args), MemoryScope.of(tenant(), userId), text(args, "memoryId", null));
          if (found.isEmpty()) {
            return "No such memory.";
          }
          return renderRead(found.get());
        });
  }

  private String context(Map<String, Object> args) {
    return guarded(
        () -> {
          if (!memory.contextTiers().enabled())
            throw new IllegalArgumentException("tiered context is disabled");
          var who = principal(args);
          var scope = scopeOf(args);
          var limit = integer(args, "limit", 10);
          if (limit < 1 || limit > 1000)
            throw new IllegalArgumentException("limit must be 1..1000");
          var required = list(args, "requiredIds");
          if (required.size() > 1000)
            throw new IllegalArgumentException("at most 1000 required IDs");
          var ranked =
              memory.recall(
                  who,
                  scope,
                  text(args, "query", null),
                  limit,
                  com.integrallis.memory.api.query.MemoryFilter.any(),
                  touch);
          return memory
              .tieredContext(who, scope, ranked, new java.util.HashSet<>(required))
              .context()
              .text();
        });
  }

  private String expand(Map<String, Object> args) {
    return guarded(
        () ->
            memory
                .expandContext(
                    principal(args),
                    scopeOf(args),
                    text(args, "windowId", null),
                    text(args, "memoryId", null))
                .map(this::renderRead)
                .orElse("No such memory."));
  }

  private String renderRead(MemoryRecord record) {
    var now = clock.instant();
    var retired = !record.validity().isValidAt(now);
    // Under exclude-stale a recall leaves this memory out; read by id it is served, and
    // marked as the REST read by id marks it (#58, #612).
    var stale =
        !retired
            && memory.engine().excludeStale()
            && com.integrallis.memory.api.temporal.StaleAfter.isStaleAt(record.metadata(), now);
    return "["
        + record.typeId()
        + "] "
        + record.content()
        + (retired ? " (retired — no longer current)" : "")
        + (stale
            ? " (stale: its staleAfter "
                + com.integrallis.memory.api.temporal.StaleAfter.declared(record.metadata())
                    .orElse("")
                + " has passed)"
            : "")
        + provenance(record)
        + "\nrecorded "
        + record.validity().recordedAt();
  }

  private String delete(Map<String, Object> args) {
    return guarded(
        () -> {
          var userId = text(args, "userId", null);
          var id = text(args, "memoryId", null);
          var retired =
              memory.invalidate(
                  principal(args),
                  MemoryScope.of(tenant(), userId),
                  id,
                  InvalidationReason.RETRACTED);
          return retired
              ? "Retired memory " + id + " — it will no longer surface in searches."
              : "No such memory.";
        });
  }

  private String workingAdd(Map<String, Object> args) {
    return guarded(
        () -> {
          var named = text(args, "role", "user");
          var role =
              switch (named.toLowerCase(Locale.ROOT)) {
                case "user" -> MemoryMessage.Role.USER;
                case "assistant" -> MemoryMessage.Role.ASSISTANT;
                case "system" -> MemoryMessage.Role.SYSTEM;
                case "tool" -> MemoryMessage.Role.TOOL;
                // Refused, not recorded as the user's (#237): a turn attributed to the wrong
                // speaker is what extraction and promotion then read.
                default ->
                    throw new IllegalArgumentException(
                        "role must be user, assistant, system or tool, not '" + named + "'");
              };
          memory.append(
              principal(args),
              session(args),
              MemoryMessage.of(role, text(args, "content", null), clock.instant()));
          return "Added to working memory.";
        });
  }

  private String workingGet(Map<String, Object> args) {
    return guarded(
        () -> {
          var found = memory.session(principal(args), session(args));
          // The conversation an agent reads back: a turn whose model call failed (#296) is a
          // question nobody answered, and is not handed back as context.
          var turns = found.map(WorkingMemory::contextMessages).orElse(List.of());
          if (turns.isEmpty()) {
            return "Working memory is empty.";
          }
          var out = new StringBuilder();
          for (var message : turns) {
            out.append(message.role()).append(": ").append(message.content()).append('\n');
          }
          return out.toString().stripTrailing();
        });
  }

  private String workingClear(Map<String, Object> args) {
    return guarded(
        () -> {
          var scope = session(args);
          var who = principal(args);
          var existing = memory.session(who, scope);
          if (existing.isEmpty()) {
            return "Working memory was already empty.";
          }
          memory.clearSession(who, scope);
          return "Cleared working memory.";
        });
  }

  private String taskBegin(Map<String, Object> args) {
    return guarded(
        () -> {
          var options = com.integrallis.memory.facade.TaskOptions.defaults();
          var query = text(args, "contextQuery", "");
          if (!query.isEmpty()) {
            options =
                options.withContext(
                    query,
                    integer(
                        args,
                        "contextLimit",
                        com.integrallis.memory.facade.TaskOptions.DEFAULT_CONTEXT_LIMIT));
          }
          var rule = text(args, "onUnsettled", "");
          if (!rule.isEmpty()) {
            options =
                options.withOnUnsettled(
                    com.integrallis.memory.facade.TaskOptions.OnUnsettled.parse(rule));
          }
          var parentId = text(args, "parentTaskId", "");
          var task =
              parentId.isEmpty()
                  ? memory.openTask(principal(args), scopeOf(args), options)
                  : openTask(args, parentId).child(options);
          var out = new StringBuilder("Began task ").append(task.id());
          task.parentId().ifPresent(parent -> out.append(" under task ").append(parent));
          out.append(
              ". Notes added with task_note stay out of long-term memory until task_end reports"
                  + " success.");
          if (!task.context().isEmpty()) {
            out.append("\nRelevant memories:");
            for (var record : task.context()) {
              out.append("\n- [")
                  .append(record.typeId())
                  .append("] ")
                  .append(record.content())
                  .append(" (id ")
                  .append(record.id())
                  .append(")")
                  .append(provenance(record));
            }
          }
          return out.toString();
        });
  }

  private String taskNote(Map<String, Object> args) {
    return guarded(
        () -> {
          var task = openTask(args, text(args, "taskId", null));
          var noted =
              task.note(text(args, "text", null), knownType(text(args, "memoryType", "semantic")));
          return "Noted in task "
              + task.id()
              + " as "
              + noted.id()
              + ". It is staged, not long-term memory, until the task succeeds.";
        });
  }

  private String taskEnd(Map<String, Object> args) {
    return guarded(
        () -> {
          var outcome = text(args, "outcome", "").toLowerCase(Locale.ROOT);
          if (!outcome.isEmpty() && !outcome.equals("succeeded") && !outcome.equals("failed")) {
            // Refused rather than read as no outcome (#237): settling a task the agent meant to
            // pass as abandoned would discard what it learned.
            throw new IllegalArgumentException(
                "outcome must be succeeded or failed, or left out, not '" + outcome + "'");
          }
          var task = openTask(args, text(args, "taskId", null));
          if (outcome.equals("succeeded")) {
            // The MCP surface stamps its own authority (#22): a success reported here is the
            // agent's own word, whatever the agent says, so the outcome gate never passes on it.
            task.succeed(
                com.integrallis.memory.facade.TaskEvidence.by(
                    com.integrallis.memory.api.provenance.WriteAuthority.AGENT_TOOL));
          } else if (outcome.equals("failed")) {
            task.fail(text(args, "reason", "no reason given"));
          }
          task.close();
          var result = task.result().orElseThrow();
          return "Task "
              + result.taskId()
              + ": "
              + result.settlement()
              + ", staged "
              + result.staged()
              + ". "
              + result.reason();
        });
  }

  private String taskStatus(Map<String, Object> args) {
    return guarded(
        () -> {
          var id = text(args, "taskId", null);
          var status =
              memory
                  .taskStatus(principal(args), scopeOf(args), id)
                  .orElseThrow(
                      () -> new IllegalArgumentException("no task " + id + " for this user"));
          var out =
              new StringBuilder("Task ")
                  .append(status.taskId())
                  .append(": ")
                  .append(status.state())
                  .append(", staged ")
                  .append(status.staged());
          status.parentTaskId().ifPresent(parent -> out.append(", under task ").append(parent));
          status.outcome().ifPresent(outcome -> out.append(", outcome ").append(outcome));
          status.settlement().ifPresent(settled -> out.append(", ").append(settled));
          out.append('.');
          status.reason().ifPresent(reason -> out.append(' ').append(reason));
          for (var child : status.children()) {
            out.append("\n- subtask ").append(child.taskId()).append(": ").append(child.state());
            child.outcome().ifPresent(outcome -> out.append(", ").append(outcome));
          }
          return out.toString();
        });
  }

  /**
   * The open task the call names, as the caller; refused in the tool channel when there is none.
   */
  private com.integrallis.memory.facade.TaskScope openTask(Map<String, Object> args, String id) {
    return memory
        .task(principal(args), scopeOf(args), id)
        .orElseThrow(() -> new IllegalArgumentException("no open task " + id + " for this user"));
  }

  private String listTypes(Map<String, Object> args) {
    return guarded(
        () -> {
          var out = new StringBuilder("Memory types:\n");
          for (var spec : memory.types().all()) {
            out.append("- ").append(spec.typeId()).append(": ").append(spec.displayName());
            if (spec.ttl().defaultTtl().isPresent()) {
              out.append(" (expires after ").append(spec.ttl().defaultTtl().get()).append(')');
            }
            out.append('\n');
          }
          return out.toString().stripTrailing();
        });
  }

  // ------------------------------------------------------------------

  /**
   * Runs a tool body, turning every failure into text the agent can act on. An exception crossing
   * the tool boundary tells a model nothing and usually ends the turn; a sentence tells it what to
   * do differently.
   */
  private static String guarded(java.util.function.Supplier<String> body) {
    try {
      return body.get();
    } catch (SecuredMemoryStore.AccessDeniedException denied) {
      // Worded as every host words it (#702): the message names the principal and the scope.
      return ToolAnswers.ofFailure(denied);
    } catch (SecuredMemoryStore.ReadOnlyAttachmentException readOnly) {
      // The session's attachment to this scope is read-only (#23): said as a refusal the agent can
      // act on, not an exception that ends its turn, in the fixed words of #702.
      return ToolAnswers.ofFailure(readOnly);
    } catch (IllegalArgumentException invalid) {
      // The caller's input refused, in the rule every host uses (#702): its message, or the
      // generic failure when it has none.
      return ToolAnswers.ofFailure(invalid);
    } catch (IllegalStateException refused) {
      // A state the catalog refuses (a claim limit, a widened attachment) says why in its message;
      // one without a message is the generic failure, never "Cannot do that: null" (#702).
      return refused.getMessage() == null
          ? ToolAnswers.ofFailure(refused)
          : ToolAnswers.CANNOT + refused.getMessage();
    }
  }

  /**
   * {@code n} with the word for one or for several (#520): "1 current version", "2 current
   * versions".
   */
  private static String counted(long n, String one, String several) {
    return n + " " + (n == 1 ? one : several);
  }

  /**
   * How an agent tells a computed value from an opinion (#59): an attested memory is marked with
   * its computation and, when a validator ran on recall, the outcome; an asserted one carries no
   * mark, so every existing line reads as it did.
   */
  private static String provenance(MemoryRecord record) {
    var attestation = com.integrallis.memory.api.provenance.Attestation.of(record.metadata());
    if (attestation.isEmpty()) {
      return "";
    }
    var a = attestation.get();
    var what = a.computation().isEmpty() ? "a computation" : a.computation();
    var on = a.runtime().isEmpty() ? "" : " on " + a.runtime();
    var checked =
        record.metadata().get(com.integrallis.memory.api.provenance.Validation.STATUS_KEY);
    return " [attested: "
        + what
        + on
        + (checked == null ? ", not re-run" : ", re-run " + checked.toLowerCase(Locale.ROOT))
        + "]";
  }

  /**
   * The user, or the agent acting for them when the call names one (#83); who that is, is the
   * {@link ToolCallers}' answer (#458 S1).
   */
  private Principal principal(Map<String, Object> args) {
    return callers.principal(tenant(), text(args, "userId", null), text(args, "agentId", ""));
  }

  /** The user's segment, narrowed to the calling agent when the call names one (#83). */
  private MemoryScope scopeOf(Map<String, Object> args) {
    var scope = MemoryScope.of(tenant(), text(args, "userId", null));
    var agentId = callers.agent(text(args, "agentId", ""));
    return agentId == null || agentId.isEmpty() ? scope : scope.withAgent(agentId);
  }

  private MemoryScope session(Map<String, Object> args) {
    return scopeOf(args).withSession(text(args, "sessionId", null));
  }

  private static String text(Map<String, Object> args, String key, String fallback) {
    var value = args.get(key);
    if (value == null || String.valueOf(value).isBlank()) {
      if (fallback == null) {
        throw new IllegalArgumentException(key + " is required");
      }
      return fallback;
    }
    return String.valueOf(value);
  }

  /**
   * An optional boolean argument: absent is false; true or "true" is true; anything else refused.
   */
  private static boolean bool(Map<String, Object> args, String key) {
    var value = args.get(key);
    if (value == null) {
      return false;
    }
    if (value instanceof Boolean flag) {
      return flag;
    }
    return switch (String.valueOf(value).trim().toLowerCase(java.util.Locale.ROOT)) {
      case "true" -> true;
      case "false", "" -> false;
      default ->
          throw new IllegalArgumentException(key + " must be true or false, not '" + value + "'");
    };
  }

  /**
   * An explanation as compact JSON, written here because this module carries no serialization
   * library: maps, strings and numbers are all an explanation holds.
   */
  private static String json(Object value) {
    if (value instanceof Map<?, ?> map) {
      var out = new StringBuilder("{");
      var first = true;
      for (var entry : map.entrySet()) {
        out.append(first ? "" : ",").append(json(String.valueOf(entry.getKey()))).append(':');
        out.append(json(entry.getValue()));
        first = false;
      }
      return out.append('}').toString();
    }
    if (value instanceof Number) {
      return String.valueOf(value);
    }
    var text = String.valueOf(value);
    var out = new StringBuilder("\"");
    for (var c : text.toCharArray()) {
      switch (c) {
        case '"' -> out.append("\\\"");
        case '\\' -> out.append("\\\\");
        case '\n' -> out.append("\\n");
        default -> {
          if (c < 0x20) {
            out.append(String.format(java.util.Locale.ROOT, "\\u%04x", (int) c));
          } else {
            out.append(c);
          }
        }
      }
    }
    return out.append('"').toString();
  }

  private static int integer(Map<String, Object> args, String key, int fallback) {
    var value = args.get(key);
    if (value == null) {
      return fallback;
    }
    if (value instanceof Number number) {
      return number.intValue();
    }
    try {
      return Integer.parseInt(String.valueOf(value).trim());
    } catch (NumberFormatException e) {
      // Refused rather than replaced by the default (#237).
      throw new IllegalArgumentException(key + " must be an integer, not '" + value + "'", e);
    }
  }

  /** The type, when this memory knows it; refused otherwise, as REST and the CLI refuse it. */
  private String knownType(String typeId) {
    if (memory.types().spec(typeId).isEmpty()) {
      throw new IllegalArgumentException(
          "unknown memoryType '"
              + typeId
              + "'; known: "
              + memory.types().all().stream().map(spec -> spec.typeId()).toList());
    }
    return typeId;
  }

  private static List<String> list(Map<String, Object> args, String key) {
    var value = args.get(key);
    if (value == null) {
      return List.of();
    }
    if (value instanceof List<?> values) {
      var out = new ArrayList<String>(values.size());
      values.forEach(item -> out.add(String.valueOf(item)));
      return List.copyOf(out);
    }
    return List.of(String.valueOf(value).split(","));
  }

  private static String requireText(String value, String what) {
    Objects.requireNonNull(value, what);
    if (value.isBlank()) {
      throw new IllegalArgumentException(what + " must not be blank");
    }
    return value;
  }
}
