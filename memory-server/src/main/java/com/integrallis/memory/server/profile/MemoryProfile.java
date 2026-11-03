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
    boolean reviewQueue) {

  /**
   * The validators a profile may name (#25, #59), in a stable order for messages: none, the file
   * citation check, or the re-run of built-in attested computations.
   */
  public static final java.util.SortedSet<String> VALIDATORS =
      java.util.Collections.unmodifiableSortedSet(
          new java.util.TreeSet<>(
              java.util.List.of("none", "file-citation", "attested-computation")));

  public MemoryProfile {
    Objects.requireNonNull(name, "name");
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
        + quote(scopes)
        + "\n"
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

  /** The first twelve hex digits of the canonical YAML's SHA-256: what a result records. */
  public String hash() {
    try {
      var digest =
          MessageDigest.getInstance("SHA-256").digest(toYaml().getBytes(StandardCharsets.UTF_8));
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
    out.put("profile.admission.scopes", scopes);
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

  private static String blankToDefault(String value, String fallback) {
    return value == null || value.isBlank() ? fallback : value.trim();
  }

  private static String quote(String value) {
    return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
  }
}
