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
    String supersedeTypes) {

  /**
   * The validators a profile may name (#25, #59), in a stable order for messages: none, the file
   * citation check, or the re-run of built-in attested computations.
   */
  public static final java.util.SortedSet<String> VALIDATORS =
      java.util.Collections.unmodifiableSortedSet(
          new java.util.TreeSet<>(
              java.util.List.of("none", "file-citation", "attested-computation", "source-span")));

  /** A profile whose supersession applies to every type (#39's default). */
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
    mayAdmit = blankToDefault(mayAdmit, "ALL");
    maySupersede = blankToDefault(maySupersede, "ALL");
    scopes = scopes == null ? "" : scopes.trim();
    grants = grants == null ? "" : grants.trim();
    validator = blankToDefault(validator, "none");
    fileRoot = fileRoot == null ? "" : fileRoot.trim();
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
        + "\n";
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
