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

import com.integrallis.memory.api.temporal.ResourceDescriptor;
import com.integrallis.memory.server.guarded.GuardedServerSettings;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/** Deployment-declared identities and relation directions, shared by ingestion and querying. */
public final class CantorCatalog {
  public enum SourceUpdatePolicy {
    PRODUCT_EXPLICIT("product_explicit"),
    BENCHMARK_SOURCE_SERIAL("benchmark_source_serial");

    private final String value;

    SourceUpdatePolicy(String value) {
      this.value = value;
    }

    public String value() {
      return value;
    }

    public static SourceUpdatePolicy parse(String value) {
      for (var policy : values()) {
        if (policy.value.equals(value)) return policy;
      }
      throw new IllegalArgumentException("Unknown source update policy");
    }
  }

  private final GuardedServerSettings settings;
  private final Map<String, String> entities;
  private final Map<String, String> relations;
  private final Map<String, String> inverses;
  private final SourceUpdatePolicy sourceUpdatePolicy;
  private final Map<String, java.util.List<String>> relationTemplates;

  /** Normalized alias entries grouped by their first token, for one-pass mention scanning. */
  private final Map<String, java.util.List<Map.Entry<String, String>>> aliasesByFirstToken;

  /** Exact descriptor to key index; the descriptor record is the identity. */
  private final Map<ResourceDescriptor, String> keysByDescriptor;

  /** Declared relations per canonical entity, resource and environment. */
  private final Map<String, java.util.TreeSet<String>> relationsByEntityScope;

  public CantorCatalog(
      GuardedServerSettings settings,
      Map<String, String> entityAliases,
      Map<String, String> relationAliases,
      Map<String, String> inverseRelations) {
    this(
        settings,
        entityAliases,
        relationAliases,
        inverseRelations,
        SourceUpdatePolicy.PRODUCT_EXPLICIT);
  }

  public CantorCatalog(
      GuardedServerSettings settings,
      Map<String, String> entityAliases,
      Map<String, String> relationAliases,
      Map<String, String> inverseRelations,
      SourceUpdatePolicy sourceUpdatePolicy) {
    this(settings, entityAliases, relationAliases, inverseRelations, sourceUpdatePolicy, Map.of());
  }

  /**
   * Relation templates are source-derived predicate wordings per canonical relation ("{subject}
   * works in the field of {value}"); they describe relations to the planner and never add keys.
   */
  public CantorCatalog(
      GuardedServerSettings settings,
      Map<String, String> entityAliases,
      Map<String, String> relationAliases,
      Map<String, String> inverseRelations,
      SourceUpdatePolicy sourceUpdatePolicy,
      Map<String, java.util.List<String>> relationTemplates) {
    this.settings = Objects.requireNonNull(settings, "settings");
    this.sourceUpdatePolicy = Objects.requireNonNull(sourceUpdatePolicy, "sourceUpdatePolicy");
    var templateMap = new java.util.TreeMap<String, java.util.List<String>>();
    relationTemplates.forEach((k, v) -> templateMap.put(k, java.util.List.copyOf(v)));
    this.relationTemplates = Map.copyOf(templateMap);
    var entityMap = new LinkedHashMap<String, String>();
    var relationMap = new LinkedHashMap<String, String>();
    settings
        .contract()
        .descriptors()
        .values()
        .forEach(
            d -> {
              add(entityMap, d.entityId(), d.entityId());
              add(relationMap, d.relationId(), d.relationId());
            });
    entityAliases.forEach(
        (alias, id) -> {
          if (!entityMap.containsValue(id))
            throw new IllegalArgumentException("Unknown entity alias target");
          add(entityMap, alias, id);
        });
    relationAliases.forEach(
        (alias, id) -> {
          if (!relationMap.containsValue(id))
            throw new IllegalArgumentException("Unknown relation alias target");
          add(relationMap, alias, id);
        });
    var inverseMap = new LinkedHashMap<String, String>();
    inverseRelations.forEach(
        (alias, id) -> {
          if (!relationMap.containsValue(id) || relationMap.containsKey(normalize(alias)))
            throw new IllegalArgumentException("Unknown or ambiguous inverse relation");
          add(inverseMap, alias, id);
        });
    entities = Map.copyOf(entityMap);
    relations = Map.copyOf(relationMap);
    inverses = Map.copyOf(inverseMap);
    var byToken = new java.util.HashMap<String, java.util.List<Map.Entry<String, String>>>();
    entities.forEach(
        (alias, id) ->
            byToken
                .computeIfAbsent(firstToken(alias), k -> new java.util.ArrayList<>())
                .add(Map.entry(alias, id)));
    aliasesByFirstToken = Map.copyOf(byToken);
    var byDescriptor = new java.util.HashMap<ResourceDescriptor, String>();
    var byScope = new java.util.HashMap<String, java.util.TreeSet<String>>();
    settings
        .contract()
        .descriptors()
        .forEach(
            (key, d) -> {
              byDescriptor.putIfAbsent(d, key);
              byScope
                  .computeIfAbsent(
                      scopeKey(d.entityId(), d.resourceId(), d.environment()),
                      k -> new java.util.TreeSet<>())
                  .add(d.relationId());
            });
    keysByDescriptor = Map.copyOf(byDescriptor);
    relationsByEntityScope = Map.copyOf(byScope);
  }

  private static String scopeKey(String entity, String resource, String environment) {
    return entity + "\u0000" + resource + "\u0000" + environment;
  }

  private static boolean boundary(char c) {
    return !(Character.isLetterOrDigit(c)
        || c == '_'
        || Character.getType(c) == Character.NON_SPACING_MARK
        || Character.getType(c) == Character.COMBINING_SPACING_MARK
        || Character.getType(c) == Character.ENCLOSING_MARK);
  }

  private static String firstToken(String normalizedAlias) {
    int end = 0;
    while (end < normalizedAlias.length() && !boundary(normalizedAlias.charAt(end))) end++;
    return normalizedAlias.substring(0, end);
  }

  public GuardedServerSettings settings() {
    return settings;
  }

  /** The deployment's declared wordings per canonical relation, empty when none are configured. */
  public Map<String, java.util.List<String>> relationTemplates() {
    return relationTemplates;
  }

  public SourceUpdatePolicy sourceUpdatePolicy() {
    return sourceUpdatePolicy;
  }

  public String canonicalEntity(String value) {
    return entities.getOrDefault(normalize(value), value.trim());
  }

  public String canonicalRelation(String value) {
    String normalized = normalize(value);
    return relations.getOrDefault(normalized, inverses.getOrDefault(normalized, value.trim()));
  }

  public boolean isInverse(String relation) {
    return inverses.containsKey(normalize(relation));
  }

  /** Ground a proposed identity in a whole source name or a declared alias, never a substring. */
  public boolean entityMention(String proposed, String quote) {
    if (quote == null || quote.isBlank()) return false;
    String canonical = canonicalEntity(proposed);
    String normalizedQuote = normalize(quote);
    return entities.entrySet().stream()
            .filter(e -> e.getValue().equals(canonical))
            .anyMatch(
                e ->
                    java.util.regex.Pattern.compile(
                            "(?<![\\p{L}\\p{N}\\p{M}_])"
                                + java.util.regex.Pattern.quote(e.getKey())
                                + "(?![\\p{L}\\p{N}\\p{M}_])")
                        .matcher(normalizedQuote)
                        .find())
        || java.util.regex.Pattern.compile(
                "(?<![\\p{L}\\p{N}\\p{M}_])"
                    + java.util.regex.Pattern.quote(normalize(proposed))
                    + "(?![\\p{L}\\p{N}\\p{M}_])")
            .matcher(normalizedQuote)
            .find();
  }

  public String key(String entity, String relation, String resource, String environment) {
    var descriptor =
        new ResourceDescriptor(
            canonicalEntity(entity), resource, environment, canonicalRelation(relation));
    String key = keysByDescriptor.get(descriptor);
    if (key == null)
      throw new IllegalArgumentException("Undeclared entity/relation/resource binding");
    return key;
  }

  /** Safe model-facing schema; physical paths and credentials never cross this boundary. */
  public Map<String, Object> schema() {
    var descriptors = new LinkedHashMap<String, Object>();
    settings
        .contract()
        .descriptors()
        .forEach((key, descriptor) -> descriptors.put(key, descriptor.asData()));
    return Map.of(
        "catalogVersion",
        settings.contract().catalogVersion(),
        "descriptors",
        descriptors,
        "policies",
        settings.policies(),
        "entityAliases",
        entities,
        "relationAliases",
        relations,
        "inverseRelations",
        inverses,
        "sourceUpdatePolicy",
        sourceUpdatePolicy.value());
  }

  /**
   * Extraction receives source-mentioned bindings in the submitted resource scope. Admission still
   * checks every proposal against the full catalog. Inverse relations retain the scoped schema and
   * complete alias maps because their subject is selected after swapping source literals.
   */
  public Map<String, Object> schemaForSource(String text, String resource, String environment) {
    var descriptors = new LinkedHashMap<String, Object>();
    var policies = new LinkedHashMap<String, Object>();
    var selectedEntities = new java.util.HashSet<String>();
    var selectedRelations = new java.util.HashSet<String>();
    var mentioned = new java.util.HashSet<>(mentionedEntities(text));
    settings
        .contract()
        .descriptors()
        .forEach(
            (key, descriptor) -> {
              if (descriptor.resourceId().equals(resource)
                  && descriptor.environment().equals(environment)
                  && (!inverses.isEmpty() || mentioned.contains(descriptor.entityId()))) {
                descriptors.put(key, descriptor.asData());
                policies.put(key, settings.policies().get(key));
                selectedEntities.add(descriptor.entityId());
                selectedRelations.add(descriptor.relationId());
              }
            });
    var entityAliases = new LinkedHashMap<String, String>();
    var relationAliases = new LinkedHashMap<String, String>();
    entities.forEach(
        (alias, target) -> {
          if (!inverses.isEmpty() || selectedEntities.contains(target))
            entityAliases.put(alias, target);
        });
    relations.forEach(
        (alias, target) -> {
          if (!inverses.isEmpty() || selectedRelations.contains(target))
            relationAliases.put(alias, target);
        });
    return Map.of(
        "catalogVersion", settings.contract().catalogVersion(),
        "descriptors", descriptors,
        "policies", policies,
        "entityAliases", entityAliases,
        "relationAliases", relationAliases,
        "inverseRelations", inverses,
        "sourceUpdatePolicy", sourceUpdatePolicy.value());
  }

  /** Forward relations declared for one canonical entity in the resource scope, sorted. */
  public java.util.List<String> relationsOf(String entity, String resource, String environment) {
    var declared =
        relationsByEntityScope.get(scopeKey(canonicalEntity(entity), resource, environment));
    return declared == null ? java.util.List.of() : java.util.List.copyOf(declared);
  }

  /** Canonical entities whose name or declared alias occurs whole in the text, in catalog order. */
  public java.util.List<String> mentionedEntities(String text) {
    var found = new java.util.LinkedHashSet<String>();
    if (text == null || text.isBlank()) return java.util.List.of();
    String normalizedText = normalize(text);
    int length = normalizedText.length();
    int position = 0;
    while (position < length) {
      if (boundary(normalizedText.charAt(position))) {
        position++;
        continue;
      }
      int end = position;
      while (end < length && !boundary(normalizedText.charAt(end))) end++;
      var candidates = aliasesByFirstToken.get(normalizedText.substring(position, end));
      if (candidates != null) {
        for (var candidate : candidates) {
          String alias = candidate.getKey();
          int stop = position + alias.length();
          if (stop <= length
              && normalizedText.startsWith(alias, position)
              && (stop == length || boundary(normalizedText.charAt(stop))))
            found.add(candidate.getValue());
        }
      }
      position = end;
    }
    return java.util.List.copyOf(found);
  }

  /**
   * Question-scoped planner schema. The planner receives the relation inventory and the candidate
   * starting entities with their declared relations, never the full descriptor and policy tables.
   * Candidates are whole-name mentions; when none occurs, entities sharing question tokens are
   * offered as a bounded fallback. Every planned hop is still checked against the full catalog.
   */
  public Map<String, Object> schemaForQuestion(
      String question, String resource, String environment) {
    var relationsOf = new java.util.TreeMap<String, java.util.TreeSet<String>>();
    settings
        .contract()
        .descriptors()
        .values()
        .forEach(
            d -> {
              if (d.resourceId().equals(resource) && d.environment().equals(environment))
                relationsOf
                    .computeIfAbsent(d.entityId(), k -> new java.util.TreeSet<>())
                    .add(d.relationId());
            });
    var candidates = new java.util.TreeMap<String, Object>();
    for (String id : mentionedEntities(question)) {
      if (relationsOf.containsKey(id))
        candidates.put(id, java.util.List.copyOf(relationsOf.get(id)));
    }
    String selection = "mentioned";
    if (candidates.isEmpty()) {
      selection = "token_overlap";
      var questionTokens = tokens(question);
      var scored = new java.util.ArrayList<Map.Entry<String, Integer>>();
      relationsOf.forEach(
          (id, rels) -> {
            int overlap = 0;
            for (String token : tokens(id)) if (questionTokens.contains(token)) overlap++;
            if (overlap > 0) scored.add(Map.entry(id, overlap));
          });
      scored.sort(
          Map.Entry.<String, Integer>comparingByValue()
              .reversed()
              .thenComparing(Map.Entry::getKey));
      for (var entry : scored.subList(0, Math.min(scored.size(), FALLBACK_CANDIDATES))) {
        candidates.put(entry.getKey(), java.util.List.copyOf(relationsOf.get(entry.getKey())));
      }
    }
    var inventory = new java.util.TreeSet<String>();
    relationsOf.values().forEach(inventory::addAll);
    var glossary = new java.util.TreeMap<String, Object>();
    for (String relation : inventory) {
      if (relationTemplates.containsKey(relation))
        glossary.put(relation, relationTemplates.get(relation));
    }
    var schema = new LinkedHashMap<String, Object>();
    schema.put("catalogVersion", settings.contract().catalogVersion());
    schema.put("relations", java.util.List.copyOf(inventory));
    schema.put("relationTemplates", glossary);
    schema.put("relationAliases", relations);
    schema.put("inverseRelations", inverses);
    schema.put("candidateEntities", candidates);
    schema.put("candidateSelection", selection);
    schema.put("sourceUpdatePolicy", sourceUpdatePolicy.value());
    return schema;
  }

  private static final int FALLBACK_CANDIDATES = 40;

  private static java.util.Set<String> tokens(String value) {
    var result = new java.util.HashSet<String>();
    for (String token : normalize(value).split("[^\\p{L}\\p{N}]+")) {
      if (token.length() >= 3) result.add(token);
    }
    return result;
  }

  private static String normalize(String value) {
    if (value == null || value.isBlank()) throw new IllegalArgumentException("Empty catalog name");
    return value.strip().toLowerCase(Locale.ROOT).replaceAll("[\\s_-]+", " ");
  }

  private static void add(Map<String, String> aliases, String alias, String id) {
    var prior = aliases.putIfAbsent(normalize(alias), id);
    if (prior != null && !prior.equals(id))
      throw new IllegalArgumentException("Ambiguous catalog alias");
  }
}
