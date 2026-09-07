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

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * One act of checking a memory: who, when, and what it earned.
 *
 * <p><b>The gap this closes.</b> {@link Trust} is a scalar, so a memory could say it was {@code
 * CORROBORATED} and nothing could say by whom, when, or on what basis. Compliance does not ask what
 * a fact's trust level is; it asks <em>who last verified this and when</em>, and a scalar cannot
 * answer that. OKF records {@code verified: [{by, at}]} — a list of events — and this is the same
 * idea with the conferred level attached.
 *
 * <p><b>The scalar stays the gate.</b> Trust decides whether a candidate may supersede an incumbent
 * and caps what a derivation may produce; those decisions read one comparable value and must keep
 * doing so. So verification events do not replace the scalar, they <em>explain</em> it: the level
 * is the conclusion, the events are the evidence, and {@code MemoryStore.verify} is what keeps the
 * former consistent with the latter. Making trust a computed property of the list instead would
 * change the supersession gate on every path at once, for an auditability benefit that does not
 * require it.
 *
 * <p>Stored in metadata rather than as a field on {@code MemoryRecord}, which is where {@code
 * trust} already lives. That keeps the record shape and its codec untouched, and keeps the events
 * greppable in a store dump.
 */
public record Verification(String by, Instant at, Trust conferred, Optional<String> note) {

  /** Metadata key carrying the encoded event list. Absent means never verified. */
  public static final String VERIFIED_KEY = "verified";

  private static final char RECORD_SEPARATOR = ';';
  private static final char FIELD_SEPARATOR = '|';

  public Verification {
    by = requireText(by, "by");
    Objects.requireNonNull(at, "at");
    Objects.requireNonNull(conferred, "conferred");
    Objects.requireNonNull(note, "note");
  }

  /** A verification with no further comment. */
  public static Verification by(String who, Instant at, Trust conferred) {
    return new Verification(who, at, conferred, Optional.empty());
  }

  /** The events recorded on a memory, in the order they were appended. */
  public static List<Verification> allOf(Map<String, String> metadata) {
    Objects.requireNonNull(metadata, "metadata");
    return decode(metadata.get(VERIFIED_KEY));
  }

  /**
   * The most recent event, by {@code at} rather than by position.
   *
   * <p>By timestamp because "who last verified this" is a question about the world, and a
   * backfilled event appended today may describe a check that happened last year.
   */
  public static Optional<Verification> latest(Map<String, String> metadata) {
    return allOf(metadata).stream().max(java.util.Comparator.comparing(Verification::at));
  }

  /** The events, with one appended. */
  public static List<Verification> appended(
      Map<String, String> metadata, Verification verification) {
    Objects.requireNonNull(verification, "verification");
    var all = new ArrayList<>(allOf(metadata));
    all.add(verification);
    return List.copyOf(all);
  }

  /**
   * Encodes a list into one metadata value.
   *
   * <p>Hand-rolled rather than reached for through a mapper, for the same reason {@code
   * AdmissionJournal} writes its own JSON: this module carries no serialization dependency, and the
   * shape is four flat fields. Both separators and the escape character are escaped on the way in,
   * so a {@code by} or {@code note} containing them cannot forge an extra event — the same
   * injection the journal's line format has to defend against.
   */
  public static String encode(List<Verification> verifications) {
    Objects.requireNonNull(verifications, "verifications");
    var out = new StringBuilder(64 * verifications.size());
    for (var verification : verifications) {
      if (!out.isEmpty()) {
        out.append(RECORD_SEPARATOR);
      }
      out.append(escape(verification.at().toString()))
          .append(FIELD_SEPARATOR)
          .append(escape(verification.by()))
          .append(FIELD_SEPARATOR)
          .append(escape(verification.conferred().name()))
          .append(FIELD_SEPARATOR)
          .append(escape(verification.note().orElse("")));
    }
    return out.toString();
  }

  /**
   * Decodes an encoded list, skipping anything unreadable.
   *
   * <p>Skips rather than throws: a malformed event is a corrupt audit line, and refusing to read
   * the record it sits on would turn a damaged trail into an unreadable memory. The rest of the
   * list still answers "who verified this".
   */
  public static List<Verification> decode(String encoded) {
    if (encoded == null || encoded.isBlank()) {
      return List.of();
    }
    var out = new ArrayList<Verification>();
    for (var chunk : split(encoded, RECORD_SEPARATOR)) {
      var fields = split(chunk, FIELD_SEPARATOR);
      if (fields.size() < 3) {
        continue;
      }
      try {
        var note = fields.size() > 3 ? unescape(fields.get(3)) : "";
        out.add(
            new Verification(
                unescape(fields.get(1)),
                Instant.parse(unescape(fields.get(0))),
                Trust.valueOf(unescape(fields.get(2))),
                note.isBlank() ? Optional.empty() : Optional.of(note)));
      } catch (RuntimeException unreadable) {
        // deliberately skipped; see the note above
      }
    }
    return List.copyOf(out);
  }

  private static String escape(String value) {
    var out = new StringBuilder(value.length() + 4);
    for (var i = 0; i < value.length(); i++) {
      var c = value.charAt(i);
      switch (c) {
        case '\\' -> out.append("\\\\");
        case RECORD_SEPARATOR -> out.append("\\s");
        case FIELD_SEPARATOR -> out.append("\\p");
        default -> out.append(c);
      }
    }
    return out.toString();
  }

  private static String unescape(String value) {
    var out = new StringBuilder(value.length());
    for (var i = 0; i < value.length(); i++) {
      var c = value.charAt(i);
      if (c != '\\' || i + 1 >= value.length()) {
        out.append(c);
        continue;
      }
      var next = value.charAt(++i);
      switch (next) {
        case '\\' -> out.append('\\');
        case 's' -> out.append(RECORD_SEPARATOR);
        case 'p' -> out.append(FIELD_SEPARATOR);
        default -> out.append('\\').append(next);
      }
    }
    return out.toString();
  }

  /** Splits on an unescaped separator, so an escaped one stays inside its field. */
  private static List<String> split(String value, char separator) {
    var parts = new ArrayList<String>();
    var current = new StringBuilder();
    for (var i = 0; i < value.length(); i++) {
      var c = value.charAt(i);
      if (c == '\\' && i + 1 < value.length()) {
        current.append(c).append(value.charAt(++i));
      } else if (c == separator) {
        parts.add(current.toString());
        current.setLength(0);
      } else {
        current.append(c);
      }
    }
    parts.add(current.toString());
    return parts;
  }

  private static String requireText(String value, String name) {
    Objects.requireNonNull(value, name);
    if (value.isBlank()) {
      throw new IllegalArgumentException(name + " must not be blank");
    }
    return value;
  }
}
