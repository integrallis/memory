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
package com.integrallis.memory.server.cantor;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deployment-supplied wordings that say which declared relation a source sentence states, and which
 * side of it bears the property.
 *
 * <p>An extractor that reads a sentence has to name the relation and choose a direction. Both are
 * free-text guesses, and a wrong guess loses a fact the source states plainly: it names a relation
 * the catalog does not declare for that entity, truncates the subject, or inverts the direction. A
 * deployment that knows how its records are worded can declare those wordings once, as patterns
 * over {@code {subject}} and {@code {value}}, and the sentence itself then decides.
 *
 * <p>Templates are validated when they are loaded, not when they are first used. Matching is
 * deterministic: the leading record number and the trailing stop are optional, comparison ignores
 * case and repeated blanks, and when several patterns match the one with the most literal text
 * wins, so a more specific wording is never shadowed by a shorter one it contains. Nothing here
 * consults the catalog; the caller decides whether a resolved binding is declared and admissible.
 */
public final class RelationTemplates {
  /** How far a matched wording may override what the extractor proposed. */
  public enum Authority {
    /** Templates are not consulted. */
    OFF,
    /** Only a proposal the catalog would reject is reconsidered against the wordings. */
    CORRECTING,
    /** A matched wording decides the relation, direction and slots for every claim. */
    AUTHORITATIVE;

    public static Authority of(String value) {
      String name = value == null ? "" : value.trim().toUpperCase(java.util.Locale.ROOT);
      if (name.isEmpty()) return CORRECTING;
      try {
        return valueOf(name);
      } catch (IllegalArgumentException unknown) {
        throw new IllegalArgumentException(
            "Unknown relation template authority: "
                + value
                + "; use off, correcting or authoritative");
      }
    }
  }

  /**
   * One sentence read as a claim: which relation, which side bears it, and where each side sits.
   */
  public record Resolution(
      String relation,
      String subject,
      String value,
      int subjectStart,
      int subjectEnd,
      int valueStart,
      int valueEnd,
      int specificity,
      String pattern) {
    /** The span covering both sides, which is the evidence the claim is grounded in. */
    public int start() {
      return Math.min(subjectStart, valueStart);
    }

    public int end() {
      return Math.max(subjectEnd, valueEnd);
    }
  }

  private static final Pattern SUBJECT = Pattern.compile("\\{subject\\}");
  private static final Pattern VALUE = Pattern.compile("\\{value\\}");
  private static final Pattern PLACEHOLDER = Pattern.compile("\\{(subject|value)\\}");
  private static final Pattern RECORD_NUMBER = Pattern.compile("^\\s*[0-9]+[.)]\\s+");
  private static final Pattern BLANKS = Pattern.compile("\\s+");

  private record Rule(
      String relation, String pattern, Pattern regex, boolean subjectFirst, int specificity) {}

  private final List<Rule> rules;
  private final Map<String, List<String>> declared;

  private RelationTemplates(List<Rule> rules, Map<String, List<String>> declared) {
    this.rules = List.copyOf(rules);
    this.declared = Map.copyOf(declared);
  }

  /** Validate and compile the deployment's wordings; an unusable pattern fails at startup. */
  public static RelationTemplates of(Map<String, List<String>> templates) {
    Objects.requireNonNull(templates, "templates");
    var rules = new ArrayList<Rule>();
    var kept = new LinkedHashMap<String, List<String>>();
    var seen = new LinkedHashMap<String, String>();
    templates.forEach(
        (relation, patterns) -> {
          if (relation == null || relation.isBlank() || !relation.equals(relation.trim()))
            throw new IllegalArgumentException(
                "Relation template name must be a trimmed, nonempty relation");
          if (patterns == null || patterns.isEmpty())
            throw new IllegalArgumentException("Relation " + relation + " declares no wording");
          var list = new ArrayList<String>();
          for (String pattern : patterns) {
            String normalized = normalize(pattern);
            if (normalized.isEmpty())
              throw new IllegalArgumentException(
                  "Relation " + relation + " declares an empty wording");
            if (count(SUBJECT, normalized) != 1 || count(VALUE, normalized) != 1)
              throw new IllegalArgumentException(
                  "Wording for "
                      + relation
                      + " must contain {subject} and {value} exactly once each: "
                      + pattern);
            if (normalized.contains("{subject}{value}") || normalized.contains("{value}{subject}"))
              throw new IllegalArgumentException(
                  "Wording for " + relation + " must separate {subject} and {value}: " + pattern);
            String literal = PLACEHOLDER.matcher(normalized).replaceAll("").trim();
            if (literal.isEmpty())
              throw new IllegalArgumentException(
                  "Wording for " + relation + " must carry text besides its slots: " + pattern);
            String previous = seen.putIfAbsent(normalized, relation);
            if (previous != null && !previous.equals(relation))
              throw new IllegalArgumentException(
                  "Wording is claimed by both " + previous + " and " + relation + ": " + pattern);
            if (previous == null) {
              rules.add(
                  new Rule(
                      relation,
                      normalized,
                      compile(normalized),
                      normalized.indexOf("{subject}") < normalized.indexOf("{value}"),
                      literal.replace(" ", "").length()));
              list.add(normalized);
            }
          }
          if (!list.isEmpty()) kept.put(relation, List.copyOf(list));
        });
    rules.sort(
        Comparator.comparingInt(Rule::specificity)
            .reversed()
            .thenComparing(Rule::relation)
            .thenComparing(Rule::pattern));
    return new RelationTemplates(rules, kept);
  }

  private static int count(Pattern pattern, String text) {
    int total = 0;
    for (Matcher matcher = pattern.matcher(text); matcher.find(); ) total++;
    return total;
  }

  private static String normalize(String pattern) {
    return pattern == null ? "" : BLANKS.matcher(pattern.trim()).replaceAll(" ");
  }

  private static Pattern compile(String normalized) {
    var expression = new StringBuilder("^");
    int cursor = 0;
    for (Matcher matcher = PLACEHOLDER.matcher(normalized); matcher.find(); ) {
      expression.append(literal(normalized.substring(cursor, matcher.start())));
      expression.append("(\\S.*?\\S|\\S)");
      cursor = matcher.end();
    }
    expression.append(literal(normalized.substring(cursor))).append("$");
    return Pattern.compile(expression.toString(), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
  }

  /** Literal text matches loosely over blanks, so record whitespace never decides a claim. */
  private static String literal(String text) {
    var expression = new StringBuilder();
    for (String part : text.split(" ", -1)) {
      if (!expression.isEmpty()) expression.append("\\s+");
      expression.append(Pattern.quote(part));
    }
    return expression.toString().replace("\\Q\\E", "");
  }

  public boolean isEmpty() {
    return rules.isEmpty();
  }

  /** The declared wordings per relation, for the model-facing glossary. */
  public Map<String, List<String>> declared() {
    return declared;
  }

  public List<String> wordingsOf(String relation) {
    return declared.getOrDefault(relation, List.of());
  }

  /**
   * Every reading of this sentence, most specific first. Offsets are into the supplied line, so a
   * caller can ground each side in the source exactly as it grounds an extracted claim.
   */
  public List<Resolution> resolve(String line) {
    if (line == null || line.isBlank() || rules.isEmpty()) return List.of();
    Matcher number = RECORD_NUMBER.matcher(line);
    int offset = number.lookingAt() ? number.end() : 0;
    String body = line.substring(offset);
    int trimmed = body.length();
    while (trimmed > 0
        && (Character.isWhitespace(body.charAt(trimmed - 1)) || body.charAt(trimmed - 1) == '.'))
      trimmed--;
    body = body.substring(0, trimmed);
    var found = new ArrayList<Resolution>();
    for (Rule rule : rules) {
      Matcher matcher = rule.regex().matcher(body);
      if (!matcher.matches()) continue;
      int first = 1, second = 2;
      int subjectGroup = rule.subjectFirst() ? first : second;
      int valueGroup = rule.subjectFirst() ? second : first;
      String subject = matcher.group(subjectGroup);
      String value = matcher.group(valueGroup);
      if (subject.isBlank() || value.isBlank()) continue;
      found.add(
          new Resolution(
              rule.relation(),
              subject,
              value,
              offset + matcher.start(subjectGroup),
              offset + matcher.end(subjectGroup),
              offset + matcher.start(valueGroup),
              offset + matcher.end(valueGroup),
              rule.specificity(),
              rule.pattern()));
    }
    return List.copyOf(found);
  }
}
