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
package com.integrallis.memory.store.vectors;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * One generation of an {@link ObjectStoreFloor}: for each log, the immutable segments whose
 * concatenation is the log at that generation, and the vectors generation shipped by then (#61).
 *
 * <p>Plain UTF-8 lines, one fact per line, so an operator can read a generation with {@code cat}:
 *
 * <pre>
 * memory-object-store-floor 1
 * generation 7
 * writer 3f2c....7
 * previous generations/00000000000000000006-3f2c....6
 * vectors 12
 * store memories 48211 &lt;sha-256 of the whole log&gt; &lt;incarnation&gt;
 * segment memories 0 40960 &lt;sha-256&gt; &lt;key&gt;
 * segment memories 40960 7251 &lt;sha-256&gt; &lt;key&gt;
 * </pre>
 *
 * <p>The descriptor is written before the manifest that names it and is never rewritten; the
 * manifest's content hash is the SHA-256 of these bytes, so a descriptor that does not match it is
 * refused rather than restored.
 *
 * @param generation the floor generation (the manifest's)
 * @param writer the commit attempt that wrote it: the writer's id and the attempt's number, unique
 *     per attempt, so no two attempts ever write the same key; the manifest names it
 * @param previous the key of the descriptor this generation was built on, {@code ""} for the first:
 *     older generations are found by following these, never by listing, so a descriptor a losing
 *     writer left behind is never mistaken for one the manifest chain contains
 * @param vectorsGeneration the vectors {@code CURRENT} in the bucket when it was committed, or -1
 * @param stores each log's content at this generation, in a fixed order
 */
record FloorDescriptor(
    long generation, String writer, String previous, long vectorsGeneration, List<Store> stores) {

  static final String MAGIC = "memory-object-store-floor 3";

  FloorDescriptor {
    Objects.requireNonNull(writer, "writer");
    Objects.requireNonNull(previous, "previous");
    stores = List.copyOf(stores);
  }

  /**
   * One immutable object holding bytes {@code [offset, offset + length)} of a log.
   *
   * @param key the object's key in the backend
   * @param offset where in the log the bytes begin
   * @param length how many bytes
   * @param sha256 the SHA-256 of the bytes, hex
   */
  record Segment(String key, long offset, long length, String sha256) {}

  /**
   * A log at this generation.
   *
   * @param name the log's name ({@code memories}, {@code sessions}, {@code attachments}, {@code
   *     erasures})
   * @param length the log's length in bytes
   * @param sha256 the SHA-256 of the whole log, hex
   * @param segments the segments, in offset order, contiguous from 0 to {@code length}
   * @param incarnation the log's incarnation (how many compactions produced it; see {@code
   *     FileDocumentStore.incarnation}): a local log of the same incarnation is the same log,
   *     longer or shorter, and one of a higher incarnation is a later compaction of it
   */
  record Store(String name, long length, String sha256, List<Segment> segments, long incarnation) {
    Store {
      segments = List.copyOf(segments);
    }
  }

  /** The store named {@code name}, or {@code null}. */
  Store store(String name) {
    for (var store : stores) {
      if (store.name().equals(name)) {
        return store;
      }
    }
    return null;
  }

  /** Every segment key this generation references. */
  Set<String> segmentKeys() {
    var keys = new LinkedHashSet<String>();
    for (var store : stores) {
      for (var segment : store.segments()) {
        keys.add(segment.key());
      }
    }
    return keys;
  }

  byte[] encode() {
    var out = new StringBuilder();
    out.append(MAGIC).append('\n');
    out.append("generation ").append(generation).append('\n');
    out.append("writer ").append(writer).append('\n');
    out.append("previous ").append(previous.isEmpty() ? "-" : previous).append('\n');
    out.append("vectors ").append(vectorsGeneration).append('\n');
    for (var store : stores) {
      out.append("store ")
          .append(store.name())
          .append(' ')
          .append(store.length())
          .append(' ')
          .append(store.sha256())
          .append(' ')
          .append(store.incarnation())
          .append('\n');
      for (var segment : store.segments()) {
        out.append("segment ")
            .append(store.name())
            .append(' ')
            .append(segment.offset())
            .append(' ')
            .append(segment.length())
            .append(' ')
            .append(segment.sha256())
            .append(' ')
            .append(segment.key())
            .append('\n');
      }
    }
    return out.toString().getBytes(StandardCharsets.UTF_8);
  }

  /**
   * Parses {@link #encode()}'s bytes, refusing anything malformed or non-contiguous.
   *
   * @throws IllegalArgumentException if the bytes are not a well-formed descriptor
   */
  static FloorDescriptor decode(byte[] bytes) {
    var lines = new String(bytes, StandardCharsets.UTF_8).split("\n", -1);
    if (lines.length < 5 || !lines[0].equals(MAGIC)) {
      throw new IllegalArgumentException("not an object-store floor descriptor");
    }
    var generation = Long.parseLong(field(lines[1], "generation"));
    var writer = field(lines[2], "writer");
    var previousField = field(lines[3], "previous");
    var previous = previousField.equals("-") ? "" : previousField;
    var vectors = Long.parseLong(field(lines[4], "vectors"));
    var headers = new LinkedHashMap<String, String[]>();
    var segments = new LinkedHashMap<String, List<Segment>>();
    for (var i = 5; i < lines.length; i++) {
      var line = lines[i];
      if (line.isEmpty()) {
        continue;
      }
      var parts = line.split(" ");
      switch (parts[0]) {
        case "store" -> {
          if (parts.length != 5 || headers.containsKey(parts[1])) {
            throw new IllegalArgumentException("malformed store line: " + line);
          }
          headers.put(parts[1], parts);
          segments.put(parts[1], new ArrayList<>());
        }
        case "segment" -> {
          if (parts.length != 6 || !segments.containsKey(parts[1])) {
            throw new IllegalArgumentException("malformed segment line: " + line);
          }
          segments
              .get(parts[1])
              .add(
                  new Segment(
                      parts[5], Long.parseLong(parts[2]), Long.parseLong(parts[3]), parts[4]));
        }
        default -> throw new IllegalArgumentException("unknown descriptor line: " + line);
      }
    }
    var stores = new ArrayList<Store>();
    for (Map.Entry<String, String[]> header : headers.entrySet()) {
      var parts = header.getValue();
      var length = Long.parseLong(parts[2]);
      var list = segments.get(header.getKey());
      var at = 0L;
      for (var segment : list) {
        if (segment.offset() != at || segment.length() <= 0) {
          throw new IllegalArgumentException(
              "segments of " + header.getKey() + " are not contiguous at " + at);
        }
        at += segment.length();
      }
      if (at != length) {
        throw new IllegalArgumentException(
            "segments of " + header.getKey() + " cover " + at + " of " + length + " bytes");
      }
      stores.add(new Store(header.getKey(), length, parts[3], list, Long.parseLong(parts[4])));
    }
    return new FloorDescriptor(generation, writer, previous, vectors, stores);
  }

  private static String field(String line, String name) {
    if (!line.startsWith(name + " ")) {
      throw new IllegalArgumentException("expected '" + name + "' in descriptor, got: " + line);
    }
    return line.substring(name.length() + 1);
  }
}
