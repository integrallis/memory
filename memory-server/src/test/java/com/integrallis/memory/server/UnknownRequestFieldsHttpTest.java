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
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.ObjectMapper;

/**
 * A request field the server does not take is refused with a 400 naming it, never dropped: #244 for
 * the destructive and admin routes, extended to every route that binds a JSON body by #471, after a
 * search naming {@code scopes} was answered from {@code userId} alone.
 *
 * <ul>
 *   <li>Every record body (store, search, update, sessions, tasks, erasure, verify, import) refuses
 *       a field it has no component for, nested records included.
 *   <li>Every map body declares its keys ({@code RequestKeys}) or names the handler check that
 *       refuses unknown keys; {@link #everyRouteThatBindsABodyChecksItsFields} fails on a new route
 *       that does neither.
 *   <li>Search fields that are bound for the reference harnesses but not applied are still accepted
 *       and named in a {@code Memory-Ignored-Fields} header and in the message.
 * </ul>
 */
@SpringBootTest(
    properties = {
      "memory.server.erasure.enabled=true",
      "memory.server.erasure.shared-secret=correct-horse",
      "memory.server.events.enabled=true",
      "memory.server.facts.enabled=false"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class UnknownRequestFieldsHttpTest {

  @TestConfiguration
  static class Toys {
    @Bean
    Embedder embedder() {
      return new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[8];
          vector[Math.floorMod(text.hashCode(), 8)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 8;
        }
      };
    }
  }

  @Autowired private MockMvc mvc;
  private final ObjectMapper json = new ObjectMapper();

  private ResultActions send(String path, Map<String, ?> body) throws Exception {
    return mvc.perform(
        post(path).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
  }

  @Test
  void anErasureWithAFieldItDoesNotKnowIsRefused() throws Exception {
    mvc.perform(
            post("/api/v1/admin/erasure")
                .header("X-Erasure-Credential", "correct-horse")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    """
                    {"tenantId":"default","subjectId":"uf-a","requestId":"DSAR-1",\
                    "issuedBy":"dpo@acme","confirmSegment":"default/uf-a","dryRun":true,\
                    "dry_run":true}"""))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error", containsString("dry_run")));
  }

  @Test
  void aVerificationWithAFieldItDoesNotKnowIsRefused() throws Exception {
    send(
            "/api/v1/audit/verify",
            Map.of(
                "tenantId", "default",
                "subjectId", "uf-v",
                "memoryId", "mem-1",
                "by", "auditor",
                "at", "2026-11-04T00:00:00Z",
                "conferred", "CORROBORATED",
                "confered", "AUTHORITATIVE"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error", containsString("confered")));
  }

  @Test
  void anEventWithAFieldItDoesNotKnowIsRefused() throws Exception {
    send(
            "/api/v1/events",
            Map.of(
                "userId", "uf-e",
                "source", "hr",
                "subject", "uf-e",
                "predicate", "employer",
                "reason", "SUPERSEDED",
                "authority", "HUMAN",
                "objectPattern", "Acme"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error", containsString("objectPattern")));
  }

  @Test
  void aSearchNamesTheBoundFieldsItDoesNotApply() throws Exception {
    send(
            "/api/v1/memories/search",
            Map.of(
                "userId",
                "uf-s",
                "query",
                "tea",
                "mode",
                "TEXT",
                "textWeight",
                0.3,
                "enableReranking",
                true))
        .andExpect(status().isOk())
        .andExpect(header().string("Memory-Ignored-Fields", containsString("mode")))
        .andExpect(header().string("Memory-Ignored-Fields", containsString("textWeight")))
        .andExpect(header().string("Memory-Ignored-Fields", containsString("enableReranking")))
        .andExpect(jsonPath("$.message", containsString("mode")));
  }

  @Test
  void aSearchWithAFieldItDoesNotKnowIsRefused() throws Exception {
    // #476 supports "scopes"; a misspelled field must still be refused rather than ignored.
    send(
            "/api/v1/memories/search",
            Map.of("userId", "uf-s", "query", "tea", "scopez", List.of("a")))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error", containsString("scopez")));
    send("/api/v1/memories/search", Map.of("userId", "uf-s", "query", "tea", "limitt", 3))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error", containsString("limitt")));
  }

  @Test
  void aStoreWithAFieldItDoesNotKnowIsRefusedAndStoresNothing() throws Exception {
    send(
            "/api/v1/memories",
            Map.of(
                "userId", "uf-t",
                "memoryType", "semantic",
                "text", "Uf likes oolong.",
                "authority", "HUMAN",
                "tags", List.of("drinks")))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error", containsString("tags")));
    send("/api/v1/memories/search", Map.of("userId", "uf-t", "query", "oolong"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.length()").value(0));
  }

  @Test
  void aNestedRecordWithAFieldItDoesNotKnowIsRefused() throws Exception {
    send(
            "/api/v1/memories",
            Map.of(
                "userId", "uf-n",
                "memoryType", "semantic",
                "text", "The total is 42.",
                "authority", "HUMAN",
                "attestation", Map.of("computation", "sum", "runtim", "python")))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error", containsString("attestation.runtim")));
  }

  @Test
  void everyMapRouteRefusesAKeyItDoesNotTake() throws Exception {
    var routes =
        Map.of(
            "/api/v1/memories/consolidate", Map.of("userId", "uf-m", "namespce", "x"),
            "/api/v1/memories/trunks", Map.of("userId", "uf-m", "namespce", "x"),
            "/api/v1/memories/maintenance", Map.of("userId", "uf-m", "dedupe", true),
            "/api/v1/memories/walk", Map.of("userId", "uf-m", "query", "q", "hops", 2),
            "/api/v1/attachments",
                Map.of("userId", "uf-m", "scope", "uf-m", "mode", "READ_ONLY", "readOnly", true),
            "/api/v1/review/r1/resolve",
                Map.of("userId", "uf-m", "action", "ACCEPT", "authority", "HUMAN", "why", "x"));
    for (var route : routes.entrySet()) {
      var unknown =
          route.getValue().keySet().stream()
              .filter(k -> List.of("namespce", "dedupe", "hops", "readOnly", "why").contains(k))
              .findFirst()
              .orElseThrow();
      send(route.getKey(), route.getValue())
          .andExpect(status().isBadRequest())
          .andExpect(jsonPath("$.error", containsString(unknown)));
    }
  }

  @Test
  void aToolCallWithAnArgumentTheToolDoesNotDeclareIsRefused() throws Exception {
    send(
            "/api/v1/memories/tools/memory_search",
            Map.of("userId", "uf-tool", "query", "tea", "limit", 3, "scopes", "all"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error", containsString("scopes")));
  }

  @Test
  void aQueryParameterTheRouteDoesNotTakeIsRefused() throws Exception {
    // A misspelt agentId once read as the user: the same silent drop as an unknown body field.
    mvc.perform(
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(
                    "/api/v1/records")
                .param("userId", "uf-q")
                .param("agentid", "helper"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error", containsString("agentid")));
    mvc.perform(
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(
                    "/api/v1/records")
                .param("userId", "uf-q")
                .param("agentId", "helper"))
        .andExpect(status().isOk());
  }

  @Test
  void aSearchFilterTheServerDoesNotApplyIsRefusedWhenSetAwayFromItsDefault() throws Exception {
    // includeRaptorSummaries / includeRaptorLeaves read as filters; RAPTOR does not exist here, so
    // asking to exclude them (false) would be silently ignored. The harness's own value (true, the
    // reference default) is accepted and reported as not applied.
    send(
            "/api/v1/memories/search",
            Map.of("userId", "uf-r", "query", "tea", "includeRaptorSummaries", false))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error", containsString("includeRaptorSummaries")));
    send(
            "/api/v1/memories/search",
            Map.of("userId", "uf-r", "query", "tea", "includeRaptorLeaves", false))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error", containsString("includeRaptorLeaves")));
    send(
            "/api/v1/memories/search",
            Map.of(
                "userId",
                "uf-r",
                "query",
                "tea",
                "includeRaptorSummaries",
                true,
                "includeRaptorLeaves",
                true))
        .andExpect(status().isOk())
        .andExpect(header().string("Memory-Ignored-Fields", containsString("includeRaptorLeaves")));
  }

  @Autowired
  @org.springframework.beans.factory.annotation.Qualifier("requestMappingHandlerMapping")
  private org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping
      handlers;

  /** By reflection, so this test also compiles (and fails) against a build without the check. */
  @SuppressWarnings("unchecked")
  private static List<String> uncheckedComponents(Class<?> type) {
    try {
      return (List<String>)
          com.integrallis.memory.server.api.BodyFieldsAdvice.class
              .getMethod("uncheckedComponents", Class.class)
              .invoke(null, type);
    } catch (ReflectiveOperationException e) {
      throw new AssertionError("BodyFieldsAdvice.uncheckedComponents is missing", e);
    }
  }

  @Test
  void everyRouteThatBindsABodyChecksItsFields() {
    var unchecked = new java.util.ArrayList<String>();
    handlers
        .getHandlerMethods()
        .forEach(
            (mapping, method) -> {
              for (var parameter : method.getMethodParameters()) {
                if (!parameter.hasParameterAnnotation(
                    org.springframework.web.bind.annotation.RequestBody.class)) {
                  continue;
                }
                var type = parameter.getParameterType();
                // By name, so this test also runs (and fails) against a build without the type.
                var declaresKeys =
                    java.util.Arrays.stream(parameter.getParameterAnnotations())
                        .anyMatch(
                            a ->
                                a.annotationType()
                                    .getName()
                                    .equals("com.integrallis.memory.server.api.RequestKeys"));
                if (type.isRecord()) {
                  // Every nested record must sit in a shape the check descends into.
                  uncheckedComponents(type)
                      .forEach(path -> unchecked.add(mapping + " -> nested " + path));
                  continue;
                }
                if (declaresKeys) {
                  continue;
                }
                unchecked.add(mapping + " -> " + method + " binds " + type.getSimpleName());
              }
            });
    assertThat(unchecked)
        .as("a body that is neither a record nor a map declaring its keys accepts anything")
        .isEmpty();
  }

  @Test
  void aSearchNamingOnlyFieldsItAppliesCarriesNoHeader() throws Exception {
    send("/api/v1/memories/search", Map.of("userId", "uf-s2", "query", "tea", "limit", 3))
        .andExpect(status().isOk())
        .andExpect(header().doesNotExist("Memory-Ignored-Fields"));
  }
}
