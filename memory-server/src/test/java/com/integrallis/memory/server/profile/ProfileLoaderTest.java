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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/**
 * #36: a deployment's policy as one YAML profile. Unknown keys, missing sections and out-of-range
 * values stop the server with the line that caused them; a round trip is the identity.
 */
class ProfileLoaderTest {

  private static String resource(String name) throws Exception {
    try (var in = ProfileLoaderTest.class.getResourceAsStream("/test-profiles/" + name)) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  @Test
  void aProfileLoadsAndEveryFieldIsReadable() throws Exception {
    var profile = ProfileLoader.load(resource("harness-test.yml"), "harness-test.yml");

    assertThat(profile.name()).isEqualTo("harness-test");
    assertThat(
            profile
                .writePolicies()
                .defaults()
                .maySupersede(com.integrallis.memory.api.provenance.WriteAuthority.AGENT))
        .isFalse();
    assertThat(profile.isolation().agentPrivate()).isTrue();
    assertThat(profile.isolation().grants()).hasSize(1);
    assertThat(profile.eventsEnabled()).isTrue();
    assertThat(profile.reviewQueue()).isTrue();
    assertThat(profile.validator()).isEqualTo("none");
    assertThat(profile.supersede()).isTrue();
  }

  @Test
  void aRoundTripIsTheIdentity() throws Exception {
    var once = ProfileLoader.load(resource("harness-test.yml"), "harness-test.yml");
    var twice = ProfileLoader.load(once.toYaml(), "dumped");

    assertThat(twice).isEqualTo(once);
    assertThat(twice.hash()).isEqualTo(once.hash()).hasSize(12);
  }

  @Test
  void anUnknownKeyStopsLoadingWithItsLine() throws Exception {
    var yaml =
        resource("harness-test.yml")
            .replace("events:\n  enabled: true", "events:\n  enabled: true\n  retries: 3");

    assertThatThrownBy(() -> ProfileLoader.load(yaml, "bad.yml"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("bad.yml:")
        .hasMessageContaining("events.retries")
        .hasMessageContaining("unknown");
  }

  @Test
  void aMissingSectionStopsLoading() throws Exception {
    var yaml = resource("harness-test.yml").replace("review:\n  enabled: true\n", "");

    assertThatThrownBy(() -> ProfileLoader.load(yaml, "bad.yml"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("missing section 'review'");
  }

  @Test
  void anOutOfRangeValueStopsLoadingWithItsLine() throws Exception {
    var badValidator = resource("harness-test.yml").replace("validator: none", "validator: magic");
    assertThatThrownBy(() -> ProfileLoader.load(badValidator, "bad.yml"))
        .hasMessageContaining("bad.yml:")
        .hasMessageContaining("validation.validator")
        .hasMessageContaining("magic");

    var badBoolean =
        resource("harness-test.yml").replace("agent-private: true", "agent-private: perhaps");
    assertThatThrownBy(() -> ProfileLoader.load(badBoolean, "bad.yml"))
        .hasMessageContaining("isolation.agent-private");

    var badAuthority = resource("harness-test.yml").replace("may-admit: ALL", "may-admit: ROOT");
    assertThatThrownBy(() -> ProfileLoader.load(badAuthority, "bad.yml"))
        .hasMessageContaining("ROOT");
  }

  @Test
  void describeNamesEveryField() throws Exception {
    var lines = ProfileLoader.load(resource("harness-test.yml"), "harness-test.yml").describe();

    assertThat(lines)
        .containsKeys(
            "profile",
            "profileHash",
            "profile.admission.supersede",
            "profile.admission.may-admit",
            "profile.admission.may-supersede",
            "profile.admission.scopes",
            "profile.isolation.require-agent",
            "profile.isolation.require-session",
            "profile.isolation.agent-private",
            "profile.isolation.grants",
            "profile.validation.validator",
            "profile.validation.file-root",
            "profile.events.enabled",
            "profile.review.enabled");
    assertThat(lines.get("profile")).isEqualTo("harness-test");
  }

  /**
   * #37: every field is visible. Changing any one field changes its own /config line and the hash,
   * so no field can change behaviour while reading as unchanged.
   */
  @Test
  void changingAnyOneFieldChangesItsConfigLineAndTheHash() throws Exception {
    var base = ProfileLoader.load(resource("harness-test.yml"), "harness-test.yml");
    var variants =
        java.util.Map.of(
            "profile.admission.supersede", with(base, "supersede", false),
            "profile.admission.may-admit", with(base, "mayAdmit", "HUMAN"),
            "profile.admission.may-supersede", with(base, "maySupersede", "ALL"),
            "profile.admission.scopes", with(base, "scopes", "acme/jordan=HUMAN/HUMAN"),
            "profile.isolation.require-agent", with(base, "requireAgent", true),
            "profile.isolation.require-session", with(base, "requireSession", true),
            "profile.isolation.agent-private", with(base, "agentPrivate", false),
            "profile.isolation.grants", with(base, "grants", "a>b:1"),
            "profile.events.enabled", with(base, "eventsEnabled", false),
            "profile.review.enabled", with(base, "reviewQueue", false));
    for (var entry : variants.entrySet()) {
      var changed = entry.getValue().describe();
      assertThat(changed.get(entry.getKey()))
          .as(entry.getKey())
          .isNotEqualTo(base.describe().get(entry.getKey()));
      assertThat(changed.get("profileHash"))
          .as(entry.getKey() + " moves the hash")
          .isNotEqualTo(base.hash());
    }
  }

  /**
   * #39: which memory types supersession applies to is an admission key. It is optional, so a
   * profile written without it loads unchanged, keeps its hash and means every type, as before.
   */
  @Test
  void supersedeTypesIsAnOptionalAdmissionKeyThatKeepsOldHashes() throws Exception {
    var unscoped = ProfileLoader.load(resource("harness-test.yml"), "harness-test.yml");
    // The hash this file had before the key existed (origin/main 4249cc77).
    assertThat(unscoped.hash()).isEqualTo("437097a8d171");
    assertThat(unscoped.toYaml()).doesNotContain("supersede-types");
    assertThat(unscoped.describe()).containsEntry("profile.admission.supersede-types", "all");

    var scoped =
        ProfileLoader.load(
            resource("scoped-supersession-test.yml"), "scoped-supersession-test.yml");
    assertThat(scoped.describe())
        .containsEntry("profile.admission.supersede-types", "semantic,entity");
    var reloaded = ProfileLoader.load(scoped.toYaml(), "dumped");
    assertThat(reloaded).isEqualTo(scoped);
    assertThat(reloaded.hash()).isEqualTo(scoped.hash());
    var everyType =
        ProfileLoader.load(
            resource("scoped-supersession-test.yml")
                .replace("  supersede-types: \"semantic,entity\"\n", ""),
            "every-type.yml");
    assertThat(everyType.hash()).as("scoping moves the hash").isNotEqualTo(scoped.hash());
  }

  @Test
  void aSupersedeScopeThatCouldNotApplyStopsLoading() throws Exception {
    var scoped = resource("scoped-supersession-test.yml");
    // Supersession off: a scope over it would be reported and change nothing.
    assertThatThrownBy(
            () -> ProfileLoader.load(scoped.replace("supersede: true", "supersede: false"), "b"))
        .hasMessageContaining("b:")
        .hasMessageContaining("supersede-types")
        .hasMessageContaining("supersede=false");
    // An empty entry in the list.
    assertThatThrownBy(
            () -> ProfileLoader.load(scoped.replace("semantic,entity", "semantic,,entity"), "b"))
        .hasMessageContaining("b:")
        .hasMessageContaining("supersede-types");
  }

  /** A copy of the profile with one record component replaced, by name. */
  private static MemoryProfile with(MemoryProfile base, String component, Object value)
      throws Exception {
    var components = MemoryProfile.class.getRecordComponents();
    var args = new Object[components.length];
    var types = new Class<?>[components.length];
    for (var i = 0; i < components.length; i++) {
      types[i] = components[i].getType();
      args[i] =
          components[i].getName().equals(component)
              ? value
              : components[i].getAccessor().invoke(base);
    }
    return MemoryProfile.class.getDeclaredConstructor(types).newInstance(args);
  }
}
