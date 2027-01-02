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
package com.integrallis.memory.spring.ai.session;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.session.Session;
import org.springframework.ai.session.SessionEvent;
import org.springframework.ai.session.compaction.SummaryRequest;

/**
 * Writes one local model's dialogue summaries for the #447 qualification, through the public {@link
 * LocalSessionSummarizer} a Spring AI application gets: its builder defaults (512 generated tokens,
 * an 8192-token context), Spring AI's own compaction prompt, greedy decoding.
 *
 * <p>Each dialogue line becomes one user event whose text is the line itself ({@code Speaker:
 * utterance}), and the whole dialogue is the covered span, with no prior summary and nothing
 * preserved. {@link #premise(List)} is the conversation block the prompt carries, the text the
 * faithfulness scorer checks the summary against; a unit test pins it to what Spring AI sends.
 *
 * <p>Arguments: {@code <items.jsonl> <out.jsonl> <modeljars:group:artifact:version>}. The output is
 * appended and a rerun skips items already written, so an interrupted run resumes. The protocol's
 * kill criterion is enforced here: after 20 items, a failure or blank rate above 10% stops the run
 * with exit code 3.
 */
public final class DialogueSummaryRun {
  private static final ObjectMapper JSON = new ObjectMapper();

  /** The protocol's kill criterion: the minimum items before it applies, and the rate. */
  static final int KILL_MINIMUM = 20;

  static final double KILL_RATE = 0.10;

  private DialogueSummaryRun() {}

  /** One dialogue line per user event, in order, with its speaker kept in the text. */
  static List<SessionEvent> events(List<String> lines) {
    var events = new ArrayList<SessionEvent>();
    for (var line : lines) {
      events.add(
          SessionEvent.builder().sessionId("dialogue").message(new UserMessage(line)).build());
    }
    return events;
  }

  /** The request Spring AI's compaction would hand a summarizer for the whole dialogue. */
  static SummaryRequest request(List<String> lines) {
    return new SummaryRequest(
        Session.builder().id("dialogue").build(), List.of(), events(lines), List.of());
  }

  /** The conversation block of Spring AI's summary prompt for these lines. */
  static String premise(List<String> lines) {
    var text = new StringBuilder();
    for (var line : lines) text.append("User: ").append(line).append('\n');
    return text.toString();
  }

  /** Lower-case hex SHA-256 of {@code text}'s UTF-8 bytes. */
  static String sha256(String text) {
    try {
      return java.util.HexFormat.of()
          .formatHex(
              java.security.MessageDigest.getInstance("SHA-256")
                  .digest(text.getBytes(StandardCharsets.UTF_8)));
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /** The kill criterion over the items so far. */
  static boolean killed(int attempted, int failedOrBlank) {
    return attempted >= KILL_MINIMUM && failedOrBlank > KILL_RATE * attempted;
  }

  public static void main(String[] args) throws IOException {
    if (args.length != 3) {
      System.err.println("usage: DialogueSummaryRun <items.jsonl> <out.jsonl> <coordinate>");
      System.exit(2);
    }
    var items = Path.of(args[0]);
    var out = Path.of(args[1]);
    var coordinate = args[2];
    Set<String> done = new HashSet<>();
    int attempted = 0;
    int bad = 0;
    if (Files.exists(out)) {
      for (var line : Files.readAllLines(out, StandardCharsets.UTF_8)) {
        if (line.isBlank()) continue;
        var row = JSON.readTree(line);
        done.add(row.get("key").asText());
        attempted++;
        if (!"ok".equals(row.get("status").asText())) bad++;
      }
    }
    try (var summarizer = LocalSessionSummarizer.builder(coordinate).build()) {
      for (var line : Files.readAllLines(items, StandardCharsets.UTF_8)) {
        if (line.isBlank()) continue;
        var item = JSON.readTree(line);
        var key = item.get("key").asText();
        if (done.contains(key)) continue;
        var lines = new ArrayList<String>();
        item.get("lines").forEach(l -> lines.add(l.asText()));
        var row = JSON.createObjectNode();
        row.put("key", key);
        row.put("coordinate", coordinate);
        // The dialogue's licence keeps it out of the committed record; its hash ties the row to it.
        row.put("premiseSha256", sha256(premise(lines)));
        summarize(summarizer, lines, row);
        attempted++;
        if (!"ok".equals(row.get("status").asText())) bad++;
        Files.writeString(
            out,
            JSON.writeValueAsString(row) + "\n",
            StandardCharsets.UTF_8,
            StandardOpenOption.CREATE,
            StandardOpenOption.APPEND);
        System.out.printf(
            "%s %s (%d done, %d failed or blank)%n", key, row.get("status"), attempted, bad);
        if (killed(attempted, bad)) {
          System.err.printf(
              "kill criterion: %d of %d failed or blank, above %.0f%%%n",
              bad, attempted, KILL_RATE * 100);
          System.exit(3);
        }
      }
    }
  }

  private static void summarize(
      LocalSessionSummarizer summarizer, List<String> lines, ObjectNode row) {
    try {
      var messages = summarizer.summarize(request(lines));
      var summary =
          messages.stream()
              .filter(m -> m.getMetadata().containsKey(LocalSessionSummarizer.MODEL))
              .findFirst();
      if (summary.isEmpty()
          || summary.get().getText() == null
          || summary.get().getText().isBlank()) {
        row.put("status", "blank");
        return;
      }
      row.put("status", "ok");
      row.put("summary", summary.get().getText());
      row.put(
          "model", String.valueOf(summary.get().getMetadata().get(LocalSessionSummarizer.MODEL)));
      row.put(
          "route", String.valueOf(summary.get().getMetadata().get(LocalSessionSummarizer.ROUTE)));
    } catch (RuntimeException e) {
      row.put("status", "failed");
      row.put("error", e.getClass().getName() + ": " + e.getMessage());
    }
  }
}
