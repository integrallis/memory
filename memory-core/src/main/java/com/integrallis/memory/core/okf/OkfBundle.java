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
package com.integrallis.memory.core.okf;

import com.integrallis.memory.api.temporal.Iso8601;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * An OKF v0.2 bundle read the way {@code okf-agent-memory} reads it (#19): a line-for-line Java
 * port of its bundle loader and concept parser, so a concept means here what it means to the
 * reference tooling.
 *
 * <p>Ported from {@code github.com/okf-memory/okf-agent-memory} at commit {@code d0139dc}: {@code
 * pkg/okf/bundle.go} {@code Load}/{@code ResolveLink}, {@code pkg/okf/parser.go} {@code
 * ParseConcept} and its helpers, {@code pkg/okf/scope.go} {@code IsExternalLink}, and the timestamp
 * layouts of {@code pkg/okf/validator.go}. The conformance rules themselves are in {@link
 * OkfValidator}, which reads bundles through this class.
 *
 * <p>Translated from okf-agent-memory, Copyright (c) 2026 sknr and the OKF Memory Contributors,
 * under the MIT License: permission is granted, free of charge, to deal in the Software without
 * restriction, provided the copyright notice and permission notice are included in all copies or
 * substantial portions; the Software is provided "as is", without warranty of any kind.
 */
public final class OkfBundle {

  /**
   * One concept file. Unknown keys are kept in {@code extra}, as their inline value or their block
   * lines, so nothing a bundle says is lost in reading it.
   *
   * @param parsed false when the file has no front matter; every other field is then empty
   */
  public record Concept(
      String id,
      String path,
      String rawContent,
      boolean parsed,
      String type,
      String title,
      String description,
      String resource,
      List<String> tags,
      String status,
      String governance,
      String staleAfter,
      List<String> codeRefs,
      Map<String, String> generated,
      List<Map<String, String>> verified,
      List<Map<String, String>> sources,
      Map<String, String> extra,
      String body) {

    public Concept {
      tags = List.copyOf(tags);
      codeRefs = List.copyOf(codeRefs);
      generated =
          generated == null ? null : Collections.unmodifiableMap(new LinkedHashMap<>(generated));
      verified =
          List.copyOf(
              verified.stream()
                  .map(m -> Collections.unmodifiableMap(new LinkedHashMap<>(m)))
                  .toList());
      sources =
          List.copyOf(
              sources.stream()
                  .map(m -> Collections.unmodifiableMap(new LinkedHashMap<>(m)))
                  .toList());
      extra = Collections.unmodifiableMap(new LinkedHashMap<>(extra));
    }

    /** The concepts this one links to in its body, resolved to concept ids, in body order. */
    public List<String> links() {
      var out = new ArrayList<String>();
      var m = LINK.matcher(stripFences(body));
      while (m.find()) {
        if (!isExternalLink(m.group(1))) {
          var target = resolveLink(path, m.group(1));
          if (!target.isEmpty() && !out.contains(target)) {
            out.add(target);
          }
        }
      }
      return List.copyOf(out);
    }
  }

  /** A front-matter block and the body after it. */
  public record Frontmatter(String frontmatter, String body) {}

  /**
   * A loaded bundle.
   *
   * @param declaredVersion the root {@code index.md}'s {@code okf_version}, or empty
   * @param concepts by concept id (the path without {@code .md}), in id order
   * @param indexes {@code index.md} files by path
   * @param log the root {@code log.md}, or empty
   * @param unreadable concept files that could not be parsed at all, by path, with the reason: one
   *     malformed file never stops the others being read (#367)
   */
  public record Bundle(
      Path root,
      String declaredVersion,
      SortedMap<String, Concept> concepts,
      SortedMap<String, String> indexes,
      String log,
      SortedMap<String, String> unreadable) {

    public Bundle {
      concepts = Collections.unmodifiableSortedMap(new TreeMap<>(concepts));
      indexes = Collections.unmodifiableSortedMap(new TreeMap<>(indexes));
      unreadable = Collections.unmodifiableSortedMap(new TreeMap<>(unreadable));
    }
  }

  /** A reason for a failure, with its type, capped so a huge input cannot make a huge message. */
  public static String reasonOf(RuntimeException e) {
    var text = e.getClass().getSimpleName() + ": " + e.getMessage();
    return text.length() <= 200 ? text : text.substring(0, 200) + "...";
  }

  private static final Pattern FENCE = Pattern.compile("(?s)```.*?```");
  private static final Pattern LINK = Pattern.compile("\\]\\(([^)\\s]+\\.md)(?:#[^)]*)?\\)");

  private OkfBundle() {}

  /**
   * Loads the bundle rooted at {@code root} as {@code okf} does: AGENTS.md and dot files skipped.
   */
  public static Bundle load(Path root) {
    var concepts = new TreeMap<String, Concept>();
    var indexes = new TreeMap<String, String>();
    var unreadable = new TreeMap<String, String>();
    String declared = "";
    String log = "";
    for (var file : markdownFiles(root)) {
      var rel = root.relativize(file).toString().replace('\\', '/');
      if (rel.equalsIgnoreCase("AGENTS.md")) {
        continue;
      }
      var content = read(file);
      var name = rel.substring(rel.lastIndexOf('/') + 1);
      if (name.equals("index.md")) {
        indexes.put(rel, content);
        if (rel.equals("index.md")) {
          var fm = extractFrontmatter(content);
          if (fm != null) {
            for (var line : fm.frontmatter().split("\n", -1)) {
              var idx = line.indexOf(':');
              if (idx != -1 && line.substring(0, idx).trim().equals("okf_version")) {
                declared = unquote(line.substring(idx + 1));
              }
            }
          }
        }
        continue;
      }
      if (name.equals("log.md")) {
        if (rel.equals("log.md")) {
          log = content;
        }
        continue;
      }
      try {
        var concept = parseConcept(rel, content);
        concepts.put(concept.id(), concept);
      } catch (RuntimeException e) {
        unreadable.put(rel, reasonOf(e));
      }
    }
    return new Bundle(root, declared, concepts, indexes, log, unreadable);
  }

  /** {@code text} with fenced code blocks removed, as {@code StripFences}. */
  public static String stripFences(String text) {
    return FENCE.matcher(text).replaceAll("");
  }

  public static String resolveLink(String sourceRelPath, String href) {
    var source = sourceRelPath.replace('\\', '/');
    var clean = href.replace('\\', '/').split("#", -1)[0];
    var q = clean.indexOf('?');
    if (q >= 0) {
      clean = clean.substring(0, q);
    }
    if (clean.isEmpty()) {
      return "";
    }
    String base;
    if (clean.startsWith("/")) {
      base = clean.substring(1);
    } else {
      var slash = source.lastIndexOf('/');
      base = slash < 0 ? clean : source.substring(0, slash) + "/" + clean;
    }
    var parts = new ArrayList<String>();
    for (var part : base.split("/")) {
      if (part.isEmpty() || part.equals(".")) {
        continue;
      }
      if (part.equals("..")) {
        if (!parts.isEmpty() && !parts.getLast().equals("..")) {
          parts.removeLast();
        } else {
          parts.add(part);
        }
      } else {
        parts.add(part);
      }
    }
    var path = String.join("/", parts);
    return path.endsWith(".md") ? path.substring(0, path.length() - 3) : path;
  }

  public static boolean isExternalLink(String href) {
    var norm = href.trim();
    return !norm.isEmpty()
        && (norm.contains("://")
            || norm.startsWith("@")
            || norm.startsWith("user:")
            || norm.startsWith("system:")
            || norm.startsWith("mailto:"));
  }

  /**
   * An OKF timestamp ({@code generated.at}, {@code verified[].at}), or null when it is not one.
   *
   * <p>Not the port's reading (#367): okf-agent-memory's {@code validator.go} also accepts
   * zone-less layouts and reads them as UTC. The normative text says "every timestamp-valued key in
   * OKF is an ISO 8601 datetime with an explicit UTC offset" (SPEC.md:284-285 at {@code 62432a0};
   * :378 and :389 for these two keys), so a value without an offset is refused, with the reason
   * {@link #timestampProblem} gives, rather than moved by however far its author was from UTC. So
   * is a bare {@code YYYY-MM-DD} date ({@link Iso8601#parseDateTime}): the date form is kept only
   * for {@code stale_after} and {@code last_modified}.
   */
  public static OffsetDateTime parseTimestamp(String s) {
    try {
      return Iso8601.parseDateTime(s).atOffset(ZoneOffset.UTC);
    } catch (Iso8601.Unreadable unreadable) {
      return null;
    }
  }

  /** Why {@link #parseTimestamp} refuses a value, or null when it reads it. */
  public static String timestampProblem(String s) {
    try {
      Iso8601.parseDateTime(s);
      return null;
    } catch (Iso8601.Unreadable unreadable) {
      return unreadable.getMessage();
    }
  }

  /**
   * {@code text} with every line ending as {@code \n} (#367). Line endings are how a file was
   * checked out, not what it says: a {@code \r} left in a block scalar, a kept key or the body made
   * a CRLF checkout of an unchanged concept read as different content, supersede its reading and
   * lose its verifications.
   */
  public static String normalizeLineEndings(String text) {
    return text.indexOf('\r') < 0 ? text : text.replace("\r\n", "\n").replace('\r', '\n');
  }

  public static Frontmatter extractFrontmatter(String content) {
    content = normalizeLineEndings(content);
    if (content.startsWith("﻿")) {
      content = content.substring(1);
    }
    if (!content.startsWith("---")) {
      return null;
    }
    var lines = content.split("\n", -1);
    if (lines.length < 2 || !stripCr(lines[0]).equals("---")) {
      return null;
    }
    for (var i = 1; i < lines.length; i++) {
      if (stripCr(lines[i]).equals("---")) {
        return new Frontmatter(
            String.join("\n", List.of(lines).subList(1, i)),
            String.join("\n", List.of(lines).subList(i + 1, lines.length)));
      }
    }
    return null;
  }

  private static String stripCr(String s) {
    var end = s.length();
    while (end > 0 && s.charAt(end - 1) == '\r') {
      end--;
    }
    return s.substring(0, end);
  }

  public static Concept parseConcept(String rel, String content) {
    content = normalizeLineEndings(content);
    var id = rel.endsWith(".md") ? rel.substring(0, rel.length() - 3) : rel;
    // The concept id is the stem of every record id it is imported under (#696).
    com.integrallis.memory.core.MemoryStore.requireMintableId(id);
    var fm = extractFrontmatter(content);
    if (fm == null) {
      return new Concept(
          id, rel, content, false, "", "", "", "", List.of(), "", "", "", List.of(), null,
          List.of(), List.of(), Map.of(), "");
    }
    var blocks = new LinkedHashMap<String, List<String>>();
    // The same block lines with the blank lines inside a block kept (#367): a block scalar's
    // paragraph break is data. Trailing blank lines are not inside the block and are dropped.
    var rawBlocks = new HashMap<String, List<String>>();
    var inline = new HashMap<String, String>();
    List<String> current = null;
    List<String> currentRaw = null;
    var pendingBlank = 0;
    for (var line : fm.frontmatter().split("\n", -1)) {
      if (line.trim().isEmpty()) {
        pendingBlank++;
        continue;
      }
      if (line.startsWith(" ")
          || line.startsWith("\t")
          || (current != null && line.startsWith("-"))) {
        if (current != null) {
          current.add(line);
          if (!currentRaw.isEmpty()) {
            for (var i = 0; i < pendingBlank; i++) {
              currentRaw.add("");
            }
          }
          currentRaw.add(line);
        }
        pendingBlank = 0;
        continue;
      }
      pendingBlank = 0;
      var pair = cutYamlPair(line);
      if (pair == null) {
        continue;
      }
      var key = unquote(pair[0]);
      current = new ArrayList<>();
      currentRaw = new ArrayList<>();
      blocks.put(key, current);
      rawBlocks.put(key, currentRaw);
      inline.put(key, pair[1].trim());
    }
    var extra = new LinkedHashMap<String, String>();
    String type = "";
    String resource = "";
    List<String> tags = List.of();
    String title = "";
    String description = "";
    String status = "";
    String governance = "";
    String staleAfter = "";
    List<String> codeRefs = List.of();
    Map<String, String> generated = null;
    var verified = new ArrayList<Map<String, String>>();
    var sources = new ArrayList<Map<String, String>>();
    for (var entry : blocks.entrySet()) {
      var key = entry.getKey();
      var value = inline.get(key);
      var lines = entry.getValue();
      var raw = rawBlocks.get(key);
      switch (key) {
        case "type" -> type = scalar(value, raw);
        case "title" -> title = scalar(value, raw);
        case "description" -> description = scalar(value, raw);
        case "resource" -> resource = scalar(value, raw);
        case "status" -> status = scalar(value, raw);
        case "governance" -> governance = scalar(value, raw);
        case "stale_after" -> staleAfter = scalar(value, raw);
        case "code_refs" -> codeRefs = stringList(value, lines);
        case "tags" -> tags = stringList(value, lines);
        case "generated" -> {
          var m = value.startsWith("{") ? flowMapping(value) : blockMapping(lines);
          if (value.startsWith("{") || !m.isEmpty()) {
            generated = m;
          }
        }
        case "verified" -> {
          if (value.startsWith("{")) {
            verified.add(flowMapping(value));
          } else if (value.startsWith("[")) {
            for (var part : splitFlowItems(value.substring(1, value.length() - 1))) {
              var m = flowMapping(part.trim());
              if (!m.getOrDefault("by", "").isEmpty() || !m.getOrDefault("at", "").isEmpty()) {
                verified.add(m);
              }
            }
          } else {
            verified.addAll(listOfMappings(lines));
          }
        }
        case "sources" -> sources.addAll(listOfMappings(lines));
        // Verbatim, losslessly (#367): the inline part (a block-scalar indicator, an anchor, a
        // comment) and every block line, blank lines inside the block included. A value with both
        // keeps the inline part as its first line, unindented, so it reads back as written.
        default ->
            extra.put(
                key,
                raw.isEmpty()
                    ? value
                    : value.isEmpty()
                        ? String.join("\n", raw)
                        : value + "\n" + String.join("\n", raw));
      }
    }
    return new Concept(
        id,
        rel,
        content,
        true,
        type,
        title,
        description,
        resource,
        tags,
        status,
        governance,
        staleAfter,
        codeRefs,
        generated,
        verified,
        sources,
        extra,
        fm.body());
  }

  private static final Pattern BLOCK_SCALAR = Pattern.compile("([|>])([+-]?)(\\d?)([+-]?)");

  /**
   * A scalar key's value: its inline value unquoted, or, when the inline value is a YAML block
   * scalar indicator ({@code |} literal, {@code >} folded, with optional chomping and indentation
   * indicators), the text of the block under it (#367). The port read {@code description: |} as the
   * string "|" and dropped the text. The text is stripped, as every scalar here is.
   */
  private static String scalar(String inline, List<String> raw) {
    var m = BLOCK_SCALAR.matcher(inline);
    if (raw.isEmpty() || !m.matches()) {
      return unquote(inline);
    }
    var indent = Integer.MAX_VALUE;
    for (var line : raw) {
      if (!line.isBlank()) {
        var i = 0;
        while (i < line.length() && (line.charAt(i) == ' ' || line.charAt(i) == '\t')) {
          i++;
        }
        indent = Math.min(indent, i);
      }
    }
    var lines = new ArrayList<String>();
    for (var line : raw) {
      lines.add(line.isBlank() ? "" : line.substring(Math.min(indent, line.length())));
    }
    if (m.group(1).equals("|")) {
      return String.join("\n", lines).strip();
    }
    // Folded: a line break inside a paragraph becomes a space; a blank line becomes a line break;
    // a more-indented line keeps its break.
    var out = new StringBuilder();
    var previousBlank = false;
    var previousIndented = false;
    for (var line : lines) {
      var indented = line.startsWith(" ") || line.startsWith("\t");
      if (line.isEmpty()) {
        out.append('\n');
        previousBlank = true;
        continue;
      }
      if (!out.isEmpty() && !previousBlank) {
        out.append(indented || previousIndented ? '\n' : ' ');
      }
      out.append(line);
      previousBlank = false;
      previousIndented = indented;
    }
    return out.toString().strip();
  }

  private static List<String> stringList(String inline, List<String> lines) {
    var out = new ArrayList<String>();
    if (inline.startsWith("[") && inline.endsWith("]")) {
      for (var part : splitFlowItems(inline.substring(1, inline.length() - 1))) {
        if (!unquote(part).isEmpty()) {
          out.add(unquote(part));
        }
      }
      return out;
    }
    if (!inline.isEmpty()) {
      return List.of(unquote(inline));
    }
    for (var line : lines) {
      var t = line.trim();
      if (t.startsWith("-") && !unquote(t.substring(1)).isEmpty()) {
        out.add(unquote(t.substring(1)));
      }
    }
    return out;
  }

  static Map<String, String> flowMapping(String s) {
    s = s.trim();
    if (s.startsWith("{") && s.endsWith("}")) {
      s = s.substring(1, s.length() - 1);
    }
    var out = new HashMap<String, String>();
    for (var part : splitFlowItems(s)) {
      var pair = cutYamlPair(part);
      if (pair != null && !unquote(pair[0]).isEmpty()) {
        out.put(unquote(pair[0]), unquote(pair[1]));
      }
    }
    return out;
  }

  private static Map<String, String> blockMapping(List<String> lines) {
    var out = new HashMap<String, String>();
    for (var line : lines) {
      var t = line.trim();
      if (t.startsWith("-")) {
        t = t.substring(1);
      }
      var pair = cutYamlPair(t);
      if (pair != null) {
        out.put(unquote(pair[0]), unquote(pair[1]));
      }
    }
    return out;
  }

  private static List<Map<String, String>> listOfMappings(List<String> lines) {
    var out = new ArrayList<Map<String, String>>();
    Map<String, String> cur = null;
    for (var line : lines) {
      var t = line.trim();
      if (t.isEmpty()) {
        continue;
      }
      if (t.startsWith("-")) {
        cur = new HashMap<>();
        out.add(cur);
        t = t.substring(1).trim();
        if (t.startsWith("{")) {
          cur.putAll(flowMapping(t));
          continue;
        }
      }
      var pair = cutYamlPair(t);
      if (pair != null && cur != null) {
        cur.put(unquote(pair[0]), unquote(pair[1]));
      }
    }
    return out;
  }

  static List<String> splitFlowItems(String s) {
    var out = new ArrayList<String>();
    var depth = 0;
    char quote = 0;
    var escaped = false;
    var start = 0;
    for (var i = 0; i < s.length(); i++) {
      var r = s.charAt(i);
      if (quote != 0) {
        if (quote == '"' && escaped) {
          escaped = false;
        } else if (quote == '"' && r == '\\') {
          escaped = true;
        } else if (r == quote) {
          quote = 0;
        }
        continue;
      }
      switch (r) {
        case '\'', '"' -> quote = r;
        case '{', '[' -> depth++;
        case '}', ']' -> {
          if (depth > 0) {
            depth--;
          }
        }
        case ',' -> {
          if (depth == 0) {
            out.add(s.substring(start, i));
            start = i + 1;
          }
        }
        default -> {}
      }
    }
    out.add(s.substring(start));
    return out;
  }

  static String[] cutYamlPair(String s) {
    char quote = 0;
    var escaped = false;
    for (var i = 0; i < s.length(); i++) {
      var r = s.charAt(i);
      if (quote != 0) {
        if (quote == '"' && escaped) {
          escaped = false;
          continue;
        }
        if (quote == '"' && r == '\\') {
          escaped = true;
          continue;
        }
        if (r == quote) {
          quote = 0;
        }
        continue;
      }
      if (r == '\'' || r == '"') {
        quote = r;
        continue;
      }
      if (r == ':') {
        return new String[] {s.substring(0, i), s.substring(i + 1)};
      }
    }
    return null;
  }

  public static String unquote(String s) {
    s = s.trim();
    if (s.length() >= 2) {
      if (s.charAt(0) == '"' && s.charAt(s.length() - 1) == '"') {
        var json = jsonString(s);
        return json != null ? json : s.substring(1, s.length() - 1).trim();
      }
      if (s.charAt(0) == '\'' && s.charAt(s.length() - 1) == '\'') {
        return s.substring(1, s.length() - 1).trim();
      }
    }
    return s;
  }

  /**
   * A double-quoted YAML scalar's text, read as JSON, or null when {@code quoted} is not a valid
   * JSON string (#367): an invalid one is kept as written by the caller, never guessed at.
   */
  static String decodeJsonString(String quoted) {
    if (quoted == null
        || quoted.length() < 2
        || quoted.charAt(0) != '"'
        || quoted.charAt(quoted.length() - 1) != '"') {
      return null;
    }
    return jsonString(quoted);
  }

  /** {@code json.Unmarshal} into a string: the common escapes, or null when it would fail. */
  private static String jsonString(String quoted) {
    var out = new StringBuilder();
    for (var i = 1; i < quoted.length() - 1; i++) {
      var c = quoted.charAt(i);
      if (c == '"') {
        return null;
      }
      if (c != '\\') {
        out.append(c);
        continue;
      }
      if (++i >= quoted.length() - 1) {
        return null;
      }
      switch (quoted.charAt(i)) {
        case '"' -> out.append('"');
        case '\\' -> out.append('\\');
        case '/' -> out.append('/');
        case 'b' -> out.append('\b');
        case 'f' -> out.append('\f');
        case 'n' -> out.append('\n');
        case 'r' -> out.append('\r');
        case 't' -> out.append('\t');
        case 'u' -> {
          if (i + 4 >= quoted.length()) {
            return null;
          }
          // Four hex digits, or this is not a JSON string (#367): an invalid escape must make
          // the value "not JSON", kept as written, never an exception that stops the bundle.
          var hex = quoted.substring(i + 1, i + 5);
          if (!hex.chars().allMatch(h -> Character.digit(h, 16) >= 0)) {
            return null;
          }
          out.append((char) Integer.parseInt(hex, 16));
          i += 4;
        }
        default -> {
          return null;
        }
      }
    }
    return out.toString();
  }

  /**
   * The bundle's files as {@link #load} reads them (Markdown, dot files skipped), relative path to
   * content: the bundle carried as data, for a transport that cannot send a directory (the command
   * line sending a bundle to a memory-server). {@code AGENTS.md} is left out, as {@code load}
   * ignores it.
   */
  public static SortedMap<String, String> files(Path root) {
    var out = new TreeMap<String, String>();
    for (var file : markdownFiles(root)) {
      var rel = root.relativize(file).toString().replace('\\', '/');
      if (!rel.equalsIgnoreCase("AGENTS.md")) {
        out.put(rel, read(file));
      }
    }
    return out;
  }

  private static List<Path> markdownFiles(Path root) {
    try (Stream<Path> walk = Files.walk(root)) {
      return walk.filter(Files::isRegularFile)
          .filter(p -> root.relativize(p).toString().split("/")[0].startsWith(".") == false)
          .filter(p -> !String.valueOf(p.getFileName()).startsWith("."))
          .filter(p -> String.valueOf(p.getFileName()).endsWith(".md"))
          .sorted()
          .toList();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static String read(Path file) {
    try {
      return normalizeLineEndings(Files.readString(file, StandardCharsets.UTF_8));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
