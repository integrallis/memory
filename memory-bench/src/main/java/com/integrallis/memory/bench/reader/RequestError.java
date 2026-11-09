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
package com.integrallis.memory.bench.reader;

import java.io.Serial;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A request the local reader refuses, with the HTTP status and the OpenAI-shaped error body it is
 * answered with: {@code {"error": {"message", "type", "param", "code"}}}.
 */
public final class RequestError extends Exception {

  @Serial private static final long serialVersionUID = 1L;

  /** The HTTP status. */
  private final int status;

  /** The OpenAI error type. */
  private final String type;

  /** The request field at fault, or {@code null}. */
  private final String param;

  /** The machine-readable code, or {@code null}. */
  private final String code;

  /**
   * A refusal.
   *
   * @param status the HTTP status
   * @param type the error type ({@code invalid_request_error}, {@code server_error})
   * @param param the request field at fault, or {@code null}
   * @param code a machine-readable code, or {@code null}
   * @param message what was wrong, in words
   */
  public RequestError(int status, String type, String param, String code, String message) {
    super(message);
    this.status = status;
    this.type = type;
    this.param = param;
    this.code = code;
  }

  /**
   * A 400 for a field the request may not carry or carried wrongly.
   *
   * @param param the field
   * @param message what was wrong
   * @return the refusal
   */
  public static RequestError invalid(String param, String message) {
    return new RequestError(400, "invalid_request_error", param, null, message);
  }

  /**
   * A 400 for a field this server does not implement. It is refused, never ignored: a reader that
   * silently drops a setting measures a different configuration under the requested one's name.
   *
   * @param param the field
   * @return the refusal
   */
  public static RequestError unsupported(String param) {
    return new RequestError(
        400,
        "invalid_request_error",
        param,
        "unsupported_parameter",
        "'"
            + param
            + "' is not supported by the local reader; it is refused rather than ignored, so a"
            + " run cannot record a setting that did not apply. Supported: "
            + String.join(", ", ChatRequest.FIELDS));
  }

  /**
   * The HTTP status.
   *
   * @return the status
   */
  public int status() {
    return status;
  }

  /**
   * The body the server answers with.
   *
   * @return {@code {"error": {...}}}
   */
  public Map<String, Object> body() {
    var error = new LinkedHashMap<String, Object>();
    error.put("message", getMessage());
    error.put("type", type);
    error.put("param", param);
    error.put("code", code);
    return Map.of("error", error);
  }
}
