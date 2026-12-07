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
package com.integrallis.memory.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.AccessGrant;
import com.integrallis.memory.api.security.AccessPolicy;
import com.integrallis.memory.api.security.Permission;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.security.Sensitivity;
import com.integrallis.memory.api.security.Visibility;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * #628: {@link AccessPolicy#narrowest} is the access of a record that restates its sources, so it
 * must be a meet under the evaluator that enforces it: whoever the evaluator admits to the meet, it
 * admits to every source, for every permission. Checked with the real {@link PolicyAccessEvaluator}
 * over every pair and triple of representative policies and every kind of principal: the data
 * subject, owners and grantees acting for the subject or for someone else, other users, a service,
 * raised clearances and another tenant.
 */
class AccessPolicyMeetTest {

  private static final MemoryScope SEGMENT = MemoryScope.of("acme", "jordan");
  private static final PolicyAccessEvaluator EVALUATOR = new PolicyAccessEvaluator();

  private static final List<Principal> PRINCIPALS =
      List.of(
          Principal.user("jordan", "acme"),
          Principal.user("jordan", "acme").withClearance(Sensitivity.RESTRICTED),
          Principal.user("alice", "acme"),
          Principal.user("kim", "acme"),
          Principal.agent("kim", "acme", "jordan"),
          Principal.agent("kim", "acme", "jordan").withClearance(Sensitivity.CONFIDENTIAL),
          Principal.agent("kim", "acme", "someone-else"),
          Principal.agent("kim", "acme", "someone-else").withClearance(Sensitivity.RESTRICTED),
          Principal.agent("lee", "acme", "jordan"),
          Principal.agent("lee", "acme", "someone-else"),
          Principal.agent("lee", "acme", "someone-else").withClearance(Sensitivity.RESTRICTED),
          Principal.agent("planner", "acme", "jordan"),
          Principal.service("svc", "acme", "jordan"),
          Principal.agent("kim", "other-tenant", "jordan"));

  private static AccessGrant grant(String grantee, Permission... permissions) {
    return new AccessGrant(grantee, Set.of(permissions));
  }

  private static final List<AccessPolicy> POLICIES =
      List.of(
          AccessPolicy.defaults(),
          AccessPolicy.defaults().withSensitivity(Sensitivity.PUBLIC),
          AccessPolicy.defaults().withSensitivity(Sensitivity.CONFIDENTIAL),
          AccessPolicy.defaults().withVisibility(Visibility.TENANT),
          AccessPolicy.defaults()
              .withVisibility(Visibility.TENANT)
              .withSensitivity(Sensitivity.CONFIDENTIAL),
          AccessPolicy.defaults().withGrant(grant("lee", Permission.READ)),
          AccessPolicy.defaults().withGrant(grant("kim", Permission.READ, Permission.WRITE)),
          new AccessPolicy(
              Visibility.SHARED,
              Sensitivity.INTERNAL,
              Optional.empty(),
              List.of(grant("lee", Permission.READ))),
          new AccessPolicy(
              Visibility.SHARED,
              Sensitivity.INTERNAL,
              Optional.empty(),
              List.of(
                  grant("lee", Permission.READ, Permission.WRITE), grant("kim", Permission.READ))),
          AccessPolicy.ownedBy("kim"),
          AccessPolicy.ownedBy("lee"),
          AccessPolicy.ownedBy("kim").withGrant(grant("lee", Permission.READ)),
          AccessPolicy.ownedBy("kim").withSensitivity(Sensitivity.CONFIDENTIAL),
          AccessPolicy.ownedBy("jordan"),
          // Shapes the review of #630 found missing: an owner on a SHARED policy (the evaluator
          // ignores it), grants on TENANT, PRIVATE with no owner, and a grant to the subject.
          new AccessPolicy(
              Visibility.SHARED,
              Sensitivity.INTERNAL,
              Optional.of("kim"),
              List.of(grant("lee", Permission.READ))),
          new AccessPolicy(
              Visibility.TENANT,
              Sensitivity.INTERNAL,
              Optional.empty(),
              List.of(grant("kim", Permission.READ))),
          new AccessPolicy(Visibility.PRIVATE, Sensitivity.INTERNAL, Optional.empty(), List.of()),
          AccessPolicy.defaults().withGrant(grant("jordan", Permission.READ)));

  private static boolean permits(Principal who, AccessPolicy policy, Permission permission) {
    var record =
        MemoryRecord.create("r", SEGMENT, "episodic", "text", Map.of(), Instant.EPOCH)
            .withAccess(policy);
    return EVALUATOR.permits(who, record, permission);
  }

  /** Every way the meet admits someone a source does not, as readable lines. */
  private static List<String> widenings(List<AccessPolicy> sources) {
    var meet = AccessPolicy.narrowest(sources, "jordan");
    var found = new ArrayList<String>();
    for (var who : PRINCIPALS) {
      for (var permission : Permission.values()) {
        if (!permits(who, meet, permission)) {
          continue;
        }
        for (var source : sources) {
          if (!permits(who, source, permission)) {
            found.add(who + " " + permission + " on meet " + meet + " but not on " + source);
          }
        }
      }
    }
    return found;
  }

  @Test
  void aGranteeOutsideTheSegmentDoesNotReadAMeetWithASegmentSource() {
    var shared =
        new AccessPolicy(
            Visibility.SHARED,
            Sensitivity.INTERNAL,
            Optional.empty(),
            List.of(grant("lee", Permission.READ)));
    var lee = Principal.agent("lee", "acme", "someone-else");
    var meet = AccessPolicy.narrowest(List.of(shared, AccessPolicy.defaults()), "jordan");

    assertThat(permits(lee, shared, Permission.READ)).isTrue();
    assertThat(permits(lee, AccessPolicy.defaults(), Permission.READ)).isFalse();
    assertThat(permits(lee, meet, Permission.READ)).as("lee reads " + meet).isFalse();
  }

  @Test
  void anOwnerOutsideTheSegmentDoesNotReadAMeetWithASegmentSource() {
    var kim = Principal.agent("kim", "acme", "someone-else");
    var meet =
        AccessPolicy.narrowest(
            List.of(AccessPolicy.ownedBy("kim"), AccessPolicy.defaults()), "jordan");

    assertThat(permits(kim, AccessPolicy.ownedBy("kim"), Permission.READ)).isTrue();
    assertThat(permits(kim, AccessPolicy.defaults(), Permission.READ)).isFalse();
    assertThat(permits(kim, meet, Permission.READ)).as("kim reads " + meet).isFalse();
  }

  @Test
  void noPairOrTripleOfPoliciesMeetsInAPolicyWiderThanASource() {
    var found = new ArrayList<String>();
    for (var a : POLICIES) {
      for (var b : POLICIES) {
        found.addAll(widenings(List.of(a, b)));
        for (var c : POLICIES) {
          found.addAll(widenings(List.of(a, b, c)));
        }
      }
    }
    assertThat(found).as("widenings").isEmpty();
  }

  @Test
  void theMeetOfOnePolicyAdmitsExactlyWhoThatPolicyAdmits() {
    // A meet that is merely safe could answer "nobody" everywhere; the meet of identical sources
    // must lose no one, which is what a compaction fold of one access policy relies on (#611).
    var lost = new ArrayList<String>();
    for (var policy : POLICIES) {
      for (var sources : List.of(List.of(policy), List.of(policy, policy))) {
        var meet = AccessPolicy.narrowest(sources, "jordan");
        for (var who : PRINCIPALS) {
          for (var permission : Permission.values()) {
            if (permits(who, policy, permission) != permits(who, meet, permission)) {
              lost.add(who + " " + permission + ": " + policy + " -> " + meet);
            }
          }
        }
      }
    }
    assertThat(lost).as("admission changed by a meet of identical policies").isEmpty();
  }

  @Test
  void theSubjectsOwnPrivateRecordMetWithASegmentRecordStaysReadableByTheSubject() {
    // Review of #630 (F1): a SEGMENT source admits whoever acts for the subject, and a principal
    // whose id is the subject always does, so the meet must not drop the subject's own records.
    var jordan = Principal.user("jordan", "acme");
    var sources = List.of(AccessPolicy.ownedBy("jordan"), AccessPolicy.defaults());
    var meet = AccessPolicy.narrowest(sources, "jordan");

    assertThat(sources).allMatch(source -> permits(jordan, source, Permission.READ));
    assertThat(permits(jordan, meet, Permission.READ)).as("jordan reads " + meet).isTrue();
  }

  @Test
  void grantsInAnotherOrderMeetInTheSamePolicy() {
    var kim = grant("kim", Permission.READ);
    var lee = grant("lee", Permission.READ);
    var one =
        new AccessPolicy(
            Visibility.SHARED, Sensitivity.INTERNAL, Optional.empty(), List.of(kim, lee));
    var other =
        new AccessPolicy(
            Visibility.SHARED, Sensitivity.INTERNAL, Optional.empty(), List.of(lee, kim));

    assertThat(AccessPolicy.narrowest(List.of(one), "jordan"))
        .isEqualTo(AccessPolicy.narrowest(List.of(other), "jordan"));
  }

  @Test
  void theMeetOfAMeetIsTheSamePolicy() {
    // The tier finds a summary's access group from its stored access (#630): a summary's policy,
    // met again, must be the policy it was written with, or a restarted tier files it elsewhere.
    var moved = new ArrayList<String>();
    for (var a : POLICIES) {
      for (var b : POLICIES) {
        var meet = AccessPolicy.narrowest(List.of(a, b), "jordan");
        var again = AccessPolicy.narrowest(List.of(meet), "jordan");
        if (!again.equals(meet)) {
          moved.add(meet + " -> " + again);
        }
      }
    }
    assertThat(moved).isEmpty();
  }

  @Test
  void aMeetNobodyCanReadSaysSo() {
    var twoOwners =
        AccessPolicy.narrowest(
            List.of(AccessPolicy.ownedBy("kim"), AccessPolicy.ownedBy("lee")), "jordan");

    assertThat(twoOwners.admitsNoOne()).isTrue();
    assertThat(PRINCIPALS).noneMatch(who -> permits(who, twoOwners, Permission.READ));
    for (var policy : POLICIES) {
      assertThat(policy.admitsNoOne())
          .as(policy.toString())
          .isEqualTo(PRINCIPALS.stream().noneMatch(who -> permits(who, policy, Permission.READ)));
    }
  }
}
