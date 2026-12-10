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
package com.integrallis.memory.server;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import java.io.IOException;
import java.io.PrintWriter;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * A session is reachable the moment its id reaches the client. The transport flushes the {@code
 * initialize} answer, {@code Mcp-Session-Id} included, before the servlet returns, and a client
 * sends its next request ({@code notifications/initialized}, or the GET stream) at once: a session
 * registered only after the servlet returns answered that request 404, and the SDK client then
 * dropped its session. That race failed {@code McpHttpEndpointTest} and {@code
 * PartitionMembershipHttpTest} intermittently on CI (main red after #690).
 *
 * <p>Deterministic: a filter in front of the endpoint sends the client's next request from inside
 * the transport's flush of the {@code initialize} answer, so it always lands in that window.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class McpHttpSessionHandoffTest {

  private static final String ENDPOINT = "/api/v1/mcp";
  private static final String TOKEN = "mcp-handoff-test-token-0123456789abcdef";
  private static final HttpClient HTTP =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
  private static final String INITIALIZE =
      "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":"
          + "{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{},"
          + "\"clientInfo\":{\"name\":\"raw\",\"version\":\"1\"}}}";
  private static final String INITIALIZED =
      "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}";

  @TempDir static Path temp;

  private ConfigurableApplicationContext app;

  @BeforeAll
  void start() {
    app =
        new SpringApplicationBuilder(
                MemoryServerApplication.class,
                StructuredServerIntegrationTest.DeterministicInference.class,
                FollowUpDuringFlush.class)
            .profiles("test")
            .run(
                "--server.port=0",
                "--memory.server.index=brute",
                "--memory.server.token=" + TOKEN,
                "--memory.server.data-dir=" + temp.resolve("data"),
                "--memory.server.mcp.enabled=true");
  }

  @AfterAll
  void stop() {
    if (app != null) {
      app.close();
    }
  }

  @Test
  void theClientsNextRequestReachesTheSessionWhileTheInitializeIsStillReturning() throws Exception {
    var followUp = app.getBean(FollowUpDuringFlush.class);
    followUp.port = ((WebServerApplicationContext) app).getWebServer().getPort();

    var initialized =
        HTTP.send(
            request(followUp.port, null)
                .POST(HttpRequest.BodyPublishers.ofString(INITIALIZE))
                .build(),
            HttpResponse.BodyHandlers.ofString());

    assertThat(initialized.statusCode()).as(initialized.body()).isEqualTo(200);
    assertThat(followUp.fired).as("the follow-up was sent inside the flush").isTrue();
    // The transport accepts a notification with 202; an unregistered session answered 404.
    assertThat(followUp.status.get()).isEqualTo(202);
  }

  private static HttpRequest.Builder request(int port, String session) {
    var builder =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + ENDPOINT + "?userId=alice"))
            .timeout(Duration.ofSeconds(30))
            .header("Authorization", "Bearer " + TOKEN)
            .header("Content-Type", "application/json")
            .header("Accept", "application/json, text/event-stream");
    if (session != null) {
      builder.header("mcp-session-id", session);
    }
    return builder;
  }

  /**
   * Sends {@code notifications/initialized} on the session an {@code initialize} opens, from inside
   * the transport's flush of that answer, once.
   */
  @Configuration(proxyBeanMethods = false)
  static class FollowUpDuringFlush {
    volatile int port;
    final AtomicBoolean fired = new AtomicBoolean();
    final AtomicInteger status = new AtomicInteger();

    @Bean
    FilterRegistrationBean<Filter> followUpDuringFlush() {
      Filter filter =
          (request, response, chain) -> {
            var http = (HttpServletRequest) request;
            if (http.getHeader("mcp-session-id") != null || !"POST".equals(http.getMethod())) {
              chain.doFilter(request, response);
              return;
            }
            chain.doFilter(request, new Flushing((HttpServletResponse) response, this));
          };
      var registration = new FilterRegistrationBean<>(filter);
      registration.addUrlPatterns(ENDPOINT);
      return registration;
    }

    void send(String session) {
      if (!fired.compareAndSet(false, true)) {
        return;
      }
      try {
        status.set(
            HTTP.send(
                    request(port, session)
                        .POST(HttpRequest.BodyPublishers.ofString(INITIALIZED))
                        .build(),
                    HttpResponse.BodyHandlers.ofString())
                .statusCode());
      } catch (IOException e) {
        throw new IllegalStateException(e);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException(e);
      }
    }
  }

  /** A response whose writer, once flushed with a session id set, sends the follow-up. */
  private static final class Flushing extends HttpServletResponseWrapper {
    private final FollowUpDuringFlush followUp;
    private String session;
    private PrintWriter writer;

    Flushing(HttpServletResponse response, FollowUpDuringFlush followUp) {
      super(response);
      this.followUp = followUp;
    }

    @Override
    public void setHeader(String name, String value) {
      if ("mcp-session-id".equalsIgnoreCase(name)) {
        session = value;
      }
      super.setHeader(name, value);
    }

    @Override
    public void addHeader(String name, String value) {
      if ("mcp-session-id".equalsIgnoreCase(name)) {
        session = value;
      }
      super.addHeader(name, value);
    }

    @Override
    public PrintWriter getWriter() throws IOException {
      if (writer == null) {
        writer =
            new PrintWriter(super.getWriter()) {
              @Override
              public void flush() {
                super.flush();
                if (session != null) {
                  followUp.send(session);
                }
              }
            };
      }
      return writer;
    }
  }
}
