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
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * A memory verb: opens the selected backend as the settings' principal, runs, and closes it. The
 * option parsing shared by the verbs (instants, authorities) lives here so it means the same thing
 * on every command.
 */
abstract class BackendCommand extends SubCommand {

  @Override
  final CliDocument execute(Invocation invocation) {
    var settings = invocation.settings();
    try (var backend = Backend.open(settings, invocation.env())) {
      return run(backend);
    }
  }

  /**
   * Runs the verb.
   *
   * <p>Whether a memory is current is judged at the instant after the backend answered, so a write
   * this invocation made (a retraction closes valid time at its own instant) is reflected.
   *
   * @param backend the open backend
   * @return the document to write
   */
  abstract CliDocument run(Backend backend);

  /**
   * An instant option: an ISO-8601 instant ({@code 2026-11-04T09:30:00Z}) or a date ({@code
   * 2026-11-04}, the start of that day in UTC).
   *
   * @throws CliException usage when it is neither
   */
  static Optional<Instant> instant(String option, String value) {
    if (value == null) {
      return Optional.empty();
    }
    var text = value.strip();
    try {
      return Optional.of(Instant.parse(text));
    } catch (DateTimeParseException notAnInstant) {
      try {
        return Optional.of(LocalDate.parse(text).atStartOfDay(ZoneOffset.UTC).toInstant());
      } catch (DateTimeParseException notADate) {
        throw CliException.usage(
            option
                + " must be an ISO-8601 instant (2026-11-04T09:30:00Z) or date (2026-11-04), not '"
                + value
                + "'");
      }
    }
  }

  /**
   * A write authority by name, in any case.
   *
   * @throws CliException usage naming the accepted values
   */
  static WriteAuthority authority(String value) {
    try {
      return WriteAuthority.valueOf(value.strip().toUpperCase(Locale.ROOT));
    } catch (IllegalArgumentException unknown) {
      throw CliException.usage(
          "--authority must be one of " + Arrays.toString(WriteAuthority.values()));
    }
  }

  /** A journal line's fields: every key present in both modes, null where the line has none. */
  static Map<String, Object> decision(AdmissionJournal.Entry entry) {
    var map = new LinkedHashMap<String, Object>();
    map.put("seq", entry.sequence());
    map.put("at", entry.at().toString());
    map.put("recordId", entry.recordId());
    map.put("outcome", entry.outcome().name());
    map.put("authority", entry.authority().map(Enum::name).orElse("UNSPECIFIED"));
    map.put("subject", entry.subject().orElse(null));
    map.put("predicate", entry.predicate().orElse(null));
    map.put("otherId", entry.otherId().orElse(null));
    map.put("detail", entry.detail());
    return map;
  }

  /** A journal line for a person. */
  static String decisionLine(AdmissionJournal.Entry entry) {
    return entry.sequence()
        + "  "
        + entry.at()
        + "  "
        + entry.outcome()
        + "  "
        + entry.recordId()
        + "  "
        + entry.detail();
  }

  /** The write authorities, as completion candidates. */
  static final class Authorities implements Iterable<String> {
    @Override
    public Iterator<String> iterator() {
      return Arrays.stream(WriteAuthority.values()).map(Enum::name).iterator();
    }
  }

  /** The journal outcomes, as completion candidates. */
  static final class Outcomes implements Iterable<String> {
    @Override
    public Iterator<String> iterator() {
      return Arrays.stream(AdmissionJournal.Outcome.values()).map(Enum::name).iterator();
    }
  }
}
