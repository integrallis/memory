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
package com.integrallis.memory.workbench;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.core.dreaming.Change;
import com.integrallis.memory.core.dreaming.Citation;
import com.integrallis.memory.core.dreaming.Deliberation;
import com.integrallis.memory.core.dreaming.DreamStage;
import com.integrallis.memory.core.dreaming.Generation;
import com.integrallis.memory.core.dreaming.Transcript;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;

/**
 * The workbench's demonstration dreaming stage (#29), so the proposal review page has something to
 * review without a model: it finds open memories that say the same thing up to case, whitespace and
 * final punctuation, and proposes closing every older restatement (INVALIDATE) and confirming the
 * newest (VERIFY), each citing both.
 *
 * <p>A demo, not a consolidation algorithm: it was written to exercise the review flow, it has not
 * been measured against anything, and nothing outside this application uses it.
 */
final class RestatementStage implements DreamStage {

  @Override
  public String name() {
    return "restatement (workbench demo)";
  }

  @Override
  public List<Change> propose(Generation generation, List<Transcript> transcripts) {
    var groups = new LinkedHashMap<String, List<MemoryRecord>>();
    for (var record : generation.records()) {
      if (record.validity().isOpenValidity()) {
        groups.computeIfAbsent(normalized(record.content()), k -> new ArrayList<>()).add(record);
      }
    }
    var changes = new ArrayList<Change>();
    for (var group : groups.values()) {
      if (group.size() < 2) {
        continue;
      }
      var ordered = new ArrayList<>(group);
      ordered.sort(
          Comparator.comparing((MemoryRecord r) -> r.validity().recordedAt())
              .thenComparing(MemoryRecord::id));
      var newest = ordered.getLast();
      var cited = new ArrayList<Citation>();
      ordered.forEach(r -> cited.add(new Citation.RecordInput(r.id(), r.contentHash())));
      for (var older : ordered.subList(0, ordered.size() - 1)) {
        changes.add(
            Change.invalidate(
                older.id(),
                Deliberation.of(
                    name(),
                    cited,
                    "restated later as "
                        + newest.id()
                        + "; the older copy no longer adds anything")));
      }
      changes.add(
          Change.verify(
              newest.id(),
              Deliberation.of(
                  name(), cited, "stated " + ordered.size() + " times; the newest copy stands")));
    }
    return changes;
  }

  private static String normalized(String content) {
    return content
        .toLowerCase(Locale.ROOT)
        .replaceAll("\\s+", " ")
        .replaceAll("[.!?\\s]+$", "")
        .strip();
  }
}
