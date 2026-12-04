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
package com.integrallis.memory.guardfixture;

import com.integrallis.memory.api.erasure.ErasureAuthority;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.security.PrincipalType;
import com.integrallis.memory.api.security.Sensitivity;
import com.integrallis.memory.facade.Memory;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.function.Supplier;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Negative-control routes for {@code RoutePrincipalConformanceTest}: each method is a shape the
 * route guard must find. Kept out of the server's package so the application's component scan never
 * registers it; the guard walks this package as adapter code on purpose. Never called.
 */
@RestController
public class AdminRouteFixture {

  /** A method-level admin path on a controller with no class-level mapping: an operator route. */
  @PostMapping("/api/v1/admin/forged")
  public void forgedApproval(Memory memory, MemoryScope scope) {
    // An approval the route wrote itself, naming the subject: #474 with the factory hidden.
    memory.erase(
        new ErasureAuthority.Decision.Allowed(scope.scopeId()).principalFor(scope), scope, "R-1");
  }

  @PostMapping("/api/v1/admin/assembled")
  public void assembledPrincipal(Memory memory, MemoryScope scope) {
    memory.erase(
        new Principal(
            scope.scopeId(), PrincipalType.USER, scope.tenantId(), Set.of(), Sensitivity.INTERNAL),
        scope,
        "R-2");
  }

  @PostMapping("/api/v1/things/later")
  public void anonymousRunnable(Memory memory, MemoryScope session, Executor executor) {
    executor.execute(
        new Runnable() {
          @Override
          public void run() {
            memory.clearSession(session);
          }
        });
  }

  @PostMapping("/api/v1/things/through")
  public String throughAJdkInterface(Supplier<String> supplier) {
    return supplier.get();
  }

  @PostMapping("/api/v1/things/accessors")
  public String accessors(Memory memory, MemoryScope scope) {
    memory.dreaming().proposals(scope);
    return String.valueOf(memory.secured().attachments().count());
  }

  @PostMapping("/api/v1/things/status")
  public Object status(Memory memory) {
    return memory.erasureStatus("acme", "R-1");
  }

  /**
   * Engine calls carrying no memory model type, which the configuration report's filter must not
   * drop (#497): every tenant's erasure certificates, any record's embedding, and a write.
   */
  @PostMapping("/api/v1/things/engine-reads")
  public String engineReads(
      Memory memory,
      String id,
      com.integrallis.memory.core.consolidation.PredicateConsolidationPlan plan) {
    var certificates = memory.engine().erasureLedger().entries();
    var vector =
        memory.engine().vectorOf(com.integrallis.memory.api.model.MemoryScope.of("acme", id), id);
    memory
        .engine()
        .applyPredicateConsolidation(
            plan,
            "writer",
            com.integrallis.memory.api.provenance.WriteAuthority.HUMAN,
            java.time.Instant.EPOCH);
    return certificates.size() + " " + vector.isPresent();
  }

  @PostMapping("/api/v1/admin/helped")
  public void forgedThroughAHelper(Memory memory, MemoryScope scope, String issuedBy) {
    memory.erase(
        com.integrallis.memory.facade.probe.ProbeHelper.forge(issuedBy, scope), scope, "R-3");
    memory.erase(com.integrallis.memory.facade.probe.ProbeHelper.asSubject(scope), scope, "R-4");
  }

  @PostMapping("/api/v1/things/helped")
  public void uncheckedThroughAHelper(Memory memory, MemoryScope session) {
    com.integrallis.memory.facade.probe.ProbeHelper.clearUnchecked(memory, session);
  }

  /** Reached only through {@link Supplier#get}, from {@link #throughAJdkInterface}. */
  public static final class SessionsPeek implements Supplier<String> {
    private final Memory memory;

    public SessionsPeek(Memory memory) {
      this.memory = memory;
    }

    @Override
    public String get() {
      return String.valueOf(memory.sessions());
    }
  }
}
