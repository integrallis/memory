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

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.Validator;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.server.api.EventController;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * #41: the four shipped profiles. Each loads by name, pins the values its rationale documents, and
 * every one of its settings is read back from the built {@link Memory} — not from the profile — so
 * a key the applier silently dropped fails here. Every setting a profile moves off the library
 * default is also flipped back alone, and the built memory must change: a key that does nothing
 * fails. Every setting carries a rationale comment tagged measured, design, judgement or default.
 */
class ShippedProfilesTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal SELF = Principal.user("jordan", "acme");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  /** A file every file-citation check cites: the swe profile itself, relative to the module. */
  private static final String CITED = "src/main/resources/profiles/swe.yml";

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          return new float[] {1, 0, 0, 0};
        }

        @Override
        public int dimension() {
          return 4;
        }
      };

  /** The library's own values: what the server runs with when nothing is set. */
  private static final MemoryProfile LIBRARY_DEFAULTS =
      new MemoryProfile(
          "defaults", true, "ALL", "ALL", "", false, false, false, "", "none", "", false, false);

  /** What each profile's rationale documents, field by field. Changing a file changes this. */
  private static final Map<String, MemoryProfile> DOCUMENTED =
      Map.of(
          "swe",
          new MemoryProfile(
              "swe",
              true,
              "ALL",
              "HUMAN,HOOK,VERIFIER,FILE_EDIT,PIPELINE,IMPORT,CONSOLIDATION",
              "",
              false,
              false,
              false,
              "",
              "file-citation",
              ".",
              true,
              true),
          "harness",
          new MemoryProfile(
              "harness", true, "ALL", "ALL", "", true, false, false, "", "none", "", false, false),
          "enterprise",
          new MemoryProfile(
              "enterprise",
              true,
              "ALL",
              "HUMAN,VERIFIER,PIPELINE,IMPORT,CONSOLIDATION",
              "",
              false,
              false,
              true,
              "",
              "attested-computation",
              "",
              true,
              true),
          "assistant",
          new MemoryProfile(
              "assistant",
              true,
              "ALL",
              "ALL",
              "",
              false,
              false,
              false,
              "",
              "none",
              "",
              false,
              false));

  @TempDir Path elsewhere;

  @Test
  void theFourProfilesShipUnderTheirNames() {
    assertThat(ProfileLoader.BUNDLED).containsExactly("swe", "harness", "enterprise", "assistant");
    assertThat(DOCUMENTED.keySet()).containsExactlyInAnyOrderElementsOf(ProfileLoader.BUNDLED);
  }

  @ParameterizedTest
  @ValueSource(strings = {"swe", "harness", "enterprise", "assistant"})
  void aBundledNameLoadsItsFileAndTheFileSaysWhatItsRationaleDocuments(String name)
      throws Exception {
    var profile = ProfileLoader.resolve(name);

    assertThat(profile.name()).isEqualTo(name);
    assertThat(profile).isEqualTo(DOCUMENTED.get(name));
  }

  @Test
  void aPathStillLoadsAFileAndAnUnknownNameNamesTheBundledOnes() throws Exception {
    assertThat(ProfileLoader.resolve("src/test/resources/test-profiles/harness-test.yml").name())
        .isEqualTo("harness-test");
    assertThatThrownBy(() -> ProfileLoader.resolve("sales"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("sales")
        .hasMessageContaining("swe, harness, enterprise, assistant");
  }

  /** What the profile declares, in the form {@link #applied} reads it back from the memory. */
  private static Map<String, String> declared(MemoryProfile p) {
    var out = new LinkedHashMap<String, String>();
    out.put("supersede", String.valueOf(p.supersede()));
    var writes = p.writePolicies().describe();
    out.put("mayAdmit", writes);
    out.put("maySupersede", writes);
    out.put("scopes", writes);
    var isolation = p.isolation().describe();
    out.put("requireAgent", isolation);
    out.put("requireSession", isolation);
    out.put("agentPrivate", isolation);
    out.put("grants", isolation);
    out.put("validator", p.validator());
    out.put("fileRoot", p.validator().equals("file-citation") ? "CONFIRMED" : "-");
    out.put("eventsEnabled", p.eventsEnabled() ? "accepted" : "409");
    out.put("reviewQueue", String.valueOf(p.reviewQueue()));
    var scope = p.supersedeTypeList();
    out.put(
        "supersedeTypes",
        p.supersede() && (scope.isEmpty() || scope.contains("episodic"))
            ? "Contradicts"
            : "Admitted");
    // #36: no shipped profile sets these sections, so each is the properties' default.
    var properties = MemoryProfile.PropertySettings.defaults();
    out.put("retrieval", p.retrievalOr(properties).settings().describe());
    var dreaming = p.dreamingOr(properties);
    out.put(
        "dreaming",
        dreaming.triggers().describe()
            + " "
            + (dreaming.stages().isEmpty() ? java.util.List.of("identity") : dreaming.stages()));
    var surfaces = p.surfacesOr(properties);
    out.put(
        "surfaces",
        "tools="
            + (surfaces.tools() ? 200 : 404)
            + " projection="
            + (surfaces.projection() ? 200 : 404));
    out.put(
        "decay",
        lifecycleOf(
            p.typeDecay().applyTo(com.integrallis.memory.core.types.TypeRegistry.discover())));
    return out;
  }

  /**
   * Every setting as the built memory has it: read from the engine, the secured store and the
   * admission settings the server reports in /config, and for the file root and the event webhook
   * by exercising them.
   */
  private static Map<String, String> applied(MemoryProfile p) {
    try (var memory = BuiltWithProfile.build(EMBEDDER, p)) {
      var out = new LinkedHashMap<String, String>();
      out.put("supersede", String.valueOf(memory.admissionSettings().contradictionDetection()));
      var writes = memory.engine().writePolicies().describe();
      out.put("mayAdmit", writes);
      out.put("maySupersede", writes);
      out.put("scopes", writes);
      var isolation = memory.secured().isolation().describe();
      out.put("requireAgent", isolation);
      out.put("requireSession", isolation);
      out.put("agentPrivate", isolation);
      out.put("grants", isolation);
      out.put("validator", memory.secured().validator().map(Validator::id).orElse("none"));
      out.put("fileRoot", citedOutcome(memory, p));
      out.put("eventsEnabled", eventStatus(memory, p));
      out.put("reviewQueue", String.valueOf(memory.engine().reviewQueueEnabled()));
      out.put("supersedeTypes", episodicCorrection(memory));
      out.put("retrieval", memory.engine().settings().describe());
      out.put(
          "dreaming",
          memory.dreaming().triggers().describe()
              + " "
              + memory.dreaming().dreamStages().orElseThrow());
      out.put("surfaces", surfaceStatuses(p));
      out.put("decay", lifecycleOf(memory.types()));
      return out;
    }
  }

  /**
   * #39: a human's correction of an episodic claim, admitted straight to the engine so isolation
   * and write policy stay out of it: {@code Contradicts} when supersession applies to the episodic
   * type, {@code Admitted} (stored beside) when the scope leaves it out.
   */
  private static String episodicCorrection(Memory memory) {
    var scope = MemoryScope.of("acme", "scoped");
    var at = Instant.parse("2026-03-01T00:00:00Z");
    String decision = "";
    for (var object : new String[] {"Acme", "Globex"}) {
      var metadata =
          Map.of("subject", "jordan", "predicate", "met", "object", object, "authority", "HUMAN");
      decision =
          memory
              .engine()
              .admit(
                  MemoryRecord.create(
                      "ep-" + object, scope, "episodic", "Jordan met " + object, metadata, at),
                  new float[] {1, 0, 0, 0},
                  memory.admissionSettings(),
                  com.integrallis.memory.api.admission.MemoryGovernor.none(),
                  at,
                  com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                      "test: the shipped profile's supersession scope"))
              .getClass()
              .getSimpleName();
    }
    return decision;
  }

  private static String surfaceStatuses(MemoryProfile p) {
    try {
      return BuiltWithProfile.surfaceStatuses(p);
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  /** Each type's expiry and forgetting, as /config reports them (#85). */
  private static String lifecycleOf(com.integrallis.memory.core.types.TypeRegistry registry) {
    return registry.all().stream()
        .map(
            s ->
                s.typeId()
                    + " ttl="
                    + s.ttl().describe()
                    + " forgetting="
                    + s.forgetting().describe())
        .collect(java.util.stream.Collectors.joining("; "));
  }

  /** A memory citing the first line of a real file, recalled: the validator's outcome. */
  private static String citedOutcome(Memory memory, MemoryProfile p) {
    if (!p.validator().equals("file-citation")) {
      return "-";
    }
    try {
      var firstLine = Files.readAllLines(Path.of(CITED), StandardCharsets.UTF_8).getFirst();
      memory.remember(
          SELF,
          MemoryRecord.create(
              "cited",
              JORDAN,
              "semantic",
              "The swe profile opens with its status line.",
              Map.of(
                  "authority",
                  "HUMAN",
                  "citation.path",
                  CITED,
                  "citation.lines",
                  "1-1",
                  "citation.text",
                  firstLine),
              T0));
      return String.valueOf(
          memory.recall(SELF, JORDAN, "status line", 5).getFirst().metadata().get("validation"));
    } catch (java.io.IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
  }

  /** The webhook as the server wires it (from the profile bean), answering one event. */
  private static String eventStatus(Memory memory, MemoryProfile p) {
    var status =
        new EventController(
                memory, p, com.integrallis.memory.api.inference.PredicateResolver.morphologyOnly())
            .apply(
                Map.of(
                    "userId", "jordan",
                    "namespace", "acme",
                    "source", "ci",
                    "subject", "x",
                    "predicate", "y",
                    "reason", "corrected",
                    "authority", "PIPELINE"))
            .getStatusCode()
            .value();
    if (status == 409) {
      return "409";
    }
    return status >= 200 && status < 300 ? "accepted" : "status " + status;
  }

  @ParameterizedTest
  @ValueSource(strings = {"swe", "harness", "enterprise", "assistant"})
  void everySettingAppliesOnTheBuiltMemory(String name) throws Exception {
    var profile = ProfileLoader.resolve(name);
    var fields =
        Arrays.stream(MemoryProfile.class.getRecordComponents())
            .map(c -> c.getName())
            .filter(n -> !n.equals("name"))
            .toList();

    var applied = applied(profile);

    assertThat(applied.keySet())
        .as("every profile field is read back from the built memory")
        .containsExactlyInAnyOrderElementsOf(fields);
    assertThat(applied).as(name + " as built").isEqualTo(declared(profile));
  }

  /**
   * A key the profile moves off the library default, put back alone, must change what the built
   * memory does; otherwise the key is decoration. The file root has no default a file-citation
   * validator accepts, so it is moved to an empty directory instead.
   */
  @ParameterizedTest
  @ValueSource(strings = {"swe", "harness", "enterprise", "assistant"})
  void everyNonDefaultSettingChangesTheBuiltMemoryWhenPutBack(String name) throws Exception {
    var profile = ProfileLoader.resolve(name);
    var shipped = applied(profile);
    var moved = new ArrayList<String>();
    for (var component : MemoryProfile.class.getRecordComponents()) {
      var field = component.getName();
      if (field.equals("name")) {
        continue;
      }
      var value = component.getAccessor().invoke(profile);
      var fallback = component.getAccessor().invoke(LIBRARY_DEFAULTS);
      if (value.equals(fallback)) {
        continue;
      }
      moved.add(field);
      var putBack =
          with(profile, field, field.equals("fileRoot") ? elsewhere.toString() : fallback);
      assertThat(applied(putBack).get(field))
          .as(name + "." + field + " has an effect on the built memory")
          .isNotEqualTo(shipped.get(field));
    }
    if (name.equals("assistant")) {
      assertThat(moved).as("assistant is the library defaults").isEmpty();
    } else {
      assertThat(moved).as(name + " moves at least one setting").isNotEmpty();
    }
  }

  @Test
  void eachProfileDiffersFromEveryOtherOnTheBuiltMemory() throws Exception {
    var built = new LinkedHashMap<String, Map<String, String>>();
    for (var name : ProfileLoader.BUNDLED) {
      built.put(name, applied(ProfileLoader.resolve(name)));
    }
    for (var a : ProfileLoader.BUNDLED) {
      for (var b : ProfileLoader.BUNDLED) {
        if (!a.equals(b)) {
          assertThat(built.get(a)).as(a + " vs " + b).isNotEqualTo(built.get(b));
        }
      }
    }
  }

  private static final Pattern TAG =
      Pattern.compile("^\\s*#\\s*(measured|design|judgement|default):.*");
  private static final Pattern CITATION =
      Pattern.compile("(E\\d{2,3}\\b|#\\d+|benchmark-results/|segment-directions)");
  private static final Pattern KEY = Pattern.compile("^  ([a-z-]+):.*");

  /**
   * Every setting in a shipped file is preceded by its rationale. The first comment line above it
   * is tagged measured, design, judgement or default; measured and design name their evidence (an
   * E-number, an issue, a results directory or the segment analysis); a setting moved off the
   * library default may not be tagged default. Every file opens with a status line, and swe's says
   * it is unmeasured (decision 7).
   */
  @ParameterizedTest
  @ValueSource(strings = {"swe", "harness", "enterprise", "assistant"})
  void everySettingCarriesItsRationale(String name) throws Exception {
    var lines = Files.readAllLines(Path.of("src/main/resources/profiles/" + name + ".yml"));
    var profile = ProfileLoader.resolve(name);
    var shipped = profile.describe();
    var defaults = LIBRARY_DEFAULTS.describe();

    assertThat(lines.getFirst()).startsWith("# status:");
    if (name.equals("swe")) {
      assertThat(lines.getFirst()).contains("UNMEASURED");
    }

    var section = "";
    var checked = 0;
    for (var i = 0; i < lines.size(); i++) {
      var line = lines.get(i);
      if (line.matches("^[a-z]+:.*")) {
        section = line.substring(0, line.indexOf(':'));
        continue;
      }
      var key = KEY.matcher(line);
      if (!key.matches()) {
        continue;
      }
      var path = section + "." + key.group(1);
      var block = new ArrayList<String>();
      for (var j = i - 1; j >= 0 && lines.get(j).trim().startsWith("#"); j--) {
        block.addFirst(lines.get(j));
      }
      assertThat(block).as(name + ": " + path + " has a rationale").isNotEmpty();
      var tag = TAG.matcher(block.getFirst());
      assertThat(tag.matches())
          .as(name + ": " + path + " is tagged measured/design/judgement/default")
          .isTrue();
      var text = String.join(" ", block);
      if (tag.group(1).equals("measured") || tag.group(1).equals("design")) {
        assertThat(CITATION.matcher(text).find())
            .as(name + ": " + path + " names its evidence")
            .isTrue();
      }
      var configKey = "profile." + path;
      if (!shipped.get(configKey).equals(defaults.get(configKey))) {
        assertThat(tag.group(1))
            .as(name + ": " + path + " is moved off the default, so is not tagged default")
            .isNotEqualTo("default");
      }
      checked++;
    }
    // Every profile.<section>.<key> line; profile, profileHash and the profile.<section> lines that
    // say whether an optional section is set (#36) are not settings, and admission.supersede-types
    // (#39) is an optional key a profile that leaves it out has no line for.
    var optionalAbsent =
        lines.stream().anyMatch(l -> l.trim().startsWith("supersede-types:")) ? 0 : 1;
    var settings = shipped.keySet().stream().filter(k -> k.split("\\.").length == 3).count();
    assertThat(checked)
        .as(name + ": every setting checked")
        .isEqualTo((int) settings - optionalAbsent);
  }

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
