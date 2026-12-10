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
package com.integrallis.memory.server.profile;

import com.integrallis.memory.api.admission.WritePolicies;
import com.integrallis.memory.api.security.IsolationPolicy;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * A deployment's policy as one object (#36): the segments differ on policy, not on the store, so a
 * profile selects the policy and the core stays one. Every field maps to exactly one setting the
 * server already has, and the server applies all of them from this object whether it came from a
 * profile file or from the individual properties, so a setting means the same thing on every path.
 *
 * <p>The source strings are kept as written ({@code mayAdmit}, {@code grants}, ...) so a profile
 * dumps back to what was loaded; the parsed policies are derived from them.
 *
 * <p>{@code supersedeTypes} (#39) is the comma list of memory types supersession applies to; empty
 * is every type, the behaviour before the field existed. Empty is left out of the canonical YAML,
 * so a profile written without it keeps its hash.
 *
 * <p>The retrieval defaults, the dreaming cadence and stages, and the HTTP surfaces are optional
 * sections: empty means the profile does not set them and their {@code memory.server.*} properties
 * apply, as they did before the sections existed. An empty section is not part of the canonical
 * YAML, so a profile written without them keeps the hash it had.
 */
public record MemoryProfile(
    String name,
    boolean supersede,
    String mayAdmit,
    String maySupersede,
    String scopes,
    boolean requireAgent,
    boolean requireSession,
    boolean agentPrivate,
    String grants,
    String validator,
    String fileRoot,
    boolean eventsEnabled,
    boolean reviewQueue,
    String supersedeTypes,
    java.util.Optional<Retrieval> retrieval,
    java.util.Optional<Dreaming> dreaming,
    java.util.Optional<Surfaces> surfaces,
    String decay) {

  /**
   * The validators a profile may name (#25, #59), in a stable order for messages: none, the file
   * citation check, or the re-run of built-in attested computations.
   */
  public static final java.util.SortedSet<String> VALIDATORS =
      java.util.Collections.unmodifiableSortedSet(
          new java.util.TreeSet<>(
              java.util.List.of("none", "file-citation", "attested-computation", "source-span")));

  /**
   * A profile that sets the policy sections only: supersession on every type (#39), and retrieval,
   * dreaming and surfaces unset (#36).
   */
  public MemoryProfile(
      String name,
      boolean supersede,
      String mayAdmit,
      String maySupersede,
      String scopes,
      boolean requireAgent,
      boolean requireSession,
      boolean agentPrivate,
      String grants,
      String validator,
      String fileRoot,
      boolean eventsEnabled,
      boolean reviewQueue) {
    this(
        name,
        supersede,
        mayAdmit,
        maySupersede,
        scopes,
        requireAgent,
        requireSession,
        agentPrivate,
        grants,
        validator,
        fileRoot,
        eventsEnabled,
        reviewQueue,
        "",
        java.util.Optional.empty(),
        java.util.Optional.empty(),
        java.util.Optional.empty(),
        "");
  }

  /**
   * A profile that sets the policy sections and the supersession scope (#39), with retrieval,
   * dreaming and surfaces unset (#36) and no per-type decay (#85).
   */
  public MemoryProfile(
      String name,
      boolean supersede,
      String mayAdmit,
      String maySupersede,
      String scopes,
      boolean requireAgent,
      boolean requireSession,
      boolean agentPrivate,
      String grants,
      String validator,
      String fileRoot,
      boolean eventsEnabled,
      boolean reviewQueue,
      String supersedeTypes) {
    this(
        name,
        supersede,
        mayAdmit,
        maySupersede,
        scopes,
        requireAgent,
        requireSession,
        agentPrivate,
        grants,
        validator,
        fileRoot,
        eventsEnabled,
        reviewQueue,
        supersedeTypes,
        java.util.Optional.empty(),
        java.util.Optional.empty(),
        java.util.Optional.empty(),
        "");
  }

  public MemoryProfile {
    Objects.requireNonNull(name, "name");
    supersedeTypes = String.join(",", supersedeTypeList(supersedeTypes));
    if (!supersede && !supersedeTypes.isEmpty()) {
      throw new IllegalArgumentException(
          "admission.supersede-types="
              + supersedeTypes
              + " scopes supersession, and admission.supersede=false switches it off; with"
              + " supersede=false the scope would change nothing (leave supersede-types empty)");
    }
    retrieval = retrieval == null ? java.util.Optional.empty() : retrieval;
    dreaming = dreaming == null ? java.util.Optional.empty() : dreaming;
    surfaces = surfaces == null ? java.util.Optional.empty() : surfaces;
    mayAdmit = blankToDefault(mayAdmit, "ALL");
    maySupersede = blankToDefault(maySupersede, "ALL");
    scopes = scopes == null ? "" : scopes.trim();
    grants = grants == null ? "" : grants.trim();
    validator = blankToDefault(validator, "none");
    fileRoot = fileRoot == null ? "" : fileRoot.trim();
    // Per-type decay (#85), canonical so a profile dumps and hashes the same however it was spelt.
    decay = com.integrallis.memory.core.types.TypeDecay.parse(decay).describe();
    // Parsed here so an invalid value fails at construction, wherever the profile came from.
    WritePolicies.parse(mayAdmit, maySupersede, scopes);
    IsolationPolicy.parse(requireAgent, requireSession, agentPrivate, grants);
    if (!VALIDATORS.contains(validator)) {
      throw new IllegalArgumentException(
          "unknown validator '" + validator + "' -- expected " + String.join(", ", VALIDATORS));
    }
    if (validator.equals("file-citation") && fileRoot.isEmpty()) {
      throw new IllegalArgumentException("validator file-citation needs validation.file-root");
    }
  }

  /**
   * A profile that sets the policy sections, the supersession scope (#39) and per-type decay (#85),
   * with retrieval, dreaming and surfaces unset (#36): what the individual properties build.
   */
  public MemoryProfile(
      String name,
      boolean supersede,
      String mayAdmit,
      String maySupersede,
      String scopes,
      boolean requireAgent,
      boolean requireSession,
      boolean agentPrivate,
      String grants,
      String validator,
      String fileRoot,
      boolean eventsEnabled,
      boolean reviewQueue,
      String supersedeTypes,
      String decay) {
    this(
        name,
        supersede,
        mayAdmit,
        maySupersede,
        scopes,
        requireAgent,
        requireSession,
        agentPrivate,
        grants,
        validator,
        fileRoot,
        eventsEnabled,
        reviewQueue,
        supersedeTypes,
        java.util.Optional.empty(),
        java.util.Optional.empty(),
        java.util.Optional.empty(),
        decay);
  }

  /** The per-type decay this profile sets (#85): applied to the server's type registry. */
  public com.integrallis.memory.core.types.TypeDecay typeDecay() {
    return com.integrallis.memory.core.types.TypeDecay.parse(decay);
  }

  /** The write policy this profile sets (#22). */
  public WritePolicies writePolicies() {
    return WritePolicies.parse(mayAdmit, maySupersede, scopes);
  }

  /** The isolation policy this profile sets (#83). */
  public IsolationPolicy isolation() {
    return IsolationPolicy.parse(requireAgent, requireSession, agentPrivate, grants);
  }

  /** The profile as the YAML the loader reads; loading it back yields an equal profile. */
  public String toYaml() {
    return yaml(quote(scopes));
  }

  /**
   * The overrides as {@link #hash} sees them: each override's policy, sorted, without the segment
   * it applies to (#504 review F-d). Anyone reading {@code /api/v1/config} can rebuild every other
   * part of the YAML, so a hash over the segment names would confirm a guessed name; over the
   * policies alone two guesses hash the same. Changing the set of override policies changes it;
   * moving policies between segments does not, because no hash blind to the names can see that.
   */
  private String anonymousScopes() {
    return quote(
        writePolicies().byScope().values().stream()
            .map(com.integrallis.memory.api.admission.WritePolicy::describe)
            .sorted()
            .collect(java.util.stream.Collectors.joining(";")));
  }

  private String yaml(String quotedScopes) {
    return "name: "
        + quote(name)
        + "\n"
        + "admission:\n"
        + "  supersede: "
        + supersede
        + "\n"
        + "  may-admit: "
        + quote(mayAdmit)
        + "\n"
        + "  may-supersede: "
        + quote(maySupersede)
        + "\n"
        + "  scopes: "
        + quotedScopes
        + "\n"
        + (supersedeTypes.isEmpty() ? "" : "  supersede-types: " + quote(supersedeTypes) + "\n")
        + "isolation:\n"
        + "  require-agent: "
        + requireAgent
        + "\n"
        + "  require-session: "
        + requireSession
        + "\n"
        + "  agent-private: "
        + agentPrivate
        + "\n"
        + "  grants: "
        + quote(grants)
        + "\n"
        + "validation:\n"
        + "  validator: "
        + quote(validator)
        + "\n"
        + "  file-root: "
        + quote(fileRoot)
        + "\n"
        + "events:\n"
        + "  enabled: "
        + eventsEnabled
        + "\n"
        + "review:\n"
        + "  enabled: "
        + reviewQueue
        + "\n"
        + retrieval.map(Retrieval::yaml).orElse("")
        + dreaming.map(Dreaming::yaml).orElse("")
        + surfaces.map(Surfaces::yaml).orElse("")
        // Only when set (#85), so a profile without decay keeps the YAML and hash it had before.
        + (decay.isEmpty() ? "" : "lifecycle:\n  decay: " + quote(decay) + "\n");
  }

  /**
   * The first twelve hex digits of the canonical YAML's SHA-256: what a result records. The
   * per-segment overrides enter it as their policies only, never the segments they name ({@link
   * #anonymousScopes}): renaming an override's segment, or moving policies between segments, leaves
   * the hash as it was; changing the default policy, any other profile field, or the set of
   * override policies changes it. So two profiles that restrict different tenants the same way
   * share a hash.
   */
  public String hash() {
    try {
      var digest =
          MessageDigest.getInstance("SHA-256")
              .digest(yaml(anonymousScopes()).getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(digest).substring(0, 12);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /** One line per field, keyed as {@code /api/v1/config} reports them (#37). */
  public Map<String, String> describe() {
    var out = new LinkedHashMap<String, String>();
    out.put("profile", name);
    out.put("profileHash", hash());
    out.put("profile.admission.supersede", String.valueOf(supersede));
    out.put("profile.admission.may-admit", mayAdmit);
    out.put("profile.admission.may-supersede", maySupersede);
    // How many segments the profile gives their own write policy, never which (#499 review): a
    // segment's name is a tenant's user id. profileHash covers the overrides' policies, not their
    // segments, so it cannot confirm a guessed name either (#504 review).
    out.put("profile.admission.scopes", String.valueOf(writePolicies().byScope().size()));
    out.put("profile.admission.supersede-types", describeSupersedeTypes());
    out.put("profile.isolation.require-agent", String.valueOf(requireAgent));
    out.put("profile.isolation.require-session", String.valueOf(requireSession));
    out.put("profile.isolation.agent-private", String.valueOf(agentPrivate));
    out.put("profile.isolation.grants", grants);
    out.put("profile.validation.validator", validator);
    out.put("profile.validation.file-root", fileRoot);
    out.put("profile.events.enabled", String.valueOf(eventsEnabled));
    out.put("profile.review.enabled", String.valueOf(reviewQueue));
    // The optional sections (#36): "profile" when this profile sets them, then every field;
    // "properties" when it does not, so the memory.server.* properties apply.
    out.put("profile.retrieval", retrieval.isPresent() ? "profile" : "properties");
    retrieval.ifPresent(r -> r.describe().forEach((k, v) -> out.put("profile.retrieval." + k, v)));
    out.put("profile.dreaming", dreaming.isPresent() ? "profile" : "properties");
    dreaming.ifPresent(d -> d.describe().forEach((k, v) -> out.put("profile.dreaming." + k, v)));
    out.put("profile.surfaces", surfaces.isPresent() ? "profile" : "properties");
    surfaces.ifPresent(s -> s.describe().forEach((k, v) -> out.put("profile.surfaces." + k, v)));
    out.put("profile.lifecycle.decay", decay);
    return out;
  }

  /**
   * The individual policy properties whose resolved values this profile discards (#245, owner
   * decision option B): each one, by its property name, whose value differs from the profile's
   * field after the same normalisation the profile applies. The profile wins; the caller reports
   * the list. Values are compared, not presence, since {@code application.yml} binds every key
   * through a default and so every key is always present.
   */
  public java.util.List<String> overriddenBy(
      boolean supersedeProperty,
      String mayAdmitProperty,
      String maySupersedeProperty,
      String scopesProperty,
      boolean requireAgentProperty,
      boolean requireSessionProperty,
      boolean agentPrivateProperty,
      String grantsProperty,
      String validatorProperty,
      String fileRootProperty,
      boolean eventsEnabledProperty,
      boolean reviewQueueProperty,
      String supersedeTypesProperty,
      String decayProperty) {
    var out =
        new java.util.ArrayList<>(
            overriddenBy(
                supersedeProperty,
                mayAdmitProperty,
                maySupersedeProperty,
                scopesProperty,
                requireAgentProperty,
                requireSessionProperty,
                agentPrivateProperty,
                grantsProperty,
                validatorProperty,
                fileRootProperty,
                eventsEnabledProperty,
                reviewQueueProperty,
                supersedeTypesProperty));
    differs(
        out,
        "memory.server.lifecycle.decay",
        decay,
        com.integrallis.memory.core.types.TypeDecay.parse(decayProperty).describe());
    return java.util.List.copyOf(out);
  }

  /** As above, for the properties that existed before per-type decay (#85). */
  public java.util.List<String> overriddenBy(
      boolean supersedeProperty,
      String mayAdmitProperty,
      String maySupersedeProperty,
      String scopesProperty,
      boolean requireAgentProperty,
      boolean requireSessionProperty,
      boolean agentPrivateProperty,
      String grantsProperty,
      String validatorProperty,
      String fileRootProperty,
      boolean eventsEnabledProperty,
      boolean reviewQueueProperty,
      String supersedeTypesProperty) {
    var out = new java.util.ArrayList<String>();
    differs(out, "memory.server.admission.supersede", supersede, supersedeProperty);
    differs(
        out,
        "memory.server.admission.policy.may-admit",
        mayAdmit,
        blankToDefault(mayAdmitProperty, "ALL"));
    differs(
        out,
        "memory.server.admission.policy.may-supersede",
        maySupersede,
        blankToDefault(maySupersedeProperty, "ALL"));
    differs(out, "memory.server.admission.policy.scopes", scopes, trimmed(scopesProperty));
    differs(out, "memory.server.isolation.require-agent", requireAgent, requireAgentProperty);
    differs(out, "memory.server.isolation.require-session", requireSession, requireSessionProperty);
    differs(out, "memory.server.isolation.agent-private", agentPrivate, agentPrivateProperty);
    differs(out, "memory.server.isolation.grants", grants, trimmed(grantsProperty));
    differs(
        out,
        "memory.server.validation.validator",
        validator,
        blankToDefault(validatorProperty, "none"));
    differs(out, "memory.server.validation.file-root", fileRoot, trimmed(fileRootProperty));
    differs(out, "memory.server.events.enabled", eventsEnabled, eventsEnabledProperty);
    differs(out, "memory.server.review.enabled", reviewQueue, reviewQueueProperty);
    differs(
        out,
        "memory.server.admission.supersede-types",
        supersedeTypes,
        String.join(",", supersedeTypeList(supersedeTypesProperty)));
    return java.util.List.copyOf(out);
  }

  /**
   * The memory types supersession applies to (#39), in the order written; empty is every type.
   * Installed as {@code MemoryStore#typeConflictBearing} by {@link ProfileApplier#afterBuild}.
   */
  public java.util.List<String> supersedeTypeList() {
    return supersedeTypeList(supersedeTypes);
  }

  /** {@code supersedeTypes} as /config reports it: the list, or {@code all} when empty. */
  public String describeSupersedeTypes() {
    return supersedeTypes.isEmpty() ? "all" : supersedeTypes;
  }

  /**
   * A comma list of type ids, stripped, without repeats; blank is empty; an empty entry refused.
   */
  static java.util.List<String> supersedeTypeList(String commaList) {
    if (commaList == null || commaList.isBlank()) {
      return java.util.List.of();
    }
    var out = new java.util.LinkedHashSet<String>();
    for (var entry : commaList.split(",", -1)) {
      var type = entry.strip();
      if (type.isEmpty()) {
        throw new IllegalArgumentException(
            "admission.supersede-types has an empty entry: '" + commaList + "'");
      }
      out.add(type);
    }
    return java.util.List.copyOf(out);
  }

  /**
   * The retrieval, dreaming and surface properties whose values this profile discards (#245, #36):
   * for each section the profile sets, every property whose value differs from the profile's. A
   * section the profile leaves unset discards nothing, since its properties apply.
   *
   * @param properties the three sections as the {@code memory.server.*} properties set them
   */
  public java.util.List<String> overriddenBy(PropertySettings properties) {
    var out = new java.util.ArrayList<String>();
    retrieval.ifPresent(
        r -> {
          var p = properties.retrieval();
          var at = "memory.server.retrieval.";
          differs(out, at + "mode", r.mode(), p.mode());
          differs(out, at + "graph-hops", r.graphHops(), p.graphHops());
          differs(out, at + "narrate-expansion", r.narrateExpansion(), p.narrateExpansion());
          differs(out, at + "recency", r.recency(), p.recency());
          differs(out, at + "source-channel", r.sourceChannel(), p.sourceChannel());
          differs(out, at + "fusion", r.fusion(), p.fusion());
          differs(out, at + "temporal-window", r.temporalWindow(), p.temporalWindow());
          differs(out, at + "entity-boost", r.entityBoost(), p.entityBoost());
          differs(out, at + "trust-quota", r.trustQuota(), p.trustQuota());
        });
    dreaming.ifPresent(
        d -> {
          var p = properties.dreaming();
          var at = "memory.server.dreaming.trigger.";
          differs(out, at + "every-turns", d.everyTurns(), p.everyTurns());
          differs(out, at + "every-admissions", d.everyAdmissions(), p.everyAdmissions());
          differs(out, at + "on-session-end", d.onSessionEnd(), p.onSessionEnd());
          differs(out, at + "schedule", d.schedule(), p.schedule());
          for (var stage : com.integrallis.memory.core.dreaming.DreamStages.NAMES) {
            differs(
                out,
                "memory.server.dreaming.stages." + stage,
                d.stages().contains(stage),
                p.stages().contains(stage));
          }
        });
    surfaces.ifPresent(
        s -> {
          var p = properties.surfaces();
          differs(out, "memory.server.surfaces.tools", s.tools(), p.tools());
          differs(out, "memory.server.surfaces.projection", s.projection(), p.projection());
        });
    return java.util.List.copyOf(out);
  }

  /** The retrieval defaults this profile sets, or else the ones the properties set. */
  public Retrieval retrievalOr(PropertySettings properties) {
    return retrieval.orElse(properties.retrieval());
  }

  /** The dreaming cadence and stages this profile sets, or else the ones the properties set. */
  public Dreaming dreamingOr(PropertySettings properties) {
    return dreaming.orElse(properties.dreaming());
  }

  /** The HTTP surfaces this profile serves, or else the ones the properties serve. */
  public Surfaces surfacesOr(PropertySettings properties) {
    return surfaces.orElse(properties.surfaces());
  }

  /**
   * The three optional sections as the {@code memory.server.*} properties set them: what applies
   * where a profile leaves a section unset, and what {@link #overriddenBy(PropertySettings)}
   * compares against where it sets one.
   */
  public record PropertySettings(Retrieval retrieval, Dreaming dreaming, Surfaces surfaces) {
    public PropertySettings {
      Objects.requireNonNull(retrieval, "retrieval");
      Objects.requireNonNull(dreaming, "dreaming");
      Objects.requireNonNull(surfaces, "surfaces");
    }

    /** Every property at its default, as {@code application.yml} binds it. */
    public static PropertySettings defaults() {
      return new PropertySettings(Retrieval.defaults(), Dreaming.defaults(), Surfaces.defaults());
    }
  }

  /**
   * Retrieval defaults (#36): the {@code memory.server.retrieval.*} properties that build the
   * server's {@link com.integrallis.memory.api.query.RetrievalSettings}, one key each. The values
   * are checked by building the settings, so a section that loads is one the server can apply.
   *
   * @param mode {@code hybrid}, {@code semantic} or {@code lexical}
   * @param graphHops claim edges a result walk may cross; 0 retrieves flat
   * @param narrateExpansion whether an expansion is narrated or listed
   * @param recency the weight on relevance against recency in [0, 1], or {@code off}
   * @param sourceChannel whether source text is fused into text recall (#266)
   * @param fusion {@code rrf}, {@code additive} or {@code adaptive} (#71, #12)
   * @param temporalWindow whether the question's time window adds a ranking (#68); an optional key,
   *     left out of the canonical YAML when false
   * @param entityBoost whether the entities the query names add a ranking (#71); an optional key,
   *     left out of the canonical YAML when false
   * @param trustQuota the largest fraction of a recall's results that untrusted memories may hold
   *     (#390), in [0, 1]; 1.0 is off. An optional key, left out of the canonical YAML at 1.0
   */
  public record Retrieval(
      String mode,
      int graphHops,
      boolean narrateExpansion,
      String recency,
      boolean sourceChannel,
      String fusion,
      boolean temporalWindow,
      boolean entityBoost,
      double trustQuota) {

    /** The six-key form, for sections written before the temporal window and entity boost. */
    public Retrieval(
        String mode,
        int graphHops,
        boolean narrateExpansion,
        String recency,
        boolean sourceChannel,
        String fusion) {
      this(mode, graphHops, narrateExpansion, recency, sourceChannel, fusion, false, false, 1.0);
    }

    /** The retrieval modes, in a stable order for messages. */
    public static final java.util.SortedSet<String> MODES =
        java.util.Collections.unmodifiableSortedSet(
            new java.util.TreeSet<>(java.util.List.of("hybrid", "semantic", "lexical")));

    /** The fusion algorithms, in a stable order for messages. */
    public static final java.util.SortedSet<String> FUSIONS =
        java.util.Collections.unmodifiableSortedSet(
            new java.util.TreeSet<>(java.util.List.of("rrf", "additive", "adaptive")));

    public Retrieval {
      mode = lower(mode, "hybrid");
      fusion = lower(fusion, "rrf");
      recency = recency(recency);
      if (!MODES.contains(mode)) {
        throw new IllegalArgumentException(
            "unknown retrieval mode '" + mode + "' -- expected hybrid, semantic or lexical");
      }
      if (graphHops < 0) {
        throw new IllegalArgumentException(
            "retrieval graph-hops must not be negative: " + graphHops);
      }
      if (!(trustQuota >= 0.0 && trustQuota <= 1.0)) {
        throw new IllegalArgumentException(
            "retrieval trust-quota must be a fraction in [0, 1]: " + trustQuota);
      }
      // Every remaining check, including fusion against mode, is the one the settings make.
      fusionType(fusion, mode, sourceChannel || temporalWindow || entityBoost);
    }

    /** The server's defaults, as {@code application.yml} sets them. */
    public static Retrieval defaults() {
      return new Retrieval("hybrid", 0, true, "0.80", false, "rrf");
    }

    /** The settings these defaults build; the server builds its {@code RetrievalSettings} here. */
    public com.integrallis.memory.api.query.RetrievalSettings settings() {
      var base = com.integrallis.memory.api.query.RetrievalSettings.defaults();
      var settings =
          switch (mode) {
            case "semantic" -> base.semanticOnly();
            case "lexical" -> base.lexicalOnly();
            default -> base.hybrid();
          };
      settings = settings.withGraphHops(graphHops).withNarratedExpansion(narrateExpansion);
      settings =
          settings.withFusionType(
              fusionType(fusion, mode, sourceChannel || temporalWindow || entityBoost));
      if (sourceChannel) {
        settings = settings.withSourceChannel(true);
      }
      // #68 and #71: two further rankings into fusion, each off unless named; both unmeasured.
      settings = settings.withTemporalWindow(temporalWindow).withEntityBoost(entityBoost);
      // #390: the occupancy quota on untrusted results; 1.0, the default, leaves recall as it was.
      settings = settings.withTrustQuota(trustQuota);
      return "off".equals(recency)
          ? settings.withoutRecency()
          : settings.withRecency(Double.parseDouble(recency));
    }

    /**
     * The fusion type, checked against what it fuses. One ranking is never fused (MemoryStore
     * recall caps it as it stands), so a non-default fusion over a single retriever would be
     * reported on /config and change nothing. The source channel, the temporal window and the
     * entity boost each add a ranking, so with one of them on ({@code extraRankings}) a fusion
     * choice does apply.
     */
    public static com.integrallis.memory.api.query.FusionType fusionType(
        String fusion, String mode, boolean extraRankings) {
      var type =
          switch (fusion.strip().toLowerCase(java.util.Locale.ROOT)) {
            case "rrf" -> com.integrallis.memory.api.query.FusionType.RRF;
            case "additive" -> com.integrallis.memory.api.query.FusionType.ADDITIVE;
            case "adaptive" -> com.integrallis.memory.api.query.FusionType.ADAPTIVE;
            default ->
                throw new IllegalArgumentException(
                    "unknown memory.server.retrieval.fusion '"
                        + fusion
                        + "' -- expected rrf, additive or adaptive");
          };
      if (type != com.integrallis.memory.api.query.FusionType.RRF
          && !"hybrid".equals(mode)
          && !extraRankings) {
        throw new IllegalArgumentException(
            "memory.server.retrieval.fusion="
                + fusion.strip()
                + " fuses rankings, and memory.server.retrieval.mode="
                + mode
                + " produces one (set mode=hybrid, or source-channel, temporal-window or"
                + " entity-boost to true, or leave fusion at rrf)");
      }
      return type;
    }

    /** {@code off}, or the weight as a canonical decimal; refused outside [0, 1]. */
    private static String recency(String value) {
      var v = lower(value, "0.80");
      if (v.equals("off")) {
        return v;
      }
      double weight;
      try {
        weight = Double.parseDouble(v);
      } catch (NumberFormatException e) {
        throw new IllegalArgumentException(
            "retrieval recency must be off or a number in [0, 1]: '" + value + "'", e);
      }
      if (!(weight >= 0.0 && weight <= 1.0)) {
        throw new IllegalArgumentException(
            "retrieval recency must be off or a number in [0, 1]: '" + value + "'");
      }
      return String.valueOf(weight);
    }

    Map<String, String> describe() {
      var out = new LinkedHashMap<String, String>();
      out.put("mode", mode);
      out.put("graph-hops", String.valueOf(graphHops));
      out.put("narrate-expansion", String.valueOf(narrateExpansion));
      out.put("recency", recency);
      out.put("source-channel", String.valueOf(sourceChannel));
      out.put("fusion", fusion);
      out.put("temporal-window", String.valueOf(temporalWindow));
      out.put("entity-boost", String.valueOf(entityBoost));
      out.put("trust-quota", String.valueOf(trustQuota));
      return out;
    }

    String yaml() {
      return "retrieval:\n"
          + "  mode: "
          + quote(mode)
          + "\n  graph-hops: "
          + graphHops
          + "\n  narrate-expansion: "
          + narrateExpansion
          + "\n  recency: "
          + quote(recency)
          + "\n  source-channel: "
          + sourceChannel
          + "\n  fusion: "
          + quote(fusion)
          + "\n"
          // Optional keys, written only when on, so a profile without them keeps its hash.
          + (temporalWindow ? "  temporal-window: true\n" : "")
          + (entityBoost ? "  entity-boost: true\n" : "")
          + (trustQuota < 1.0 ? "  trust-quota: " + trustQuota + "\n" : "");
    }
  }

  /**
   * When dreaming runs without being asked and which built-in stages a run calls (#30, #28): the
   * {@code memory.server.dreaming.trigger.*} and {@code memory.server.dreaming.stages.*}
   * properties.
   *
   * @param everyTurns run every N turns; 0 is off
   * @param everyAdmissions run every M admitted memories; 0 is off
   * @param onSessionEnd run when a session ends
   * @param schedule an ISO-8601 period such as {@code PT24H}; empty (or {@code off}) is off
   * @param stages the stages a run calls, in {@code DreamStages.NAMES} order; empty is none
   */
  public record Dreaming(
      int everyTurns,
      int everyAdmissions,
      boolean onSessionEnd,
      String schedule,
      java.util.List<String> stages) {

    public Dreaming {
      schedule = schedule == null ? "" : schedule.strip();
      if (schedule.equalsIgnoreCase("off")) {
        schedule = "";
      }
      var names = com.integrallis.memory.core.dreaming.DreamStages.NAMES;
      for (var stage : stages) {
        if (!names.contains(stage)) {
          throw new IllegalArgumentException(
              "no dreaming stage is named '" + stage + "'; the stages are " + names);
        }
      }
      // Run order, without repeats: the order a job runs them, whatever order they were written.
      stages = names.stream().filter(stages::contains).toList();
      // The cadence's own range checks, on the parameters: in a compact constructor the fields are
      // not assigned yet, so triggers() would check the defaults.
      com.integrallis.memory.core.dreaming.DreamTriggers.parse(
          everyTurns, everyAdmissions, onSessionEnd, schedule);
    }

    /** Every trigger and every stage off: the server's defaults. */
    public static Dreaming defaults() {
      return new Dreaming(0, 0, false, "", java.util.List.of());
    }

    /** A comma list of stage names, as a profile writes it; blank is none. */
    public static java.util.List<String> stageList(String commaList) {
      if (commaList == null || commaList.isBlank()) {
        return java.util.List.of();
      }
      return java.util.Arrays.stream(commaList.split(",")).map(String::strip).toList();
    }

    /** The triggers the server installs. */
    public com.integrallis.memory.core.dreaming.DreamTriggers triggers() {
      return com.integrallis.memory.core.dreaming.DreamTriggers.parse(
          everyTurns, everyAdmissions, onSessionEnd, schedule);
    }

    Map<String, String> describe() {
      var out = new LinkedHashMap<String, String>();
      out.put("every-turns", String.valueOf(everyTurns));
      out.put("every-admissions", String.valueOf(everyAdmissions));
      out.put("on-session-end", String.valueOf(onSessionEnd));
      out.put("schedule", schedule);
      out.put("stages", String.join(",", stages));
      return out;
    }

    String yaml() {
      return "dreaming:\n"
          + "  every-turns: "
          + everyTurns
          + "\n  every-admissions: "
          + everyAdmissions
          + "\n  on-session-end: "
          + onSessionEnd
          + "\n  schedule: "
          + quote(schedule)
          + "\n  stages: "
          + quote(String.join(",", stages))
          + "\n";
    }
  }

  /**
   * The HTTP surfaces served beside the memory API (#36): the agent tool catalog at {@code
   * /api/v1/memories/tools} and the file projection at {@code /api/v1/projection}. A surface that
   * is off answers 404 naming its switch. Both are on by default, as they always were.
   *
   * @param tools whether the tool catalog is served
   * @param projection whether the projection is served
   */
  public record Surfaces(boolean tools, boolean projection) {

    /** Both served: the server's defaults. */
    public static Surfaces defaults() {
      return new Surfaces(true, true);
    }

    Map<String, String> describe() {
      var out = new LinkedHashMap<String, String>();
      out.put("tools", String.valueOf(tools));
      out.put("projection", String.valueOf(projection));
      return out;
    }

    String yaml() {
      return "surfaces:\n  tools: " + tools + "\n  projection: " + projection + "\n";
    }
  }

  private static String lower(String value, String fallback) {
    return value == null || value.isBlank()
        ? fallback
        : value.strip().toLowerCase(java.util.Locale.ROOT);
  }

  private static void differs(
      java.util.List<String> out, String property, Object profileValue, Object propertyValue) {
    if (!profileValue.equals(propertyValue)) {
      out.add(property);
    }
  }

  private static String trimmed(String value) {
    return value == null ? "" : value.trim();
  }

  private static String blankToDefault(String value, String fallback) {
    return value == null || value.isBlank() ? fallback : value.trim();
  }

  private static String quote(String value) {
    return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
  }
}
