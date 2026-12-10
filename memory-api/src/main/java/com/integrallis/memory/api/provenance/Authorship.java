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
package com.integrallis.memory.api.provenance;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.security.PrincipalType;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * Who a record is attributed to and who wrote it (#460, docs/proposals/credential-identity.md
 * section 7.1). Stamped by the engine on every write from the principal that made it, never taken
 * from the write itself: the keys are {@linkplain EngineProvenance#RESERVED_KEYS reserved}, so a
 * caller stating one is refused.
 *
 * <ul>
 *   <li>{@value #AUTHOR}: the human or agent the content is attributed to: the user for a user, the
 *       agent for an agent, the user named in {@code onBehalfOf} for a service (a connector) acting
 *       for one, and the service itself otherwise.
 *   <li>{@value #AUTHOR_TYPE}: {@code USER}, {@code AGENT} or {@code SERVICE}, the author's.
 *   <li>{@value #AUTHOR_ROLES}: the author's roles at write time, comma-separated, sorted; absent
 *       when it has none.
 *   <li>{@value #WRITER}: the principal that made the write, when it is not the author.
 *   <li>{@value #AUTHOR_ASSERTED}: {@code true} when no credential established the principal (the
 *       bootstrap token's asserted identity, a host application's principal), so such a record is
 *       never mistaken for one a credential vouched for; absent otherwise.
 * </ul>
 *
 * <p>Stamped at write time and never recomputed: a later role change does not rewrite history, and
 * a new version of a record is attributed to whoever wrote that version. The engine's own
 * derivations write as themselves ({@link #engine}), with their sources named in {@code
 * derivedFrom}.
 */
public final class Authorship {

  /** The author: the human or agent the content is attributed to. */
  public static final String AUTHOR = "author";

  /** The author's type. */
  public static final String AUTHOR_TYPE = "authorType";

  /** The author's roles at write time, comma-separated. */
  public static final String AUTHOR_ROLES = "authorRoles";

  /** The principal that made the write, when it is not the author. */
  public static final String WRITER = "writer";

  /** {@code true} when no credential established the writing principal. */
  public static final String AUTHOR_ASSERTED = "authorAsserted";

  /** Every key this class stamps. */
  public static final Set<String> KEYS =
      Set.of(AUTHOR, AUTHOR_TYPE, AUTHOR_ROLES, WRITER, AUTHOR_ASSERTED);

  /** The author of what consolidation (summaries, compaction, claim trunks) derives. */
  public static final String CONSOLIDATION = "consolidation";

  /** The author of what a dreaming proposal's acceptance writes. */
  public static final String DREAMING = "dreaming";

  private Authorship() {}

  /** The keys a write by {@code principal} is stamped with, in a stable order. */
  public static Map<String, String> of(Principal principal) {
    Objects.requireNonNull(principal, "principal");
    var onBehalf =
        principal.type() != PrincipalType.AGENT ? principal.onBehalfOf() : Optional.<String>empty();
    var author = onBehalf.orElse(principal.id());
    var type = onBehalf.isPresent() ? PrincipalType.USER : principal.type();
    var out = new LinkedHashMap<String, String>();
    out.put(AUTHOR, author);
    out.put(AUTHOR_TYPE, type.name());
    if (!principal.authorRoles().isEmpty()) {
      out.put(AUTHOR_ROLES, String.join(",", new TreeSet<>(principal.authorRoles())));
    }
    if (!author.equals(principal.id())) {
      out.put(WRITER, principal.id());
    }
    if (!principal.credentialed()) {
      out.put(AUTHOR_ASSERTED, "true");
    }
    return out;
  }

  /**
   * The keys an engine derivation is stamped with: {@code job} ({@link #CONSOLIDATION}, {@link
   * #DREAMING}) as its {@code SERVICE} author, and the principal it was written for as its writer.
   */
  public static Map<String, String> engine(String job, Principal principal) {
    Objects.requireNonNull(job, "job");
    Objects.requireNonNull(principal, "principal");
    var out = new LinkedHashMap<String, String>();
    out.put(AUTHOR, job);
    out.put(AUTHOR_TYPE, PrincipalType.SERVICE.name());
    if (!job.equals(principal.id())) {
      out.put(WRITER, principal.id());
    }
    return out;
  }

  /** {@code record} without any key of {@link #KEYS} and with {@code stamp} in their place. */
  public static MemoryRecord stamped(MemoryRecord record, Map<String, String> stamp) {
    var out = record;
    for (var key : KEYS) {
      out = out.withoutMetadata(key);
    }
    for (var entry : stamp.entrySet()) {
      out = out.withMetadata(entry.getKey(), entry.getValue());
    }
    return out;
  }

  /** The author a record's metadata names, if any. */
  public static Optional<String> authorOf(Map<String, String> metadata) {
    return Optional.ofNullable(metadata.get(AUTHOR));
  }
}
