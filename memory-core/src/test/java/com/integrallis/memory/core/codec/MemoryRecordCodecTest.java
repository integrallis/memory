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
package com.integrallis.memory.core.codec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Specification for {@link MemoryRecordCodec}. The encoding is length-prefixed, so no value needs
 * escaping and no content can be confused for a delimiter — the property these tests pin.
 */
class MemoryRecordCodecTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-04-01T00:00:00Z");
  private static final Instant T2 = Instant.parse("2026-06-01T00:00:00Z");

  private static MemoryRecord roundTrip(MemoryRecord record) {
    return MemoryRecordCodec.decode(MemoryRecordCodec.encode(record));
  }

  @Test
  void roundTrip_preservesASimpleRecord() {
    var original = MemoryRecord.create("m1", SCOPE, MemoryType.SEMANTIC, "content", Map.of(), T0);

    assertThat(roundTrip(original)).isEqualTo(original);
  }

  @Test
  void roundTrip_preservesEveryField() {
    var original =
        MemoryRecord.create("m1", SCOPE, MemoryType.EPISODIC, "content", Map.of("k", "v"), T0)
            .withAccess(T1)
            .withImportance(0.875)
            .invalidate(T2)
            .supersede(T2);

    var decoded = roundTrip(original);

    assertThat(decoded).isEqualTo(original);
    assertThat(decoded.validity()).isEqualTo(original.validity());
    assertThat(decoded.accessCount()).isEqualTo(original.accessCount());
    assertThat(decoded.strength()).isEqualTo(original.strength());
    assertThat(decoded.importance()).isEqualTo(original.importance());
  }

  @Test
  void roundTrip_preservesACustomVerticalType() {
    var original =
        MemoryRecord.create("c1", SCOPE, "clinical-finding", "elevated BP", Map.of(), T0);

    assertThat(roundTrip(original).typeId()).isEqualTo("clinical-finding");
  }

  @Test
  void roundTrip_preservesOpenValidityWindows() {
    var original = MemoryRecord.create("m1", SCOPE, MemoryType.SEMANTIC, "c", Map.of(), T0);

    var decoded = roundTrip(original);

    assertThat(decoded.validity().isOpenValidity()).isTrue();
    assertThat(decoded.validity().isCurrentRecord()).isTrue();
    assertThat(decoded).isEqualTo(original);
  }

  @Test
  void roundTrip_preservesMultipleMetadataEntries() {
    var metadata = new LinkedHashMap<String, String>();
    metadata.put("user", "jordan");
    metadata.put("topic", "billing");
    metadata.put("source", "chat");
    var original = MemoryRecord.create("m1", SCOPE, MemoryType.SEMANTIC, "c", metadata, T0);

    assertThat(roundTrip(original).metadata()).isEqualTo(metadata);
  }

  // --- the reason for length prefixing ------------------------------------

  @Test
  void roundTrip_survivesContentThatLooksLikeTheEncoding() {
    var hostile = "7:pretend 3:abc 0:  \n\r\t ::::";
    var original =
        MemoryRecord.create(
            "m1", SCOPE, MemoryType.SEMANTIC, hostile, Map.of(hostile, hostile), T0);

    var decoded = roundTrip(original);

    assertThat(decoded.content()).isEqualTo(hostile);
    assertThat(decoded.metadata()).containsEntry(hostile, hostile);
  }

  @Test
  void roundTrip_preservesUnicodeAndEmptyValues() {
    var original =
        MemoryRecord.create(
            "m1", SCOPE, MemoryType.SEMANTIC, "🧠 mémoire 記憶", Map.of("empty", ""), T0);

    var decoded = roundTrip(original);

    assertThat(decoded.content()).isEqualTo("🧠 mémoire 記憶");
    assertThat(decoded.metadata()).containsEntry("empty", "");
  }

  @Test
  void roundTrip_preservesADoubleExactly() {
    var original =
        MemoryRecord.create("m1", SCOPE, MemoryType.SEMANTIC, "c", Map.of(), T0)
            .withImportance(0.1 + 0.2);

    assertThat(roundTrip(original).importance()).isEqualTo(0.1 + 0.2);
  }

  // --- format -------------------------------------------------------------

  @Test
  void encode_isStableForEqualRecords() {
    var a = MemoryRecord.create("m1", SCOPE, MemoryType.SEMANTIC, "c", Map.of("k", "v"), T0);
    var b = MemoryRecord.create("m1", SCOPE, MemoryType.SEMANTIC, "c", Map.of("k", "v"), T0);

    assertThat(MemoryRecordCodec.encode(a)).isEqualTo(MemoryRecordCodec.encode(b));
  }

  @Test
  void encode_startsWithTheFormatVersion() {
    var encoded = MemoryRecord.create("m1", SCOPE, MemoryType.SEMANTIC, "c", Map.of(), T0);

    // v3 since claims gained provenance; v2 and v1 text still decode, pinned below.
    assertThat(MemoryRecordCodec.encode(encoded)).startsWith("2:v3");
  }

  @Test
  void decode_readsV1TextUnderTheDefaultPolicy() {
    // A record encoded before access policies existed: same fields, no access section. Reading it
    // back under the default policy reproduces exactly the behaviour it had when written.
    var v1 =
        MemoryRecordCodec.encode(
                MemoryRecord.create("m1", SCOPE, MemoryType.SEMANTIC, "c", Map.of("k", "v"), T0))
            .replaceFirst("^2:v3", "2:v1");
    var withoutAccessSection = v1.replaceFirst(" 7:SEGMENT 8:INTERNAL 0: 1:0", "");

    var decoded = MemoryRecordCodec.decode(withoutAccessSection);

    assertThat(decoded.content()).isEqualTo("c");
    assertThat(decoded.access())
        .isEqualTo(com.integrallis.memory.api.security.AccessPolicy.defaults());
  }

  @Test
  void roundTrip_preservesClaimProvenance() {
    var claim =
        com.integrallis.memory.api.temporal.InvalidationClaim.of(
                T2, com.integrallis.memory.api.temporal.InvalidationReason.RETRACTED, "curator", T2)
            .withProvenance("deliberation:board-7:goal-3");
    var original =
        MemoryRecord.create("m1", SCOPE, MemoryType.SEMANTIC, "c", Map.of(), T0)
            .withValidity(
                MemoryRecord.create("m1", SCOPE, MemoryType.SEMANTIC, "c", Map.of(), T0)
                    .validity()
                    .invalidate(claim));

    var decoded = roundTrip(original);

    assertThat(decoded).isEqualTo(original);
    assertThat(decoded.validity().invalidations())
        .singleElement()
        .extracting(c -> c.provenanceRef().orElse(""))
        .isEqualTo("deliberation:board-7:goal-3");
  }

  @Test
  void decode_readsV2TextWithProvenancelessClaims() {
    // A claim encoded before provenance existed: same fields, no trailing provenance token.
    var claim =
        com.integrallis.memory.api.temporal.InvalidationClaim.of(
            T2, com.integrallis.memory.api.temporal.InvalidationReason.EXPIRED, "maintenance", T2);
    var record =
        MemoryRecord.create("m1", SCOPE, MemoryType.SEMANTIC, "c", Map.of(), T0)
            .withValidity(
                MemoryRecord.create("m1", SCOPE, MemoryType.SEMANTIC, "c", Map.of(), T0)
                    .validity()
                    .invalidate(claim));
    var claimTail = T2.toString().length() + ":" + T2;
    var v2 =
        MemoryRecordCodec.encode(record)
            .replaceFirst("^2:v3", "2:v2")
            .replace(claimTail + " 0:", claimTail);

    var decoded = MemoryRecordCodec.decode(v2);

    assertThat(decoded.validity().invalidations())
        .singleElement()
        .extracting(c -> c.provenanceRef())
        .isEqualTo(java.util.Optional.empty());
  }

  @Test
  void decode_rejectsAnUnknownFormatVersion() {
    assertThatIllegalArgumentException()
        .isThrownBy(() -> MemoryRecordCodec.decode("2:v9 2:m1"))
        .withMessageContaining("v9");
  }

  @Test
  void decode_rejectsMalformedInput() {
    assertThatIllegalArgumentException().isThrownBy(() -> MemoryRecordCodec.decode(""));
    assertThatIllegalArgumentException().isThrownBy(() -> MemoryRecordCodec.decode("nonsense"));
    assertThatIllegalArgumentException().isThrownBy(() -> MemoryRecordCodec.decode("5:ab"));
    assertThatIllegalArgumentException().isThrownBy(() -> MemoryRecordCodec.decode("-1:ab"));
    assertThatIllegalArgumentException().isThrownBy(() -> MemoryRecordCodec.decode("x:ab"));
  }

  @Test
  void decode_rejectsATruncatedRecord() {
    var full =
        MemoryRecordCodec.encode(
            MemoryRecord.create("m1", SCOPE, MemoryType.SEMANTIC, "c", Map.of(), T0));

    assertThatIllegalArgumentException()
        .isThrownBy(() -> MemoryRecordCodec.decode(full.substring(0, full.length() / 2)));
  }

  @Test
  void decode_rejectsAFieldNotFollowedByASeparator() {
    // A well-formed first field, then something that is not a separator.
    assertThatIllegalArgumentException()
        .isThrownBy(() -> MemoryRecordCodec.decode("2:v1X2:m1"))
        .withMessageContaining("separator");
  }

  @Test
  void decode_rejectsInputThatEndsAfterACompleteField() {
    assertThatIllegalArgumentException()
        .isThrownBy(() -> MemoryRecordCodec.decode("2:v1"))
        .withMessageContaining("separator");
  }

  @Test
  void codec_rejectsNulls() {
    assertThatNullPointerException().isThrownBy(() -> MemoryRecordCodec.encode(null));
    assertThatNullPointerException().isThrownBy(() -> MemoryRecordCodec.decode(null));
  }
}
