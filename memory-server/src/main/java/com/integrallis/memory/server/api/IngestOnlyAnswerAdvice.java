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

import com.integrallis.memory.server.access.RequestIdentity;
import com.integrallis.memory.server.api.dto.ApiResponse;
import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;

/**
 * The answer to a request that only a service's {@code ingest} capability admitted (#459 S3): its
 * caller is not a member of the partition it wrote to, so a successful answer carries nothing of
 * that partition. Not the stored record, which an exact duplicate would answer with the incumbent,
 * nor a session's transcript, which a turn's answer otherwise lists in full, nor any header the
 * route set (the admission decision among them): only that the write was accepted, the same answer
 * whatever the partition already held. A refusal keeps its status and carries {@link #REFUSED} for
 * its body (#698): the claim limit's 409 named the record it refused, and a refusal raised later
 * would name what it found.
 */
@RestControllerAdvice
public class IngestOnlyAnswerAdvice implements ResponseBodyAdvice<Object> {

  /** What an ingest-only write is told. */
  static final String ACCEPTED =
      "accepted for ingestion; nothing of the partition is returned to a credential that is not a"
          + " member of it";

  /** What an ingest-only request is told when it is refused, whatever refused it (#698). */
  static final String REFUSED =
      "refused; nothing of the partition is returned to a credential that is not a member of it";

  @Override
  public boolean supports(
      MethodParameter returnType, Class<? extends HttpMessageConverter<?>> converterType) {
    return true;
  }

  @Override
  public Object beforeBodyWrite(
      Object body,
      MethodParameter returnType,
      MediaType selectedContentType,
      Class<? extends HttpMessageConverter<?>> selectedConverterType,
      ServerHttpRequest request,
      ServerHttpResponse response) {
    if (body instanceof ApiResponse<?> answer && RequestIdentity.admittedOnlyByIngest()) {
      // The headers too: the admission decision (Memory-Decision), an ETag or a Location would
      // tell the caller what the partition already held, an exact duplicate confirming a guess.
      // Every header the route set goes, whatever it is, so a header added later cannot leak.
      var headers = response.getHeaders();
      for (var name : java.util.List.copyOf(headers.headerNames())) {
        if (!org.springframework.http.HttpHeaders.CONTENT_TYPE.equalsIgnoreCase(name)) {
          headers.remove(name);
        }
      }
      return answer.success() ? ApiResponse.success(null, ACCEPTED) : ApiResponse.error(REFUSED);
    }
    return body;
  }
}
