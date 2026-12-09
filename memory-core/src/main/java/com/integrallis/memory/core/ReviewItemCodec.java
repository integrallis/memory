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
package com.integrallis.memory.core;

import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.review.ReviewItem;
import com.integrallis.memory.api.review.ReviewResolution;
import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.time.Instant;
import java.util.Optional;
import java.util.Properties;

/** Review items (#84) as properties text in the document store, beside the records they name. */
final class ReviewItemCodec {

  private ReviewItemCodec() {}

  static String encode(ReviewItem item) {
    var p = new Properties();
    p.setProperty("id", item.id());
    p.setProperty("tenant", item.segment().tenantId());
    p.setProperty("scope", item.segment().scopeId());
    p.setProperty("kind", item.kind().name());
    p.setProperty("candidate", item.candidateId());
    item.incumbentId().ifPresent(v -> p.setProperty("incumbent", v));
    if (!item.derivedFrom().isEmpty()) {
      p.setProperty("derivedFrom", String.join(",", item.derivedFrom()));
    }
    p.setProperty("evidence", item.evidence());
    // The ids the evidence names (#685), joined by U+001F; absent on items from before it.
    item.namedIds().ifPresent(ids -> p.setProperty("namedIds", String.join(NAMED_SEPARATOR, ids)));
    p.setProperty("status", item.status().name());
    p.setProperty("createdAt", item.createdAt().toString());
    item.resolution()
        .ifPresent(
            r -> {
              p.setProperty("resolution.action", r.action().name());
              p.setProperty("resolution.by", r.by());
              p.setProperty("resolution.authority", r.authority().name());
              p.setProperty("resolution.at", r.at().toString());
              p.setProperty("resolution.reason", r.reason());
            });
    var out = new StringWriter();
    try {
      p.store(out, null);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return out.toString();
  }

  static ReviewItem decode(String text) {
    var p = new Properties();
    try {
      p.load(new StringReader(text));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    var resolution =
        p.getProperty("resolution.action") == null
            ? Optional.<ReviewResolution>empty()
            : Optional.of(
                new ReviewResolution(
                    ReviewResolution.Action.valueOf(p.getProperty("resolution.action")),
                    p.getProperty("resolution.by"),
                    WriteAuthority.valueOf(p.getProperty("resolution.authority")),
                    Instant.parse(p.getProperty("resolution.at")),
                    p.getProperty("resolution.reason", "")));
    return new ReviewItem(
        p.getProperty("id"),
        MemoryScope.of(p.getProperty("tenant"), p.getProperty("scope")),
        ReviewItem.Kind.valueOf(p.getProperty("kind")),
        p.getProperty("candidate"),
        Optional.ofNullable(p.getProperty("incumbent")),
        com.integrallis.memory.api.model.Derivation.sourceIdsOf(p.getProperty("derivedFrom")),
        p.getProperty("evidence", ""),
        ReviewItem.Status.valueOf(p.getProperty("status")),
        Instant.parse(p.getProperty("createdAt")),
        resolution,
        Optional.ofNullable(p.getProperty("namedIds"))
            .map(
                ids ->
                    ids.isEmpty()
                        ? java.util.List.<String>of()
                        : java.util.List.of(ids.split(NAMED_SEPARATOR, -1))));
  }

  private static final String NAMED_SEPARATOR = "\u001f";
}
