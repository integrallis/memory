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

import static com.integrallis.memory.server.CredentialIdentityHttpTest.boot;
import static com.integrallis.memory.server.CredentialIdentityHttpTest.entry;
import static com.integrallis.memory.server.CredentialIdentityHttpTest.fields;
import static com.integrallis.memory.server.CredentialIdentityHttpTest.write;
import static com.integrallis.memory.server.ScopeAndActingForHttpTest.body;
import static com.integrallis.memory.server.ScopeAndActingForHttpTest.data;
import static com.integrallis.memory.server.ScopeAndActingForHttpTest.send;
import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Abandoned author previews must not grow the server's retained state without a bound. */
class ForgetPreviewLimitsHttpTest {
  @TempDir Path dir;

  @Test
  void anOwnerAtCapacityCannotEvictAnotherOwnersPlanAndApplyFreesCapacity() throws Exception {
    var grants =
        Map.<String, Object>of(
            "tenants", List.of("acme"),
            "capabilities", List.of("forget:author"),
            "authorities", List.of("HUMAN"));
    var alice = entry("forgetAlice1", "alice", "user", grants);
    var bob = entry("forgetBob001", "bob", "user", grants);
    var file = dir.resolve("principals.json");
    write(file, fields(List.of(alice, bob)));
    try (var app =
        boot(
            "--memory.server.auth=principals",
            "--memory.server.token=",
            "--memory.server.principals.file=" + file,
            "--memory.server.data-dir=" + dir.resolve("data"))) {
      String first = null;
      for (int i = 0; i < 8; i++) {
        var preview =
            send(
                app,
                "POST",
                "/api/v1/memories/forget/preview",
                body("namespace", "acme", "scopes", "*", "author", "dana"),
                alice.token());
        assertThat(preview.statusCode()).as(preview.body()).isEqualTo(200);
        if (i == 0) first = data(preview).path("previewId").asString();
      }
      var full =
          send(
              app,
              "POST",
              "/api/v1/memories/forget/preview",
              body("namespace", "acme", "scopes", "*", "author", "dana"),
              alice.token());
      assertThat(full.statusCode()).as(full.body()).isEqualTo(429);
      var other =
          send(
              app,
              "POST",
              "/api/v1/memories/forget/preview",
              body("namespace", "acme", "scopes", "*", "author", "dana"),
              bob.token());
      assertThat(other.statusCode()).as(other.body()).isEqualTo(200);
      var forged =
          send(
              app,
              "POST",
              "/api/v1/memories/forget/apply",
              body("namespace", "acme", "scopes", "*", "previewId", first, "authority", "HUMAN"),
              bob.token());
      assertThat(forged.statusCode()).as(forged.body()).isEqualTo(409);
      var applied =
          send(
              app,
              "POST",
              "/api/v1/memories/forget/apply",
              body("namespace", "acme", "scopes", "*", "previewId", first, "authority", "HUMAN"),
              alice.token());
      assertThat(applied.statusCode()).as(applied.body()).isEqualTo(200);
      var replacement =
          send(
              app,
              "POST",
              "/api/v1/memories/forget/preview",
              body("namespace", "acme", "scopes", "*", "author", "dana"),
              alice.token());
      assertThat(replacement.statusCode()).as(replacement.body()).isEqualTo(200);
      // The facade's per-partition plans are bounded too; limiting only composites leaves the
      // ordinary HTTP route and every composite's children unbounded.
      for (int i = 0; i < 128; i++) {
        var preview =
            send(
                app,
                "POST",
                "/api/v1/memories/forget/preview",
                body("namespace", "acme", "scope", "alice", "type", "semantic"),
                alice.token());
        assertThat(preview.statusCode()).as(preview.body()).isEqualTo(200);
      }
      var singleFull =
          send(
              app,
              "POST",
              "/api/v1/memories/forget/preview",
              body("namespace", "acme", "scope", "alice", "type", "semantic"),
              alice.token());
      assertThat(singleFull.statusCode()).as(singleFull.body()).isEqualTo(429);
      var otherSingle =
          send(
              app,
              "POST",
              "/api/v1/memories/forget/preview",
              body("namespace", "acme", "scope", "bob", "type", "semantic"),
              bob.token());
      assertThat(otherSingle.statusCode()).as(otherSingle.body()).isEqualTo(200);
    }
  }
}
