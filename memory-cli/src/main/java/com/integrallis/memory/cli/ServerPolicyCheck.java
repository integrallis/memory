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
package com.integrallis.memory.cli;

import com.integrallis.memory.api.admission.WritePolicies;
import com.integrallis.memory.api.admission.WritePolicy;
import com.integrallis.memory.api.security.IsolationPolicy;
import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SortedMap;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * The embedded store's policy variables, checked against a server (#242, owner decision of
 * 2026-12-03, option C).
 *
 * <p>memory-server reads the same variable names as the embedded store ({@link
 * EmbeddedBackend#policyVariables()}, {@code application.yml}), so one shell often starts the
 * server and runs the CLI against it. With {@code --server} a variable set in the shell therefore
 * means "I expect this policy": the policy it describes is computed as the embedded store would
 * compute it ({@link WritePolicies#parse}, {@link IsolationPolicy#parse}, the same flags) and
 * compared with what the server's {@code GET /api/v1/config} reports. A variable that matches
 * passes silently; one that does not, and one whose policy the server does not report, is a usage
 * error (exit 2) naming the variable, what it describes and what the server reports, raised before
 * the command runs. The secret {@code MEMORY_ERASURE_SHARED_SECRET} is compared by presence only
 * (an erasure authority installed or none): a server never reports a secret, and its value is never
 * printed.
 *
 * <p>Every policy variable has a rule here; one without a rule is refused against a server as
 * unverifiable, so a variable added to the embedded store can never be ignored silently in remote
 * mode. Nothing is fetched when no policy variable is set.
 */
final class ServerPolicyCheck {

  /** How {@code /api/v1/config} reports a server with no erasure authority installed. */
  static final String NO_ERASURE_AUTHORITY = "none (every call refused)";

  /** What a variable expects of one field the server reports, and what the server reports. */
  private record Expectation(String configKey, String expected, Optional<String> actual) {}

  /** One variable's rule: the field of {@code /config} it describes and how to read both sides. */
  @FunctionalInterface
  private interface Rule {
    Expectation expect(String value, SortedMap<String, String> reported);
  }

  private static final Map<String, Rule> RULES = rules();

  private static final String SCOPE_POLICIES = "MEMORY_ADMISSION_SCOPE_POLICIES";

  private ServerPolicyCheck() {}

  /**
   * Checks every policy variable set in {@code variables} against the server's report, fetched once
   * through {@code reported} and only when one is set.
   *
   * @throws CliException a usage error naming each variable the server does not confirm
   */
  static void check(
      Map<String, String> variables,
      URI server,
      Supplier<SortedMap<String, String>> reported,
      java.io.PrintStream err) {
    var set =
        EmbeddedBackend.policyVariables().keySet().stream().filter(variables::containsKey).toList();
    if (set.isEmpty()) {
      return;
    }
    var config = reported.get();
    var mismatches = new ArrayList<String>();
    var refused = new ArrayList<String>();
    for (var name : set) {
      var rule = RULES.get(name);
      if (rule == null) {
        mismatches.add(
            name
                + " has no counterpart this command line can read from the server's /api/v1/config");
        continue;
      }
      var expectation = rule.expect(variables.get(name), config);
      if (expectation.actual().isEmpty()) {
        mismatches.add(
            name
                + " cannot be confirmed: the server's /api/v1/config does not report "
                + expectation.configKey());
      } else if (!expectation.expected().equals(expectation.actual().get())) {
        mismatches.add(
            name
                + " describes "
                + expectation.configKey()
                + " '"
                + expectation.expected()
                + "', but the server reports '"
                + expectation.actual().get()
                + "'");
      }
    }
    if (mismatches.isEmpty()
        && set.contains(SCOPE_POLICIES)
        && !"0".equals(config.get("admissionPolicyOverrides"))) {
      err.println(
          "memory: "
              + SCOPE_POLICIES
              + " matches the number of scope policies "
              + server
              + " reports, but their per-scope contents cannot be verified remotely (the server"
              + " reports a count, not which segments or policies).");
    }
    if (!mismatches.isEmpty()) {
      for (var name : set) {
        if (mismatches.stream().anyMatch(line -> line.startsWith(name + " "))) {
          refused.add(name);
        }
      }
      var unset = new StringBuilder("env");
      refused.forEach(name -> unset.append(" -u ").append(name));
      throw CliException.usage(
          String.join("; ", mismatches)
              + ". With --server these variables are checked against "
              + server
              + " (the embedded store's policy is the server's to apply), and every command is"
              + " refused while one differs. Unset it (`unset NAME` in this shell), or run one"
              + " command without it, for example `"
              + unset
              + " memory --server "
              + server
              + " config` to read the policy the server applies.");
    }
  }

  private static Map<String, Rule> rules() {
    return Map.ofEntries(
        Map.entry(
            "MEMORY_ADMISSION_MAY_ADMIT",
            (value, config) ->
                field(
                    config,
                    "admissionPolicy",
                    token(writePolicy(value, "ALL").describe(), "admit="),
                    reported -> token(defaults(reported), "admit="))),
        Map.entry(
            "MEMORY_ADMISSION_MAY_SUPERSEDE",
            (value, config) ->
                field(
                    config,
                    "admissionPolicy",
                    token(writePolicy("ALL", value).describe(), "supersede="),
                    reported -> token(defaults(reported), "supersede="))),
        Map.entry(
            "MEMORY_ADMISSION_SCOPE_POLICIES",
            // Since #504 the server reports how many segments override the default, never which
            // (a segment's name is a user id): the count is compared exactly, and a matching count
            // of one or more comes with a notice that the contents were not verified (#507 B3).
            (value, config) ->
                field(
                    config,
                    "admissionPolicyOverrides",
                    String.valueOf(writePolicies(value).byScope().size()),
                    reported -> reported)),
        Map.entry(
            "MEMORY_ISOLATION_REQUIRE_AGENT",
            (value, config) ->
                isolationFlag(config, "requireAgent=", "MEMORY_ISOLATION_REQUIRE_AGENT", value)),
        Map.entry(
            "MEMORY_ISOLATION_REQUIRE_SESSION",
            (value, config) ->
                isolationFlag(
                    config, "requireSession=", "MEMORY_ISOLATION_REQUIRE_SESSION", value)),
        Map.entry(
            "MEMORY_ISOLATION_AGENT_PRIVATE",
            (value, config) ->
                isolationFlag(config, "agentPrivate=", "MEMORY_ISOLATION_AGENT_PRIVATE", value)),
        Map.entry(
            "MEMORY_ISOLATION_GRANTS",
            (value, config) ->
                field(
                    config,
                    "isolationPolicy",
                    grants(isolation(value).describe()),
                    ServerPolicyCheck::grants)),
        Map.entry(
            "MEMORY_TASKS_OUTCOME_GATE",
            (value, config) ->
                field(
                    config,
                    "taskOutcomeGate",
                    String.valueOf(EmbeddedBackend.flag(Map.of("v", value), "v")),
                    reported -> reported)),
        Map.entry(
            EmbeddedBackend.ERASURE_ENABLED,
            (value, config) ->
                field(
                    config,
                    "erasure",
                    EmbeddedBackend.flag(Map.of("v", value), "v") ? "enabled" : "disabled",
                    reported -> reported)),
        Map.entry(
            EmbeddedBackend.ERASURE_SHARED_SECRET,
            (value, config) ->
                field(
                    config,
                    "erasureAuthority",
                    value.isBlank() ? NO_ERASURE_AUTHORITY : "an erasure authority",
                    reported ->
                        NO_ERASURE_AUTHORITY.equals(reported)
                            ? NO_ERASURE_AUTHORITY
                            : "an erasure authority")));
  }

  private static Expectation field(
      SortedMap<String, String> config,
      String key,
      String expected,
      java.util.function.Function<String, String> read) {
    return new Expectation(
        key, expected, Optional.ofNullable(config.get(key)).map(String::strip).map(read));
  }

  private static Expectation isolationFlag(
      SortedMap<String, String> config, String prefix, String name, String value) {
    var flag = EmbeddedBackend.flag(Map.of(name, value), name);
    return field(config, "isolationPolicy", prefix + flag, reported -> token(reported, prefix));
  }

  private static WritePolicy writePolicy(String admit, String supersede) {
    try {
      return WritePolicy.of(admit, supersede);
    } catch (IllegalArgumentException invalid) {
      throw CliException.usage("invalid write policy: " + invalid.getMessage());
    }
  }

  private static WritePolicies writePolicies(String overrides) {
    try {
      return WritePolicies.parse("ALL", "ALL", overrides);
    } catch (IllegalArgumentException invalid) {
      throw CliException.usage("invalid write policy: " + invalid.getMessage());
    }
  }

  private static IsolationPolicy isolation(String grants) {
    try {
      return IsolationPolicy.parse(false, false, false, grants);
    } catch (IllegalArgumentException invalid) {
      throw CliException.usage("invalid isolation policy: " + invalid.getMessage());
    }
  }

  /**
   * The default policy of a {@link WritePolicies#describe()}: {@code admit=.. supersede=..}, the
   * text between {@code default: } and the first per-scope entry.
   */
  private static String defaults(String described) {
    var end = described.indexOf(';');
    var head = end < 0 ? described : described.substring(0, end);
    return head.startsWith("default:") ? head.substring("default:".length()).strip() : head;
  }

  /** The grants of an {@link IsolationPolicy#describe()}, as a canonical (sorted) set. */
  private static String grants(String described) {
    // The rest of the report after "grants=": an agent id may hold a space (#507 review).
    var at = described.indexOf("grants=");
    var listed = at < 0 ? "(not reported)" : described.substring(at + "grants=".length()).strip();
    if (listed.equals("none") || listed.isBlank()) {
      return "grants=none";
    }
    // A set: the same grant named twice is one grant.
    return "grants="
        + Arrays.stream(listed.split(","))
            .map(String::strip)
            .distinct()
            .sorted()
            .collect(Collectors.joining(","));
  }

  /** The space-separated {@code key=value} token of {@code text} starting with {@code prefix}. */
  private static String token(String text, String prefix) {
    for (var part : List.of(text.split("\\s+"))) {
      if (part.startsWith(prefix)) {
        return part;
      }
    }
    return prefix + "(not reported)";
  }
}
