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
import java.util.regex.Pattern;

/**
 * The {@code corpus} step: a slice of a published, SHA-256-pinned dataset ingested through the REST
 * API, one fresh user per item, then each item's question searched and its outcome compared with
 * the one pinned in the scenario.
 *
 * <pre>
 * - corpus:
 *     dataset:
 *       name: hotpotqa              # the cache file is &lt;name&gt;.json in the dataset cache
 *       url: https://...            # optional: fetched into the cache when the file is absent
 *       sha256: 3ad9c0...           # required: the step refuses a corpus without one
 *       license: "..."              # required: whose data it is, under what terms
 *     format: hotpotqa              # hotpotqa (HotpotQA, 2WikiMultihopQA) | longmemeval
 *     namespace: corpus-hotpotqa    # default corpus
 *     k: 5                          # default 5
 *     items:
 *       - {id: "5abe953b5542993f32c2a170", expect: "2/2"}
 * </pre>
 *
 * <p>An item's outcome is {@code found/evidence}: how many of its evidence documents are among the
 * first {@code k} results, out of how many it has. Any difference from the pin fails, in either
 * direction, and is re-pinned deliberately, as the {@code longmemeval} step's outcomes are.
 *
 * <p>Formats, read from the files themselves:
 *
 * <ul>
 *   <li>{@code hotpotqa}: an array of {@code {_id, question, context: [[title, [sentences]]],
 *       supporting_facts: [[title, sentence index]]}}, the shape of HippoRAG's {@code
 *       reproduce/dataset/hotpotqa.json} and {@code 2wikimultihopqa.json}. One memory per context
 *       paragraph, {@code "<title>: <sentences joined by a space>"}; the evidence is every
 *       paragraph whose title a supporting fact names.
 *   <li>{@code longmemeval}: an array of {@code {question_id, question, haystack_session_ids,
 *       haystack_dates, haystack_sessions}} (LongMemEval-S cleaned). One memory per non-empty user
 *       turn with its session id and date, as {@link LongMemEvalSample} ingests it; the evidence is
 *       every user turn flagged {@code has_answer}.
 * </ul>
 *
 * <p>Published data only: a quality assertion over a corpus somebody wrote scores that author's
 * assumptions. The pin is the guard: a dataset named without its SHA-256 is refused before anything
 * is read, and a file whose bytes hash differently is refused rather than used. Datasets stay in
 * the cache outside the repository.
 */
final class CorpusStep {

  private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
  private static final DateTimeFormatter LME_STAMP =
      DateTimeFormatter.ofPattern("yyyy/MM/dd '('EEE')' HH:mm", Locale.ENGLISH);

  /** One stored document: its text, and session and date when the format has them. */
  record Document(String text, String sessionId, String occurredAt, boolean evidence) {}

  /** One item: an id, the question searched, and the documents ingested for it. */
  record Item(String id, String question, List<Document> documents) {}

  private final JsonNode args;
  private final ServerClient http;
  private final Path cache;

  CorpusStep(JsonNode args, ServerClient http, Path cache) {
    this.args = args;
    this.http = http;
    this.cache = cache;
  }

  void run() {
    var dataset = args.path("dataset");
    var name = required(dataset, "name");
    var sha256 = dataset.path("sha256").asText("").strip();
    if (!SHA256.matcher(sha256).matches()) {
      throw new IllegalArgumentException(
          "corpus '"
              + name
              + "' names no sha256 (64 lowercase hex): a corpus is a published dataset pinned to"
              + " its bytes, never data written for the test");
    }
    required(dataset, "license");
    var format = args.path("format").asText("");
    if (!format.equals("hotpotqa") && !format.equals("longmemeval")) {
      throw new IllegalArgumentException(
          "corpus format is hotpotqa or longmemeval; not '" + format + "'");
    }
    var k = args.path("k").asInt(5);
    var namespace = args.path("namespace").asText("corpus");
    var pinned = new LinkedHashMap<String, String>();
    args.path("items")
        .forEach(
            item -> {
              if (!item.path("id").isTextual()) {
                throw new IllegalArgumentException("quote every item id; read " + item);
              }
              pinned.put(item.path("id").asText(), required(item, "expect"));
            });
    if (pinned.isEmpty()) {
      throw new IllegalArgumentException("corpus '" + name + "' pins no items");
    }
    var file = resolve(name, dataset.path("url").asText(""), sha256);
    var items = read(file, format, pinned.keySet());
    var report = new ArrayList<String>();
    var differences = new ArrayList<String>();
    for (var entry : pinned.entrySet()) {
      var item = items.get(entry.getKey());
      if (item == null) {
        throw new AssertionError("item " + entry.getKey() + " is not in " + name);
      }
      var user = name + "-" + item.id();
      ingest(name, namespace, user, item);
      var outcome = outcome(namespace, user, item, k);
      var line =
          String.format(
              "%s documents=%d outcome=%s pinned=%s",
              item.id(), item.documents().size(), outcome, entry.getValue());
      System.out.println("[e2e] corpus " + name + " " + line);
      report.add(line);
      if (!outcome.equals(entry.getValue())) {
        differences.add(line);
      }
    }
    System.out.println("[e2e] corpus " + name + " k=" + k + ":\n  " + String.join("\n  ", report));
    if (!differences.isEmpty()) {
      throw new AssertionError(
          "corpus "
              + name
              + " moved from the pinned outcomes (re-pin deliberately if the change is intended):"
              + "\n  "
              + String.join("\n  ", differences));
    }
  }

  private static String required(JsonNode node, String field) {
    var value = node.path(field).asText("").strip();
    if (value.isEmpty()) {
      throw new IllegalArgumentException("corpus step needs '" + field + "'; read " + node);
    }
    return value;
  }

  private void ingest(String source, String namespace, String user, Item item) {
    try (var pool = Executors.newFixedThreadPool(4)) {
      var futures = new ArrayList<Future<Integer>>();
      for (var document : item.documents()) {
        var body = new LinkedHashMap<String, Object>();
        body.put("text", document.text());
        body.put("memoryType", "semantic");
        body.put("authority", "IMPORT");
        body.put("userId", user);
        body.put("namespace", namespace);
        body.put("source", source);
        if (document.sessionId() != null) {
          body.put("sessionId", document.sessionId());
        }
        if (document.occurredAt() != null) {
          body.put("occurredAt", document.occurredAt());
        }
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
            failed + " of " + futures.size() + " stores failed for " + item.id());
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("interrupted ingesting " + item.id(), e);
    } catch (ExecutionException e) {
      throw new AssertionError("ingesting " + item.id() + " failed: " + e.getCause(), e);
    }
  }

  /** {@code found/evidence}: distinct evidence documents among the first k results. */
  private String outcome(String namespace, String user, Item item, int k) {
    var evidence = new LinkedHashSet<String>();
    item.documents().stream().filter(Document::evidence).forEach(d -> evidence.add(keyOf(d)));
    var body = new LinkedHashMap<String, Object>();
    body.put("query", item.question());
    body.put("userId", user);
    body.put("namespace", namespace);
    body.put("limit", k);
    var response = http.send("POST", "/api/v1/memories/search", body);
    if (response.status() != 200) {
      throw new AssertionError("search for " + item.id() + " answered " + response.status());
    }
    var hits = response.body().path("data");
    var found = new LinkedHashSet<String>();
    for (var i = 0; i < Math.min(k, hits.size()); i++) {
      var hit = hits.get(i);
      var sessionId = hit.path("sessionId");
      var key =
          keyOf(
              new Document(
                  hit.path("text").asText().strip(),
                  sessionId.isMissingNode() || sessionId.isNull() ? null : sessionId.asText(),
                  null,
                  false));
      if (evidence.contains(key)) {
        found.add(key);
      }
    }
    return found.size() + "/" + evidence.size();
  }

  private static String keyOf(Document document) {
    return (document.sessionId() == null ? "" : document.sessionId()) + "\u0000" + document.text();
  }

  /** The dataset file in the cache, fetched first when absent and a URL is given; verified. */
  Path resolve(String name, String url, String sha256) {
    var cached = cache.resolve(name + ".json");
    if (!Files.isRegularFile(cached)) {
      if (url.isBlank()) {
        throw new IllegalStateException(
            "corpus '" + name + "' is not in the dataset cache (" + cached + ") and has no url");
      }
      if (!url.startsWith("https://")) {
        throw new IllegalArgumentException("corpus url must be https: " + url);
      }
      fetch(url, cached);
    }
    var actual = sha256(cached);
    if (!actual.equals(sha256)) {
      throw new IllegalStateException(
          cached + " has sha256 " + actual + ", expected " + sha256 + "; not the pinned dataset");
    }
    return cached;
  }

  private static void fetch(String url, Path target) {
    System.out.println("[e2e] fetching corpus from " + url + " into " + target);
    try {
      Files.createDirectories(target.getParent());
      var partial = target.resolveSibling(target.getFileName() + ".partial");
      try (var client =
          HttpClient.newBuilder()
              .followRedirects(HttpClient.Redirect.NORMAL)
              .connectTimeout(Duration.ofSeconds(30))
              .build()) {
        var response =
            client.send(
                HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofMinutes(20)).build(),
                HttpResponse.BodyHandlers.ofFile(partial));
        if (response.statusCode() != 200) {
          Files.deleteIfExists(partial);
          throw new IllegalStateException("fetching " + url + " returned " + response.statusCode());
        }
      }
      Files.move(partial, target, StandardCopyOption.REPLACE_EXISTING);
    } catch (IOException e) {
      throw new UncheckedIOException("cannot fetch " + url, e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted fetching " + url, e);
    }
  }

  private static String sha256(Path file) {
    try (var in = Files.newInputStream(file)) {
      var digest = MessageDigest.getInstance("SHA-256");
      var buffer = new byte[1 << 16];
      for (var read = in.read(buffer); read > 0; read = in.read(buffer)) {
        digest.update(buffer, 0, read);
      }
      return HexFormat.of().formatHex(digest.digest());
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /** Streams the file's root array once and keeps only the wanted items. */
  static Map<String, Item> read(Path file, String format, Set<String> wanted) {
    var idField = format.equals("hotpotqa") ? "_id" : "question_id";
    var out = new LinkedHashMap<String, Item>();
    var mapper = ServerClient.JSON;
    try (var parser = mapper.getFactory().createParser(file.toFile())) {
      if (parser.nextToken() != JsonToken.START_ARRAY) {
        throw new IllegalStateException("expected a JSON array at the root of " + file);
      }
      while (parser.nextToken() == JsonToken.START_OBJECT && out.size() < wanted.size()) {
        JsonNode entry = mapper.readTree(parser);
        var id = entry.path(idField).asText();
        if (wanted.contains(id)) {
          out.put(id, format.equals("hotpotqa") ? hotpotqa(entry) : longmemeval(entry));
        }
      }
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read " + file, e);
    }
    return out;
  }

  private static Item hotpotqa(JsonNode entry) {
    var supporting = new LinkedHashSet<String>();
    entry.path("supporting_facts").forEach(fact -> supporting.add(fact.path(0).asText()));
    var documents = new ArrayList<Document>();
    for (var paragraph : entry.path("context")) {
      var title = paragraph.path(0).asText();
      var sentences = new ArrayList<String>();
      paragraph.path(1).forEach(s -> sentences.add(s.asText().strip()));
      documents.add(
          new Document(
              (title + ": " + String.join(" ", sentences)).strip(),
              null,
              null,
              supporting.contains(title)));
    }
    return new Item(entry.path("_id").asText(), entry.path("question").asText(), documents);
  }

  private static Item longmemeval(JsonNode entry) {
    var documents = new ArrayList<Document>();
    var ids = entry.path("haystack_session_ids");
    var dates = entry.path("haystack_dates");
    var sessions = entry.path("haystack_sessions");
    for (var s = 0; s < ids.size(); s++) {
      var when = LocalDateTime.parse(dates.path(s).asText().strip(), LME_STAMP);
      var session = sessions.path(s);
      for (var t = 0; t < session.size(); t++) {
        var turn = session.path(t);
        var content = turn.path("content").asText("").strip();
        if (!"user".equals(turn.path("role").asText()) || content.isEmpty()) {
          continue;
        }
        documents.add(
            new Document(
                content,
                ids.path(s).asText(),
                when.withSecond(Math.min(59, t)).toInstant(ZoneOffset.UTC).toString(),
                turn.path("has_answer").asBoolean()));
      }
    }
    return new Item(entry.path("question_id").asText(), entry.path("question").asText(), documents);
  }
}
