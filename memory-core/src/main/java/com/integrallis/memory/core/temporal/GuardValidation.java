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
package com.integrallis.memory.core.temporal;

import static com.integrallis.memory.core.temporal.TemporalFields.fields;

import com.integrallis.memory.api.temporal.StructuredGuardContract;
import com.integrallis.memory.core.codec.StructuredCodec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/** Immutable contract shared by admission, scoped projection and audit snapshots. */
final class GuardValidation {
  private final StructuredGuardContract contract;
  private final String digest;

  GuardValidation(StructuredGuardContract contract, Map<String, Object> policies) {
    this.contract = contract;
    if (!contract.descriptors().keySet().equals(policies.keySet())) {
      throw new IllegalArgumentException(
          "Every policy key requires one declared resource descriptor");
    }
    try {
      digest =
          HexFormat.of()
              .formatHex(
                  MessageDigest.getInstance("SHA-256")
                      .digest(
                          StructuredCodec.encode(contract.asData())
                              .getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException error) {
      throw new IllegalStateException("JVM lacks SHA-256", error);
    }
  }

  EvidenceAdmission apply(EvidenceAdmission base, boolean evidence) {
    var event = base.event();
    var reasons = new TreeSet<>(base.reasons());
    var temporal = TemporalProvenance.check(event, contract);
    reasons.addAll(temporal);
    if (evidence && !temporal.isEmpty()) {
      reasons.add("uncertain_metadata");
    }
    String key = event.get("key") instanceof String declared ? declared : base.reviewKey();
    var descriptor = key == null ? null : contract.descriptors().get(key);
    String scope = descriptor == null ? "unresolved" : "inherited_declared_key";
    if (event.containsKey("descriptor_ref")
        && (descriptor == null || !descriptor.asData().equals(event.get("descriptor_ref")))) {
      reasons.add("scope_descriptor_mismatch");
      scope = "mismatch";
    }
    var receipt =
        fields(
            "validator",
            "cantor-guard-validator-v1",
            "contract_sha256",
            digest,
            "temporal_status",
            temporal.isEmpty() ? "structurally_verified" : "unresolved",
            "temporal_reasons",
            temporal,
            "scope_status",
            scope,
            "descriptor",
            descriptor == null ? null : descriptor.asData());
    return new EvidenceAdmission(
        event,
        reasons.isEmpty() ? "accepted" : evidence ? "pending" : "rejected",
        List.copyOf(reasons),
        base.reviewKey(),
        base.routingBasis(),
        receipt);
  }

  StructuredGuardContract contract() {
    return contract;
  }

  String digest() {
    return digest;
  }
}
