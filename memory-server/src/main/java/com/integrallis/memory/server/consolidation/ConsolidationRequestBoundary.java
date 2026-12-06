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
package com.integrallis.memory.server.consolidation;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;

/**
 * Where a request's consolidation work runs (#561): after the handler, never inside an engine write
 * the handler made. The filter makes the request thread defer the tier work the engine's admissions
 * queue ({@link ConsolidationService#deferring}); the advice runs it once the handler has returned
 * and before the response body is written, so a client reading right after its write sees the tier
 * up to date, as it did when the controllers called the tier themselves. A response without a body
 * runs it as the filter finishes. Nothing is deferred while consolidation is off.
 */
public final class ConsolidationRequestBoundary {

  private ConsolidationRequestBoundary() {}

  /**
   * Defers the request thread's tier work for the whole request, and runs what is left at its end.
   */
  @Component
  public static class Filter extends OncePerRequestFilter {

    private final ConsolidationService consolidation;

    public Filter(ConsolidationService consolidation) {
      this.consolidation = consolidation;
    }

    @Override
    protected void doFilterInternal(
        HttpServletRequest request, HttpServletResponse response, FilterChain chain)
        throws ServletException, IOException {
      if (!consolidation.enabled()) {
        chain.doFilter(request, response);
        return;
      }
      consolidation.deferring();
      try {
        chain.doFilter(request, response);
      } finally {
        consolidation.stopDeferring();
      }
    }
  }

  /** Runs the request's queued tier work after the handler returned, before its body is written. */
  @RestControllerAdvice
  public static class BeforeBody implements ResponseBodyAdvice<Object> {

    private final ConsolidationService consolidation;

    public BeforeBody(ConsolidationService consolidation) {
      this.consolidation = consolidation;
    }

    @Override
    public boolean supports(
        MethodParameter returnType, Class<? extends HttpMessageConverter<?>> converterType) {
      return consolidation.enabled();
    }

    @Override
    public Object beforeBodyWrite(
        Object body,
        MethodParameter returnType,
        MediaType selectedContentType,
        Class<? extends HttpMessageConverter<?>> selectedConverterType,
        ServerHttpRequest request,
        ServerHttpResponse response) {
      consolidation.drain();
      return body;
    }
  }
}
