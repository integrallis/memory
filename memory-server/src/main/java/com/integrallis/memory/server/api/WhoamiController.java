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
package com.integrallis.memory.server.api;

import com.integrallis.memory.server.access.Caller;
import com.integrallis.memory.server.access.CallerBinding;
import com.integrallis.memory.server.access.RequestIdentity;
import com.integrallis.memory.server.api.dto.ApiResponse;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code GET /api/v1/whoami} (#458 S1, docs/proposals/credential-identity.md section 4.4): what the
 * presented credential resolved to. The principal, its type and the entry's key id, and what it
 * permits; never the secret or its digest. Under the bootstrap token, {@code identity: asserted}
 * and every list {@code *}: each request names its own principal.
 */
@RestController
@RequestMapping("/api/v1")
public class WhoamiController {

  @GetMapping("/whoami")
  public ApiResponse<Map<String, Object>> whoami(@Caller RequestIdentity caller) {
    return ApiResponse.success(describe(caller.binding()));
  }

  /** A binding as whoami reports it, lists sorted. */
  static Map<String, Object> describe(CallerBinding binding) {
    var out = new LinkedHashMap<String, Object>();
    out.put("identity", binding.identity());
    binding.principal().ifPresent(p -> out.put("principal", p));
    if (!binding.asserted()) {
      out.put("type", binding.type().name());
    }
    binding.keyId().ifPresent(k -> out.put("keyId", k));
    out.put("tenants", sorted(binding.tenants()));
    out.put("partitions", sorted(binding.partitions()));
    out.put("agents", sorted(binding.agents()));
    out.put("actsFor", sorted(binding.actsFor()));
    out.put("capabilities", sorted(binding.capabilities()));
    out.put("sources", sorted(binding.sources()));
    out.put("authorities", sorted(binding.authorities()));
    out.put("roles", sorted(binding.roles()));
    out.put("groups", sorted(binding.groups()));
    out.put("clearance", binding.clearance().name());
    return out;
  }

  private static Set<String> sorted(Set<String> values) {
    return new TreeSet<>(values);
  }
}
