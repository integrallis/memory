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

import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.core.codec.MemoryRecordCodec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;

/**
 * The version-1 serialised form of a {@link ProposedGeneration}, written and read by hand.
 *
 * <p>Hand-written for the reason the admission journal's line format is: the core carries no
 * serialisation dependency, and a format pinned by a fixture is easier to keep stable when every
 * byte of it is chosen here. Members are written in a fixed order and absent optional members are
 * omitted, so equal proposals serialise identically. A proposed record is embedded as its {@link
 * MemoryRecordCodec} encoding, the exact bytes the store persists, rather than re-described in
 * JSON: one record format, versioned once.
 */
final class ProposalJson {

  private ProposalJson() {}

  static String write(ProposedGeneration proposal) {
    return write(proposal, true);
  }

  static String idOf(ProposedGeneration proposal) {
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      return HexFormat.of()
          .formatHex(digest.digest(write(proposal, false).getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }

  private static String write(ProposedGeneration proposal, boolean withId) {
    var out = new StringBuilder(512);
    out.append("{\"v\":").append(ProposedGeneration.FORMAT_VERSION);
    if (withId) {
      out.append(',');
      string(out, "id", idOf(proposal));
    }
    out.append(',');
    string(out, "tenant", proposal.scope().tenantId());
    out.append(',');
    string(out, "scope", proposal.scope().scopeId());
    out.append(',');
    string(out, "proposedAt", proposal.proposedAt().toString());
    out.append(",\"basis\":");
    basis(out, proposal.basis());
    out.append(",\"transcripts\":[");
    var first = true;
    for (var transcript : proposal.transcripts()) {
      first = comma(out, first);
      out.append('{');
      string(out, "session", transcript.sessionId());
      out.append(",\"messages\":").append(transcript.messages()).append(',');
      string(out, "hash", transcript.hash());
      out.append('}');
    }
    out.append("],\"stages\":[");
    first = true;
    for (var stage : proposal.stages()) {
      first = comma(out, first);
      quoted(out, stage);
    }
    out.append("],\"changes\":[");
    first = true;
    for (var change : proposal.changes()) {
      first = comma(out, first);
      change(out, change);
    }
    return out.append("]}").toString();
  }

  private static void basis(StringBuilder out, Generation.Basis basis) {
    out.append('{');
    string(out, "hash", basis.hash());
    out.append(",\"records\":").append(basis.records());
    basis.journalEntries().ifPresent(n -> out.append(",\"journalEntries\":").append(n));
    basis.sequence().ifPresent(s -> out.append(",\"seq\":").append(s));
    basis.state().ifPresent(state -> string(out.append(','), "state", state));
    out.append('}');
  }

  private static void change(StringBuilder out, Change change) {
    var deliberation = change.deliberation();
    out.append('{');
    string(out, "op", change.operation().name());
    out.append(',');
    string(out, "stage", deliberation.stage());
    out.append(',');
    string(out, "authority", deliberation.authority().name());
    change.target().ifPresent(t -> string(out.append(','), "target", t));
    change.record().ifPresent(r -> string(out.append(','), "record", MemoryRecordCodec.encode(r)));
    // Added after version 1 was pinned (#28), and omitted when absent, so every line written before
    // it reads, and hashes to its id, exactly as it did.
    change.survivor().ifPresent(s -> string(out.append(','), "survivor", s));
    out.append(",\"inputs\":[");
    var first = true;
    for (var input : deliberation.inputs()) {
      first = comma(out, first);
      out.append('{');
      switch (input) {
        case Citation.RecordInput r -> {
          string(out, "record", r.recordId());
          out.append(',');
          string(out, "hash", r.contentHash());
        }
        case Citation.TranscriptSpan s -> {
          string(out, "session", s.sessionId());
          out.append(",\"from\":").append(s.from()).append(",\"to\":").append(s.to());
        }
      }
      out.append('}');
    }
    out.append("],");
    string(out, "rationale", deliberation.rationale());
    out.append('}');
  }

  private static boolean comma(StringBuilder out, boolean first) {
    if (!first) {
      out.append(',');
    }
    return false;
  }

  private static void string(StringBuilder out, String key, String value) {
    quoted(out, key);
    out.append(':');
    quoted(out, value);
  }

  private static void quoted(StringBuilder out, String value) {
    out.append('"');
    for (var i = 0; i < value.length(); i++) {
      var c = value.charAt(i);
      switch (c) {
        case '"' -> out.append("\\\"");
        case '\\' -> out.append("\\\\");
        case '\n' -> out.append("\\n");
        case '\r' -> out.append("\\r");
        case '\t' -> out.append("\\t");
        default -> {
          if (c < 0x20) {
            out.append(String.format("\\u%04x", (int) c));
          } else {
            out.append(c);
          }
        }
      }
    }
    out.append('"');
  }

  static ProposedGeneration read(String json) {
    if (json == null) {
      throw new IllegalArgumentException("no proposal text");
    }
    try {
      var root = object(new Reader(json.strip()).document());
      var version = root.get("v");
      if (!(version instanceof Long v) || v != ProposedGeneration.FORMAT_VERSION) {
        throw new IllegalArgumentException(
            "proposal format version "
                + version
                + " is not readable by a version "
                + ProposedGeneration.FORMAT_VERSION
                + " reader");
      }
      var basisJson = object(root.get("basis"));
      var journalEntries = basisJson.get("journalEntries");
      var seq = basisJson.get("seq");
      var basis =
          new Generation.Basis(
              text(basisJson, "hash"),
              Math.toIntExact(number(basisJson, "records")),
              journalEntries == null
                  ? OptionalInt.empty()
                  : OptionalInt.of(Math.toIntExact(number(basisJson, "journalEntries"))),
              seq == null ? OptionalLong.empty() : OptionalLong.of(number(basisJson, "seq")),
              // Added after version 1 was pinned (#29); a field added is not a version bumped.
              basisJson.get("state") == null
                  ? java.util.Optional.empty()
                  : java.util.Optional.of(text(basisJson, "state")));
      var transcripts = new ArrayList<Transcript.Ref>();
      for (var item : list(root.get("transcripts"))) {
        var t = object(item);
        transcripts.add(
            new Transcript.Ref(
                text(t, "session"), Math.toIntExact(number(t, "messages")), text(t, "hash")));
      }
      var stages = new ArrayList<String>();
      for (var item : list(root.get("stages"))) {
        if (!(item instanceof String stage)) {
          throw new IllegalArgumentException("a stage name must be a string");
        }
        stages.add(stage);
      }
      var changes = new ArrayList<Change>();
      for (var item : list(root.get("changes"))) {
        changes.add(change(object(item)));
      }
      var proposal =
          new ProposedGeneration(
              MemoryScope.of(text(root, "tenant"), text(root, "scope")),
              basis,
              transcripts,
              Instant.parse(text(root, "proposedAt")),
              stages,
              changes);
      var declared = text(root, "id");
      if (!declared.equals(proposal.id())) {
        throw new IllegalArgumentException(
            "proposal id " + declared + " does not match its content (" + proposal.id() + ")");
      }
      return proposal;
    } catch (DateTimeParseException | ArithmeticException | IndexOutOfBoundsException e) {
      throw new IllegalArgumentException("malformed proposal: " + e.getMessage(), e);
    }
  }

  private static Change change(Map<String, Object> json) {
    var inputs = new ArrayList<Citation>();
    for (var item : list(json.get("inputs"))) {
      var input = object(item);
      if (input.containsKey("record")) {
        inputs.add(new Citation.RecordInput(text(input, "record"), text(input, "hash")));
      } else {
        inputs.add(
            new Citation.TranscriptSpan(
                text(input, "session"),
                Math.toIntExact(number(input, "from")),
                Math.toIntExact(number(input, "to"))));
      }
    }
    var deliberation =
        new Deliberation(
            text(json, "stage"),
            inputs,
            text(json, "rationale"),
            WriteAuthority.valueOf(text(json, "authority")));
    var record = json.get("record");
    return new Change(
        Change.Operation.valueOf(text(json, "op")),
        Optional.ofNullable(json.get("target")).map(t -> text(json, "target")),
        record == null
            ? Optional.empty()
            : Optional.of(MemoryRecordCodec.decode(text(json, "record"))),
        deliberation,
        Optional.ofNullable(json.get("survivor")).map(s -> text(json, "survivor")));
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> object(Object value) {
    if (!(value instanceof Map<?, ?>)) {
      throw new IllegalArgumentException("expected a JSON object");
    }
    return (Map<String, Object>) value;
  }

  private static List<?> list(Object value) {
    if (!(value instanceof List<?> items)) {
      throw new IllegalArgumentException("expected a JSON array");
    }
    return items;
  }

  private static String text(Map<String, Object> json, String key) {
    if (!(json.get(key) instanceof String value)) {
      throw new IllegalArgumentException("expected a string member '" + key + "'");
    }
    return value;
  }

  private static long number(Map<String, Object> json, String key) {
    if (!(json.get(key) instanceof Long value)) {
      throw new IllegalArgumentException("expected an integer member '" + key + "'");
    }
    return value;
  }

  /**
   * A strict reader for the subset of JSON the writer produces: objects, arrays, strings and
   * integers. Anything else — floats, booleans, null, trailing text — is refused.
   */
  private static final class Reader {

    private final String text;
    private int position;

    Reader(String text) {
      this.text = text;
    }

    Object document() {
      var value = value();
      if (position != text.length()) {
        throw new IllegalArgumentException("trailing text at " + position);
      }
      return value;
    }

    private Object value() {
      if (position >= text.length()) {
        throw new IllegalArgumentException("unexpected end of proposal");
      }
      var c = text.charAt(position);
      if (c == '{') {
        return objectValue();
      }
      if (c == '[') {
        return arrayValue();
      }
      if (c == '"') {
        return stringValue();
      }
      if (c == '-' || (c >= '0' && c <= '9')) {
        return integerValue();
      }
      throw new IllegalArgumentException("unexpected '" + c + "' at " + position);
    }

    private Map<String, Object> objectValue() {
      expect('{');
      var out = new LinkedHashMap<String, Object>();
      if (peek('}')) {
        position++;
        return out;
      }
      do {
        var key = stringValue();
        expect(':');
        if (out.put(key, value()) != null) {
          throw new IllegalArgumentException("duplicate member '" + key + "'");
        }
      } while (next(','));
      expect('}');
      return out;
    }

    private List<Object> arrayValue() {
      expect('[');
      var out = new ArrayList<Object>();
      if (peek(']')) {
        position++;
        return out;
      }
      do {
        out.add(value());
      } while (next(','));
      expect(']');
      return out;
    }

    private String stringValue() {
      expect('"');
      var out = new StringBuilder();
      while (true) {
        var c = text.charAt(position++);
        if (c == '"') {
          return out.toString();
        }
        if (c != '\\') {
          out.append(c);
          continue;
        }
        var escaped = text.charAt(position++);
        switch (escaped) {
          case '"', '\\', '/' -> out.append(escaped);
          case 'n' -> out.append('\n');
          case 'r' -> out.append('\r');
          case 't' -> out.append('\t');
          case 'b' -> out.append('\b');
          case 'f' -> out.append('\f');
          case 'u' -> {
            out.append((char) Integer.parseInt(text.substring(position, position + 4), 16));
            position += 4;
          }
          default -> throw new IllegalArgumentException("bad escape at " + (position - 1));
        }
      }
    }

    private Long integerValue() {
      var start = position;
      if (text.charAt(position) == '-') {
        position++;
      }
      while (position < text.length() && Character.isDigit(text.charAt(position))) {
        position++;
      }
      try {
        return Long.parseLong(text.substring(start, position));
      } catch (NumberFormatException e) {
        throw new IllegalArgumentException("bad integer at " + start, e);
      }
    }

    private boolean peek(char c) {
      return position < text.length() && text.charAt(position) == c;
    }

    private boolean next(char c) {
      if (peek(c)) {
        position++;
        return true;
      }
      return false;
    }

    private void expect(char c) {
      if (!peek(c)) {
        throw new IllegalArgumentException("expected '" + c + "' at " + position);
      }
      position++;
    }
  }
}
