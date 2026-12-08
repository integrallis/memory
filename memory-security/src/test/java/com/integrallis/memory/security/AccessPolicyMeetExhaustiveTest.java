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
import com.integrallis.memory.api.security.PrincipalType;
import com.integrallis.memory.api.security.Sensitivity;
import com.integrallis.memory.api.security.Visibility;
import java.time.Instant;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * #628, from the review of #630: the meet checked over the evaluator exhaustively rather than over
 * hand-picked shapes. Every visibility, three sensitivities, every owner (none, the subject, two
 * others) and eleven grant sets give 480 policies. Principals cover four ids, every principal type,
 * four acts-for sets, every clearance and another tenant. All pairs are checked, then a fixed-seed
 * sample of triples to quintuples. Admission is tabulated once per policy as a bit set.
 */
class AccessPolicyMeetExhaustiveTest {

  private static final MemoryScope SEGMENT = MemoryScope.of("acme", "jordan");
  private static final PolicyAccessEvaluator EVALUATOR = new PolicyAccessEvaluator();
  private static final String[] IDS = {"jordan", "kim", "lee"};
  private static final Permission[] PERMISSIONS = Permission.values();

  private static List<Principal> principals() {
    var out = new ArrayList<Principal>();
    for (var id : new String[] {"jordan", "kim", "lee", "zed"}) {
      for (var type : PrincipalType.values()) {
        for (var actsFor :
            List.<Set<String>>of(
                Set.of(), Set.of("jordan"), Set.of("other"), Set.of("jordan", "other"))) {
          for (var clearance : Sensitivity.values()) {
            out.add(new Principal(id, type, "acme", actsFor, clearance));
          }
        }
      }
    }
    out.add(Principal.user("jordan", "other-tenant"));
    out.add(
        new Principal(
            "kim", PrincipalType.AGENT, "other-tenant", Set.of("jordan"), Sensitivity.RESTRICTED));
    return out;
  }

  private static List<AccessPolicy> policies() {
    var grantSets = new ArrayList<List<AccessGrant>>();
    grantSets.add(List.of());
    for (var id : IDS) {
      grantSets.add(List.of(new AccessGrant(id, Set.of(Permission.READ))));
      grantSets.add(List.of(new AccessGrant(id, EnumSet.allOf(Permission.class))));
    }
    grantSets.add(List.of(new AccessGrant("kim", Set.of())));
    grantSets.add(
        List.of(
            new AccessGrant("kim", Set.of(Permission.READ)),
            new AccessGrant("kim", Set.of(Permission.WRITE, Permission.SHARE, Permission.ERASE))));
    grantSets.add(
        List.of(
            new AccessGrant("kim", Set.of(Permission.READ)),
            new AccessGrant("lee", Set.of(Permission.WRITE))));
    var owners = new ArrayList<Optional<String>>();
    owners.add(Optional.empty());
    for (var id : IDS) {
      owners.add(Optional.of(id));
    }
    var out = new ArrayList<AccessPolicy>();
    for (var visibility : Visibility.values()) {
      for (var sensitivity :
          new Sensitivity[] {Sensitivity.PUBLIC, Sensitivity.INTERNAL, Sensitivity.RESTRICTED}) {
        for (var owner : owners) {
          for (var grants : grantSets) {
            out.add(new AccessPolicy(visibility, sensitivity, owner, grants));
          }
        }
      }
    }
    return out;
  }

  private static final List<Principal> PRINCIPALS = principals();
  private final Map<AccessPolicy, BitSet> table = new HashMap<>();

  private BitSet admits(AccessPolicy policy) {
    return table.computeIfAbsent(
        policy,
        key -> {
          var record =
              MemoryRecord.create("r", SEGMENT, "episodic", "t", Map.of(), Instant.EPOCH)
                  .withAccess(key);
          var bits = new BitSet();
          for (var i = 0; i < PRINCIPALS.size(); i++) {
            for (var j = 0; j < PERMISSIONS.length; j++) {
              if (EVALUATOR.permits(PRINCIPALS.get(i), record, PERMISSIONS[j])) {
                bits.set(i * PERMISSIONS.length + j);
              }
            }
          }
          return bits;
        });
  }

  private List<String> widenings(List<AccessPolicy> sources) {
    var found = new ArrayList<String>();
    var meet = AccessPolicy.narrowest(sources, "jordan");
    var admitted = admits(meet);
    for (var source : sources) {
      var wider = (BitSet) admitted.clone();
      wider.andNot(admits(source));
      if (!wider.isEmpty()) {
        found.add(sources + " -> " + meet);
      }
    }
    var anyReads = false;
    for (var i = 0; i < PRINCIPALS.size(); i++) {
      anyReads |= admitted.get(i * PERMISSIONS.length + Permission.READ.ordinal());
    }
    if (meet.admitsNoOne() && anyReads) {
      found.add("admitsNoOne but readable: " + meet);
    }
    return found;
  }

  @Test
  void noPairAndNoSampledLongerListMeetsWiderThanASource() {
    var policies = policies();
    var found = new ArrayList<String>();
    for (var a : policies) {
      for (var b : policies) {
        found.addAll(widenings(List.of(a, b)));
      }
    }
    var random = new Random(628);
    for (var i = 0; i < 20_000; i++) {
      var sources = new ArrayList<AccessPolicy>();
      for (var n = 3 + random.nextInt(3); n > 0; n--) {
        sources.add(policies.get(random.nextInt(policies.size())));
      }
      found.addAll(widenings(sources));
    }
    assertThat(found).as("widenings").isEmpty();
  }

  @Test
  void theMeetOfOnePolicyRepeatedAdmitsExactlyWhoItAdmits() {
    var lost = new ArrayList<String>();
    for (var policy : policies()) {
      for (var sources : List.of(List.of(policy), List.of(policy, policy, policy))) {
        var meet = AccessPolicy.narrowest(sources, "jordan");
        if (!admits(meet).equals(admits(policy))) {
          lost.add(policy + " -> " + meet);
        }
      }
    }
    assertThat(lost).isEmpty();
  }

  @Test
  void aPolicysKeyIsTheMeetOfItselfHoweverOftenItIsRepeated() {
    // Review 2 of #630 (F1): the tier files a record under narrowest([a]) and a summary of such
    // records carries narrowest([a, a, ...]); they must be the same policy, or a group splits
    // across lanes after a restart.
    var differ = new ArrayList<String>();
    for (var policy : policies()) {
      var one = AccessPolicy.narrowest(List.of(policy), "jordan");
      var two = AccessPolicy.narrowest(List.of(policy, policy), "jordan");
      var three = AccessPolicy.narrowest(List.of(policy, policy, policy), "jordan");
      if (!one.equals(two) || !two.equals(three)) {
        differ.add(policy + ": " + one + " / " + two + " / " + three);
      }
    }
    assertThat(differ).isEmpty();
  }

  /**
   * #633 item 6: the tier, the trunk rebuild and compaction file a record under its access group
   * ({@link AccessPolicy#group}). Two policies share a group exactly when they admit the same
   * principals for the same permissions, so no pair builds two lanes for one audience (about 1,170
   * pairs did under {@code narrowest([a])}); a group admits exactly what its policies admit, is its
   * own group, and the meet of two policies of one group files under that group again.
   */
  @Test
  void twoPoliciesShareAGroupExactlyWhenTheyAdmitTheSamePrincipals() {
    var policies = policies();
    var wrong = new ArrayList<String>();
    for (var policy : policies) {
      var group = AccessPolicy.group(policy, "jordan");
      if (!admits(group).equals(admits(policy))) {
        wrong.add("group admits differently: " + policy + " -> " + group);
      }
      if (!AccessPolicy.group(group, "jordan").equals(group)) {
        wrong.add("not its own group: " + group);
      }
    }
    var split = 0;
    var merged = 0;
    for (var a : policies) {
      for (var b : policies) {
        var sameGroup = AccessPolicy.group(a, "jordan").equals(AccessPolicy.group(b, "jordan"));
        var sameAudience = admits(a).equals(admits(b));
        if (sameAudience && !sameGroup) {
          split++;
          if (wrong.size() < 20) {
            wrong.add("split: " + a + " | " + b);
          }
        }
        if (sameGroup && !sameAudience) {
          merged++;
          if (wrong.size() < 20) {
            wrong.add("merged: " + a + " | " + b);
          }
        }
        if (sameGroup
            && !AccessPolicy.group(AccessPolicy.narrowest(List.of(a, b), "jordan"), "jordan")
                .equals(AccessPolicy.group(a, "jordan"))) {
          wrong.add("meet leaves the group: " + a + " ^ " + b);
        }
      }
    }
    assertThat(wrong).as("split=" + split + " merged=" + merged).isEmpty();
  }
}
