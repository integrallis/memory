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
package com.integrallis.memory.e2e;

import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * A fixed sample of LongMemEval-S questions (MIT; Wu et al., ICLR 2025), retrieval only.
 *
 * <p>Each question's haystack is ingested through the REST API the way {@code
 * memory-bench/harness/run_longmemeval.py} does it ({@code ingest} and {@code store_turn}, lines
 * 197-270): one memory per non-empty USER turn, in a fresh user per question under namespace {@code
 * longmemeval}, with authority {@code IMPORT}, source {@code longmemeval}, the session id as {@code
 * sessionId} and the session's date as {@code occurredAt} (seconds set to the turn index, capped at
 * 59), four concurrent writers. The question is then searched with {@code limit = k}, and a hit is
 * the evidence when its (sessionId, text) is a user turn the dataset flags {@code has_answer}.
 *
 * <p>The outcome per question (evidence in the top k, or not) is pinned in the scenario file from a
 * run of the current build. Any difference fails, in either direction: a question that starts to
 * hit is a change in retrieval too, and is re-pinned deliberately rather than absorbed.
 *
 * <p>The dataset is fetched from the URL {@code memory-bench}'s {@code DatasetSource} pins ({@code
 * DatasetSource.java:76-81}), verified against the same SHA-256, and cached outside the repository;
 * datasets never enter it (WORKING-AGREEMENT.md).
 */
final class LongMemEvalSample {

  static final String URL =
      "https://huggingface.co/datasets/xiaowu0162/longmemeval-cleaned/resolve/main/longmemeval_s_cleaned.json";
  static final String SHA256 = "d6f21ea9d60a0d56f34a05b609c79c88a451d2ae03597821ea3d5a9678c3a442";
  private static final String NAMESPACE = "longmemeval";
  private static final DateTimeFormatter STAMP =
      DateTimeFormatter.ofPattern("yyyy/MM/dd '('EEE')' HH:mm", Locale.ENGLISH);

  private record Turn(String sessionId, String text, String occurredAt, boolean evidence) {}

  private record Question(String id, String type, String question, List<Turn> turns) {}

  private final JsonNode args;
  private final ServerClient http;

  LongMemEvalSample(JsonNode args, ServerClient http) {
    this.args = args;
    this.http = http;
  }

  void run() {
    var k = args.path("k").asInt(5);
    var pinned = new LinkedHashMap<String, JsonNode>();
    args.path("questions")
        .forEach(
            q -> {
              // YAML reads an unquoted 1e043500 as a number (Infinity): an id must be quoted.
              if (!q.path("id").isTextual()) {
                throw new IllegalArgumentException("quote every question id; read " + q);
              }
              pinned.put(q.path("id").asText(), q);
            });
    var questions = read(dataset(), pinned.keySet());
    var report = new ArrayList<String>();
    var differences = new ArrayList<String>();
    for (var id : pinned.keySet()) {
      var question = questions.get(id);
      if (question == null) {
        throw new AssertionError("question " + id + " is not in the dataset");
      }
      var spec = pinned.get(id);
      if (!spec.path("type").asText().equals(question.type())) {
        throw new AssertionError(
            id + " is " + question.type() + ", the scenario says " + spec.path("type").asText());
      }
      var started = System.nanoTime();
      ingest(question);
      var ingestSeconds = (System.nanoTime() - started) / 1_000_000_000L;
      var rank = evidenceRank(question, k);
      var outcome = rank > 0 ? "hit" : "miss";
      var expected = spec.path("expect").asText();
      var line =
          String.format(
              "%s %-20s turns=%d ingest=%ds evidence-rank=%s outcome=%s pinned=%s",
              id,
              question.type(),
              question.turns().size(),
              ingestSeconds,
              rank > 0 ? Integer.toString(rank) : "none@" + k,
              outcome,
              expected);
      System.out.println("[e2e] longmemeval " + line);
      report.add(line);
      if (!outcome.equals(expected)) {
        differences.add(line);
      }
    }
    System.out.println("[e2e] longmemeval sample, k=" + k + ":\n  " + String.join("\n  ", report));
    if (!differences.isEmpty()) {
      throw new AssertionError(
          "LongMemEval-S retrieval moved from the pinned outcome (re-pin deliberately if the change"
              + " is intended):\n  "
              + String.join("\n  ", differences));
    }
  }

  private void ingest(Question question) {
    var user = "lme-" + question.id();
    try (var pool = Executors.newFixedThreadPool(4)) {
      var futures = new ArrayList<Future<Integer>>();
      for (var turn : question.turns()) {
        var body = new LinkedHashMap<String, Object>();
        body.put("text", turn.text());
        body.put("memoryType", "semantic");
        body.put("authority", "IMPORT");
        body.put("userId", user);
        body.put("namespace", NAMESPACE);
        body.put("sessionId", turn.sessionId());
        body.put("source", "longmemeval");
        body.put("topics", List.of("longmemeval"));
        body.put("occurredAt", turn.occurredAt());
        futures.add(pool.submit(() -> http.send("POST", "/api/v1/memories", body).status()));
      }
      var failed = 0;
      for (var future : futures) {
        if (future.get() != 201) {
          failed++;
        }
      }
      if (failed > 0) {
        throw new AssertionError(
            failed + " of " + futures.size() + " stores failed for " + question.id());
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("interrupted ingesting " + question.id(), e);
    } catch (ExecutionException e) {
      throw new AssertionError("ingesting " + question.id() + " failed: " + e.getCause(), e);
    }
  }

  /** The 1-based rank of the first evidence turn in the top k, or 0. */
  private int evidenceRank(Question question, int k) {
    var evidence = new LinkedHashSet<String>();
    question.turns().stream()
        .filter(Turn::evidence)
        .forEach(t -> evidence.add(t.sessionId() + "\u0000" + t.text()));
    var body = new LinkedHashMap<String, Object>();
    body.put("query", question.question());
    body.put("userId", "lme-" + question.id());
    body.put("namespace", NAMESPACE);
    body.put("limit", k);
    var response = http.send("POST", "/api/v1/memories/search", body);
    if (response.status() != 200) {
      throw new AssertionError("search for " + question.id() + " answered " + response.status());
    }
    var hits = response.body().path("data");
    for (var i = 0; i < Math.min(k, hits.size()); i++) {
      var hit = hits.get(i);
      if (evidence.contains(
          hit.path("sessionId").asText() + "\u0000" + hit.path("text").asText().strip())) {
        return i + 1;
      }
    }
    return 0;
  }

  /** Streams the 277 MB file once and keeps only the named questions. */
  private static Map<String, Question> read(Path file, Set<String> wanted) {
    var out = new LinkedHashMap<String, Question>();
    var mapper = ServerClient.JSON;
    try (var parser = mapper.getFactory().createParser(file.toFile())) {
      if (parser.nextToken() != JsonToken.START_ARRAY) {
        throw new IllegalStateException("expected a JSON array at the root of " + file);
      }
      while (parser.nextToken() == JsonToken.START_OBJECT && out.size() < wanted.size()) {
        JsonNode entry = mapper.readTree(parser);
        var id = entry.path("question_id").asText();
        if (wanted.contains(id)) {
          out.put(id, question(entry));
        }
      }
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read " + file, e);
    }
    return out;
  }

  private static Question question(JsonNode entry) {
    var turns = new ArrayList<Turn>();
    var ids = entry.path("haystack_session_ids");
    var dates = entry.path("haystack_dates");
    var sessions = entry.path("haystack_sessions");
    for (var s = 0; s < ids.size(); s++) {
      var when = LocalDateTime.parse(dates.path(s).asText().strip(), STAMP);
      var session = sessions.path(s);
      for (var t = 0; t < session.size(); t++) {
        var turn = session.path(t);
        var content = turn.path("content").asText("").strip();
        if (!"user".equals(turn.path("role").asText()) || content.isEmpty()) {
          continue;
        }
        var occurred = when.withSecond(Math.min(59, t)).toInstant(ZoneOffset.UTC).toString();
        turns.add(
            new Turn(ids.path(s).asText(), content, occurred, turn.path("has_answer").asBoolean()));
      }
    }
    return new Question(
        entry.path("question_id").asText(),
        entry.path("question_type").asText(),
        entry.path("question").asText(),
        List.copyOf(turns));
  }

  /** The dataset, from the cache when its bytes match, otherwise downloaded and then verified. */
  static Path dataset() {
    var cached = E2eSettings.datasetCache().resolve("longmemeval-s.json");
    if (Files.isRegularFile(cached)) {
      return verified(cached);
    }
    System.out.println("[e2e] fetching LongMemEval-S from " + URL + " into " + cached);
    try {
      Files.createDirectories(cached.getParent());
      var partial = cached.resolveSibling(cached.getFileName() + ".partial");
      try (var client =
          HttpClient.newBuilder()
              .followRedirects(HttpClient.Redirect.NORMAL)
              .connectTimeout(Duration.ofSeconds(30))
              .build()) {
        var response =
            client.send(
                HttpRequest.newBuilder(URI.create(URL)).timeout(Duration.ofMinutes(20)).build(),
                HttpResponse.BodyHandlers.ofFile(partial));
        if (response.statusCode() != 200) {
          Files.deleteIfExists(partial);
          throw new IllegalStateException("fetching " + URL + " returned " + response.statusCode());
        }
      }
      Files.move(partial, cached, StandardCopyOption.REPLACE_EXISTING);
      return verified(cached);
    } catch (IOException e) {
      throw new UncheckedIOException("cannot fetch " + URL, e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted fetching " + URL, e);
    }
  }

  private static Path verified(Path file) {
    try (var in = Files.newInputStream(file)) {
      var digest = MessageDigest.getInstance("SHA-256");
      var buffer = new byte[1 << 16];
      for (var read = in.read(buffer); read > 0; read = in.read(buffer)) {
        digest.update(buffer, 0, read);
      }
      var actual = HexFormat.of().formatHex(digest.digest());
      if (!actual.equals(SHA256)) {
        throw new IllegalStateException(
            file + " has sha256 " + actual + ", expected " + SHA256 + "; not the pinned dataset");
      }
      return file;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
