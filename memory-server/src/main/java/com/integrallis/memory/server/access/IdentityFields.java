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

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * The partition and acting-for fields every route that names a partition takes (#457, slice S2 of
 * docs/proposals/credential-identity.md, sections 4.3 and 5).
 *
 * <ul>
 *   <li>{@code scope} names the partition (the segment's scope id). {@code userId}, which every
 *       route took before, stays as its alias; a request naming both with different values is a 400
 *       ({@link Conflict}).
 *   <li>{@code actingFor} names the user a service credential acts for. It is checked against the
 *       credential when it is read ({@link RequestIdentity#actingFor}) and carried on the principal
 *       as {@code onBehalfOf}.
 * </ul>
 *
 * <p>A route takes these wherever it takes {@code userId} as a request field (a body record
 * component, a {@code RequestKeys} key, a handler-checked body that declares it, or a query
 * parameter), unless that route gives {@code scope} a meaning of its own (attachments, where {@code
 * userId} is the attached principal and {@code scope} the partition). The body side is read by
 * {@code BodyFieldsAdvice} and the query side by {@code QueryParametersGate}, the two places every
 * request field already passes through, so a new route takes them without opting in.
 */
public final class IdentityFields {

  /** The partition field. */
  public static final String SCOPE = "scope";

  /** The partition field's alias, the one field routes took before S2. */
  public static final String USER_ID = "userId";

  /** The user a service credential acts for. */
  public static final String ACTING_FOR = "actingFor";

  /** The fields a route that takes {@link #USER_ID} also takes. */
  public static final Set<String> ALIASES = Set.of(SCOPE, ACTING_FOR);

  /**
   * The identity fields a request may name at most once, as a parameter or a body key, in the order
   * they are checked: a list, so a request repeating two of them is told the same one every run.
   */
  public static final java.util.List<String> SINGLE = java.util.List.of(USER_ID, SCOPE, ACTING_FOR);

  /**
   * The request attribute {@link #aliasingQuery} sets when it read a {@code scope} query parameter
   * as {@code userId}, so a route that takes neither is told about the field that was sent.
   */
  public static final String QUERY_USER_ID_FROM_SCOPE =
      IdentityFields.class.getName() + ".queryUserIdFromScope";

  /** The request attribute the checked {@code actingFor} travels under. */
  static final String ACTING_FOR_ATTRIBUTE = IdentityFields.class.getName() + ".actingFor";

  private IdentityFields() {}

  /** A request named {@code userId} and {@code scope} with different values: a 400. */
  public static final class Conflict extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public Conflict(String message) {
      super(message);
    }
  }

  /**
   * The partition a request names through {@code userId}, {@code scope} or both.
   *
   * @return the one named, or null when neither is (blank counts as absent)
   * @throws Conflict when both are named with different values
   */
  public static String partition(String userId, String scope) {
    var user = blankToNull(userId);
    var named = blankToNull(scope);
    if (user != null && named != null && !user.equals(named)) {
      throw new Conflict(
          "userId and scope name different partitions; userId is an alias of scope, send one of"
              + " them or the same value in both");
    }
    return named != null ? named : user;
  }

  /**
   * The request as a route that takes {@code userId} as a query parameter reads it: {@code scope}
   * alone is read as {@code userId}, so the route's binding of {@code userId} sees the partition
   * either names. Everything else is the request unchanged; {@code QueryParametersGate} refuses a
   * disagreement and a route that takes neither.
   */
  public static HttpServletRequest aliasingQuery(HttpServletRequest request) {
    var scope = request.getParameterValues(SCOPE);
    if (scope == null || request.getParameterValues(USER_ID) != null) {
      return request;
    }
    var parameters = new LinkedHashMap<String, String[]>(request.getParameterMap());
    parameters.put(USER_ID, scope);
    var view = Collections.unmodifiableMap(parameters);
    request.setAttribute(QUERY_USER_ID_FROM_SCOPE, Boolean.TRUE);
    return new HttpServletRequestWrapper(request) {
      @Override
      public String getParameter(String name) {
        var values = view.get(name);
        return values == null || values.length == 0 ? null : values[0];
      }

      @Override
      public String[] getParameterValues(String name) {
        var values = view.get(name);
        return values == null ? null : values.clone();
      }

      @Override
      public Map<String, String[]> getParameterMap() {
        return view;
      }

      @Override
      public Enumeration<String> getParameterNames() {
        return Collections.enumeration(view.keySet());
      }
    };
  }

  /**
   * Refuses a request that repeats {@code userId}, {@code scope} or {@code actingFor} as a
   * parameter: a binding reads only the first value, so a second would be dropped unread. The
   * refusal names the field the request repeated (#681): a {@code userId} {@link #aliasingQuery}
   * read from a {@code scope} is reported as that {@code scope}.
   *
   * @throws Conflict for a repeated one
   */
  public static void requireSingle(HttpServletRequest request) {
    var fromScope = request.getAttribute(QUERY_USER_ID_FROM_SCOPE) != null;
    for (var name : SINGLE) {
      if (fromScope && name.equals(USER_ID)) {
        continue;
      }
      var values = request.getParameterValues(name);
      if (values != null && values.length > 1) {
        throw repeated(name);
      }
    }
  }

  /** The refusal of a request that names {@code name} more than once. */
  public static Conflict repeated(String name) {
    return new Conflict(name + " is named more than once; name it once");
  }

  private static String blankToNull(String value) {
    return value == null || value.isBlank() ? null : value;
  }
}
