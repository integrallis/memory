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
package com.integrallis.memory.api.admission;

import com.integrallis.memory.api.provenance.WriteAuthority;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Which write authorities may admit into a scope, and which may supersede what is there (#22).
 *
 * <p>Evaluated in admission: an authority that may not admit is refused (a decision and a journal
 * line, the record not stored); one that may admit but not supersede is stored beside the incumbent
 * it contradicts, which keeps its validity, exactly as an under-trusted claim is.
 *
 * @param admit the authorities that may write
 * @param supersede the authorities whose claims may retire an existing claim
 */
public record WritePolicy(Set<WriteAuthority> admit, Set<WriteAuthority> supersede) {

  public WritePolicy {
    admit = copy(Objects.requireNonNull(admit, "admit"));
    supersede = copy(Objects.requireNonNull(supersede, "supersede"));
  }

  /** Every authority may admit and supersede: the configuration every existing measurement used. */
  public static WritePolicy permissive() {
    return new WritePolicy(
        EnumSet.allOf(WriteAuthority.class), EnumSet.allOf(WriteAuthority.class));
  }

  /**
   * A policy from two comma-separated lists of authority names; {@code ALL} and {@code NONE} (or an
   * empty list) are accepted. An unknown name is refused.
   */
  public static WritePolicy of(String admit, String supersede) {
    return new WritePolicy(parse(admit), parse(supersede));
  }

  /** The authorities that may write, as a copy: a value type does not hand out its state. */
  @Override
  public Set<WriteAuthority> admit() {
    return admit.isEmpty() ? EnumSet.noneOf(WriteAuthority.class) : EnumSet.copyOf(admit);
  }

  /** The authorities that may supersede, as a copy. */
  @Override
  public Set<WriteAuthority> supersede() {
    return supersede.isEmpty() ? EnumSet.noneOf(WriteAuthority.class) : EnumSet.copyOf(supersede);
  }

  public boolean mayAdmit(WriteAuthority authority) {
    return admit.contains(authority);
  }

  public boolean maySupersede(WriteAuthority authority) {
    return supersede.contains(authority);
  }

  /** True when no authority is restricted. */
  public boolean isPermissive() {
    return admit.size() == WriteAuthority.values().length
        && supersede.size() == WriteAuthority.values().length;
  }

  /** In the terms the configuration accepts: {@code admit=HUMAN,PIPELINE supersede=HUMAN}. */
  public String describe() {
    return "admit=" + names(admit) + " supersede=" + names(supersede);
  }

  private static String names(Set<WriteAuthority> set) {
    if (set.size() == WriteAuthority.values().length) {
      return "ALL";
    }
    if (set.isEmpty()) {
      return "NONE";
    }
    return set.stream().sorted().map(Enum::name).collect(Collectors.joining(","));
  }

  private static Set<WriteAuthority> parse(String list) {
    var out = EnumSet.noneOf(WriteAuthority.class);
    if (list == null || list.isBlank() || list.trim().equalsIgnoreCase("NONE")) {
      return out;
    }
    if (list.trim().equalsIgnoreCase("ALL")) {
      return EnumSet.allOf(WriteAuthority.class);
    }
    for (var name : list.split(",")) {
      if (!name.isBlank()) {
        out.add(WriteAuthority.parse(name));
      }
    }
    return out;
  }

  private static Set<WriteAuthority> copy(Set<WriteAuthority> set) {
    return Set.copyOf(set);
  }
}
