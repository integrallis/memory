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
import tools.jackson.databind.ObjectMapper;

/**
 * Enforces {@link BodyFields} on request bodies (#244, option C).
 *
 * <p>Jackson drops a field a record has no component for, which is its default and the server's. A
 * dropped field is a setting that changed nothing, and nothing said so. For a body type marked
 * {@link BodyFields}, this reads the JSON's field names before Jackson binds it. A strict type
 * refuses an unknown field with a 400 that names it. A lenient type records unknown fields and
 * bound-but-ignored ones, and the response carries them in the {@value #HEADER} header and appends
 * them to its message.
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
    return marked(targetType) != null;
  }

  @Override
  public HttpInputMessage beforeBodyRead(
      HttpInputMessage message,
      MethodParameter parameter,
      Type targetType,
      Class<? extends HttpMessageConverter<?>> converterType)
      throws IOException {
    var bytes = message.getBody().readAllBytes();
    var type = (Class<?>) targetType;
    var rule = marked(targetType);
    var named = fieldNames(bytes);
    var components = componentsOf(type);
    var unknown = new TreeSet<>(named);
    unknown.removeAll(components);
    if (rule.strict()) {
      if (!unknown.isEmpty()) {
        throw new UnknownFieldsException(
            "unknown fields " + unknown + "; this route takes " + new TreeSet<>(components));
      }
    } else {
      var ignored = new TreeSet<>(unknown);
      Arrays.stream(rule.ignored()).filter(named::contains).forEach(ignored::add);
      if (!ignored.isEmpty()) {
        RequestContextHolder.currentRequestAttributes()
            .setAttribute(ATTRIBUTE, List.copyOf(ignored), RequestAttributes.SCOPE_REQUEST);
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

  private static BodyFields marked(Type targetType) {
    return targetType instanceof Class<?> type ? type.getAnnotation(BodyFields.class) : null;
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

  /** The body's top-level field names; none when it is not a JSON object (binding reports that). */
  private Set<String> fieldNames(byte[] bytes) {
    try {
      var tree = json.readTree(bytes);
      if (tree == null || !tree.isObject()) {
        return Set.of();
      }
      return tree.properties().stream()
          .map(java.util.Map.Entry::getKey)
          .collect(Collectors.toUnmodifiableSet());
    } catch (JacksonException malformed) {
      return Set.of();
    }
  }
}
