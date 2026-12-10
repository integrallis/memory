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
package com.integrallis.memory.core.validation;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.model.SourceLayer;
import com.integrallis.memory.api.provenance.Validation;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The span validator (#266) re-reads a fact's span in its source: confirmed when the text is there,
 * refuted when the span no longer holds it, unresolvable when there is nothing to check against.
 */
class SourceSpanValidatorTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final String SOURCE = "Jordan prefers window seats. Jordan works at Acme.";

  private final Map<String, MemoryRecord> sources = new HashMap<>();
  private final SourceSpanValidator validator =
      SourceSpanValidator.citing((citing, id) -> Optional.ofNullable(sources.get(id)));

  private void source(String id, String text) {
    sources.put(id, MemoryRecord.create(id, SCOPE, SourceLayer.TYPE_ID, text, Map.of(), T0));
  }

  private static MemoryRecord fact(String text, Map<String, String> metadata) {
    return MemoryRecord.create("f1", SCOPE, MemoryType.SEMANTIC, text, metadata, T0);
  }

  @Test
  void idIsTheProfileName() {
    assertThat(validator.id()).isEqualTo("source-span");
  }

  @Test
  void aFactWithoutACitationIsUnresolvable() {
    var result = validator.validate(fact("Jordan prefers window seats.", Map.of()), T0);
    assertThat(result.outcome()).isEqualTo(Validation.Outcome.UNRESOLVABLE);
    assertThat(result.evidence()).contains("no source citation");
  }

  @Test
  void aSpanThatStillHoldsTheTextIsConfirmed() {
    source("s1", SOURCE);
    var cited = SourceLayer.cite(Map.of(), "s1", SOURCE, "Jordan prefers window seats.");
    var result = validator.validate(fact("Jordan prefers window seats.", cited), T0);
    assertThat(result.outcome()).isEqualTo(Validation.Outcome.CONFIRMED);
    assertThat(result.evidence()).contains("s1").contains("0:28");
  }

  @Test
  void aFactRestatedByAnotherSourceIsCheckedAgainstTheFirstItCites() {
    source("s1", SOURCE);
    source("s2", "Elsewhere: Jordan prefers window seats.");
    var cited =
        new HashMap<>(SourceLayer.cite(Map.of(), "s1", SOURCE, "Jordan prefers window seats."));
    // #687: the restating source joins the citation after the first; the span is into s1.
    cited.put(SourceLayer.SOURCE_ID_KEY, "s1,s2");
    var result = validator.validate(fact("Jordan prefers window seats.", cited), T0);
    assertThat(result.outcome()).isEqualTo(Validation.Outcome.CONFIRMED);
    assertThat(result.evidence()).contains("s1@0:28");
  }

  @Test
  void whenTheFirstCitedSourceIsGoneTheNextOneStillThereIsRead() {
    source("doc2", "Elsewhere: Jordan prefers window seats.");
    var cited =
        new HashMap<>(SourceLayer.cite(Map.of(), "doc1", SOURCE, "Jordan prefers window seats."));
    cited.put(SourceLayer.SOURCE_ID_KEY, "doc1,doc2");
    var result = validator.validate(fact("Jordan prefers window seats.", cited), T0);
    // doc1's span says nothing about doc2: doc2 is read as a citation without a span.
    assertThat(result.outcome()).isEqualTo(Validation.Outcome.CONFIRMED);
    assertThat(result.evidence()).contains("doc2").contains("without a recorded span");

    sources.clear();
    var gone = validator.validate(fact("Jordan prefers window seats.", cited), T0);
    assertThat(gone.outcome()).isEqualTo(Validation.Outcome.UNRESOLVABLE);
    assertThat(gone.evidence()).contains("doc1,doc2 are gone");
  }

  @Test
  void aFactWhoseTextChangedUnderItsSpanIsRefuted() {
    source("s1", SOURCE);
    var cited = SourceLayer.cite(Map.of(), "s1", SOURCE, "Jordan prefers window seats.");
    // The fact was rewritten (a PUT) but kept its citation: the span no longer holds its text.
    var result = validator.validate(fact("Jordan prefers aisle seats.", cited), T0);
    assertThat(result.outcome()).isEqualTo(Validation.Outcome.REFUTED);
    assertThat(result.evidence()).contains("no longer");
  }

  @Test
  void aCitationWithoutASpanIsConfirmedOnlyWhenTheTextIsStillInTheSource() {
    source("s1", SOURCE);
    var verbatim =
        validator.validate(
            fact("Jordan works at Acme.", Map.of(SourceLayer.SOURCE_ID_KEY, "s1")), T0);
    assertThat(verbatim.outcome()).isEqualTo(Validation.Outcome.CONFIRMED);
    assertThat(verbatim.evidence()).contains("without a recorded span");

    var rewritten =
        validator.validate(
            fact("Jordan's employer is Acme", Map.of(SourceLayer.SOURCE_ID_KEY, "s1")), T0);
    assertThat(rewritten.outcome()).isEqualTo(Validation.Outcome.UNRESOLVABLE);
    assertThat(rewritten.evidence()).contains("rewrote");
  }

  @Test
  void aMissingSourceIsUnresolvableNotRefuted() {
    var result =
        validator.validate(
            fact("Jordan works at Acme.", Map.of(SourceLayer.SOURCE_ID_KEY, "gone")), T0);
    assertThat(result.outcome()).isEqualTo(Validation.Outcome.UNRESOLVABLE);
    assertThat(result.evidence()).contains("gone");
  }

  @Test
  void aMalformedSpanIsUnresolvable() {
    source("s1", SOURCE);
    var bad = Map.of(SourceLayer.SOURCE_ID_KEY, "s1", SourceLayer.SOURCE_SPAN_KEY, "x:y");
    var result = validator.validate(fact("Jordan works at Acme.", bad), T0);
    assertThat(result.outcome()).isEqualTo(Validation.Outcome.UNRESOLVABLE);
    assertThat(result.evidence()).contains("x:y");
  }
}
