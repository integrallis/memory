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
package com.integrallis.memory.cli;

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.provenance.WriteAuthority;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.SortedMap;

/**
 * Where the CLI's commands are carried out: an embedded store in this process, or a memory-server
 * over HTTP. Every command is written against this interface, so a command behaves the same in both
 * modes and the parity suite can run each one against both.
 *
 * <p>Phase C0 of #128 defined the interface with {@link #reported()}; C1 adds the memory verbs.
 * Each operation acts as the settings' principal, in that principal's own segment. Point-in-time
 * selection, listing filters and the history and blame views are computed by the commands from what
 * these operations return, so that logic exists once and cannot differ between the modes.
 */
public interface Backend extends AutoCloseable {

  /** {@code embedded} or {@code remote}. */
  String mode();

  /** The store directory or the server URL. */
  String location();

  /**
   * What the backend reports about itself, read from the backend rather than from the settings that
   * selected it: a server answers from its own {@code /api/v1/config}; the embedded backend from
   * the store directory. Keys shared by both modes ({@code build}, {@code persistence}) mean the
   * same thing in each.
   *
   * @return the reported settings, sorted by key
   * @throws CliException when the backend cannot be reached or refuses
   */
  SortedMap<String, String> reported();

  /**
   * Stores a memory through admission.
   *
   * @return the admission decision's name and the memory it left in place
   * @throws CliException refused (3) when the write policy refuses the authority
   */
  Written remember(Remember request);

  /**
   * Recalls what the principal may see.
   *
   * @return the memories, best first
   */
  List<CliRecord> recall(Recall request);

  /** One version by id, if the principal's segment holds it. */
  Optional<CliRecord> get(String id);

  /** Every version of the memory {@code id} belongs to, oldest first; empty when there is none. */
  List<CliRecord> versions(String id);

  /**
   * The segment's memories, every version, oldest first; with {@code since}, those whose
   * transaction time moved at or after it.
   */
  List<CliRecord> records(Optional<Instant> since);

  /**
   * Replaces a memory with a new version.
   *
   * @return the decision's name and the version now current
   * @throws CliException not found (6) when there is no such memory
   */
  Written update(String id, String text, WriteAuthority authority, Optional<String> ifMatch);

  /**
   * Closes a memory's valid time as retracted; nothing is deleted.
   *
   * @return the retracted version
   * @throws CliException not found (6) when there is no such memory
   */
  CliRecord retract(String id, Optional<String> ifMatch);

  /** The segment's journal as the principal may read it; empty when no journal is kept. */
  Optional<List<AdmissionJournal.Entry>> journal();

  @Override
  void close();

  /**
   * What a write did.
   *
   * @param decision the admission decision's name, such as ADMITTED or EXACT_DUPLICATE
   * @param record the version the write left in place
   */
  record Written(String decision, CliRecord record) {}

  /**
   * A memory to store.
   *
   * @param text the content
   * @param type the memory type
   * @param authority the write authority it carries
   * @param validFrom when it became true, if not now
   * @param subject the claim's subject, given with a predicate
   * @param predicate the claim's relation, given with a subject
   */
  record Remember(
      String text,
      String type,
      WriteAuthority authority,
      Optional<Instant> validFrom,
      Optional<String> subject,
      Optional<String> predicate) {
    public Remember {
      Objects.requireNonNull(text, "text");
      Objects.requireNonNull(type, "type");
      Objects.requireNonNull(authority, "authority");
      Objects.requireNonNull(validFrom, "validFrom");
      Objects.requireNonNull(subject, "subject");
      Objects.requireNonNull(predicate, "predicate");
    }
  }

  /**
   * A recall.
   *
   * @param query the query text
   * @param k how many to return
   * @param asOf valid time, if not now
   * @param knownAt transaction time, if not now
   * @param type the memory type to narrow to, if any
   * @param touch whether the recall records each read
   */
  record Recall(
      String query,
      int k,
      Optional<Instant> asOf,
      Optional<Instant> knownAt,
      Optional<String> type,
      boolean touch) {
    public Recall {
      Objects.requireNonNull(query, "query");
      Objects.requireNonNull(asOf, "asOf");
      Objects.requireNonNull(knownAt, "knownAt");
      Objects.requireNonNull(type, "type");
    }
  }

  /**
   * The backend the settings select.
   *
   * @param settings the resolved settings
   * @param env the process environment: the embedder, the store policy, the token
   * @return the backend; the caller closes it
   */
  static Backend open(Settings settings, CliEnvironment env) {
    return switch (settings.mode()) {
      case "embedded" -> new EmbeddedBackend(settings, env);
      case "remote" -> new RemoteBackend(settings, env);
      default -> throw new IllegalStateException("unknown mode " + settings.mode());
    };
  }
}
