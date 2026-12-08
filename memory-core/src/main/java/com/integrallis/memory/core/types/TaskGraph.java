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
package com.integrallis.memory.core.types;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.core.types.AgentTypes.Problem;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * The task board of a scope (#40): {@code task} records, their dependency edges, and the readiness
 * query over them.
 *
 * <p><b>Vocabulary.</b> A task's content is its description. Its metadata may carry:
 *
 * <ul>
 *   <li>{@value #TASK_ID_KEY} — the key the task is known by. Absent, it is the record's id with
 *       any write-path reading suffix removed, so a task created as a file keeps its key when
 *       edited.
 *   <li>{@value #PROGRESS_KEY} — {@code open}, {@code in-progress} or {@code done}; absent means
 *       {@code open}. Any other value is a {@link Problem}. A task with no progress whose {@value
 *       #LEGACY_PROGRESS_KEY} holds one of those values (stored before the key existed) is read by
 *       that value; one whose status is an authored lifecycle ({@code draft}, {@code stable},
 *       {@code deprecated}) is {@code open}; any other status is a {@link Problem}.
 *   <li>{@value #BLOCKED_BY_KEY} — comma-separated keys of the tasks this one waits for.
 *   <li>{@value #BLOCKS_KEY} — comma-separated keys of the tasks that wait for this one; the same
 *       edge written from the other end, so either writer can record it.
 * </ul>
 *
 * <p><b>Readiness.</b> {@link #ready()} is the frontier of the dependency graph: tasks whose status
 * is {@code open} and whose every blocker is {@code done}. A blocker that is open, in progress,
 * unreadable, held by two current records, or held by none at all counts as unfinished — readiness
 * is a claim that nothing stands in the way, and an unknown blocker is not known to be out of the
 * way. Only direct blockers are consulted: an unfinished blocker is unfinished whatever it waits
 * for itself, so there is no walk, and a dependency cycle cannot make the query loop. Cycles are
 * found separately and reported, because a cycle is a board on which those tasks can never become
 * ready.
 *
 * <p><b>Status changes are supersessions.</b> Marking a task done writes a new reading and closes
 * the old one, exactly like any other edit, so the board as of last week is the board as it was
 * last week. Edges name task keys, never record ids, which is why they survive the change.
 */
public final class TaskGraph {

  /** Metadata key holding the key a task is known by. */
  public static final String TASK_ID_KEY = "taskId";

  /**
   * Metadata key holding a task's progress (#614 item 2): {@code open}, {@code in-progress} or
   * {@code done}. Its own key, apart from the authored lifecycle's {@code status} (#58), which a
   * task may also carry. The one place the name is spelt.
   */
  public static final String PROGRESS_KEY = "progress";

  /**
   * The key task progress was kept under before {@link #PROGRESS_KEY} (#614 item 2), shared with
   * the authored lifecycle. For one release a progress value under it is accepted on input and
   * moved to {@link #PROGRESS_KEY} at admission. Stored tasks are not rewritten (owner decision on
   * #660): a task stored before the key keeps its progress here, and {@link #progressOf}, the one
   * place progress is read, maps it.
   */
  public static final String LEGACY_PROGRESS_KEY = "status";

  /** Metadata key listing the tasks this one blocks. */
  public static final String BLOCKS_KEY = "blocks";

  /** Metadata key listing the tasks this one is blocked by. */
  public static final String BLOCKED_BY_KEY = "blockedBy";

  /** Where a task stands. */
  public enum Status {
    /** Not started; ready once nothing blocks it. */
    OPEN("open"),
    /** Someone is on it: not ready, and still unfinished for anything it blocks. */
    IN_PROGRESS("in-progress"),
    /** Finished: no longer blocks anything. */
    DONE("done");

    private final String declared;

    Status(String declared) {
      this.declared = declared;
    }

    /** The value as it is written into metadata. */
    public String declared() {
      return declared;
    }

    /** The progress {@code value} names, {@link #OPEN} for none; empty when it names none. */
    public static Optional<Status> parse(String value) {
      if (value == null || value.isBlank()) {
        return Optional.of(OPEN);
      }
      var wanted = value.strip().toLowerCase(Locale.ROOT);
      for (var status : values()) {
        if (status.declared.equals(wanted)) {
          return Optional.of(status);
        }
      }
      return Optional.empty();
    }
  }

  /**
   * One task on the board.
   *
   * @param taskId the key the task is known by
   * @param status where it stands
   * @param record the reading believed at the instant the board was assembled
   */
  public record Task(String taskId, Status status, MemoryRecord record) {
    public Task {
      Objects.requireNonNull(taskId, "taskId");
      Objects.requireNonNull(status, "status");
      Objects.requireNonNull(record, "record");
    }

    /** The task's description: its record's content. */
    public String description() {
      return record.content();
    }
  }

  private final Map<String, Task> tasks;
  private final Map<String, Set<String>> blockers;
  private final List<Problem> problems;

  private TaskGraph(
      Map<String, Task> tasks, Map<String, Set<String>> blockers, List<Problem> problems) {
    this.tasks = tasks;
    this.blockers = blockers;
    this.problems = problems;
  }

  /**
   * A task's progress as its metadata gives it (#614 item 2): {@link #PROGRESS_KEY} when present;
   * otherwise a progress value under {@link #LEGACY_PROGRESS_KEY}, or {@code open} when that is
   * absent or an authored lifecycle. Empty when neither names a progress the board reads.
   */
  public static Optional<Status> progressOf(java.util.Map<String, String> metadata) {
    var declared = metadata.get(PROGRESS_KEY);
    if (declared != null) {
      return Status.parse(declared);
    }
    var legacy = metadata.get(LEGACY_PROGRESS_KEY);
    var asProgress = Status.parse(legacy);
    if (asProgress.isPresent()) {
      return asProgress;
    }
    return com.integrallis.memory.api.model.AuthoredStatus.parse(legacy).isPresent()
        ? Optional.of(Status.OPEN)
        : Optional.empty();
  }

  /** The board of the {@code task} records among {@code records} believed at {@code believedAt}. */
  public static TaskGraph of(Collection<MemoryRecord> records, Instant believedAt) {
    var believed = AgentTypes.believed(records, AgentTypes.TASK, believedAt);
    var problems = new ArrayList<Problem>();
    var byKey = new TreeMap<String, List<MemoryRecord>>();
    var parsed = new HashMap<String, Status>();
    for (var record : believed) {
      var key = AgentTypes.stableKey(record, TASK_ID_KEY);
      byKey.computeIfAbsent(key, k -> new ArrayList<>()).add(record);
      var status = progressOf(record.metadata());
      if (status.isEmpty()) {
        var declared = record.metadata().get(PROGRESS_KEY);
        problems.add(
            new Problem(
                record.id(),
                "task "
                    + key
                    + " has "
                    + (declared != null ? "progress" : "status")
                    + " '"
                    + (declared != null ? declared : record.metadata().get(LEGACY_PROGRESS_KEY))
                    + "'; expected one of open, in-progress, done. It is left off the board and"
                    + " counts as unfinished for anything it blocks"));
      } else {
        parsed.put(record.id(), status.get());
      }
    }

    var tasks = new TreeMap<String, Task>();
    byKey.forEach(
        (key, held) -> {
          if (held.size() > 1) {
            problems.add(
                new Problem(
                    key,
                    "task "
                        + key
                        + " is held by "
                        + held.size()
                        + " current records ("
                        + String.join(", ", held.stream().map(MemoryRecord::id).toList())
                        + "); none of them is ready, and it counts as unfinished, until one is"
                        + " retired"));
            return;
          }
          var only = held.getFirst();
          var status = parsed.get(only.id());
          if (status != null) {
            tasks.put(key, new Task(key, status, only));
          }
        });

    var blockers = new TreeMap<String, Set<String>>();
    for (var record : believed) {
      var key = AgentTypes.stableKey(record, TASK_ID_KEY);
      for (var blocker : AgentTypes.list(record.metadata().get(BLOCKED_BY_KEY))) {
        blockers.computeIfAbsent(key, k -> new TreeSet<>()).add(blocker);
        if (!byKey.containsKey(blocker)) {
          problems.add(
              new Problem(
                  record.id(),
                  "task "
                      + key
                      + " is blocked by "
                      + blocker
                      + ", which no current task holds; it counts as unfinished"));
        }
      }
      for (var dependent : AgentTypes.list(record.metadata().get(BLOCKS_KEY))) {
        blockers.computeIfAbsent(dependent, k -> new TreeSet<>()).add(key);
        if (!byKey.containsKey(dependent)) {
          problems.add(
              new Problem(
                  record.id(),
                  "task " + key + " blocks " + dependent + ", which no current task holds"));
        }
      }
    }

    var graph = new TaskGraph(tasks, blockers, problems);
    for (var cycle : graph.cycles(byKey.keySet())) {
      problems.add(
          new Problem(
              cycle.getFirst(),
              "tasks "
                  + String.join(", ", cycle)
                  + " block each other in a cycle; none of them can become ready until an edge"
                  + " is removed"));
    }
    return new TaskGraph(
        java.util.Collections.unmodifiableMap(tasks),
        java.util.Collections.unmodifiableMap(blockers),
        List.copyOf(problems));
  }

  /**
   * The frontier: open tasks whose every blocker is done, in key order. Nothing else — not a task
   * in progress, not one with any unfinished, unreadable or unknown blocker.
   */
  public List<Task> ready() {
    var out = new ArrayList<Task>();
    for (var task : tasks.values()) {
      if (task.status() == Status.OPEN && openBlockersOf(task.taskId()).isEmpty()) {
        out.add(task);
      }
    }
    return List.copyOf(out);
  }

  /** The direct blockers of {@code taskId} that are not done, in key order. */
  public List<String> openBlockersOf(String taskId) {
    Objects.requireNonNull(taskId, "taskId");
    var out = new ArrayList<String>();
    for (var blocker : blockers.getOrDefault(taskId, Set.of())) {
      if (!isDone(blocker)) {
        out.add(blocker);
      }
    }
    return List.copyOf(out);
  }

  /** The task held under {@code taskId}, when exactly one readable current record holds it. */
  public Optional<Task> task(String taskId) {
    return Optional.ofNullable(tasks.get(taskId));
  }

  /** Every task on the board, in key order. */
  public List<Task> tasks() {
    return List.copyOf(tasks.values());
  }

  /** What could not be read or can never resolve; empty on a clean board. */
  public List<Problem> problems() {
    return List.copyOf(problems);
  }

  private boolean isDone(String key) {
    var task = tasks.get(key);
    return task != null && task.status() == Status.DONE;
  }

  /**
   * The cycles among unfinished tasks: strongly connected components of the blocker graph with more
   * than one task, or one task that blocks itself.
   *
   * <p>Tarjan's algorithm, iterative rather than recursive, so a ten-thousand-task chain costs a
   * deque rather than ten thousand stack frames.
   */
  private List<List<String>> cycles(Set<String> known) {
    var edges = new TreeMap<String, List<String>>();
    for (var key : known) {
      if (isDone(key)) {
        continue;
      }
      var next = new ArrayList<String>();
      for (var blocker : blockers.getOrDefault(key, Set.of())) {
        if (known.contains(blocker) && !isDone(blocker)) {
          next.add(blocker);
        }
      }
      edges.put(key, next);
    }
    var index = new HashMap<String, Integer>();
    var low = new HashMap<String, Integer>();
    var onStack = new HashSet<String>();
    var stack = new ArrayDeque<String>();
    var found = new ArrayList<List<String>>();
    var counter = 0;
    for (var root : edges.keySet()) {
      if (index.containsKey(root)) {
        continue;
      }
      var work = new ArrayDeque<Map.Entry<String, Iterator<String>>>();
      counter = visit(root, counter, index, low, onStack, stack, work, edges);
      while (!work.isEmpty()) {
        var frame = work.peek();
        var node = frame.getKey();
        var successors = frame.getValue();
        if (successors.hasNext()) {
          var next = successors.next();
          if (!index.containsKey(next)) {
            counter = visit(next, counter, index, low, onStack, stack, work, edges);
          } else if (onStack.contains(next)) {
            low.put(node, Math.min(low.get(node), index.get(next)));
          }
          continue;
        }
        work.pop();
        if (!work.isEmpty()) {
          var parent = work.peek().getKey();
          low.put(parent, Math.min(low.get(parent), low.get(node)));
        }
        if (low.get(node).equals(index.get(node))) {
          var component = new ArrayList<String>();
          String member;
          do {
            member = stack.pop();
            onStack.remove(member);
            component.add(member);
          } while (!member.equals(node));
          if (component.size() > 1 || edges.get(node).contains(node)) {
            component.sort(null);
            found.add(List.copyOf(component));
          }
        }
      }
    }
    found.sort(java.util.Comparator.comparing(List::getFirst));
    return found;
  }

  private static int visit(
      String node,
      int counter,
      Map<String, Integer> index,
      Map<String, Integer> low,
      Set<String> onStack,
      ArrayDeque<String> stack,
      ArrayDeque<Map.Entry<String, Iterator<String>>> work,
      Map<String, List<String>> edges) {
    index.put(node, counter);
    low.put(node, counter);
    stack.push(node);
    onStack.add(node);
    work.push(Map.entry(node, edges.get(node).iterator()));
    return counter + 1;
  }
}
