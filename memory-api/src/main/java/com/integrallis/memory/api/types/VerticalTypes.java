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
package com.integrallis.memory.api.types;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Vertical memory types declared in a file, so a deployment defines one without writing Java.
 *
 * <p>{@link MemoryTypeProvider} already covers the Java path, and a jar is the wrong unit for
 * something an administrator edits: a Contract type is configuration, not code. This is the same
 * choice {@link com.integrallis.memory.api.inference.PredicateVocabulary#fromTsv} already made, and
 * for the same reason.
 *
 * <p>Tab-separated, one type per line. Blank lines and lines starting with {@code #} are ignored.
 *
 * <pre>
 * # typeId          displayName       ttl      forgetting  policy
 * contract-clause   Contract clause   none     never       retrieveNum=40
 * support-ticket    Support ticket    P90D     never       extractClaims=false
 * policy-document   Policy document   none     never       extractClaims=true retrieveNum=40
 * </pre>
 *
 * <p><b>ttl</b> is {@code none} or an ISO-8601 duration ({@code P90D}, {@code PT12H}).
 * <b>forgetting</b> is {@code never} today; other policies need parameters this grammar does not
 * yet express, and inventing a syntax for them before anything uses it would be guesswork.
 * <b>policy</b> is space-separated {@code key=value} pairs drawn from {@link MemoryTypePolicy} — an
 * unknown key is an <em>error</em>, never a shrug.
 *
 * <p><b>Why unknown keys fail loudly.</b> A vertical whose policy silently dropped a key would
 * behave like the server while claiming to be configured, and a benchmark run against it would
 * report that the setting does not matter. That is the failure this project has recorded three
 * times from three directions, and a typo in a config file is the cheapest possible way to
 * reproduce it.
 */
public final class VerticalTypes {

  private VerticalTypes() {}

  /**
   * The types declared in a TSV file.
   *
   * @throws UncheckedIOException if the file cannot be read — a definition file that silently
   *     failed to load looks exactly like one that declared nothing
   * @throws IllegalArgumentException on a malformed line, naming the line number and the problem
   */
  public static List<MemoryTypeSpec> fromTsv(Path file) {
    Objects.requireNonNull(file, "file");
    List<String> lines;
    try {
      lines = Files.readAllLines(file, StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read vertical type definitions: " + file, e);
    }
    return parse(lines, file.toString());
  }

  /** The types declared in already-read lines, for callers holding the text. */
  public static List<MemoryTypeSpec> parse(List<String> lines, String origin) {
    Objects.requireNonNull(lines, "lines");
    var specs = new ArrayList<MemoryTypeSpec>();
    var seen = new LinkedHashSet<String>();
    for (var i = 0; i < lines.size(); i++) {
      var raw = lines.get(i);
      var line = raw.strip();
      if (line.isEmpty() || line.startsWith("#")) {
        continue;
      }
      var where = origin + ":" + (i + 1);
      var columns = line.split("\t+");
      if (columns.length < 4) {
        throw new IllegalArgumentException(
            where
                + ": expected typeId, displayName, ttl, forgetting (tab-separated), got: "
                + line);
      }
      var typeId = columns[0].strip();
      if (typeId.isEmpty()) {
        throw new IllegalArgumentException(where + ": typeId must not be blank");
      }
      if (!seen.add(typeId)) {
        // Two definitions of one id in one file is a mistake with a silent winner otherwise.
        throw new IllegalArgumentException(where + ": duplicate typeId '" + typeId + "'");
      }
      var spec =
          MemoryTypeSpec.of(
              typeId,
              columns[1].strip(),
              parseTtl(columns[2].strip(), where),
              parseForgetting(columns[3].strip(), where),
              parsePolicy(columns.length > 4 ? columns[4].strip() : "", where));
      specs.add(spec);
    }
    return List.copyOf(specs);
  }

  private static TtlPolicy parseTtl(String value, String where) {
    if (value.isEmpty() || "none".equalsIgnoreCase(value)) {
      return TtlPolicy.none();
    }
    try {
      var ttl = Duration.parse(value);
      if (ttl.isNegative() || ttl.isZero()) {
        throw new IllegalArgumentException(where + ": ttl must be positive: " + value);
      }
      // A declared TTL is a FIXED expiry, not a sliding one: `P90D` means ninety days from
      // creation, not ninety days from the last read. TtlPolicy.of always enables extendOnAccess,
      // which would make a ticket immortal precisely while anyone kept looking at it -- the
      // opposite of what a retention policy is for. Pinned records still bypass, as elsewhere.
      return new TtlPolicy(
          java.util.Optional.of(ttl), java.util.Optional.of(ttl), false, Duration.ZERO, true);
    } catch (DateTimeParseException e) {
      throw new IllegalArgumentException(
          where + ": ttl must be 'none' or an ISO-8601 duration like P90D, got: " + value);
    }
  }

  private static ForgettingPolicy parseForgetting(String value, String where) {
    if ("never".equalsIgnoreCase(value)) {
      return ForgettingPolicy.never();
    }
    throw new IllegalArgumentException(
        where + ": forgetting must be 'never' in this grammar, got: " + value);
  }

  private static MemoryTypePolicy parsePolicy(String value, String where) {
    var policy = MemoryTypePolicy.inherit();
    if (value.isEmpty()) {
      return policy;
    }
    for (var token : value.split("\\s+")) {
      if (token.isEmpty()) {
        continue;
      }
      var equals = token.indexOf('=');
      if (equals <= 0 || equals == token.length() - 1) {
        throw new IllegalArgumentException(where + ": policy needs key=value, got: " + token);
      }
      var key = token.substring(0, equals).strip().toLowerCase(Locale.ROOT);
      var setting = token.substring(equals + 1).strip();
      policy =
          switch (key) {
            case "extractclaims" -> policy.withExtractClaims(parseBoolean(setting, where, key));
            case "retrievenum" -> policy.withRetrieveNum(parseInt(setting, where, key));
            // Loudly, on purpose. A dropped key would make the type behave like the server while
            // reading as configured, which is indistinguishable from the setting not mattering.
            default ->
                throw new IllegalArgumentException(
                    where
                        + ": unknown policy key '"
                        + key
                        + "'. Known keys: extractClaims, retrieveNum. Graph depth and narration are"
                        + " not settable per type yet — see MemoryTypePolicy.");
          };
    }
    return policy;
  }

  private static boolean parseBoolean(String value, String where, String key) {
    if ("true".equalsIgnoreCase(value)) {
      return true;
    }
    if ("false".equalsIgnoreCase(value)) {
      return false;
    }
    throw new IllegalArgumentException(
        where + ": " + key + " must be true or false, got: " + value);
  }

  private static int parseInt(String value, String where, String key) {
    try {
      return Integer.parseInt(value);
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException(where + ": " + key + " must be a number, got: " + value);
    }
  }
}
