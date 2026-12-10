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
package com.integrallis.memory.server.access;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.security.PrincipalType;
import com.integrallis.memory.api.security.Sensitivity;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.HandlerMapping;

/**
 * #698 item 2 (mutant M13): a {@code POST} whose handler pattern is unknown counts as a write, so
 * the {@code ingest} capability admits nothing on it. Ingestion is admitted by the pattern of the
 * route Spring chose and never by default; no request reaches the gate without a pattern today, so
 * this holds the rule for the one that later does.
 */
class IngestRouteClassificationTest {

  /** A service with {@code ingest}, acting for a user who is not a member of the channel. */
  static final CallerBinding IMPORTER =
      new CallerBinding(
          Optional.of("importerKey"),
          Optional.of("slack-importer"),
          PrincipalType.SERVICE,
          Set.of("acme"),
          Set.of("ch-*"),
          Set.of(),
          Set.of("tom"),
          Set.of(RequestIdentity.INGEST),
          Set.of(),
          Set.of(),
          Set.of(),
          Set.of(),
          Sensitivity.INTERNAL,
          false);

  @AfterEach
  void clear() {
    RequestContextHolder.resetRequestAttributes();
  }

  private static RequestIdentity post(String pattern) {
    var request = new MockHttpServletRequest("POST", "/api/v1/memories");
    if (pattern != null) {
      request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, pattern);
    }
    RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    var identity = new RequestIdentity(IMPORTER);
    identity.actingFor("tom");
    return identity;
  }

  @Test
  void anIngestionRoutesPatternIsAdmittedAsIngestOnly() {
    var identity = post("/api/v1/memories");
    identity.requirePartition("acme", "ch-general");
    assertThat(RequestIdentity.admittedOnlyByIngest()).isTrue();
  }

  @Test
  void aPostWithNoMatchedPatternIsAWriteThatIngestDoesNotAdmit() {
    var identity = post(null);
    assertThatThrownBy(() -> identity.requirePartition("acme", "ch-general"))
        .isInstanceOf(IdentityRefused.class);
    assertThat(RequestIdentity.admittedOnlyByIngest()).isFalse();
  }
}
