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
package com.integrallis.memory.core;

import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.WorkingMemory;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/** Engine-owned coverage of every turn supplied to a rolling session summary. */
final class SessionSummarySources {
  static final String KEY = "wm.summarySources";

  private SessionSummarySources() {}

  static Optional<Set<String>> read(WorkingMemory memory) {
    var encoded = memory.data().get(KEY);
    if (encoded == null) return Optional.empty();
    var incarnation = memory.data().get(WorkingMemorySessions.INCARNATION_KEY);
    if (incarnation == null || incarnation.isBlank())
      throw new UnsupportedOperationException("session summary has no incarnation");
    var parts = encoded.split("\n", -1);
    if (parts.length != 2
        || memory.summary().isEmpty()
        || !parts[0].equals(hash(memory.summary().orElseThrow()))) {
      throw new UnsupportedOperationException("session summary source proof differs from its text");
    }
    var ids = new HashSet<String>();
    if (!parts[1].isEmpty()) {
      for (var value : parts[1].split(",", -1)) {
        var refs = WorkingMemorySessions.TurnRef.decodeAll(value);
        if (refs.size() != 1 || !refs.getFirst().encode().equals(value))
          throw new UnsupportedOperationException("malformed session summary source proof");
        var ref = refs.getFirst();
        if (!memory.scope().sessionId().orElseThrow().equals(ref.sessionId())
            || !ref.incarnation().equals(incarnation)
            || ref.turnId().isBlank()
            || !ids.add(ref.turnId())) {
          throw new UnsupportedOperationException(
              "session summary sources have a different identity");
        }
      }
    }
    return Optional.of(Set.copyOf(ids));
  }

  static String compacted(WorkingMemory memory, List<MemoryMessage> folded, String summary) {
    var prior = read(memory);
    if (memory.summary().filter(text -> !text.isBlank()).isPresent() && prior.isEmpty())
      return null;
    var ids = new HashSet<>(prior.orElse(Set.of()));
    folded.stream()
        .filter(turn -> !turn.isFailed() && !memory.isHidden(turn))
        .map(MemoryMessage::turnId)
        .forEach(ids::add);
    var session = memory.scope().sessionId().orElseThrow();
    var incarnation = memory.data().get(WorkingMemorySessions.INCARNATION_KEY);
    if (incarnation == null) return null;
    var sources =
        ids.stream()
            .sorted()
            .map(id -> new WorkingMemorySessions.TurnRef(session, incarnation, id).encode())
            .collect(Collectors.joining(","));
    return hash(summary) + "\n" + sources;
  }

  private static String hash(String text) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }
}
