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
package com.integrallis.memory.bench;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.core.dreaming.Change;
import com.integrallis.memory.core.dreaming.Citation;
import com.integrallis.memory.core.dreaming.Dream;
import com.integrallis.memory.core.dreaming.DreamStages;
import com.integrallis.memory.core.dreaming.Generation;
import com.integrallis.memory.core.dreaming.Transcript;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/** Runs the real proposal-only dreaming stages on native transcript-shaped generations. */
public final class DreamStageApplicability {
  private static final Clock CLOCK =
      Clock.fixed(Instant.parse("2030-01-01T00:00:00Z"), ZoneOffset.UTC);

  private DreamStageApplicability() {}

  static Map<String, Object> measure(JsonNode input) {
    var dataset = input.required("dataset").asText();
    var unit = input.required("unitId").asText();
    var scope = MemoryScope.of("dream-stage-bench", dataset + "-" + unit);
    var records = new ArrayList<MemoryRecord>();
    var transcripts = new ArrayList<Transcript>();
    var held = new HashSet<String>();
    var sessions = new HashSet<String>();
    for (var session : input.required("sessions")) {
      var sid = session.required("id").asText();
      if (!sessions.add(sid)) throw new IllegalArgumentException("duplicate session identity");
      var at = Instant.parse(session.required("at").asText());
      var messages = new ArrayList<MemoryMessage>();
      for (var turn : session.required("turns")) {
        var id = turn.required("id").asText();
        if (!held.add(id)) throw new IllegalArgumentException("duplicate turn identity");
        var text = turn.required("text").asText();
        var role = turn.required("role").asText();
        var speaker = turn.required("speaker").asText();
        records.add(
            MemoryRecord.create(
                id,
                scope.withSession(sid),
                MemoryType.EPISODIC,
                text,
                Map.of("authority", "IMPORT", "nativeRole", role, "nativeSpeaker", speaker),
                at));
        messages.add(
            new MemoryMessage(
                MemoryMessage.Role.valueOf(role), text, at, Optional.empty(), false, id));
      }
      transcripts.add(new Transcript(sid, Optional.empty(), messages, Optional.empty()));
    }
    var generation = new Generation(scope, records, Optional.empty());
    var before = generation.contentHash();
    var arms = new ArrayList<Map<String, Object>>();
    var selections = new ArrayList<List<String>>();
    selections.add(List.of());
    DreamStages.NAMES.forEach(name -> selections.add(List.of(name)));
    selections.add(DreamStages.NAMES);
    for (var selected : selections) {
      var dream = selected.isEmpty() ? Dream.noop(CLOCK) : DreamStages.of(CLOCK).dream(selected);
      var proposal = dream.propose(scope, generation, transcripts);
      if (!proposal.stages().equals(selected) || !generation.contentHash().equals(before))
        throw new IllegalStateException("stage reporting or input immutability failed");
      var arm = new LinkedHashMap<String, Object>();
      arm.put("stages", proposal.stages());
      arm.put("proposalId", proposal.id());
      arm.put("changes", proposal.changes().stream().map(DreamStageApplicability::change).toList());
      arms.add(arm);
    }
    var row = new LinkedHashMap<String, Object>();
    row.put("dataset", dataset);
    row.put("unitId", unit);
    row.put("generationHash", before);
    row.put(
        "records",
        generation.records().stream()
            .map(
                record ->
                    Map.of(
                        "id",
                        record.id(),
                        "session",
                        record.scope().sessionId().orElseThrow(),
                        "at",
                        record.validity().recordedAt().toString(),
                        "contentHash",
                        record.contentHash(),
                        "textSha256",
                        sha(record.content()),
                        "speakerSha256",
                        sha(record.metadata().get("nativeSpeaker")),
                        "role",
                        record.metadata().get("nativeRole")))
            .toList());
    row.put(
        "transcripts",
        transcripts.stream()
            .map(
                t ->
                    Map.of(
                        "id", t.sessionId(), "turns", t.messages().size(), "hash", t.contentHash()))
            .toList());
    row.put("arms", arms);
    return row;
  }

  private static Map<String, Object> change(Change change) {
    var out = new LinkedHashMap<String, Object>();
    out.put("operation", change.operation().name());
    out.put("stage", change.deliberation().stage());
    out.put("authority", change.deliberation().authority().name());
    out.put("target", change.target().orElse(null));
    out.put("survivor", change.survivor().orElse(null));
    out.put(
        "inputs",
        change.deliberation().inputs().stream()
            .map(
                input ->
                    switch (input) {
                      case Citation.RecordInput r ->
                          Map.<String, Object>of("record", r.recordId(), "hash", r.contentHash());
                      case Citation.TranscriptSpan t ->
                          Map.<String, Object>of(
                              "session", t.sessionId(), "from", t.from(), "to", t.to());
                    })
            .toList());
    out.put(
        "record",
        change
            .record()
            .map(
                r ->
                    Map.of(
                        "id",
                        r.id(),
                        "contentHash",
                        r.contentHash(),
                        "textSha256",
                        sha(r.content()),
                        "characters",
                        r.content().length(),
                        "metadata",
                        new TreeMap<>(r.metadata())))
            .orElse(null));
    return out;
  }

  /**
   * Runs one bounded replicate; native dialogue remains in the external prepared input.
   *
   * @param args new output directory and prepared native transcript JSONL
   * @throws Exception if execution, input or output is invalid
   */
  public static void main(String[] args) throws Exception {
    if (args.length != 2) throw new IllegalArgumentException("expected output and prepared input");
    var out = Path.of(args[0]);
    Files.createDirectory(out);
    var mapper = new ObjectMapper();
    var receipt = new LinkedHashMap<String, Object>();
    receipt.put("startedAt", Instant.now().toString());
    receipt.put("preparedSha256", sha(Files.readString(Path.of(args[1]))));
    receipt.put("java", System.getProperty("java.runtime.version"));
    receipt.put("maxHeapBytes", Runtime.getRuntime().maxMemory());
    mapper.writerWithDefaultPrettyPrinter().writeValue(out.resolve("run.json").toFile(), receipt);
    int completed = 0;
    try (var lines = Files.lines(Path.of(args[1]))) {
      for (var line : (Iterable<String>) lines::iterator) {
        var row = measure(mapper.readTree(line));
        Files.writeString(
            out.resolve("units.jsonl"),
            mapper.writeValueAsString(row) + "\n",
            StandardOpenOption.CREATE,
            StandardOpenOption.APPEND);
        if (++completed % 10 == 0) System.out.println("completed " + completed + "/135");
      }
    }
    if (completed != 135) throw new IllegalStateException("native unit count changed");
    receipt.put("completedUnits", completed);
    receipt.put("finishedAt", Instant.now().toString());
    receipt.put("unitsSha256", sha(Files.readString(out.resolve("units.jsonl"))));
    mapper.writerWithDefaultPrettyPrinter().writeValue(out.resolve("run.json").toFile(), receipt);
  }

  private static String sha(String text) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
    } catch (java.security.NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }
}
