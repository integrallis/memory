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
package com.integrallis.memory.api.erasure;

import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.security.PrincipalType;
import com.integrallis.memory.api.security.Sensitivity;
import java.util.ArrayList;
import java.util.Objects;
import java.util.Optional;
import java.util.ServiceLoader;

/**
 * Who may destroy a segment, decided outside the engine.
 *
 * <p><b>Why this is a seam and not a setting.</b> Erasure is the one operation that removes bytes,
 * and every enterprise that buys a memory has already decided who is allowed to authorise one — a
 * DPO, a privacy queue, a ticketing system with dual approval. None of that belongs in a memory
 * engine, and a shipped answer to it would be wrong for every deployment that has its own. So the
 * engine asks and something else answers.
 *
 * <p><b>Deny by default, and that is not a placeholder.</b> {@link #denyAll()} is what a deployment
 * gets until it installs an authority on purpose. The failure mode being avoided is the ordinary
 * one for destructive endpoints: a flag flipped to expose the route, and authorisation assumed to
 * have been configured somewhere else. Here, exposing the route grants nothing.
 *
 * <p><b>The credential is the capability, until credential identity.</b> In token mode (one server
 * token, no per-caller identity) holding {@code X-Erasure-Credential} is what makes a caller an
 * erasure operator (owner decision on #474): a request without one is refused by {@link #decide}
 * before any authority is asked, so an authority is never consulted about a caller who presented
 * nothing. Credential identity (S1, #458) replaces this with a per-caller {@code erasure}
 * capability.
 *
 * <p>This interface deliberately says nothing about <em>how</em> a caller proves who they are.
 * {@link Request#credential()} is opaque — a bearer token, a signed approval, a ticket id — because
 * the engine has no business parsing it and no business logging it.
 */
public interface ErasureAuthority {

  /**
   * An erasure someone is asking for.
   *
   * <p>{@code toString} is overridden to withhold {@link #credential()}. A record's generated
   * {@code toString} prints every component, and this one is routinely passed to a logger by the
   * code that denies it — which would write the caller's token into the log line that says access
   * was refused.
   *
   * @param segmentKey the segment proposed for erasure
   * @param requestId the erasure request being fulfilled — a DSAR ticket, not a generated id
   * @param issuedBy who is asking, as they identified themselves: unauthenticated, a claim for the
   *     authority to weigh against the credential, and never what the certificate records (#474);
   *     the certificate's issuer is {@link Decision.Allowed#approvedBy()}
   * @param credential opaque proof, for the authority to interpret; never parsed or logged here
   */
  record Request(
      String segmentKey, String requestId, String issuedBy, Optional<String> credential) {

    public Request {
      Objects.requireNonNull(segmentKey, "segmentKey");
      Objects.requireNonNull(requestId, "requestId");
      Objects.requireNonNull(issuedBy, "issuedBy");
      Objects.requireNonNull(credential, "credential");
    }

    @Override
    public String toString() {
      return "ErasureAuthority.Request[segmentKey="
          + segmentKey
          + ", requestId="
          + requestId
          + ", issuedBy="
          + issuedBy
          + ", credential="
          + (credential.isPresent() ? "<redacted>" : "<none>")
          + ']';
    }
  }

  /** Allowed, naming who approved it, or refused with a reason safe to return to the caller. */
  sealed interface Decision {

    /**
     * @param approvedBy who authorised it, as the authority established it from the credential —
     *     recorded on the certificate as its issuer (#474), so it must be real and never copied
     *     from {@link Request#issuedBy()} unless the credential proves that name
     */
    record Allowed(String approvedBy) implements Decision {
      public Allowed {
        Objects.requireNonNull(approvedBy, "approvedBy");
        if (approvedBy.isBlank()) {
          throw new IllegalArgumentException("approvedBy must name who authorised the erasure");
        }
      }

      /**
       * The principal the erasure runs as (#474): the approver, a service acting for the segment's
       * subject. Never the subject itself, which would satisfy the principal-level check on erasure
       * by construction and certify the person whose data went as the one who erased it.
       *
       * @param scope the segment being erased
       */
      public Principal principalFor(MemoryScope scope) {
        Objects.requireNonNull(scope, "scope");
        return new Principal(
            approvedBy,
            PrincipalType.SERVICE,
            scope.tenantId(),
            java.util.Set.of(scope.scopeId()),
            Sensitivity.INTERNAL);
      }
    }

    /**
     * @param reason why not — returned to the caller, so it must not disclose whether the segment
     *     exists, which would make this endpoint an enumeration oracle for tenant names
     */
    record Denied(String reason) implements Decision {
      public Denied {
        Objects.requireNonNull(reason, "reason");
      }
    }
  }

  /** Decides. Must not throw; a throwing authority is treated as a denial by the caller. */
  Decision authorize(Request request);

  /**
   * Who {@link #sharedSecret} certifies an erasure as (#474): the holder of the secret, since that
   * is all the secret proves. Not the request's {@code issuedBy}, which anyone holding the secret
   * could set to any name.
   */
  String SHARED_SECRET_HOLDER = "shared-secret-holder";

  /**
   * The refusal for a request that carries no credential (#474, owner decision B): until credential
   * identity brings per-caller capabilities (S1, #458), holding the erasure credential is the
   * erasure capability, so a caller without one is refused before any authority is asked.
   */
  String CREDENTIAL_REQUIRED = "an erasure credential is required";

  /**
   * Asks {@code authority} about {@code request} the way every erasure path must: refused with
   * {@link #CREDENTIAL_REQUIRED}, without asking, when the request carries no credential (holding
   * one is the erasure capability until S1, #458); and an authority that throws is a denial, never
   * an allowance. The server's erasure routes and the embedded CLI decide through this one method,
   * so the rule cannot differ between them.
   */
  static Decision decide(ErasureAuthority authority, Request request) {
    Objects.requireNonNull(authority, "authority");
    Objects.requireNonNull(request, "request");
    if (authority == DENY_ALL) {
      // Nothing installed: say so, whatever the request carries. Nothing is asked either way.
      return DENY_ALL.authorize(request);
    }
    if (request.credential().filter(value -> !value.isBlank()).isEmpty()) {
      return new Decision.Denied(CREDENTIAL_REQUIRED);
    }
    try {
      var decision = authority.authorize(request);
      return decision == null ? new Decision.Denied(FAILED) : decision;
    } catch (RuntimeException e) {
      // Logged with the stack trace, without the request: its toString withholds the credential
      // anyway, but the authority's own message may carry detail an operator needs.
      System.getLogger(ErasureAuthority.class.getName())
          .log(
              System.Logger.Level.WARNING,
              "erasure authority threw; refusing request " + request.requestId(),
              e);
      return new Decision.Denied(FAILED);
    }
  }

  /** The refusal when the authority threw or answered nothing. */
  String FAILED = "erasure authorisation failed";

  /** The refusal returned when nothing has been configured to allow anything. */
  String UNCONFIGURED = "no erasure authority is configured";

  /**
   * Refuses everything. The default, and what an unconfigured deployment gets.
   *
   * <p>A singleton rather than a fresh lambda per call, so a caller can ask {@code authority ==
   * denyAll()} to find out whether anything was actually installed — wiring code needs that, and
   * probing an authority with a fake request to infer it is both indirect and a lie to whatever is
   * on the other side of the SPI.
   */
  ErasureAuthority DENY_ALL = request -> new Decision.Denied(UNCONFIGURED);

  /** Refuses everything. The default, and what an unconfigured deployment gets. */
  static ErasureAuthority denyAll() {
    return DENY_ALL;
  }

  /**
   * Accepts a shared secret, for single-operator deployments.
   *
   * <p>Honestly labelled: this is the weakest authority that is still worth shipping. It proves
   * possession of a secret and nothing else — not who the operator is, not that anyone approved,
   * not that a request was ever filed. So it approves as {@link #SHARED_SECRET_HOLDER}, never as
   * the name the request typed. A deployment with a real privacy process should implement {@link
   * ErasureAuthority} against it rather than use this. It exists so that "erasure is available"
   * does not depend on writing Java first.
   *
   * <p>Comparison is constant-time, so a wrong secret cannot be recovered by timing the refusals.
   *
   * @param secret the expected credential; blank means this authority refuses everything
   */
  static ErasureAuthority sharedSecret(String secret) {
    var expected = secret == null ? "" : secret;
    if (expected.isBlank()) {
      // Not a lambda that always denies: returning the shared deny-all makes "no secret was set"
      // and "nothing was installed" the same object, so wiring code reports one truth rather than
      // two descriptions of it.
      return DENY_ALL;
    }
    return request -> {
      var offered = request.credential().orElse("");
      if (!constantTimeEquals(expected, offered)) {
        return new Decision.Denied("erasure credential rejected");
      }
      return new Decision.Allowed(SHARED_SECRET_HOLDER);
    };
  }

  /** Compares without leaking the position of the first difference through timing. */
  private static boolean constantTimeEquals(String expected, String offered) {
    var a = expected.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    var b = offered.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    var difference = a.length ^ b.length;
    for (var i = 0; i < a.length; i++) {
      // Index into b modulo its length so the loop count depends on the expected secret only.
      difference |= a[i] ^ (b.length == 0 ? 0 : b[i % b.length]);
    }
    return difference == 0;
  }

  /**
   * The authority on the classpath, or {@link #denyAll()} when there is none.
   *
   * <p>More than one is a configuration error rather than something to combine. Unlike an audit
   * journal, where writing to several sinks is sensible, two authorities would have to be resolved
   * as either "any may allow" or "all must allow", and silently picking one of those is how a
   * deployment ends up with weaker authorisation than it believes it has.
   */
  static ErasureAuthority discover() {
    var found = new ArrayList<ErasureAuthority>();
    ServiceLoader.load(ErasureAuthority.class).forEach(found::add);
    if (found.isEmpty()) {
      return denyAll();
    }
    if (found.size() > 1) {
      throw new IllegalStateException(
          "more than one ErasureAuthority on the classpath ("
              + found.size()
              + "); erasure authorisation must be unambiguous");
    }
    return found.getFirst();
  }
}
