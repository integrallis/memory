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

import com.integrallis.memory.api.temporal.StaleAfter;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * A line-for-line Java port of the OKF v0.2 bundle validator (#13): holds the projection fixture
 * and every OKF export (#20) to OKF conformance, and backs the CLI's validation (#128).
 *
 * <p>Ported from {@code github.com/okf-memory/okf-agent-memory} at commit {@code d0139dc} (MIT):
 * {@code pkg/okf/validator.go} {@code Validate}, {@code pkg/okf/parser.go} {@code ParseConcept},
 * {@code pkg/okf/bundle.go} {@code Load}/{@code buildGraph}/{@code ResolveLink}, {@code
 * pkg/okf/types.go} {@code IsValidActor} and {@code pkg/okf/scope.go} {@code IsExternalLink}. It
 * checks what {@code okf validate --strict --drift} checks; the scorecard and {@code
 * --stale-within} are not ported. It is a port, not the tool, and a port can drift from its
 * source: {@code ProjectionFormatTest} proves each ported rule fires on a broken copy of the
 * fixture, and the tests also run the real {@code okf} binary (release {@code v0.7.2}, the tag of
 * {@code d0139dc}, fetched and checksum-verified for tests only, #13) on the fixture, the broken
 * copies and exports, beside this port.
 *
 * <p><b>Where it follows the normative text instead (#367).</b> okf-agent-memory froze its reading
 * of v0.2 before {@code GoogleCloudPlatform/knowledge-catalog/okf/SPEC.md} changed at {@code
 * 62432a0}, which made every timestamp an ISO 8601 datetime with an explicit offset and kept the
 * version at 0.2. Here, {@code stale_after} and {@code sources[].last_modified} are accepted in
 * that form as well as the older {@code YYYY-MM-DD}, {@code stale_after} is judged as {@code now >=
 * stale_after} on its instant, and a verification older than {@code generated.at} is not reported,
 * because the spec makes the two independent. {@code log.md} headings stay {@code YYYY-MM-DD}, as
 * the spec still requires (SPEC.md:550).
 *
 * <p>Translated from okf-agent-memory, Copyright (c) 2026 sknr and the OKF Memory Contributors,
 * under the MIT License: permission is granted, free of charge, to deal in the Software without
 * restriction, provided the copyright notice and permission notice are included in all copies or
 * substantial portions; the Software is provided "as is", without warranty of any kind.
 */
public final class OkfValidator {

  /** What {@code Validate} reports, field for field with {@code ValidationResult}. */
  public record Result(
      String declaredVersion,
      int conceptCount,
      List<String> errors,
      List<String> warnings,
      List<String> gateFindings,
      List<String> brokenLinks,
      List<String> orphans) {

    public Result {
      errors = List.copyOf(errors);
      warnings = List.copyOf(warnings);
      gateFindings = List.copyOf(gateFindings);
      brokenLinks = List.copyOf(brokenLinks);
      orphans = List.copyOf(orphans);
    }

    /**
     * The result as plain fields, in order: {@code declaredVersion}, {@code conceptCount}, {@code
     * errors}, {@code warnings}, {@code gateFindings}, {@code brokenLinks}, {@code orphans}. What a
     * surface answers with when it refuses a bundle.
     */
    public java.util.Map<String, Object> fields() {
      var fields = new java.util.LinkedHashMap<String, Object>();
      fields.put("declaredVersion", declaredVersion);
      fields.put("conceptCount", conceptCount);
      fields.put("errors", errors);
      fields.put("warnings", warnings);
      fields.put("gateFindings", gateFindings);
      fields.put("brokenLinks", brokenLinks);
      fields.put("orphans", orphans);
      fields.put("cleanUnderStrictAndDrift", cleanUnderStrictAndDrift());
      return fields;
    }

    /** {@code GatePassed} under {@code Strict} on a v0.2 bundle, with {@code Drift} warnings. */
    public boolean cleanUnderStrictAndDrift() {
      return errors.isEmpty()
          && warnings.isEmpty()
          && gateFindings.isEmpty()
          && brokenLinks.isEmpty()
          && orphans.isEmpty();
    }
  }

  /**
   * A bundle refused because the validator found errors in it (a concept file with no front matter,
   * no {@code type}, a whitespace {@code title}, a file that cannot be read): what an import
   * through a surface answers before it writes anything. Warnings, gate findings, broken links and
   * orphans are reported in the result but do not refuse a bundle.
   */
  public static final class InvalidBundleException extends IllegalArgumentException {

    @java.io.Serial private static final long serialVersionUID = 1L;

    private final transient Result result;

    public InvalidBundleException(Result result) {
      super("not a valid OKF bundle: " + String.join("; ", result.errors()));
      this.result = result;
    }

    /** What the validator found. */
    public Result result() {
      return result;
    }
  }

  private static final Pattern ISO_DATE = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}$");

  /**
   * The finding for a timestamp that is neither form: the normative text's ISO 8601 datetime with
   * an explicit offset (SPEC.md:284-285), nor okf-agent-memory's {@code YYYY-MM-DD} date.
   */
  private static final String NOT_A_TIMESTAMP =
      "is neither an ISO 8601 datetime with an offset nor YYYY-MM-DD";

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

  private OkfValidator() {}

  /**
   * Validates against the wall clock; see {@link #validate(Path, Instant)}. Package-private: a
   * convenience for this package's tests; callers elsewhere name the instant.
   */
  static Result validate(Path root) {
    return validate(root, Instant.now());
  }

  /**
   * Validates as at the start of {@code today}, UTC: the reading okf-agent-memory's {@code today >=
   * stale_after} gives a date, kept so a caller pinned to a date still means the same thing.
   * Package-private, for this package's tests.
   */
  static Result validate(Path root, LocalDate today) {
    return validate(root, today.atStartOfDay(ZoneOffset.UTC).toInstant());
  }

  /**
   * Validates the bundle at {@code root}, judging {@code stale_after} against {@code now} as the
   * normative text does ({@code now >= stale_after}, SPEC.md §5.5), so a caller that must be
   * reproducible (a test, a recorded check) can pin the instant.
   */
  public static Result validate(Path root, Instant now) {
    var bundle = OkfBundle.load(root);
    var concepts = bundle.concepts();
    var indexes = bundle.indexes();
    var declared = bundle.declaredVersion();
    var log = bundle.log();

    var errors = new ArrayList<String>();
    var warnings = new ArrayList<String>();
    var gates = new ArrayList<String>();
    var broken = new ArrayList<String>();
    var orphans = new ArrayList<String>();
    buildGraph(concepts, indexes, broken, orphans);
    var isV2 = declared.equals("0.2");

    for (var entry : indexes.entrySet()) {
      if (!entry.getKey().equals("index.md")
          && OkfBundle.extractFrontmatter(entry.getValue()) != null) {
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

    bundle.unreadable().forEach((path, reason) -> errors.add(path + ": unreadable: " + reason));
    for (var c : concepts.values()) {
      var at = c.path();
      if (!c.parsed()) {
        errors.add(
            at.substring(at.lastIndexOf('/') + 1).equals("README.md")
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
        var fm = OkfBundle.extractFrontmatter(c.rawContent());
        if (fm != null
            && (fm.frontmatter().contains("timestamp:") || c.extra().containsKey("timestamp"))) {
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
        if (!modified.isEmpty() && StaleAfter.parse(modified).isEmpty()) {
          warnings.add(
              at
                  + ": sources["
                  + i
                  + "].last_modified "
                  + StaleAfter.problem(modified).orElse(NOT_A_TIMESTAMP));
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
        } else if (OkfBundle.parseTimestamp(genAt) == null) {
          warnings.add(
              at
                  + ": generated.at is not a valid ISO 8601 timestamp: "
                  + OkfBundle.timestampProblem(genAt));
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
        // A verification older than generated.at is not a finding: the normative text makes
        // verified independent of generated.at (SPEC.md:392-393), and its own worked example
        // verifies before it regenerates (SPEC.md:937-938). okf-agent-memory gates it as a
        // "superseded verification"; that rule is not ported (#367).
        var vAt = v.getOrDefault("at", "");
        if (vAt.isEmpty()) {
          warnings.add(at + ": verified[" + i + "] has no 'at' timestamp");
        } else if (OkfBundle.parseTimestamp(vAt) == null) {
          warnings.add(
              at
                  + ": verified["
                  + i
                  + "].at is not a valid ISO 8601 timestamp: "
                  + OkfBundle.timestampProblem(vAt));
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
        var due = StaleAfter.parse(c.staleAfter());
        if (due.isEmpty()) {
          warnings.add(
              at + ": stale_after " + StaleAfter.problem(c.staleAfter()).orElse(NOT_A_TIMESTAMP));
        } else if (!now.isBefore(due.get())) {
          warnings.add(
              at + ": concept is stale (stale_after " + c.staleAfter() + " <= " + now + ")");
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
      Map<String, OkfBundle.Concept> concepts, Map<String, String> indexes, List<String> warnings) {
    for (var entry : indexes.entrySet()) {
      var m = DRIFT_ENTRY.matcher(FENCE.matcher(entry.getValue()).replaceAll(""));
      while (m.find()) {
        var href = m.group(1);
        if (OkfBundle.isExternalLink(href)) {
          continue;
        }
        var concept = concepts.get(OkfBundle.resolveLink(entry.getKey(), href));
        if (concept != null
            && !concept.description().isEmpty()
            && !normText(m.group(2)).contains(normText(concept.description()))) {
          warnings.add(
              entry.getKey()
                  + ": listing for "
                  + OkfBundle.resolveLink(entry.getKey(), href)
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
        if (!OkfBundle.isExternalLink(m.group(1))) {
          var id = OkfBundle.resolveLink(entry.getKey(), m.group(1));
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
      Map<String, OkfBundle.Concept> concepts,
      Map<String, String> indexes,
      List<String> broken,
      List<String> orphans) {
    var linked = new HashSet<String>();
    for (var c : concepts.values()) {
      var m = LINK.matcher(FENCE.matcher(c.body()).replaceAll(""));
      while (m.find()) {
        var href = m.group(1);
        if (OkfBundle.isExternalLink(href)) {
          linked.add(c.id());
          continue;
        }
        var target = OkfBundle.resolveLink(c.path(), href);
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
        if (OkfBundle.isExternalLink(href)) {
          continue;
        }
        var target = OkfBundle.resolveLink(entry.getKey(), href);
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

  public static boolean isValidActor(String actor) {
    return !actor.isEmpty() && ACTOR.matcher(actor).matches();
  }
}
