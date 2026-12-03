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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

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
 *       named in the {@value #HEADER} header and appended to the response message.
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
    var bytes = message.getBody().readAllBytes();
    var tree = tree(bytes);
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
   * Collects the fields of {@code node} that {@code type} has no component for, descending into
   * components that are themselves records (and lists of them), each named by its path.
   */
  private static void unknownIn(Class<?> type, JsonNode node, String path, Set<String> unknown) {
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
              } else if (component.getType().isRecord()) {
                unknownIn(
                    component.getType(), entry.getValue(), path + entry.getKey() + ".", unknown);
              } else if (List.class.isAssignableFrom(component.getType())
                  && component.getGenericType() instanceof ParameterizedType list
                  && list.getActualTypeArguments()[0] instanceof Class<?> element
                  && element.isRecord()
                  && entry.getValue().isArray()) {
                var i = 0;
                for (var item : entry.getValue()) {
                  unknownIn(element, item, path + entry.getKey() + "[" + i++ + "].", unknown);
                }
              }
            });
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

  /** The body as a tree; null when it is not JSON (binding reports that). */
  private JsonNode tree(byte[] bytes) {
    try {
      return json.readTree(bytes);
    } catch (JacksonException malformed) {
      return null;
    }
  }
}
