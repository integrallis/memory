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

  /**
   * #85, owner decision "all three": per-type decay is a profile setting, in an optional {@code
   * lifecycle} section. Absent, the profile is what it was (no decay, the same YAML and hash);
   * present, it round-trips, and a value the decay grammar refuses stops loading.
   */
  @Test
  void anOptionalLifecycleSectionCarriesPerTypeDecay() throws Exception {
    var without = ProfileLoader.load(resource("harness-test.yml"), "harness-test.yml");
    assertThat(without.decay()).isEmpty();
    assertThat(without.toYaml()).doesNotContain("lifecycle");

    var with =
        ProfileLoader.load(
            resource("harness-test.yml") + "lifecycle:\n  decay: \"episodic=reference\"\n",
            "decay.yml");
    assertThat(with.decay()).isEqualTo("episodic=reference");
    assertThat(ProfileLoader.load(with.toYaml(), "dumped")).isEqualTo(with);
    assertThat(with.hash()).isNotEqualTo(without.hash());
    assertThat(with.describe()).containsEntry("profile.lifecycle.decay", "episodic=reference");

    assertThatThrownBy(
            () ->
                ProfileLoader.load(
                    resource("harness-test.yml") + "lifecycle:\n  decay: \"episodic=forever\"\n",
                    "bad.yml"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("bad.yml")
        .hasMessageContaining("forever");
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
            "profile.review.enabled",
            "profile.lifecycle.decay");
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
    var all = new java.util.HashMap<>(variants);
    all.put("profile.lifecycle.decay", with(base, "decay", "episodic=reference"));
    for (var entry : all.entrySet()) {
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

  /**
   * #36: retrieval defaults, dreaming cadence and stages, and the surfaces are profile fields. A
   * profile that sets them reports every one under {@code profile.<section>.<key>}.
   */
  @Test
  void retrievalDreamingAndSurfacesAreProfileFields() throws Exception {
    var lines = ProfileLoader.load(resource("settings-test.yml"), "settings-test.yml").describe();

    assertThat(lines)
        .containsEntry("profile.retrieval", "profile")
        .containsEntry("profile.retrieval.mode", "lexical")
        .containsEntry("profile.retrieval.graph-hops", "2")
        .containsEntry("profile.retrieval.narrate-expansion", "false")
        .containsEntry("profile.retrieval.recency", "off")
        .containsEntry("profile.retrieval.source-channel", "false")
        .containsEntry("profile.retrieval.fusion", "rrf")
        .containsEntry("profile.dreaming", "profile")
        .containsEntry("profile.dreaming.every-turns", "5")
        .containsEntry("profile.dreaming.every-admissions", "7")
        .containsEntry("profile.dreaming.on-session-end", "true")
        .containsEntry("profile.dreaming.schedule", "PT12H")
        .containsEntry("profile.dreaming.stages", "duplicate-merge,pattern-notes")
        .containsEntry("profile.surfaces", "profile")
        .containsEntry("profile.surfaces.tools", "false")
        .containsEntry("profile.surfaces.projection", "false");
  }

  @Test
  void aRoundTripWithEverySectionIsTheIdentity() throws Exception {
    var once = ProfileLoader.load(resource("settings-test.yml"), "settings-test.yml");
    var twice = ProfileLoader.load(once.toYaml(), "dumped");

    assertThat(twice).isEqualTo(once);
    assertThat(twice.describe()).isEqualTo(once.describe());
    assertThat(twice.hash()).isEqualTo(once.hash());
  }

  /**
   * The new sections are optional, so every profile file written before them still loads, means
   * what it meant, and keeps its hash: a section the profile leaves out is reported as set by the
   * properties, and does not enter the canonical YAML.
   */
  @Test
  void aProfileWithoutTheNewSectionsLoadsUnchangedAndKeepsItsHash() throws Exception {
    var profile = ProfileLoader.load(resource("harness-test.yml"), "harness-test.yml");

    // The hash this file had before the sections existed (origin/main 4249cc77).
    assertThat(profile.hash()).isEqualTo("437097a8d171");
    assertThat(profile.toYaml()).doesNotContain("retrieval:", "dreaming:", "surfaces:");
    assertThat(profile.describe())
        .containsEntry("profile.retrieval", "properties")
        .containsEntry("profile.dreaming", "properties")
        .containsEntry("profile.surfaces", "properties")
        .doesNotContainKeys(
            "profile.retrieval.mode", "profile.dreaming.stages", "profile.surfaces.tools");
  }

  @Test
  void eachNewSectionChangesTheHash() throws Exception {
    var full = resource("settings-test.yml");
    var hash = ProfileLoader.load(full, "full").hash();
    for (var replacement :
        java.util.List.of(
            new String[] {"mode: lexical", "mode: semantic"},
            new String[] {"graph-hops: 2", "graph-hops: 3"},
            new String[] {"narrate-expansion: false", "narrate-expansion: true"},
            new String[] {"recency: \"off\"", "recency: \"0.5\""},
            new String[] {"every-turns: 5", "every-turns: 6"},
            new String[] {"every-admissions: 7", "every-admissions: 8"},
            new String[] {"on-session-end: true", "on-session-end: false"},
            new String[] {"schedule: PT12H", "schedule: PT6H"},
            new String[] {"stages: \"duplicate-merge,pattern-notes\"", "stages: \"pattern-notes\""},
            new String[] {"tools: false", "tools: true"},
            new String[] {"projection: false", "projection: true"})) {
      var changed = full.replace(replacement[0], replacement[1]);
      assertThat(changed).as(replacement[0]).isNotEqualTo(full);
      assertThat(ProfileLoader.load(changed, "changed").hash())
          .as(replacement[0] + " moves the hash")
          .isNotEqualTo(hash);
    }
  }

  @Test
  void aNewSectionIsCheckedAsStrictlyAsTheOthers() throws Exception {
    var full = resource("settings-test.yml");
    // An unknown key in a new section, with its line.
    assertThatThrownBy(
            () ->
                ProfileLoader.load(
                    full.replace("  fusion: rrf\n", "  fusion: rrf\n  k: 60\n"), "b"))
        .hasMessageContaining("b:")
        .hasMessageContaining("retrieval.k")
        .hasMessageContaining("unknown");
    // A present section must carry every key.
    assertThatThrownBy(() -> ProfileLoader.load(full.replace("  tools: false\n", ""), "b"))
        .hasMessageContaining("section 'surfaces' is missing 'tools'");
    // Out of range, each naming the key.
    var bad =
        java.util.Map.of(
            "mode: lexical", "mode: fuzzy",
            "graph-hops: 2", "graph-hops: -1",
            "recency: \"off\"", "recency: \"1.5\"",
            "every-turns: 5", "every-turns: -2",
            "every-admissions: 7", "every-admissions: many",
            "schedule: PT12H", "schedule: tomorrow",
            "stages: \"duplicate-merge,pattern-notes\"", "stages: \"duplicate-merge,tidy-up\"",
            "projection: false", "projection: perhaps",
            "fusion: rrf", "fusion: magic");
    for (var entry : bad.entrySet()) {
      var yaml = full.replace(entry.getKey(), entry.getValue());
      var key = entry.getKey().substring(0, entry.getKey().indexOf(':'));
      assertThat(
              org.assertj.core.api.Assertions.catchThrowable(
                  () -> ProfileLoader.load(yaml, "b.yml")))
          .as(entry.getValue())
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("b.yml")
          .hasMessageContaining(key);
    }
    // A fusion other than rrf over one ranking would be reported and change nothing.
    assertThatThrownBy(
            () -> ProfileLoader.load(full.replace("fusion: rrf", "fusion: adaptive"), "b.yml"))
        .hasMessageContaining("b.yml")
        .hasMessageContaining("fuses rankings");
  }

  /**
   * #68 and #71 in a profile's retrieval section: {@code temporal-window} and {@code entity-boost}
   * are optional keys (false when left out, and then not part of the canonical YAML, so a profile
   * written before them keeps its hash). Either adds a ranking, so a non-default fusion with one
   * retriever loads when one of them is on.
   */
  @Test
  void aProfileMayTurnOnTheTemporalWindowAndEntityBoostAndThenFuseOneRetriever() throws Exception {
    var full = resource("settings-test.yml");
    var before = ProfileLoader.load(full, "settings-test.yml");
    var semantic =
        full.replace("mode: lexical", "mode: semantic").replace("fusion: rrf", "fusion: adaptive");
    var profile =
        ProfileLoader.load(
            semantic.replace(
                "  fusion: adaptive\n", "  fusion: adaptive\n  temporal-window: true\n"),
            "window.yml");

    var settings = profile.retrieval().orElseThrow().settings();
    assertThat(settings.entityBoost()).isFalse();
    assertThat(settings.temporalWindow()).isTrue();
    assertThat(settings.fusionType())
        .isEqualTo(com.integrallis.memory.api.query.FusionType.ADAPTIVE);
    assertThat(profile.describe())
        .containsEntry("profile.retrieval.temporal-window", "true")
        .containsEntry("profile.retrieval.entity-boost", "false");
    assertThat(ProfileLoader.load(profile.toYaml(), "dumped")).isEqualTo(profile);

    var boosted =
        ProfileLoader.load(
            semantic.replace("  fusion: adaptive\n", "  fusion: adaptive\n  entity-boost: true\n"),
            "boost.yml");
    assertThat(boosted.retrieval().orElseThrow().settings().entityBoost()).isTrue();

    // Left out, they are off and the hash is the one the profile had before the keys existed.
    assertThat(before.retrieval().orElseThrow().settings().temporalWindow()).isFalse();
    assertThat(before.toYaml()).doesNotContain("temporal-window").doesNotContain("entity-boost");
    // With neither on, one ranking still refuses a non-default fusion.
    assertThatThrownBy(() -> ProfileLoader.load(semantic, "b.yml"))
        .hasMessageContaining("fuses rankings");
  }

  /**
   * #390 in a profile's retrieval section: {@code trust-quota} is an optional key, 1.0 (off) when
   * left out and then not part of the canonical YAML, so a profile written before it keeps its
   * hash; set, it reaches the settings the server builds, round-trips, and a value outside [0, 1]
   * is refused with the file and line.
   */
  @Test
  void aProfileMaySetTheTrustQuota() throws Exception {
    var full = resource("settings-test.yml");
    var before = ProfileLoader.load(full, "settings-test.yml");
    assertThat(before.retrieval().orElseThrow().settings().trustQuota()).isEqualTo(1.0);
    assertThat(before.toYaml()).doesNotContain("trust-quota");

    var quota =
        ProfileLoader.load(
            full.replace("  fusion: rrf\n", "  fusion: rrf\n  trust-quota: 0.3\n"), "quota.yml");
    assertThat(quota.retrieval().orElseThrow().settings().trustQuota()).isEqualTo(0.3);
    assertThat(quota.describe()).containsEntry("profile.retrieval.trust-quota", "0.3");
    assertThat(ProfileLoader.load(quota.toYaml(), "dumped")).isEqualTo(quota);

    // A property the profile's value replaces is named, trust-quota among them (#245).
    var r = before.retrieval().orElseThrow();
    var properties =
        new MemoryProfile.PropertySettings(
            new MemoryProfile.Retrieval(
                r.mode(),
                r.graphHops(),
                r.narrateExpansion(),
                r.recency(),
                r.sourceChannel(),
                r.fusion(),
                r.temporalWindow(),
                r.entityBoost(),
                0.3),
            before.dreamingOr(MemoryProfile.PropertySettings.defaults()),
            before.surfacesOr(MemoryProfile.PropertySettings.defaults()));
    assertThat(before.overriddenBy(properties))
        .containsExactly("memory.server.retrieval.trust-quota");

    for (var bad : java.util.List.of("1.5", "-0.1", "half")) {
      assertThatThrownBy(
              () ->
                  ProfileLoader.load(
                      full.replace(
                          "  fusion: rrf\n", "  fusion: rrf\n  trust-quota: " + bad + "\n"),
                      "b.yml"))
          .as(bad)
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("b.yml")
          .hasMessageContaining("trust-quota");
    }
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
