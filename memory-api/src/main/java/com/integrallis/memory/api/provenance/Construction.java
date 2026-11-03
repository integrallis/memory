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
package com.integrallis.memory.api.provenance;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * How a scope's memories were built: the provenance of construction (#55).
 *
 * <p><b>Why.</b> A regression after a model upgrade cannot be attributed without it. The same
 * build, run seven weeks apart against a hosted model addressed by alias, scored 60.75 against
 * 63.79 (E110); arms that spanned builds have been compared as though they were one system. What a
 * scope holds depends on which model extracted its claims, under which instruction, keyed by which
 * vocabulary, embedded by which recipe, into which index, by which build. None of that is visible
 * in a record, so it is recorded beside the scope.
 *
 * <p>A construction is a value: two are equal exactly when every field is, and {@link
 * #fingerprint()} is the SHA-256 of the canonical encoding, so "were these two scopes built the
 * same way" is one string comparison. It carries hashes and identifiers, never content: a prompt is
 * named by its digest and a vocabulary file by the digest of its bytes, because this record is
 * served on an operator endpoint and written beside benchmark results.
 *
 * @param extractorModel the fact extractor's model: a dated snapshot id, {@code
 *     modeljars:<coordinate>}, {@code none} when extraction is off, or {@code unidentified} for an
 *     extractor that cannot name itself
 * @param promptHashes SHA-256 of each instruction the construction path sends, by stage name
 * @param vocabulary SHA-256 over the declared relation vocabulary's sources, or {@code none}
 * @param predicateKeying how a written predicate becomes the key claims are compared on
 * @param chunking what is known about how documents were cut: the server cuts nothing itself, so
 *     this names that fact and the embedder's long-text policy; the client records its own sizes
 * @param embedder the embedding recipe of the serving collection (#34), and the embedder's own
 *     declared identity and dimension
 * @param index the vector index class the engine holds
 * @param build the server artifact: version and source commit
 * @param schema the persisted formats this build writes (record codec, journal line)
 */
public record Construction(
    String extractorModel,
    Map<String, String> promptHashes,
    String vocabulary,
    String predicateKeying,
    Map<String, String> chunking,
    Map<String, String> embedder,
    String index,
    Map<String, String> build,
    Map<String, String> schema) {

  /** The stored encoding's version. Bumped when a field changes meaning. */
  public static final int FORMAT_VERSION = 1;

  public Construction {
    Objects.requireNonNull(extractorModel, "extractorModel");
    Objects.requireNonNull(vocabulary, "vocabulary");
    Objects.requireNonNull(predicateKeying, "predicateKeying");
    Objects.requireNonNull(index, "index");
    promptHashes = Map.copyOf(checkedNames(promptHashes, "promptHashes"));
    chunking = Map.copyOf(checkedNames(chunking, "chunking"));
    embedder = Map.copyOf(checkedNames(embedder, "embedder"));
    build = Map.copyOf(checkedNames(build, "build"));
    schema = Map.copyOf(checkedNames(schema, "schema"));
  }

  /**
   * Every field as one flat, ordered map — what {@code /config} prints under {@code construction.*}
   * and what a benchmark result file carries. Map fields become prefixed keys in key order, so the
   * order is stable across processes.
   */
  public Map<String, String> toMap() {
    var flat = new LinkedHashMap<String, String>();
    flat.put("extractor.model", extractorModel);
    new TreeMap<>(promptHashes).forEach((k, v) -> flat.put("prompt." + k, v));
    flat.put("vocabulary", vocabulary);
    flat.put("predicateKeying", predicateKeying);
    new TreeMap<>(chunking).forEach((k, v) -> flat.put("chunking." + k, v));
    new TreeMap<>(embedder).forEach((k, v) -> flat.put("embedder." + k, v));
    flat.put("index", index);
    new TreeMap<>(build).forEach((k, v) -> flat.put("build." + k, v));
    new TreeMap<>(schema).forEach((k, v) -> flat.put("schema." + k, v));
    return Collections.unmodifiableMap(flat);
  }

  /**
   * The inverse of {@link #toMap()}.
   *
   * @throws IllegalArgumentException for a key this version does not define, or a missing field — a
   *     reader that skipped an unknown field would report two different constructions as equal
   */
  public static Construction fromMap(Map<String, String> flat) {
    Objects.requireNonNull(flat, "flat");
    var prompts = new TreeMap<String, String>();
    var chunks = new TreeMap<String, String>();
    var embedding = new TreeMap<String, String>();
    var artifact = new TreeMap<String, String>();
    var formats = new TreeMap<String, String>();
    String model = null;
    String vocab = null;
    String keying = null;
    String indexKind = null;
    for (var entry : flat.entrySet()) {
      var key = entry.getKey();
      var value = entry.getValue();
      switch (key) {
        case "extractor.model" -> model = value;
        case "vocabulary" -> vocab = value;
        case "predicateKeying" -> keying = value;
        case "index" -> indexKind = value;
        default -> {
          if (!putPrefixed(key, value, "prompt.", prompts)
              && !putPrefixed(key, value, "chunking.", chunks)
              && !putPrefixed(key, value, "embedder.", embedding)
              && !putPrefixed(key, value, "build.", artifact)
              && !putPrefixed(key, value, "schema.", formats)) {
            throw new IllegalArgumentException("unknown construction field: " + key);
          }
        }
      }
    }
    if (model == null || vocab == null || keying == null || indexKind == null) {
      throw new IllegalArgumentException("construction is missing a required field: " + flat);
    }
    return new Construction(
        model, prompts, vocab, keying, chunks, embedding, indexKind, artifact, formats);
  }

  /** SHA-256 of the canonical encoding, lowercase hex: equal constructions, equal fingerprints. */
  public String fingerprint() {
    return sha256(encode());
  }

  /**
   * The flat keys whose values differ between this construction and {@code other}, in key order —
   * what a journal line names when a scope's construction changes.
   */
  public List<String> differences(Construction other) {
    Objects.requireNonNull(other, "other");
    var mine = toMap();
    var theirs = other.toMap();
    var keys = new TreeSet<String>(mine.keySet());
    keys.addAll(theirs.keySet());
    var changed = new ArrayList<String>();
    for (var key : keys) {
      if (!Objects.equals(mine.get(key), theirs.get(key))) {
        changed.add(key);
      }
    }
    return List.copyOf(changed);
  }

  /**
   * The stored form: a version line, then one {@code key<TAB>value} line per field of {@link
   * #toMap()}, values escaped so that neither a tab nor a newline in a value can split a field.
   */
  public String encode() {
    var out = new StringBuilder(512);
    out.append("v\t").append(FORMAT_VERSION).append('\n');
    toMap().forEach((k, v) -> out.append(k).append('\t').append(escape(v)).append('\n'));
    return out.toString();
  }

  /**
   * Reads {@link #encode()}'s output. Strict on the version, like the journal reader: a guess at
   * another format would report a construction that was never recorded.
   *
   * @throws IllegalArgumentException for another version or a malformed encoding
   */
  public static Construction decode(String encoded) {
    Objects.requireNonNull(encoded, "encoded");
    var lines = encoded.lines().filter(l -> !l.isEmpty()).toList();
    if (lines.isEmpty() || !lines.getFirst().equals("v\t" + FORMAT_VERSION)) {
      throw new IllegalArgumentException(
          "construction format is not version " + FORMAT_VERSION + ": " + firstLine(lines));
    }
    var flat = new LinkedHashMap<String, String>();
    for (var line : lines.subList(1, lines.size())) {
      var tab = line.indexOf('\t');
      if (tab <= 0) {
        throw new IllegalArgumentException("malformed construction line: " + line);
      }
      flat.put(line.substring(0, tab), unescape(line.substring(tab + 1)));
    }
    return fromMap(flat);
  }

  /** SHA-256 of a text's UTF-8 bytes, lowercase hex. */
  public static String sha256(String text) {
    return sha256(Objects.requireNonNull(text, "text").getBytes(StandardCharsets.UTF_8));
  }

  /** SHA-256 of bytes, lowercase hex. */
  public static String sha256(byte[] bytes) {
    Objects.requireNonNull(bytes, "bytes");
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException e) {
      // Every Java platform is required to provide SHA-256 (MessageDigest's own contract).
      throw new IllegalStateException("SHA-256 is unavailable", e);
    }
  }

  /**
   * One construction a scope was built under, numbered, with when it took effect.
   *
   * @param number 1 for the scope's first construction, incremented on every change
   * @param since when the first admission under this construction happened
   * @param construction what was in force
   */
  public record Revision(int number, Instant since, Construction construction) {

    public Revision {
      if (number < 1) {
        throw new IllegalArgumentException("a revision number starts at 1: " + number);
      }
      Objects.requireNonNull(since, "since");
      Objects.requireNonNull(construction, "construction");
    }

    /** The stored form: the revision number and instant, then the construction's encoding. */
    public String encode() {
      return "rev\t" + number + "\nsince\t" + since + "\n" + construction.encode();
    }

    /**
     * Reads {@link #encode()}'s output.
     *
     * @throws IllegalArgumentException for a malformed encoding
     */
    public static Revision decode(String encoded) {
      Objects.requireNonNull(encoded, "encoded");
      var lines = encoded.split("\n", 3);
      if (lines.length < 3 || !lines[0].startsWith("rev\t") || !lines[1].startsWith("since\t")) {
        throw new IllegalArgumentException("malformed construction revision");
      }
      try {
        return new Revision(
            Integer.parseInt(lines[0].substring(4)),
            Instant.parse(lines[1].substring(6)),
            Construction.decode(lines[2]));
      } catch (NumberFormatException | java.time.format.DateTimeParseException e) {
        throw new IllegalArgumentException("malformed construction revision", e);
      }
    }
  }

  private static boolean putPrefixed(
      String key, String value, String prefix, Map<String, String> target) {
    if (!key.startsWith(prefix) || key.length() == prefix.length()) {
      return false;
    }
    target.put(key.substring(prefix.length()), value);
    return true;
  }

  private static Map<String, String> checkedNames(Map<String, String> source, String name) {
    Objects.requireNonNull(source, name);
    source.forEach(
        (k, v) -> {
          Objects.requireNonNull(k, name + " key");
          Objects.requireNonNull(v, name + " value");
          if (k.isBlank() || k.indexOf('\t') >= 0 || k.indexOf('\n') >= 0 || k.indexOf('\r') >= 0) {
            throw new IllegalArgumentException(name + " key must be a plain name: " + k);
          }
        });
    return source;
  }

  private static String firstLine(List<String> lines) {
    return lines.isEmpty() ? "(empty)" : lines.getFirst();
  }

  private static String escape(String value) {
    var out = new StringBuilder(value.length() + 8);
    for (var i = 0; i < value.length(); i++) {
      var c = value.charAt(i);
      switch (c) {
        case '\\' -> out.append("\\\\");
        case '\t' -> out.append("\\t");
        case '\n' -> out.append("\\n");
        case '\r' -> out.append("\\r");
        default -> out.append(c);
      }
    }
    return out.toString();
  }

  private static String unescape(String value) {
    var out = new StringBuilder(value.length());
    for (var i = 0; i < value.length(); i++) {
      var c = value.charAt(i);
      if (c != '\\' || i + 1 == value.length()) {
        out.append(c);
        continue;
      }
      var next = value.charAt(++i);
      switch (next) {
        case 't' -> out.append('\t');
        case 'n' -> out.append('\n');
        case 'r' -> out.append('\r');
        default -> out.append(next);
      }
    }
    return out.toString();
  }
}
