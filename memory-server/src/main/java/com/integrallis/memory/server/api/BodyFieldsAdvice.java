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

import com.integrallis.memory.server.access.IdentityFields;
import com.integrallis.memory.server.access.RequestIdentity;
import com.integrallis.memory.server.api.dto.ApiResponse;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.servlet.mvc.method.annotation.RequestBodyAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Refuses request-body fields a route does not take (#244, #471).
 *
 * <p>Jackson drops a field a record has no component for. A dropped field is a setting that changed
 * nothing, and nothing said so: a search naming {@code scopes} was answered from {@code userId}
 * alone, a confident answer to a question nobody asked (#471). So this reads the JSON's field names
 * before Jackson binds the body, on every route that binds one:
 *
 * <ul>
 *   <li>a record body refuses any field it has no component for, at the top level and inside nested
 *       record components (an {@code attestation}), with a 400 naming the field and the route's
 *       fields;
 *   <li>a {@code Map} body refuses any key its {@link RequestKeys} does not list, or leaves the
 *       check to the handler that {@link RequestKeys#checkedBy()} names;
 *   <li>a record's {@link BodyFields#ignored()} components, bound but not applied, are accepted and
 *       named in the {@value #HEADER} header and appended to the response message;
 *   <li>a route that takes {@code userId} also takes {@code scope}, its partition, and {@code
 *       actingFor}, read here before any of the checks above (#457, {@link IdentityFields}).
 * </ul>
 */
@RestControllerAdvice
public class BodyFieldsAdvice implements RequestBodyAdvice, ResponseBodyAdvice<Object> {

  /** The response header naming the fields a lenient route did not apply. */
  public static final String HEADER = "Memory-Ignored-Fields";

  private static final String ATTRIBUTE = BodyFieldsAdvice.class.getName() + ".ignored";

  private final ObjectMapper json;

  public BodyFieldsAdvice(ObjectMapper json) {
    this.json = json;
  }

  /** A strict body named fields its route does not take. */
  static final class UnknownFieldsException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    UnknownFieldsException(String message) {
      super(message);
    }
  }

  // ---------------------------------------------------------------- request side

  @Override
  public boolean supports(
      MethodParameter parameter,
      Type targetType,
      Class<? extends HttpMessageConverter<?>> converterType) {
    return isRecord(targetType) || keysOf(parameter) != null;
  }

  @Override
  public HttpInputMessage beforeBodyRead(
      HttpInputMessage message,
      MethodParameter parameter,
      Type targetType,
      Class<? extends HttpMessageConverter<?>> converterType)
      throws IOException {
    var read = message.getBody().readAllBytes();
    refuseRepeatedIdentity(read);
    var tree = tree(read);
    var bytes = aliasPartition(parameter, targetType, tree) ? json.writeValueAsBytes(tree) : read;
    if (isRecord(targetType)) {
      var type = (Class<?>) targetType;
      var unknown = new TreeSet<String>();
      unknownIn(type, tree, "", unknown);
      if (!unknown.isEmpty()) {
        throw new UnknownFieldsException(
            "unknown fields "
                + unknown
                + "; this route takes "
                + new TreeSet<>(componentsOf(type)));
      }
      var rule = type.getAnnotation(BodyFields.class);
      if (rule != null && tree != null && tree.isObject()) {
        var ignored =
            Arrays.stream(rule.ignored())
                .filter(name -> tree.has(name))
                .collect(Collectors.toCollection(TreeSet::new));
        if (!ignored.isEmpty()) {
          RequestContextHolder.currentRequestAttributes()
              .setAttribute(ATTRIBUTE, List.copyOf(ignored), RequestAttributes.SCOPE_REQUEST);
        }
      }
    } else {
      var keys = keysOf(parameter);
      if (keys.checkedBy().isEmpty() && tree != null && tree.isObject()) {
        var allowed = Set.of(keys.value());
        var unknown = new TreeSet<String>();
        tree.properties()
            .forEach(
                e -> {
                  if (!allowed.contains(e.getKey())) {
                    unknown.add(e.getKey());
                  }
                });
        if (!unknown.isEmpty()) {
          throw new UnknownFieldsException(
              "unknown fields " + unknown + "; this route takes " + new TreeSet<>(allowed));
        }
      }
    }
    var headers = message.getHeaders();
    return new HttpInputMessage() {
      @Override
      public InputStream getBody() {
        return new ByteArrayInputStream(bytes);
      }

      @Override
      public HttpHeaders getHeaders() {
        return headers;
      }
    };
  }

  /**
   * Reads the partition and acting-for fields of a route that takes {@code userId} (#457, {@link
   * IdentityFields}): {@code scope} is read as {@code userId}, a disagreement between them is a
   * 400, and {@code actingFor} is checked against the credential and kept for the principal. Both
   * are removed from the body, so the route binds the partition as its {@code userId} and sees
   * neither. A route that gives {@code scope} a meaning of its own is left as it is.
   *
   * @return whether {@code tree} was changed and must be re-serialized
   */
  private static boolean aliasPartition(MethodParameter parameter, Type targetType, JsonNode tree) {
    if (!(tree instanceof ObjectNode body) || !takesPartition(parameter, targetType)) {
      return false;
    }
    var changed = false;
    var scope = body.get(IdentityFields.SCOPE);
    if (scope != null && (scope.isString() || scope.isNull())) {
      var userId = body.get(IdentityFields.USER_ID);
      if (userId != null && !userId.isNull() && !userId.isString()) {
        // Not overwritten by the scope (review of #673): a userId that is not a string beside a
        // scope is a request the server cannot read one way.
        throw new IdentityFields.Conflict("userId must be a string, the same value as scope");
      }
      var partition =
          IdentityFields.partition(
              userId != null && userId.isString() ? userId.asString() : null,
              scope.isString() ? scope.asString() : null);
      body.remove(IdentityFields.SCOPE);
      if (partition != null) {
        body.put(IdentityFields.USER_ID, partition);
      }
      changed = true;
    }
    var actingFor = body.get(IdentityFields.ACTING_FOR);
    if (actingFor != null && (actingFor.isString() || actingFor.isNull())) {
      RequestIdentity.current().actingFor(actingFor.isString() ? actingFor.asString() : null);
      body.remove(IdentityFields.ACTING_FOR);
      changed = true;
    }
    return changed;
  }

  /**
   * Whether a route's body takes {@code userId} as the partition: a record with a {@code userId}
   * component, a map whose {@link RequestKeys} list it or whose handler check declares it ({@link
   * RequestKeys#partition()}), in each case without a {@code scope} of its own.
   */
  static boolean takesPartition(MethodParameter parameter, Type targetType) {
    if (isRecord(targetType)) {
      var components = componentsOf((Class<?>) targetType);
      return components.contains(IdentityFields.USER_ID)
          && !components.contains(IdentityFields.SCOPE);
    }
    var keys = keysOf(parameter);
    if (keys == null) {
      return false;
    }
    var listed = Set.of(keys.value());
    if (listed.contains(IdentityFields.SCOPE)) {
      return false;
    }
    return listed.contains(IdentityFields.USER_ID)
        || (!keys.checkedBy().isEmpty() && keys.partition());
  }

  /**
   * Collects the fields of {@code node} that {@code type} has no component for, descending into
   * every component that holds records: a record, a {@code Collection} ({@code List}, {@code Set})
   * or array of records, a {@code Map} with string keys and record values, and an {@code Optional}
   * of a record. Each unknown field is named by its path ({@code attestation.runtim}, {@code
   * items[2].nme}, {@code byName.ana.nme}).
   */
  static void unknownIn(Class<?> type, JsonNode node, String path, Set<String> unknown) {
    if (node == null || !node.isObject()) {
      return;
    }
    var components = new java.util.HashMap<String, RecordComponent>();
    Arrays.stream(type.getRecordComponents()).forEach(c -> components.put(c.getName(), c));
    node.properties()
        .forEach(
            entry -> {
              var component = components.get(entry.getKey());
              if (component == null) {
                unknown.add(path + entry.getKey());
              } else {
                descend(
                    component.getGenericType(), entry.getValue(), path + entry.getKey(), unknown);
              }
            });
  }

  /** Checks {@code value} against the declared {@code type}, where that type holds records. */
  private static void descend(Type type, JsonNode value, String path, Set<String> unknown) {
    if (value == null || value.isNull()) {
      return;
    }
    if (type instanceof Class<?> plain) {
      if (plain.isRecord()) {
        unknownIn(plain, value, path + ".", unknown);
      } else if (plain.isArray() && value.isArray()) {
        var i = 0;
        for (var item : value) {
          descend(plain.getComponentType(), item, path + "[" + i++ + "]", unknown);
        }
      }
      return;
    }
    if (type instanceof java.lang.reflect.GenericArrayType array && value.isArray()) {
      var i = 0;
      for (var item : value) {
        descend(array.getGenericComponentType(), item, path + "[" + i++ + "]", unknown);
      }
      return;
    }
    if (!(type instanceof ParameterizedType generic)
        || !(generic.getRawType() instanceof Class<?> raw)) {
      return;
    }
    var arguments = generic.getActualTypeArguments();
    if (java.util.Collection.class.isAssignableFrom(raw) && value.isArray()) {
      var i = 0;
      for (var item : value) {
        descend(arguments[0], item, path + "[" + i++ + "]", unknown);
      }
    } else if (java.util.Map.class.isAssignableFrom(raw) && value.isObject()) {
      value
          .properties()
          .forEach(e -> descend(arguments[1], e.getValue(), path + "." + e.getKey(), unknown));
    } else if (java.util.Optional.class.equals(raw)) {
      descend(arguments[0], value, path, unknown);
    }
  }

  /**
   * The components, anywhere under a request record, that hold records in a shape {@link
   * #unknownIn} does not descend into (a map keyed by records, a raw container, a wildcard), named
   * by path. {@code UnknownRequestFieldsHttpTest} requires none on any route, so a new body shape
   * cannot quietly accept unknown nested fields.
   */
  public static List<String> uncheckedComponents(Class<?> type) {
    var out = new java.util.ArrayList<String>();
    uncheckedIn(type, type.getSimpleName(), out, new java.util.HashSet<>());
    return List.copyOf(out);
  }

  private static void uncheckedIn(
      Class<?> type, String path, List<String> out, Set<Class<?>> seen) {
    if (!seen.add(type)) {
      return;
    }
    for (var component : type.getRecordComponents()) {
      uncheckedType(component.getGenericType(), path + "." + component.getName(), out, seen);
    }
  }

  private static void uncheckedType(Type type, String path, List<String> out, Set<Class<?>> seen) {
    if (type instanceof Class<?> plain) {
      if (plain.isRecord()) {
        uncheckedIn(plain, path, out, seen);
      } else if (plain.isArray()) {
        uncheckedType(plain.getComponentType(), path + "[]", out, seen);
      } else if (java.util.Collection.class.isAssignableFrom(plain)
          || java.util.Map.class.isAssignableFrom(plain)
          || java.util.Optional.class.equals(plain)) {
        out.add(path + " (raw " + plain.getSimpleName() + ")");
      }
      return;
    }
    if (type instanceof java.lang.reflect.GenericArrayType array) {
      uncheckedType(array.getGenericComponentType(), path + "[]", out, seen);
      return;
    }
    if (type instanceof ParameterizedType generic && generic.getRawType() instanceof Class<?> raw) {
      var arguments = generic.getActualTypeArguments();
      if (java.util.Collection.class.isAssignableFrom(raw)
          || java.util.Optional.class.equals(raw)) {
        uncheckedType(arguments[0], path + "[]", out, seen);
      } else if (java.util.Map.class.isAssignableFrom(raw)) {
        if (holdsRecord(arguments[0])) {
          out.add(path + " (map keyed by a record)");
        }
        uncheckedType(arguments[1], path + "{}", out, seen);
      }
      return;
    }
    if (holdsRecord(type)) {
      out.add(path + " (" + type.getTypeName() + ")");
    }
  }

  private static boolean holdsRecord(Type type) {
    return type instanceof Class<?> plain
        ? plain.isRecord()
        : type instanceof java.lang.reflect.WildcardType
            || type instanceof java.lang.reflect.TypeVariable;
  }

  @Override
  public Object afterBodyRead(
      Object body,
      HttpInputMessage message,
      MethodParameter parameter,
      Type targetType,
      Class<? extends HttpMessageConverter<?>> converterType) {
    return body;
  }

  @Override
  public Object handleEmptyBody(
      Object body,
      HttpInputMessage message,
      MethodParameter parameter,
      Type targetType,
      Class<? extends HttpMessageConverter<?>> converterType) {
    return body;
  }

  @ExceptionHandler(UnknownFieldsException.class)
  public ResponseEntity<ApiResponse<Void>> unknownFields(UnknownFieldsException e) {
    return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(ApiResponse.error(e.getMessage()));
  }

  // ---------------------------------------------------------------- response side

  @Override
  public boolean supports(
      MethodParameter returnType, Class<? extends HttpMessageConverter<?>> converterType) {
    return true;
  }

  @Override
  public Object beforeBodyWrite(
      Object body,
      MethodParameter returnType,
      MediaType contentType,
      Class<? extends HttpMessageConverter<?>> converterType,
      ServerHttpRequest request,
      ServerHttpResponse response) {
    if (!(request instanceof ServletServerHttpRequest servlet)
        || !(servlet.getServletRequest().getAttribute(ATTRIBUTE) instanceof List<?> ignored)
        || ignored.isEmpty()) {
      return body;
    }
    var names = ignored.stream().map(String::valueOf).collect(Collectors.joining(","));
    response.getHeaders().set(HEADER, names);
    if (body instanceof ApiResponse<?> api && api.success()) {
      var note = "ignored fields: [" + names + "]";
      return new ApiResponse<>(
          true,
          api.data(),
          api.message() == null ? note : api.message() + "; " + note,
          api.error(),
          api.timestamp());
    }
    return body;
  }

  // ----------------------------------------------------------------

  private static boolean isRecord(Type targetType) {
    return targetType instanceof Class<?> type && type.isRecord();
  }

  private static RequestKeys keysOf(MethodParameter parameter) {
    return parameter.getParameterAnnotation(RequestKeys.class);
  }

  private static Set<String> componentsOf(Class<?> type) {
    var components = type.getRecordComponents();
    if (components == null) {
      return Set.of();
    }
    return Arrays.stream(components)
        .map(RecordComponent::getName)
        .collect(Collectors.toUnmodifiableSet());
  }

  /**
   * Refuses a body that names {@code userId}, {@code scope} or {@code actingFor} more than once at
   * its top level (#681). The tree keeps the last value of a repeated key, so {@code
   * {"scope":"ch-general","scope":"alice"}} was checked and stored as alice while a reader of the
   * body may take the first. Every body this advice reads is checked, whatever its route takes. A
   * body that is not JSON is left to binding, which reports it.
   */
  private void refuseRepeatedIdentity(byte[] bytes) {
    try (var parser = json.createParser(bytes)) {
      if (parser.nextToken() != JsonToken.START_OBJECT) {
        return;
      }
      var seen = new java.util.HashSet<String>();
      while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
        var name = parser.currentName();
        if (IdentityFields.SINGLE.contains(name) && !seen.add(name)) {
          throw IdentityFields.repeated(name);
        }
        parser.nextToken();
        parser.skipChildren();
      }
    } catch (JacksonException malformed) {
      // Not JSON: binding refuses it with its own message.
    }
  }

  /** The body as a tree; null when it is not JSON (binding reports that). */
  private JsonNode tree(byte[] bytes) {
    try {
      return json.readTree(bytes);
    } catch (JacksonException malformed) {
      return null;
    }
  }
}
