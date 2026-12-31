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

import com.integrallis.memory.api.inference.Embedder;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * #840, over real HTTP on a durable data directory. Repeated {@code POST /trunks} over unchanged
 * claims must not grow the segment: a rebuild keeps a current trunk whose rederivation is identical
 * rather than retiring it and writing a copy, so stored trunk versions are bounded by changes, not
 * by rebuilds. A real change still retires the trunks that cite it and leaves the earlier rendering
 * answerable at an instant before the change. {@code GET /records} pages with {@code limit} and the
 * {@code Memory-Next-Cursor} header, and the pages together are the unpaged list.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {"memory.server.facts.enabled=false"})
@ActiveProfiles("test")
class TrunkRebuildStorageHttpTest {

  // Under the module's build directory, which a clean removes, and never deleted here: the shared
  // Spring context closes this store at JVM shutdown, after any class-level teardown would have
  // run, and deleting the directory first makes that close fail.
  private static final Path DATA;

  static {
    try {
      DATA =
          Files.createTempDirectory(
              Files.createDirectories(Path.of("build", "tmp")), "trunk-rebuild-storage");
    } catch (IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
  }

  @DynamicPropertySource
  static void dataDir(DynamicPropertyRegistry registry) {
    registry.add("memory.server.data-dir", DATA::toString);
  }

  @TestConfiguration
  static class Toys {
    @Bean
    Embedder embedder() {
      return new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[64];
          vector[Math.floorMod(text.hashCode(), 64)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 64;
        }
      };
    }
  }

  @LocalServerPort int port;

  @org.springframework.beans.factory.annotation.Value("${memory.server.token}")
  String token;

  private final HttpClient http = HttpClient.newHttpClient();
  private final ObjectMapper json = new ObjectMapper();

  private HttpResponse<String> send(String method, String path, Object body) throws Exception {
    var builder =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer " + token);
    builder.method(
        method,
        body == null
            ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
    return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
  }

  private String claim(String user, String subject, String predicate, String object)
      throws Exception {
    var body = new LinkedHashMap<String, Object>();
    body.put("memoryType", "semantic");
    body.put("authority", "HUMAN");
    body.put("userId", user);
    body.put("text", subject + " " + predicate + " " + object + ".");
    body.put("subject", subject);
    body.put("predicate", predicate);
    body.put("object", object);
    var response = send("POST", "/api/v1/memories", body);
    assertThat(response.statusCode()).isEqualTo(201);
    return json.readTree(response.body()).path("data").path("id").asString();
  }

  private List<String> rebuild(String user) throws Exception {
    var response = send("POST", "/api/v1/memories/trunks", Map.of("userId", user));
    assertThat(response.statusCode()).isEqualTo(200);
    var ids = new ArrayList<String>();
    json.readTree(response.body()).path("data").forEach(id -> ids.add(id.asString()));
    return ids;
  }

  private static String q(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8);
  }

  private List<JsonNode> records(String user, String extra) throws Exception {
    var response = send("GET", "/api/v1/records?userId=" + q(user) + extra, null);
    assertThat(response.statusCode()).isEqualTo(200);
    var out = new ArrayList<JsonNode>();
    json.readTree(response.body()).path("data").forEach(out::add);
    return out;
  }

  private static long trunks(List<JsonNode> records) {
    return records.stream().filter(r -> "trunk".equals(r.path("memoryType").asString())).count();
  }

  private void seed(String user) throws Exception {
    for (var i = 0; i < 6; i++) {
      claim(user, "person-" + i, "lives-in", "city-" + (i % 3));
      claim(user, "city-" + (i % 3), "located-in", "country-" + (i % 2));
    }
  }

  @Test
  void rebuildsOverUnchangedClaimsStoreNoNewTrunkVersions() throws Exception {
    var user = "bounded";
    seed(user);
    var first = rebuild(user);
    assertThat(first).isNotEmpty();
    var afterFirst = trunks(records(user, ""));
    for (var i = 0; i < 20; i++) {
      assertThat(rebuild(user)).containsExactlyElementsOf(first);
    }
    assertThat(trunks(records(user, ""))).isEqualTo(afterFirst);
  }

  @Test
  void aChangedClaimRetiresOnlyItsTrunksAndKeepsTheEarlierRenderingAnswerable() throws Exception {
    var user = "changed";
    seed(user);
    var first = rebuild(user);
    var before = java.time.Instant.now().toString();
    var beforeText = new HashSet<String>();
    records(user, "&validAt=" + q(before) + "&knownAt=" + q(before)).stream()
        .filter(r -> "trunk".equals(r.path("memoryType").asString()))
        .forEach(r -> beforeText.add(r.path("text").asString()));
    var afterFirst = trunks(records(user, ""));

    claim(user, "person-0", "lives-in", "city-9");
    var second = rebuild(user);
    var stored = trunks(records(user, ""));
    // Only trunks whose rendering changed were written again; the rest are the same records.
    assertThat(second).containsAnyElementsOf(first);
    assertThat(stored - afterFirst).isPositive().isLessThan(first.size());
    for (var i = 0; i < 5; i++) {
      assertThat(rebuild(user)).containsExactlyElementsOf(second);
    }
    assertThat(trunks(records(user, ""))).isEqualTo(stored);

    var then = new HashSet<String>();
    records(user, "&validAt=" + q(before) + "&knownAt=" + q(before)).stream()
        .filter(r -> "trunk".equals(r.path("memoryType").asString()))
        .forEach(r -> then.add(r.path("text").asString()));
    assertThat(then).isEqualTo(beforeText);
  }

  @Test
  void recordsPageTogetherToTheUnpagedList() throws Exception {
    var user = "paged";
    seed(user);
    rebuild(user);
    var all = records(user, "").stream().map(r -> r.path("id").asString()).toList();
    assertThat(all.size()).isGreaterThan(7);

    var paged = new ArrayList<String>();
    String cursor = null;
    var pages = 0;
    do {
      var response =
          send(
              "GET",
              "/api/v1/records?userId="
                  + q(user)
                  + "&limit=7"
                  + (cursor == null ? "" : "&cursor=" + q(cursor)),
              null);
      assertThat(response.statusCode()).isEqualTo(200);
      var page = json.readTree(response.body()).path("data");
      assertThat(page.size()).isLessThanOrEqualTo(7);
      page.forEach(r -> paged.add(r.path("id").asString()));
      cursor = response.headers().firstValue("Memory-Next-Cursor").orElse(null);
      pages++;
    } while (cursor != null && pages < 100);
    assertThat(paged).containsExactlyElementsOf(all);
    assertThat(pages).isEqualTo((all.size() + 6) / 7);
  }

  @Test
  void aMalformedPageRequestIsRefused() throws Exception {
    for (var limit : List.of("0", "-1", "1001", "", "abc", "2147483648")) {
      assertThat(send("GET", "/api/v1/records?userId=x&limit=" + q(limit), null).statusCode())
          .as("limit=" + limit)
          .isEqualTo(400);
    }
    assertThat(send("GET", "/api/v1/records?userId=x&limit=1000", null).statusCode())
        .isEqualTo(200);
    var issued = cursorOf("2026-01-01T00:00:00Z", "mem-1");
    assertThat(send("GET", "/api/v1/records?userId=x&cursor=" + q(issued), null).statusCode())
        .as("cursor without limit")
        .isEqualTo(400);
    for (var malformed : List.of("!!", "", cursorOf("not-a-time", "x"), encoded("no-separator"))) {
      assertThat(
              send("GET", "/api/v1/records?userId=x&limit=1&cursor=" + q(malformed), null)
                  .statusCode())
          .as("cursor=" + malformed)
          .isEqualTo(400);
    }
  }

  /**
   * A cursor is a position, not a credential: a well-formed one the server did not issue, or one
   * issued for another segment, is answered (200) and reads only the requested segment.
   */
  @Test
  void aForeignOrForgedCursorReadsOnlyTheRequestedSegment() throws Exception {
    var mine = new HashSet<String>();
    for (var i = 0; i < 4; i++) {
      mine.add(claim("cursor-owner", "owner-" + i, "knows", "secret-" + i));
    }
    for (var i = 0; i < 4; i++) {
      claim("cursor-other", "other-" + i, "knows", "note-" + i);
    }
    var first = send("GET", "/api/v1/records?userId=cursor-owner&limit=2", null);
    var cursor = first.headers().firstValue("Memory-Next-Cursor").orElseThrow();
    for (var foreign : List.of(cursor, cursorOf("1970-01-01T00:00:00Z", "!"))) {
      var response =
          send("GET", "/api/v1/records?userId=cursor-other&limit=10&cursor=" + q(foreign), null);
      assertThat(response.statusCode()).isEqualTo(200);
      var ids = new HashSet<String>();
      json.readTree(response.body()).path("data").forEach(r -> ids.add(r.path("id").asString()));
      assertThat(ids).doesNotContainAnyElementsOf(mine);
    }
  }

  /** A record written between pages is served later, and none already served is repeated. */
  @Test
  void aWriteBetweenPagesNeitherRepeatsNorSkips() throws Exception {
    var user = "between-pages";
    var before = new ArrayList<String>();
    for (var i = 0; i < 6; i++) {
      before.add(claim(user, "item-" + i, "is", "value-" + i));
    }
    var seen = new ArrayList<String>();
    var page = send("GET", "/api/v1/records?userId=" + user + "&limit=3", null);
    json.readTree(page.body()).path("data").forEach(r -> seen.add(r.path("id").asString()));
    var cursor = page.headers().firstValue("Memory-Next-Cursor").orElseThrow();
    var added = claim(user, "item-late", "is", "value-late");
    while (cursor != null) {
      page = send("GET", "/api/v1/records?userId=" + user + "&limit=3&cursor=" + q(cursor), null);
      json.readTree(page.body()).path("data").forEach(r -> seen.add(r.path("id").asString()));
      cursor = page.headers().firstValue("Memory-Next-Cursor").orElse(null);
    }
    assertThat(seen).doesNotHaveDuplicates().containsAll(before).contains(added);
  }

  private static String cursorOf(String instant, String id) {
    return encoded(instant + "\n" + id);
  }

  private static String encoded(String text) {
    return java.util.Base64.getUrlEncoder()
        .withoutPadding()
        .encodeToString(text.getBytes(StandardCharsets.UTF_8));
  }
}
