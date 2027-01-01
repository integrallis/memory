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

import com.integrallis.memory.api.erasure.ErasureCertificate.SourceTurn;
import com.integrallis.memory.api.model.MemoryRecord;
import java.util.HashSet;
import java.util.Set;

/** Strict provenance decoding for erasure: malformed references cannot mean no source. */
final class SelectedSourceTurns {
  private SelectedSourceTurns() {}

  static Set<SourceTurn> of(MemoryRecord record) {
    var turns = new HashSet<SourceTurn>();
    var local = record.metadata().get(WorkingMemorySessions.SOURCE_TURNS);
    var incarnation = record.metadata().get(WorkingMemorySessions.SOURCE_SESSION);
    if (local != null) {
      var session =
          record
              .scope()
              .sessionId()
              .orElseThrow(
                  () -> new UnsupportedOperationException("source turns have no session identity"));
      if (local.isBlank() || incarnation == null || incarnation.isBlank())
        throw new UnsupportedOperationException("source turns have no exact incarnation");
      for (var turn : local.split(",", -1)) {
        if (turn.isBlank() || !turn.equals(turn.strip()))
          throw new UnsupportedOperationException("malformed source-turn identity");
        turns.add(new SourceTurn(session, incarnation, turn));
      }
    }
    var cross = record.metadata().get(WorkingMemorySessions.SOURCE_TURN_REFS);
    if (cross != null) {
      if (cross.isBlank()) throw new UnsupportedOperationException("empty source-turn references");
      for (var encoded : cross.split(",", -1)) {
        var decoded = WorkingMemorySessions.TurnRef.decodeAll(encoded);
        if (decoded.size() != 1 || !decoded.getFirst().encode().equals(encoded))
          throw new UnsupportedOperationException("malformed source-turn reference");
        var ref = decoded.getFirst();
        try {
          turns.add(new SourceTurn(ref.sessionId(), ref.incarnation(), ref.turnId()));
        } catch (IllegalArgumentException malformed) {
          throw new UnsupportedOperationException("incomplete source-turn reference", malformed);
        }
      }
    }
    // A note its writer wrote (#460) has no source turns to name: it is selected by its author.
    if (record.scope().sessionId().isPresent()
        && turns.isEmpty()
        && !"true".equals(record.metadata().get(WorkingMemorySessions.AUTHORED_NOTE)))
      throw new UnsupportedOperationException("session record has no exact source-turn provenance");
    return Set.copyOf(turns);
  }
}
