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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class RelationTemplatesTest {
  static final Map<String, List<String>> WORDINGS =
      Map.of(
          "head_of_government",
              List.of("the name of the current head of the {subject} government is {value}"),
          "current_head",
              List.of(
                  "the name of the current head of the {subject} is {value}",
                  "the name of the current head of {value} is {subject}"),
          "head_of_state", List.of("the name of the current head of state in {subject} is {value}"),
          "producer", List.of("the company that produced {subject} is {value}"),
          "spoken_language", List.of("{subject} speaks the language of {value}"),
          "creation_country", List.of("{subject} was created in the country of {value}"));

  static RelationTemplates templates() {
    return RelationTemplates.of(WORDINGS);
  }

  @Test
  void theMoreSpecificWordingWinsOverTheShorterOneItContains() {
    // "... head of the Indonesia government is ..." also reads as current_head of "Indonesia
    // government". The wording carrying the word government is longer, so it is offered first.
    var found =
        templates()
            .resolve(
                "10956. The name of the current head of the Indonesia government is Joko Widodo.");
    assertThat(found).isNotEmpty();
    var best = found.getFirst();
    assertThat(best.relation()).isEqualTo("head_of_government");
    assertThat(best.subject()).isEqualTo("Indonesia");
    assertThat(best.value()).isEqualTo("Joko Widodo");
    assertThat(found.stream().map(RelationTemplates.Resolution::relation)).contains("current_head");
    assertThat(found.stream().map(RelationTemplates.Resolution::specificity))
        .isSortedAccordingTo(java.util.Comparator.reverseOrder());
  }

  @Test
  void slotsCarrySourceOffsetsThatSurviveTheRecordNumber() {
    String line = "12655. Michael Dell speaks the language of English.";
    var best = templates().resolve(line).getFirst();
    assertThat(best.relation()).isEqualTo("spoken_language");
    assertThat(line.substring(best.subjectStart(), best.subjectEnd())).isEqualTo("Michael Dell");
    assertThat(line.substring(best.valueStart(), best.valueEnd())).isEqualTo("English");
    assertThat(line.substring(best.start(), best.end()))
        .isEqualTo("Michael Dell speaks the language of English");
  }

  @Test
  void theWordingDecidesWhichSideBearsTheProperty() {
    // The producer of Coca-Cola is the bearer's property; an extractor reading left to right can
    // easily propose the opposite pair.
    var best =
        templates().resolve("6971. The company that produced Coca-Cola is Toyota.").getFirst();
    assertThat(best.relation()).isEqualTo("producer");
    assertThat(best.subject()).isEqualTo("Coca-Cola");
    assertThat(best.value()).isEqualTo("Toyota");
    // A wording may also name the value first; the slot positions, not the word order, decide.
    var reversed =
        templates().resolve("The name of the current head of Ruritania is Ada Lovelace.");
    assertThat(reversed).isNotEmpty();
    assertThat(reversed.getFirst().relation()).isEqualTo("current_head");
    assertThat(reversed.getFirst().subject()).isEqualTo("Ada Lovelace");
    assertThat(reversed.getFirst().value()).isEqualTo("Ruritania");
  }

  @Test
  void matchingIgnoresCaseRepeatedBlanksAndTheTrailingStop() {
    var one = templates().resolve("BLEACH   was created    in the country of Japan");
    assertThat(one).hasSize(1);
    assertThat(one.getFirst().relation()).isEqualTo("creation_country");
    assertThat(one.getFirst().subject()).isEqualTo("BLEACH");
    assertThat(templates().resolve("Bleach was created in the country of Japan.")).hasSize(1);
  }

  @Test
  void aSentenceNoWordingCoversResolvesToNothing() {
    assertThat(templates().resolve("Bleach was serialised weekly.")).isEmpty();
    assertThat(templates().resolve("   ")).isEmpty();
    assertThat(RelationTemplates.of(Map.of()).resolve("anything at all")).isEmpty();
    assertThat(RelationTemplates.of(Map.of()).isEmpty()).isTrue();
  }

  @Test
  void anUnusableWordingIsRefusedWhenItIsLoaded() {
    for (Map<String, List<String>> broken :
        List.of(
            Map.of("r", List.of("{subject} and {value} and {value}")),
            Map.of("r", List.of("{subject} only")),
            Map.of("r", List.of("{subject}{value}")),
            Map.of("r", List.of("{subject} {value}")),
            Map.of("r", List.of("")),
            Map.of("r", List.<String>of()),
            Map.of(" spaced ", List.of("{subject} owns {value}")))) {
      assertThatThrownBy(() -> RelationTemplates.of(broken))
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test
  void twoRelationsCannotClaimTheSameWording() {
    assertThatThrownBy(
            () ->
                RelationTemplates.of(
                    Map.of(
                        "owner", List.of("{subject} belongs to {value}"),
                        "keeper", List.of("{subject}  belongs to  {value}"))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("claimed by both");
    // The same relation repeating a wording is harmless and is kept once.
    var repeated =
        RelationTemplates.of(
            Map.of(
                "owner", List.of("{subject} belongs to {value}", "{subject} belongs to {value}")));
    assertThat(repeated.wordingsOf("owner")).containsExactly("{subject} belongs to {value}");
  }

  @Test
  void authorityIsNamedInConfigurationAndDefaultsToCorrecting() {
    assertThat(RelationTemplates.Authority.of(""))
        .isEqualTo(RelationTemplates.Authority.CORRECTING);
    assertThat(RelationTemplates.Authority.of(null))
        .isEqualTo(RelationTemplates.Authority.CORRECTING);
    assertThat(RelationTemplates.Authority.of(" Authoritative "))
        .isEqualTo(RelationTemplates.Authority.AUTHORITATIVE);
    assertThat(RelationTemplates.Authority.of("off")).isEqualTo(RelationTemplates.Authority.OFF);
    assertThatThrownBy(() -> RelationTemplates.Authority.of("sometimes"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("off, correcting or authoritative");
  }
}
