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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * What a request's {@code actingFor} does to the principal a route acts as (#457 S2,
 * docs/proposals/credential-identity.md sections 3.3, 4.1 and 4.3): a service credential acting for
 * a user it lists acts in the partition the request names, on behalf of that user. The HTTP side
 * (which routes take the field, and the refusals) is {@code ScopeAndActingForHttpTest}.
 */
class RequestIdentityActingForTest {

  static CallerBinding binding(String id, PrincipalType type, Set<String> actsFor) {
    return new CallerBinding(
        Optional.of(id + "Key"),
        Optional.of(id),
        type,
        Set.of("acme"),
        Set.of("ch-*"),
        Set.of(),
        actsFor,
        Set.of(),
        Set.of(),
        Set.of(),
        Set.of(),
        Set.of(),
        Sensitivity.INTERNAL,
        false);
  }

  static final CallerBinding SLACK =
      binding("slack-connector", PrincipalType.SERVICE, Set.of("tom"));

  @BeforeEach
  void request() {
    RequestContextHolder.setRequestAttributes(
        new ServletRequestAttributes(new MockHttpServletRequest()));
  }

  @AfterEach
  void clear() {
    RequestContextHolder.resetRequestAttributes();
  }

  @Test
  void aConnectorActingForAUserItListsActsInTheChannelOnBehalfOfThatUser() {
    var identity = new RequestIdentity(SLACK);
    identity.actingFor("tom");
    // Acting for Tom reaches only what Tom reaches (#459 S3): he is a member of #general.
    var acls = new com.integrallis.memory.security.PartitionAcls();
    acls.put(
        com.integrallis.memory.api.model.MemoryScope.of("acme", "ch-general"),
        "tom",
        com.integrallis.memory.security.PartitionAcl.Role.MEMBER,
        com.integrallis.memory.security.PartitionAcl.Kind.SHARED);
    RequestContextHolder.getRequestAttributes()
        .setAttribute(
            RequestIdentity.ACLS_ATTRIBUTE,
            acls,
            org.springframework.web.context.request.RequestAttributes.SCOPE_REQUEST);

    var principal = identity.principal("acme", "ch-general", null);

    assertThat(principal.id()).isEqualTo("slack-connector");
    assertThat(principal.type()).isEqualTo(PrincipalType.SERVICE);
    assertThat(principal.canActFor("ch-general")).isTrue();
    assertThat(principal.onBehalfOf()).contains("tom");
    assertThat(principal.canActFor("tom"))
        .as("onBehalfOf says who the request was for; it opens no partition")
        .isFalse();
  }

  @Test
  void withoutActingForThePrincipalIsOnBehalfOfNoOne() {
    assertThat(new RequestIdentity(SLACK).principal("acme", "ch-general", null).onBehalfOf())
        .isEmpty();
  }

  @Test
  void aUserOutsideTheAllowlistOrACredentialThatIsNotAServiceIsRefused() {
    assertThatThrownBy(() -> new RequestIdentity(SLACK).actingFor("mallory"))
        .isInstanceOf(IdentityRefused.class);
    var alice = binding("alice", PrincipalType.USER, Set.of("*"));
    assertThatThrownBy(() -> new RequestIdentity(alice).actingFor("tom"))
        .as("actsFor on a user credential does not make it a connector")
        .isInstanceOf(IdentityRefused.class);
  }

  @Test
  void underTheBootstrapTokenTheRequestNamesTheUserItActsFor() {
    var identity = new RequestIdentity(CallerBinding.ASSERTED);
    identity.actingFor("tom");

    var principal = identity.principal("acme", "ch-general", null);

    assertThat(principal.id())
        .as("asserted: userId still names the principal")
        .isEqualTo("ch-general");
    assertThat(principal.onBehalfOf()).contains("tom");
  }

  @Test
  void namingTwoDifferentUsersIsAConflict() {
    var identity =
        new RequestIdentity(
            binding("slack-connector", PrincipalType.SERVICE, Set.of("tom", "priya")));
    identity.actingFor("tom");
    identity.actingFor("tom");
    assertThatThrownBy(() -> identity.actingFor("priya"))
        .isInstanceOf(IdentityFields.Conflict.class);
  }

  @Test
  void aScopeAndAUserIdThatDisagreeAreAConflict() {
    assertThat(IdentityFields.partition("alice", null)).isEqualTo("alice");
    assertThat(IdentityFields.partition(null, "alice")).isEqualTo("alice");
    assertThat(IdentityFields.partition("alice", "alice")).isEqualTo("alice");
    assertThat(IdentityFields.partition(" ", null)).isNull();
    assertThatThrownBy(() -> IdentityFields.partition("alice", "bob"))
        .isInstanceOf(IdentityFields.Conflict.class);
  }
}
