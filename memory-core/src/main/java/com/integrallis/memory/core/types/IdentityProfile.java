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
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.provenance.Validation;
import com.integrallis.memory.api.provenance.Verification;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.types.AgentTypes.Problem;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;

/**
 * Who the user is (#40): slow-changing statements, each used only once it has been validated.
 *
 * <p><b>Vocabulary.</b> An identity record's content is the statement. Its metadata carries {@value
 * #ASPECT_KEY}, what the statement is about ({@code name}, {@code role}, {@code timezone}; absent,
 * its id with any write-path reading suffix removed). A change is a supersession, never an expiry:
 * the declared type has no TTL and never forgets.
 *
 * <p><b>Validated before use.</b> A statement's {@link Standing} comes from the latest {@link
 * Verification} recorded on it at or before the profile's instant:
 *
 * <ul>
 *   <li>none at all — {@link Standing#UNVERIFIED};
 *   <li>a note beginning {@code REFUTED:} or {@code UNRESOLVABLE:} — {@link Standing#REFUTED} or
 *       {@link Standing#UNRESOLVED}. That prefix is how the recall-path validator (#25) records its
 *       outcome, and it confers no more trust than the memory already had ({@code
 *       SecuredMemoryStore.validate}, memory-security), so trust alone would still read as vouched
 *       for after a refutation;
 *   <li>otherwise, conferring at least {@link Trust#CORROBORATED} — {@link Standing#VALIDATED};
 *       below that — {@link Standing#UNVERIFIED}.
 * </ul>
 *
 * <p>Only {@link #validated()} statements are for use. An edit made through the projection is new
 * content that nobody has checked, and the write path does not carry the old reading's
 * verifications over to it, so an edited statement is unverified until it is checked again. Two
 * current statements for one aspect are {@link Standing#CONFLICTED} and both are withheld.
 *
 * <p>What this does not do: the generic recall path does not consult it. A caller that recalls
 * across types receives identity records whatever their standing, as it does today; the gate is
 * this view.
 */
public final class IdentityProfile {

  /** Metadata key holding what an identity statement is about. */
  public static final String ASPECT_KEY = "aspect";

  /** Whether a statement may be used, and if not, why. */
  public enum Standing {
    /** Its latest check vouched for it at {@link Trust#CORROBORATED} or above. */
    VALIDATED,
    /** Never checked, or checked without being vouched for. */
    UNVERIFIED,
    /** Its latest check found the source of truth says otherwise. */
    REFUTED,
    /** Its latest check could not consult the source of truth. */
    UNRESOLVED,
    /** Another current statement claims the same aspect. */
    CONFLICTED
  }

  /**
   * One identity statement.
   *
   * @param aspect what it is about
   * @param standing whether it may be used
   * @param record the reading believed when the profile was assembled
   */
  public record Identity(String aspect, Standing standing, MemoryRecord record) {
    public Identity {
      Objects.requireNonNull(aspect, "aspect");
      Objects.requireNonNull(standing, "standing");
      Objects.requireNonNull(record, "record");
    }

    /** The statement: the record's content. */
    public String statement() {
      return record.content();
    }
  }

  private final List<Identity> all;
  private final List<Problem> problems;

  private IdentityProfile(List<Identity> all, List<Problem> problems) {
    this.all = all;
    this.problems = problems;
  }

  /** The profile believed in {@code scope} at {@code believedAt}. */
  public static IdentityProfile assemble(MemoryStore store, MemoryScope scope, Instant believedAt) {
    Objects.requireNonNull(store, "store");
    Objects.requireNonNull(scope, "scope");
    return of(store.records(scope), believedAt);
  }

  /** The {@code identity} records among {@code records} believed at {@code believedAt}. */
  public static IdentityProfile of(Collection<MemoryRecord> records, Instant believedAt) {
    var byAspect = new TreeMap<String, List<MemoryRecord>>();
    for (var record : AgentTypes.believed(records, AgentTypes.IDENTITY, believedAt)) {
      byAspect
          .computeIfAbsent(AgentTypes.stableKey(record, ASPECT_KEY), k -> new ArrayList<>())
          .add(record);
    }
    var all = new ArrayList<Identity>();
    var problems = new ArrayList<Problem>();
    byAspect.forEach(
        (aspect, held) -> {
          if (held.size() > 1) {
            problems.add(
                new Problem(
                    aspect,
                    "identity aspect "
                        + aspect
                        + " is claimed by "
                        + held.size()
                        + " current statements ("
                        + String.join(", ", held.stream().map(MemoryRecord::id).toList())
                        + "); none is used until one is retired"));
            held.forEach(record -> all.add(new Identity(aspect, Standing.CONFLICTED, record)));
            return;
          }
          var record = held.getFirst();
          all.add(new Identity(aspect, standingOf(record, believedAt), record));
        });
    return new IdentityProfile(List.copyOf(all), List.copyOf(problems));
  }

  private static Standing standingOf(MemoryRecord record, Instant believedAt) {
    Verification latest = null;
    for (var check : Verification.allOf(record.metadata())) {
      // Later position wins a tie on `at`: the event appended last is the newer statement.
      if (!check.at().isAfter(believedAt)
          && (latest == null || !check.at().isBefore(latest.at()))) {
        latest = check;
      }
    }
    if (latest == null) {
      return Standing.UNVERIFIED;
    }
    var note = latest.note().orElse("");
    if (note.startsWith(Validation.Outcome.REFUTED.name() + ":")) {
      return Standing.REFUTED;
    }
    if (note.startsWith(Validation.Outcome.UNRESOLVABLE.name() + ":")) {
      return Standing.UNRESOLVED;
    }
    return latest.conferred().atLeast(Trust.CORROBORATED)
        ? Standing.VALIDATED
        : Standing.UNVERIFIED;
  }

  /** Every current statement with its standing, by aspect. */
  public List<Identity> all() {
    return List.copyOf(all);
  }

  /** The statements that may be used, by aspect. */
  public List<Identity> validated() {
    return all.stream().filter(i -> i.standing() == Standing.VALIDATED).toList();
  }

  /** The statement about {@code aspect}, only if it may be used. */
  public Optional<Identity> validated(String aspect) {
    return validated().stream().filter(i -> i.aspect().equals(aspect)).findFirst();
  }

  /** Aspects claimed by more than one current statement. */
  public List<Problem> problems() {
    return List.copyOf(problems);
  }
}
