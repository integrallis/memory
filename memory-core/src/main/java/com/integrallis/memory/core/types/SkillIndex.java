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
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.types.AgentTypes.Problem;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;

/**
 * The skills of a scope (#40), read by progressive disclosure: {@link #lines()} is one short line
 * per skill, cheap enough to keep in context always, and {@link #skill(String)} loads one skill's
 * procedure only when it is wanted.
 *
 * <p><b>Vocabulary.</b> A skill's content is its procedure. Its metadata carries {@value
 * #SKILL_KEY}, the name it is asked for by (absent, its id with any write-path reading suffix
 * removed), and {@value #TRIGGER_KEY}, when to use it. A skill without a trigger cannot be indexed,
 * since the index line is the only thing a reader sees before choosing it, and is reported rather
 * than listed with a blank hook. Two current skills with one name are a conflict: neither is
 * listed, because choosing one silently would hand out a procedure nobody chose.
 */
public final class SkillIndex {

  /** Metadata key holding the name a skill is asked for by. */
  public static final String SKILL_KEY = "skill";

  /** Metadata key holding when a skill applies. */
  public static final String TRIGGER_KEY = "trigger";

  /**
   * One skill.
   *
   * @param name what it is asked for by
   * @param trigger when it applies, on one line
   * @param record the reading believed when the index was assembled
   */
  public record Skill(String name, String trigger, MemoryRecord record) {
    public Skill {
      Objects.requireNonNull(name, "name");
      Objects.requireNonNull(trigger, "trigger");
      Objects.requireNonNull(record, "record");
    }

    /** The procedure: the record's content, loaded only on request. */
    public String procedure() {
      return record.content();
    }

    /** The skill's line in the index: {@code - <name>: <trigger>}. */
    public String indexLine() {
      return "- " + name + ": " + trigger;
    }
  }

  private final Map<String, Skill> skills;
  private final List<Problem> problems;

  private SkillIndex(Map<String, Skill> skills, List<Problem> problems) {
    this.skills = skills;
    this.problems = problems;
  }

  /** The skills believed in {@code scope} at {@code believedAt}. */
  public static SkillIndex assemble(MemoryStore store, MemoryScope scope, Instant believedAt) {
    Objects.requireNonNull(store, "store");
    Objects.requireNonNull(scope, "scope");
    return of(store.records(scope), believedAt);
  }

  /** The {@code skill} records among {@code records} believed at {@code believedAt}. */
  public static SkillIndex of(Collection<MemoryRecord> records, Instant believedAt) {
    var byName = new TreeMap<String, List<MemoryRecord>>();
    for (var record : AgentTypes.believed(records, AgentTypes.SKILL, believedAt)) {
      byName
          .computeIfAbsent(AgentTypes.stableKey(record, SKILL_KEY), k -> new ArrayList<>())
          .add(record);
    }
    var skills = new TreeMap<String, Skill>();
    var problems = new ArrayList<Problem>();
    byName.forEach(
        (name, held) -> {
          if (held.size() > 1) {
            problems.add(
                new Problem(
                    name,
                    "skill "
                        + name
                        + " is held by "
                        + held.size()
                        + " current records ("
                        + String.join(", ", held.stream().map(MemoryRecord::id).toList())
                        + "); it is not indexed until one is retired"));
            return;
          }
          var record = held.getFirst();
          var trigger = record.metadata().get(TRIGGER_KEY);
          if (trigger == null || trigger.isBlank()) {
            problems.add(
                new Problem(
                    record.id(),
                    "skill " + name + " has no " + TRIGGER_KEY + ", so it cannot be indexed"));
            return;
          }
          skills.put(name, new Skill(name, AgentTypes.oneLine(trigger), record));
        });
    return new SkillIndex(java.util.Collections.unmodifiableMap(skills), List.copyOf(problems));
  }

  /** Every indexed skill, by name. */
  public List<Skill> skills() {
    return List.copyOf(skills.values());
  }

  /** The index: one line per skill, by name. */
  public List<String> lines() {
    return skills.values().stream().map(Skill::indexLine).toList();
  }

  /** One skill, procedure included, by name. */
  public Optional<Skill> skill(String name) {
    return Optional.ofNullable(skills.get(name));
  }

  /** What could not be indexed, and why. */
  public List<Problem> problems() {
    return List.copyOf(problems);
  }
}
