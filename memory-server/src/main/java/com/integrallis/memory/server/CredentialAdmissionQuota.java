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
package com.integrallis.memory.server;

import com.integrallis.memory.api.admission.AdmissionQuota;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.core.InMemoryAdmissionQuota;
import com.integrallis.memory.server.access.RequestIdentity;
import org.springframework.web.context.request.RequestContextHolder;

/**
 * The server's quota uses the authenticated principal when a request presents one (#725).
 * Credentials for the same principal share a counter; request attribution, agent names and key
 * rotation cannot reset it. REST and HTTP MCP put the resolved binding on their request thread.
 *
 * <p>Asserted identity and host work outside a request retain the store's segment-owner key. Inside
 * a request, a missing credential binding is refused by {@link RequestIdentity#current}, never
 * treated as asserted. The store keeps its fast precheck and its locked recheck and count,
 * including the ingest-only exact-duplicate count.
 */
final class CredentialAdmissionQuota implements AdmissionQuota {

  private final AdmissionQuota counters;

  CredentialAdmissionQuota(long limit) {
    counters = new InMemoryAdmissionQuota(limit);
  }

  @Override
  public String mayAdmit(String writer, MemoryScope scope) {
    return counters.mayAdmit(writerKey(writer), scope);
  }

  @Override
  public void record(String writer, MemoryScope scope) {
    counters.record(writerKey(writer), scope);
  }

  @Override
  public String describe() {
    return counters.describe() + " writer=credential-principal-or-segment-owner";
  }

  private static String writerKey(String assertedWriter) {
    if (RequestContextHolder.getRequestAttributes() == null) {
      return assertedWriter;
    }
    var binding = RequestIdentity.current().binding();
    return binding.asserted()
        ? assertedWriter
        : "credential:" + binding.type().name() + ":" + binding.principal().orElseThrow();
  }
}
