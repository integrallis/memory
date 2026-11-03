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
package com.integrallis.memory.core.projection;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * A line-for-line Java port of the OKF v0.2 bundle validator, used to hold the projection fixture
 * to OKF conformance in a test (#13).
 *
 * <p>Ported from {@code github.com/okf-memory/okf-agent-memory} at commit {@code d0139dc} (MIT):
 * {@code pkg/okf/validator.go} {@code Validate}, {@code pkg/okf/parser.go} {@code ParseConcept},
 * {@code pkg/okf/bundle.go} {@code Load}/{@code buildGraph}/{@code ResolveLink}, {@code
 * pkg/okf/types.go} {@code IsValidActor} and {@code pkg/okf/scope.go} {@code IsExternalLink}. It
 * checks what {@code okf validate --strict --drift} checks; the scorecard and {@code
 * --stale-within} are not ported. It is a port, not the tool: the fixture has not been run through
 * the {@code okf} binary itself, and a port can drift from its source, which is why {@code
 * ProjectionFormatTest} also proves each ported rule fires on a broken copy of the fixture.
 *
 * <p>Translated from okf-agent-memory, Copyright (c) 2026 sknr and the OKF Memory Contributors,
 * under the MIT License: permission is granted, free of charge, to deal in the Software without
 * restriction, provided the copyright notice and permission notice are included in all copies or
 * substantial portions; the Software is provided "as is", without warranty of any kind.
 */
final class OkfConformance {

  /** What {@code Validate} reports, field for field with {@code ValidationResult}. */
  record Result(
      String declaredVersion,
      int conceptCount,
      List<String> errors,
      List<String> warnings,
      List<String> gateFindings,
      List<String> brokenLinks,
      List<String> orphans) {

    /** {@code GatePassed} under {@code Strict} on a v0.2 bundle, with {@code Drift} warnings. */
    boolean cleanUnderStrictAndDrift() {
      return errors.isEmpty()
          && warnings.isEmpty()
          && gateFindings.isEmpty()
          && brokenLinks.isEmpty()
          && orphans.isEmpty();
    }
  }

  private static final Pattern ISO_DATE = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}$");
  private static final Pattern ACTOR =
      Pattern.compile("^(?:[a-zA-Z][\\w.-]*:\\S+|[^\\s/]+/[^\\s/]+)$");
  private static final Pattern FENCE = Pattern.compile("(?s)```.*?```");
  private static final Pattern LINK = Pattern.compile("\\]\\(([^)\\s]+\\.md)(?:#[^)]*)?\\)");
  private static final Pattern CITATIONS = Pattern.compile("(?m)^#\\s+Citations\\s*$");
  private static final Pattern FOOTNOTE = Pattern.compile("\\[\\^([^\\]]+)\\]");
  private static final Pattern DRIFT_ENTRY =
      Pattern.compile("(?m)^[*-]\\s+\\[[^\\]]+\\]\\(([^)\\s]+\\.md)\\)\\s*[-–:]\\s+(.+)$");
  private static final Set<String> STATUSES = Set.of("draft", "stable", "deprecated");
  private static final Set<String> GOVERNANCES = Set.of("constraint", "hold", "context");

  private OkfConformance() {}

  private record Concept(
      String id,
      String path,
      String rawContent,
      boolean parsed,
      String type,
      String title,
      String description,
      String status,
      String governance,
      String staleAfter,
      List<String> codeRefs,
      Map<String, String> generated,
      List<Map<String, String>> verified,
      List<Map<String, String>> sources,
      Set<String> extraKeys,
      String body) {}

  private record Frontmatter(String frontmatter, String body) {}

  static Result validate(Path root) {
    var concepts = new TreeMap<String, Concept>();
    var indexes = new TreeMap<String, String>();
    String declared = "";
    String log = "";
    for (var file : markdownFiles(root)) {
      var rel = root.relativize(file).toString().replace('\\', '/');
      if (rel.equalsIgnoreCase("AGENTS.md")) {
        continue;
      }
      var content = read(file);
      var name = file.getFileName().toString();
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
      var concept = parseConcept(rel, content);
      concepts.put(concept.id(), concept);
    }

    var errors = new ArrayList<String>();
    var warnings = new ArrayList<String>();
    var gates = new ArrayList<String>();
    var broken = new ArrayList<String>();
    var orphans = new ArrayList<String>();
    buildGraph(concepts, indexes, broken, orphans);
    var today = LocalDate.now(ZoneOffset.UTC).toString();
    var isV2 = declared.equals("0.2");

    for (var entry : indexes.entrySet()) {
      if (!entry.getKey().equals("index.md") && extractFrontmatter(entry.getValue()) != null) {
        warnings.add(
            entry.getKey() + ": index.md should carry no frontmatter (only bundle-root may)");
      }
    }
    if (!log.isEmpty()) {
      for (var line : log.split("\n", -1)) {
        if (line.startsWith("## ")) {
          var date = line.substring(3).trim();
          if (!ISO_DATE.matcher(date).matches()) {
            warnings.add("log.md: log heading '" + date + "' is not ISO 8601 YYYY-MM-DD");
          }
        }
      }
    }

    for (var c : concepts.values()) {
      var at = c.path();
      if (!c.parsed()) {
        errors.add(
            Path.of(at).getFileName().toString().equals("README.md")
                ? at
                    + ": README.md inside a bundle is a concept to a consumer, and has no frontmatter"
                : at + ": missing YAML frontmatter block");
        continue;
      }
      if (c.type().trim().isEmpty()) {
        errors.add(at + ": 'type' field is missing or empty");
      }
      if (!c.title().isEmpty() && c.title().trim().isEmpty()) {
        errors.add(at + ": 'title' field cannot be whitespace");
      }
      var body = FENCE.matcher(c.body()).replaceAll("");
      if (isV2) {
        var fm = extractFrontmatter(c.rawContent());
        if (fm != null
            && (fm.frontmatter().contains("timestamp:") || c.extraKeys().contains("timestamp"))) {
          gates.add(at + ": legacy 'timestamp' (v0.2 records it as 'generated: { by, at }')");
        }
        if (CITATIONS.matcher(body).find()) {
          gates.add(at + ": legacy '# Citations' body section (v0.2 uses 'sources' frontmatter)");
        }
      }
      var sourceIds = new HashSet<String>();
      for (var i = 0; i < c.sources().size(); i++) {
        var s = c.sources().get(i);
        if (s.getOrDefault("resource", "").isEmpty()) {
          gates.add(at + ": sources[" + i + "] has no 'resource'");
        }
        if (!s.getOrDefault("id", "").isEmpty()) {
          sourceIds.add(s.get("id"));
        }
        var author = s.getOrDefault("author", "");
        if (!author.isEmpty() && !isValidActor(author)) {
          warnings.add(at + ": sources[" + i + "].author '" + author + "' is not a valid actor");
        }
        var modified = s.getOrDefault("last_modified", "");
        if (!modified.isEmpty() && !ISO_DATE.matcher(modified).matches()) {
          warnings.add(
              at + ": sources[" + i + "].last_modified '" + modified + "' is not YYYY-MM-DD");
        }
      }
      if (!sourceIds.isEmpty()) {
        var m = FOOTNOTE.matcher(body);
        while (m.find()) {
          if (!sourceIds.contains(m.group(1))) {
            warnings.add(at + ": footnote [^" + m.group(1) + "] matches no 'sources' entry id");
          }
        }
      }
      var generated = c.generated();
      if (generated != null) {
        var by = generated.getOrDefault("by", "");
        if (by.isEmpty()) {
          gates.add(at + ": 'generated' has no 'by' field");
        } else if (!isValidActor(by)) {
          warnings.add(at + ": generated.by '" + by + "' is not a valid actor");
        }
        var genAt = generated.getOrDefault("at", "");
        if (genAt.isEmpty()) {
          warnings.add(at + ": 'generated' has no 'at' timestamp");
        } else if (parseTimestamp(genAt) == null) {
          warnings.add(at + ": generated.at '" + genAt + "' is not a valid ISO 8601 timestamp");
        }
      }
      for (var i = 0; i < c.verified().size(); i++) {
        var v = c.verified().get(i);
        var by = v.getOrDefault("by", "");
        if (by.isEmpty()) {
          warnings.add(at + ": verified[" + i + "] has no 'by'");
        } else if (!isValidActor(by)) {
          warnings.add(at + ": verified[" + i + "].by '" + by + "' is not a valid actor");
        }
        var vAt = v.getOrDefault("at", "");
        if (vAt.isEmpty()) {
          warnings.add(at + ": verified[" + i + "] has no 'at' timestamp");
        } else {
          var vT = parseTimestamp(vAt);
          if (vT == null) {
            warnings.add(
                at + ": verified[" + i + "].at '" + vAt + "' is not a valid ISO 8601 timestamp");
          } else if (generated != null && !generated.getOrDefault("at", "").isEmpty()) {
            var genT = parseTimestamp(generated.get("at"));
            if (genT != null && vT.isBefore(genT)) {
              gates.add(
                  at
                      + ": verified["
                      + i
                      + "].at '"
                      + vAt
                      + "' predates generated.at '"
                      + generated.get("at")
                      + "' (superseded verification)");
            }
          }
        }
      }
      if (!c.governance().isEmpty() && !GOVERNANCES.contains(c.governance().toLowerCase())) {
        gates.add(at + ": governance '" + c.governance() + "' is not constraint|hold|context");
      }
      for (var ref : c.codeRefs()) {
        var trimmed = ref.trim();
        if (trimmed.isEmpty()) {
          continue;
        }
        var clean = Path.of(trimmed.replace('\\', '/')).normalize().toString();
        if (clean.startsWith("/") || (clean.length() >= 2 && clean.charAt(1) == ':')) {
          gates.add(at + ": code_refs '" + trimmed + "' must be a relative path");
        } else if (clean.equals("..") || clean.startsWith("../")) {
          gates.add(at + ": code_refs '" + trimmed + "' contains forbidden '..' traversal");
        }
      }
      if (!c.status().isEmpty() && !STATUSES.contains(c.status())) {
        gates.add(at + ": status '" + c.status() + "' is not draft|stable|deprecated");
      }
      if (!c.staleAfter().isEmpty()) {
        if (!ISO_DATE.matcher(c.staleAfter()).matches()) {
          warnings.add(at + ": stale_after '" + c.staleAfter() + "' is not YYYY-MM-DD");
        } else if (today.compareTo(c.staleAfter()) >= 0) {
          warnings.add(
              at + ": concept is stale (stale_after " + c.staleAfter() + " <= " + today + ")");
        }
      }
    }

    drift(concepts, indexes, warnings);

    return new Result(
        declared,
        concepts.size(),
        List.copyOf(errors),
        List.copyOf(warnings),
        List.copyOf(gates),
        List.copyOf(broken),
        List.copyOf(orphans));
  }

  private static void drift(
      Map<String, Concept> concepts, Map<String, String> indexes, List<String> warnings) {
    for (var entry : indexes.entrySet()) {
      var m = DRIFT_ENTRY.matcher(FENCE.matcher(entry.getValue()).replaceAll(""));
      while (m.find()) {
        var href = m.group(1);
        if (isExternalLink(href)) {
          continue;
        }
        var concept = concepts.get(resolveLink(entry.getKey(), href));
        if (concept != null
            && !concept.description().isEmpty()
            && !normText(m.group(2)).contains(normText(concept.description()))) {
          warnings.add(
              entry.getKey()
                  + ": listing for "
                  + resolveLink(entry.getKey(), href)
                  + ".md differs from concept description");
        }
      }
    }
    if (indexes.isEmpty()) {
      return;
    }
    var targets = new HashMap<String, Set<String>>();
    for (var entry : indexes.entrySet()) {
      var set = new HashSet<String>();
      var m = LINK.matcher(FENCE.matcher(entry.getValue()).replaceAll(""));
      while (m.find()) {
        if (!isExternalLink(m.group(1))) {
          var id = resolveLink(entry.getKey(), m.group(1));
          if (!id.isEmpty()) {
            set.add(id);
          }
        }
      }
      targets.put(entry.getKey(), set);
    }
    for (var c : concepts.values()) {
      var slash = c.path().lastIndexOf('/');
      var indexRel = slash < 0 ? "index.md" : c.path().substring(0, slash) + "/index.md";
      var listed = targets.get(indexRel);
      if (listed == null) {
        warnings.add(c.path() + ": parent index " + indexRel + " does not exist");
      } else if (!listed.contains(c.id())) {
        warnings.add(c.path() + ": concept is not listed in parent index " + indexRel);
      }
    }
  }

  private static String normText(String s) {
    s = s.toLowerCase();
    for (var drop : new String[] {"\\", "\"", "'", "`", "*", "_"}) {
      s = s.replace(drop, "");
    }
    s = String.join(" ", s.trim().split("\\s+"));
    if (s.endsWith(".")) {
      s = s.substring(0, s.length() - 1);
    }
    return s.trim();
  }

  private static void buildGraph(
      Map<String, Concept> concepts,
      Map<String, String> indexes,
      List<String> broken,
      List<String> orphans) {
    var linked = new HashSet<String>();
    for (var c : concepts.values()) {
      var m = LINK.matcher(FENCE.matcher(c.body()).replaceAll(""));
      while (m.find()) {
        var href = m.group(1);
        if (isExternalLink(href)) {
          linked.add(c.id());
          continue;
        }
        var target = resolveLink(c.path(), href);
        var targetRel = target + ".md";
        var base = targetRel.substring(targetRel.lastIndexOf('/') + 1);
        if (base.equalsIgnoreCase("index.md")
            || targetRel.equalsIgnoreCase("log.md")
            || targetRel.equalsIgnoreCase("AGENTS.md")) {
          broken.add(c.path() + " -> " + href + ": reserved navigation file");
          continue;
        }
        if (concepts.containsKey(target)) {
          if (!target.equals(c.id())) {
            linked.add(c.id());
            linked.add(target);
          }
        } else {
          broken.add(c.path() + " -> " + href + ": target concept does not exist");
        }
      }
    }
    for (var entry : indexes.entrySet()) {
      var m = LINK.matcher(FENCE.matcher(entry.getValue()).replaceAll(""));
      while (m.find()) {
        var href = m.group(1);
        if (isExternalLink(href)) {
          continue;
        }
        var target = resolveLink(entry.getKey(), href);
        var targetRel = target + ".md";
        var base = targetRel.substring(targetRel.lastIndexOf('/') + 1);
        if (base.equalsIgnoreCase("index.md")
            || targetRel.equalsIgnoreCase("log.md")
            || targetRel.equalsIgnoreCase("AGENTS.md")) {
          continue;
        }
        if (!concepts.containsKey(target)) {
          broken.add(entry.getKey() + " -> " + href + ": target concept does not exist");
        }
      }
    }
    if (concepts.size() > 1) {
      for (var id : concepts.keySet()) {
        if (!linked.contains(id)) {
          orphans.add(id);
        }
      }
    }
  }

  static String resolveLink(String sourceRelPath, String href) {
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

  static boolean isValidActor(String actor) {
    return !actor.isEmpty() && ACTOR.matcher(actor).matches();
  }

  private static boolean isExternalLink(String href) {
    var norm = href.trim();
    return !norm.isEmpty()
        && (norm.contains("://")
            || norm.startsWith("@")
            || norm.startsWith("user:")
            || norm.startsWith("system:")
            || norm.startsWith("mailto:"));
  }

  private static OffsetDateTime parseTimestamp(String s) {
    var t = s.trim();
    try {
      return OffsetDateTime.parse(t);
    } catch (DateTimeParseException ignored) {
      // fall through to the zone-less layouts validator.go also accepts
    }
    for (var candidate : new String[] {t, t.replace(' ', 'T')}) {
      try {
        return LocalDateTime.parse(candidate).atOffset(ZoneOffset.UTC);
      } catch (DateTimeParseException ignored) {
        // next layout
      }
    }
    try {
      return LocalDate.parse(t).atStartOfDay().atOffset(ZoneOffset.UTC);
    } catch (DateTimeParseException ignored) {
      return null;
    }
  }

  private static Frontmatter extractFrontmatter(String content) {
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

  private static Concept parseConcept(String rel, String content) {
    var id = rel.endsWith(".md") ? rel.substring(0, rel.length() - 3) : rel;
    var fm = extractFrontmatter(content);
    if (fm == null) {
      return new Concept(
          id, rel, content, false, "", "", "", "", "", "", List.of(), null, List.of(), List.of(),
          Set.of(), "");
    }
    var blocks = new LinkedHashMap<String, List<String>>();
    var inline = new HashMap<String, String>();
    List<String> current = null;
    for (var line : fm.frontmatter().split("\n", -1)) {
      if (line.trim().isEmpty()) {
        continue;
      }
      if (line.startsWith(" ")
          || line.startsWith("\t")
          || (current != null && line.startsWith("-"))) {
        if (current != null) {
          current.add(line);
        }
        continue;
      }
      var pair = cutYamlPair(line);
      if (pair == null) {
        continue;
      }
      var key = unquote(pair[0]);
      current = new ArrayList<>();
      blocks.put(key, current);
      inline.put(key, pair[1].trim());
    }
    var extra = new HashSet<String>();
    String type = "";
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
      switch (key) {
        case "type" -> type = unquote(value);
        case "title" -> title = unquote(value);
        case "description" -> description = unquote(value);
        case "resource" -> {
          // parsed, but no v0.2 rule reads the concept-level resource
        }
        case "status" -> status = unquote(value);
        case "governance" -> governance = unquote(value);
        case "stale_after" -> staleAfter = unquote(value);
        case "code_refs" -> codeRefs = stringList(value, lines);
        case "tags" -> {
          // parsed, but no v0.2 rule reads tags
        }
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
        default -> extra.add(key);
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

  private static Map<String, String> flowMapping(String s) {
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

  private static List<String> splitFlowItems(String s) {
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

  private static String[] cutYamlPair(String s) {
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

  private static String unquote(String s) {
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
          out.append((char) Integer.parseInt(quoted.substring(i + 1, i + 5), 16));
          i += 4;
        }
        default -> {
          return null;
        }
      }
    }
    return out.toString();
  }

  private static List<Path> markdownFiles(Path root) {
    try (Stream<Path> walk = Files.walk(root)) {
      return walk.filter(Files::isRegularFile)
          .filter(p -> root.relativize(p).toString().split("/")[0].startsWith(".") == false)
          .filter(p -> !p.getFileName().toString().startsWith("."))
          .filter(p -> p.getFileName().toString().endsWith(".md"))
          .sorted()
          .toList();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static String read(Path file) {
    try {
      return Files.readString(file, StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
