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
package com.integrallis.memory.facade;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.store.DocumentStore;
import com.integrallis.memory.api.temporal.StructuredData;
import com.integrallis.memory.api.temporal.TemporalQuery;
import com.integrallis.memory.core.codec.StructuredCodec;
import com.integrallis.memory.core.temporal.StructuredTemporalMemory;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Opt-in structured memory for one authenticated tenant/subject segment.
 *
 * <p>Operations are persisted through the existing DocumentStore SPI and replayed under fixed
 * policy. One batch occupies one atomic putIfAbsent key; a competing writer fails explicitly
 * instead of overwriting history. Applications own and protect the document store and embedder.
 * Embeddings are cached only in this instance, never trusted from an unverified persistent vector
 * cache.
 *
 * <p>This path does not alter legacy Memory.remember/recall, authenticate arbitrary Principal
 * objects, infer metadata, sign external storage or execute agent actions. The application maps
 * authenticated callers into Principal before invoking it and keeps the configured embedder stable.
 */
public final class StructuredMemorySession {
  private final MemoryScope scope;
  private final Map<String, Object> policies;
  private final DocumentStore documents;
  private final Embedder embedder;
  private final String prefix;
  private final Map<String, double[]> embeddings = new LinkedHashMap<>();

  /** Set by {@link #erase()}: every later call is refused rather than served from nothing. */
  private boolean erased;

  /**
   * Erases this session's segment from the store (#309) and fences this instance: its policy
   * snapshot and every operation are deleted, its embedding cache is dropped, and any later call on
   * it is refused. A session opened afterwards over the same store starts the segment afresh. The
   * caller owns physical removal from durable storage: a file-backed store keeps deleted values in
   * its log until {@link com.integrallis.memory.api.store.DocumentStore#compact()} runs.
   *
   * @return the number of stored entries deleted
   */
  public synchronized int erase() {
    erased = true;
    embeddings.clear();
    return erase(documents, scope);
  }

  /**
   * Erases a segment's structured history from a store no session holds open (#309): the policy
   * snapshot and every operation, under the key prefix a session for {@code scope} uses.
   *
   * @return the number of stored entries deleted
   */
  public static int erase(DocumentStore documents, MemoryScope scope) {
    Objects.requireNonNull(documents, "documents");
    var prefix = prefixOf(scope.segment());
    var deleted = 0;
    // Operations first, the policy snapshot last: an interrupted erasure leaves a segment that
    // still names its policy, which a later erasure completes.
    for (String key : documents.keysWithPrefix(prefix + "operation:")) {
      if (documents.delete(key)) {
        deleted++;
      }
    }
    for (String key : documents.keysWithPrefix(prefix)) {
      if (documents.delete(key)) {
        deleted++;
      }
    }
    return deleted;
  }

  private static String prefixOf(MemoryScope segment) {
    var identity =
        Map.<String, Object>of("tenant", segment.tenantId(), "subject", segment.scopeId());
    return "structured-temporal:" + hash(StructuredCodec.encode(identity)) + ":";
  }

  private void requireNotErased() {
    if (erased) {
      throw new IllegalStateException(
          "This structured session's segment was erased; open a new session");
    }
  }

  public StructuredMemorySession(
      MemoryScope scope, Map<String, Object> policies, DocumentStore documents, Embedder embedder) {
    this.scope = Objects.requireNonNull(scope, "scope").segment();
    this.policies = StructuredData.copyMap(policies);
    this.documents = Objects.requireNonNull(documents, "documents");
    this.embedder = Objects.requireNonNull(embedder, "embedder");
    new StructuredTemporalMemory(this.policies);
    var identity =
        Map.<String, Object>of("tenant", this.scope.tenantId(), "subject", this.scope.scopeId());
    prefix = prefixOf(this.scope);
    String configuration =
        StructuredCodec.encode(Map.of("scope", identity, "policies", this.policies));
    documents.putIfAbsent(prefix + "policy", configuration);
    if (!documents.get(prefix + "policy").orElseThrow().equals(configuration)) {
      throw new IllegalStateException("Structured history belongs to a different policy snapshot");
    }
  }

  public synchronized List<Map<String, Object>> ingestEvents(
      Principal who, List<Map<String, Object>> events) {
    return append(who, events, "evidence");
  }

  public synchronized List<Map<String, Object>> resolvePending(
      Principal who, List<Map<String, Object>> resolutions) {
    return append(who, resolutions, "resolution");
  }

  public synchronized Map<String, Object> snapshot(Principal who) {
    authorize(who);
    return replay().memory().snapshot();
  }

  public synchronized Map<String, Object> retrieve(Principal who, TemporalQuery query) {
    authorize(who);
    var state = replay().memory();
    if (query.mode().equals("alias_bm25")) {
      return state.retrieve(query, Map.of());
    }
    var vectors = new LinkedHashMap<String, double[]>();
    for (var event : state.acceptedEvents()) {
      String text = (String) event.get("text");
      vectors.put(text, embedding(text));
    }
    vectors.put(query.question(), embedding(query.question()));
    return state.retrieve(query, vectors);
  }

  private List<Map<String, Object>> append(
      Principal who, List<Map<String, Object>> input, String kind) {
    authorize(who);
    var events = input.stream().map(StructuredData::copyMap).toList();
    for (var event : events) {
      if (!who.id().equals(event.get("source"))) {
        throw new SecurityException("Evidence source must equal the authenticated caller");
      }
    }
    var state = replay();
    var receipts =
        kind.equals("evidence")
            ? state.memory().ingestEvents(events)
            : state.memory().resolvePending(events);
    if (receipts.stream().allMatch(receipt -> Boolean.TRUE.equals(receipt.get("replayed")))) {
      return receipts;
    }
    String record =
        StructuredCodec.encode(Map.of("type", kind, "events", events, "receipts", receipts));
    String key = operationKey(state.next());
    if (!documents.putIfAbsent(key, record)) {
      throw new IllegalStateException(
          "A concurrent structured writer won this position; inspect and retry explicitly");
    }
    return receipts;
  }

  private Replay replay() {
    var memory = new StructuredTemporalMemory(policies);
    long next = 0;
    for (String key : documents.keysWithPrefix(prefix + "operation:")) {
      if (!key.equals(operationKey(next))) {
        throw new IllegalStateException("Structured operation log has a gap or invalid ordering");
      }
      var record = StructuredCodec.decode(documents.get(key).orElseThrow());
      String type = (String) record.get("type");
      var events = maps(record.get("events"));
      var receipts =
          switch (type) {
            case "evidence" -> memory.ingestEvents(events);
            case "resolution" -> memory.resolvePending(events);
            default -> throw new IllegalStateException("Unknown persisted structured operation");
          };
      if (!receipts.equals(record.get("receipts"))) {
        throw new IllegalStateException(
            "Structured replay differs from persisted admission receipts");
      }
      next++;
    }
    return new Replay(memory, next);
  }

  private double[] embedding(String text) {
    return embeddings.computeIfAbsent(
        text,
        key -> {
          float[] vector = Objects.requireNonNull(embedder.embed(key), "embedding");
          double[] result = new double[vector.length];
          for (int i = 0; i < vector.length; i++) {
            result[i] = vector[i];
          }
          return result;
        });
  }

  private void authorize(Principal who) {
    Objects.requireNonNull(who, "who");
    requireNotErased();
    if (!scope.tenantId().equals(who.tenantId()) || !who.canActFor(scope.scopeId())) {
      throw new SecurityException("Principal cannot access this tenant/subject history");
    }
  }

  private String operationKey(long sequence) {
    return prefix + "operation:" + String.format(Locale.ROOT, "%020d", sequence);
  }

  private static List<Map<String, Object>> maps(Object value) {
    if (!(value instanceof List<?> list)) {
      throw new IllegalArgumentException("Persisted operation requires an event list");
    }
    var result = new ArrayList<Map<String, Object>>();
    for (Object item : list) {
      if (!(item instanceof Map<?, ?> map)) {
        throw new IllegalArgumentException("Persisted event must be an object");
      }
      var fields = new LinkedHashMap<String, Object>();
      map.forEach((key, field) -> fields.put((String) key, field));
      result.add(StructuredData.copyMap(fields));
    }
    return List.copyOf(result);
  }

  private static String hash(String value) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException error) {
      throw new IllegalStateException("JVM lacks SHA-256", error);
    }
  }

  private record Replay(StructuredTemporalMemory memory, long next) {}
}
