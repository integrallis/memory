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

import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.security.PartitionAcl;
import com.integrallis.memory.security.PartitionAcls;
import com.integrallis.memory.server.access.RequestIdentity;
import com.integrallis.memory.server.api.dto.ApiResponse;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Membership administration (#459, slice S3 of docs/proposals/credential-identity.md, section 6.2):
 * {@code GET}, {@code PUT} and {@code DELETE /api/v1/partitions/{id}/members[/{principal}]}.
 *
 * <ul>
 *   <li>{@code GET .../members}: the partition's ACL, its kind and entries ({@code acl: false} and
 *       no entries when it has none);
 *   <li>{@code GET .../members/{principal}}: that entry's role, 404 when it has none;
 *   <li>{@code PUT .../members/{principal}} with {@code {"role": "MEMBER"}}: gives the entry the
 *       role, creating the ACL when the partition has none;
 *   <li>{@code PUT .../members} with {@code {"kind": "SHARED", "entries": {"u-mei": "OWNER"}}}:
 *       replaces the whole ACL, as a connector mirroring a channel's membership does;
 *   <li>{@code DELETE .../members/{principal}}: removes the entry; the ACL stays, even empty;
 *   <li>{@code DELETE .../members}: drops the ACL, returning the partition to the closed default.
 * </ul>
 *
 * <p>An entry is a principal id or {@code group:<name>}; a role is {@code OWNER}, {@code MEMBER},
 * {@code READER} or {@code GUEST}. Every route takes {@code namespace} as the others do.
 *
 * <p>Who may administer: under a credential, one that reaches the partition (its tenant, and its
 * own id or its {@code partitions} allowlist) and either holds capability {@code membership:admin}
 * or is the partition's {@code OWNER}, by an entry or as the implicit owner of the person's
 * partition named after it. Under the bootstrap token every request may, as it may every other
 * route; the ACLs are kept but not consulted in that mode (section 6.3). Anyone else is refused
 * with the same 403 whether or not the partition exists.
 *
 * <p>A new ACL's kind is the request's {@code kind} when given; otherwise {@code PERSON} for the
 * partition named after the caller and {@code SHARED} for any other. An existing ACL keeps its kind
 * unless a whole-ACL {@code PUT} names another.
 */
@RestController
@RequestMapping("/api/v1/partitions")
public class PartitionController {

  private final PartitionAcls acls;

  public PartitionController(PartitionAcls acls) {
    this.acls = acls;
  }

  /** The body of a whole-ACL {@code PUT}. */
  public record MembersRequest(String namespace, String kind, Map<String, String> entries) {}

  @GetMapping("/{id}/members")
  public ApiResponse<Map<String, Object>> list(
      @PathVariable String id, @RequestParam(required = false) String namespace) {
    var segment = administered(namespace, id);
    return ApiResponse.success(describe(segment, acls().find(segment).orElse(null)));
  }

  @GetMapping("/{id}/members/{principal}")
  public ResponseEntity<ApiResponse<Map<String, Object>>> member(
      @PathVariable String id,
      @PathVariable String principal,
      @RequestParam(required = false) String namespace) {
    var segment = administered(namespace, id);
    var role = acls().find(segment).map(acl -> acl.entries().get(principal)).orElse(null);
    if (role == null) {
      return ResponseEntity.status(HttpStatus.NOT_FOUND)
          .body(ApiResponse.error("no entry for that principal on this partition"));
    }
    var out = new LinkedHashMap<String, Object>();
    out.put("scope", id);
    out.put("principal", principal);
    out.put("role", role.name());
    return ResponseEntity.ok(ApiResponse.success(out));
  }

  @PutMapping("/{id}/members/{principal}")
  public ApiResponse<Map<String, Object>> put(
      @PathVariable String id,
      @PathVariable String principal,
      @RequestKeys({"role", "kind", "namespace"}) @RequestBody Map<String, String> request) {
    var segment = administered(request.get("namespace"), id);
    var role = role(request.get("role"));
    var acl = acls().put(segment, principal, role, kindOf(request.get("kind"), id));
    return ApiResponse.success(describe(segment, acl));
  }

  @PutMapping("/{id}/members")
  public ApiResponse<Map<String, Object>> replace(
      @PathVariable String id, @RequestBody MembersRequest request) {
    var segment = administered(request.namespace(), id);
    if (request.entries() == null) {
      throw new IllegalArgumentException("entries is required: a map of principal to role");
    }
    var entries = new LinkedHashMap<String, PartitionAcl.Role>();
    request.entries().forEach((who, role) -> entries.put(who, role(role)));
    var kind =
        request.kind() == null || request.kind().isBlank()
            ? acls().find(segment).map(PartitionAcl::kind).orElse(kindOf(null, id))
            : kindOf(request.kind(), id);
    return ApiResponse.success(describe(segment, acls().replace(segment, kind, entries)));
  }

  @DeleteMapping("/{id}/members/{principal}")
  public ApiResponse<Map<String, Object>> remove(
      @PathVariable String id,
      @PathVariable String principal,
      @RequestParam(required = false) String namespace) {
    var segment = administered(namespace, id);
    return ApiResponse.success(describe(segment, acls().remove(segment, principal).orElse(null)));
  }

  @DeleteMapping("/{id}/members")
  public ApiResponse<Map<String, Object>> drop(
      @PathVariable String id, @RequestParam(required = false) String namespace) {
    var segment = administered(namespace, id);
    acls().drop(segment);
    return ApiResponse.success(describe(segment, null));
  }

  @org.springframework.web.bind.annotation.ExceptionHandler(IllegalArgumentException.class)
  public ResponseEntity<ApiResponse<Void>> badRequest(IllegalArgumentException e) {
    return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
  }

  private PartitionAcls acls() {
    return acls;
  }

  /**
   * The segment the request administers, once the caller is found to administer it.
   *
   * @throws com.integrallis.memory.server.access.IdentityRefused for a caller that does not
   */
  private MemoryScope administered(String namespace, String id) {
    var identity = RequestIdentity.current();
    var tenant = identity.tenant(namespace);
    identity.requireAdministrator(acls(), tenant, id);
    return MemoryScope.of(tenant, id);
  }

  /** The kind a request names, or the default for a new ACL: the caller's own is a person's. */
  private static PartitionAcl.Kind kindOf(String named, String id) {
    if (named != null && !named.isBlank()) {
      try {
        return PartitionAcl.Kind.valueOf(named.strip().toUpperCase(Locale.ROOT));
      } catch (IllegalArgumentException e) {
        throw new IllegalArgumentException("kind must be PERSON or SHARED");
      }
    }
    var binding = RequestIdentity.current().binding();
    return binding.principal().map(id::equals).orElse(false)
        ? PartitionAcl.Kind.PERSON
        : PartitionAcl.Kind.SHARED;
  }

  private static PartitionAcl.Role role(String named) {
    if (named == null || named.isBlank()) {
      throw new IllegalArgumentException("role is required: OWNER, MEMBER, READER or GUEST");
    }
    try {
      return PartitionAcl.Role.valueOf(named.strip().toUpperCase(Locale.ROOT));
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException("role must be OWNER, MEMBER, READER or GUEST");
    }
  }

  private static Map<String, Object> describe(MemoryScope segment, PartitionAcl acl) {
    var out = new LinkedHashMap<String, Object>();
    out.put("scope", segment.scopeId());
    out.put("namespace", segment.tenantId());
    out.put("acl", acl != null);
    if (acl != null) {
      out.put("kind", acl.kind().name());
      var entries = new TreeMap<String, String>();
      acl.entries().forEach((who, role) -> entries.put(who, role.name()));
      out.put("entries", entries);
    } else {
      out.put("entries", Map.of());
    }
    return out;
  }
}
