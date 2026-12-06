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
package com.integrallis.memory.e2e;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * A scenario's actors and the principals file that credentials them (#458 S1, the harness half of
 * slice S0 in docs/proposals/credential-identity.md).
 *
 * <pre>
 * principals:
 *   alice: {id: alice, type: user, tenants: [acme], authorities: [HUMAN]}
 *   globex: {id: gina, type: user, tenants: [globex], authorities: [HUMAN]}
 * server:
 *   env:
 *     MEMORY_AUTH: principals
 *     MEMORY_PRINCIPALS_FILE: ${dataDir}/principals.json
 * </pre>
 *
 * <p>Each actor's entry is written as given, plus {@code keyId} and {@code secretSha256}: the key
 * id is derived from the actor's name, the secret is 256 bits from {@link SecureRandom} drawn for
 * this run, so no token is ever committed. The file is written owner-only ({@code 0600}), replaced
 * atomically, before every start to wherever {@code MEMORY_PRINCIPALS_FILE} points. A step sends an
 * actor's token with {@code as: <actor>}; without one, a step sends the first actor's. {@code
 * principals.revoke: {actor: <actor>}} rewrites the file with that entry {@code revoked: true}
 * while the server runs, as an operator revoking a credential does.
 */
final class Principals {

  private static final SecureRandom RANDOM = new SecureRandom();

  /** No actors: the scenario runs on the server's own token, as every scenario before S1 did. */
  static final Principals NONE = new Principals(new LinkedHashMap<>());

  private final Map<String, ObjectNode> entries;
  private final Map<String, String> tokens = new LinkedHashMap<>();
  private final Set<String> revoked = new TreeSet<>();

  private Principals(Map<String, ObjectNode> entries) {
    this.entries = entries;
    entries.forEach(
        (actor, entry) -> {
          var keyId = keyIdOf(actor);
          var bytes = new byte[32];
          RANDOM.nextBytes(bytes);
          var secret = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
          entry.put("keyId", keyId);
          entry.put("secretSha256", sha256(secret));
          tokens.put(actor, "mem_" + keyId + "_" + secret);
        });
  }

  /** The scenario's {@code principals} map, or {@link #NONE} when it has none. */
  static Principals read(JsonNode node, Path file) {
    if (node == null || node.isMissingNode() || node.isNull()) {
      return NONE;
    }
    if (!node.isObject() || node.isEmpty()) {
      throw new IllegalArgumentException(file + ": principals is a map of actor to entry");
    }
    var entries = new LinkedHashMap<String, ObjectNode>();
    node.properties()
        .forEach(
            e -> {
              if (!e.getValue().isObject()) {
                throw new IllegalArgumentException(
                    file + ": principals." + e.getKey() + " is an entry (a map)");
              }
              if (e.getValue().has("keyId") || e.getValue().has("secretSha256")) {
                throw new IllegalArgumentException(
                    file
                        + ": principals."
                        + e.getKey()
                        + " names keyId or secretSha256; the"
                        + " harness draws them so no secret is committed");
              }
              entries.put(e.getKey(), ((ObjectNode) e.getValue()).deepCopy());
            });
    return new Principals(entries);
  }

  boolean isEmpty() {
    return entries.isEmpty();
  }

  /** The token a step without {@code as} sends: the first actor's. */
  Optional<String> defaultToken() {
    return tokens.values().stream().findFirst();
  }

  /** The actor's token. */
  String token(String actor) {
    var token = tokens.get(actor);
    if (token == null) {
      throw new IllegalArgumentException(
          "no actor '" + actor + "' in principals; declared: " + tokens.keySet());
    }
    return token;
  }

  /** Marks the actor revoked; the next {@link #write} carries it. */
  void revoke(String actor) {
    token(actor);
    revoked.add(actor);
  }

  /** The file's content as it would be written now. */
  JsonNode document() {
    var root = JsonNodeFactory.instance.objectNode();
    var list = root.putArray("principals");
    entries.forEach(
        (actor, entry) -> {
          var copy = entry.deepCopy();
          if (revoked.contains(actor)) {
            copy.put("revoked", true);
          }
          list.add(copy);
        });
    return root;
  }

  /** Writes the file owner-only, replacing any earlier one in one move. */
  void write(Path file) {
    try {
      var directory = file.toAbsolutePath().getParent();
      Files.createDirectories(directory);
      var partial =
          Files.createTempFile(
              directory,
              ".principals-",
              ".partial",
              PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
      Files.writeString(partial, ServerClient.JSON.writeValueAsString(document()));
      Files.move(
          partial, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    } catch (IOException e) {
      throw new UncheckedIOException("cannot write the principals file " + file, e);
    }
  }

  /** Twelve base64url characters naming the actor's entry. */
  static String keyIdOf(String actor) {
    try {
      var digest =
          MessageDigest.getInstance("SHA-256")
              .digest(("key:" + actor).getBytes(StandardCharsets.UTF_8));
      return Base64.getUrlEncoder().withoutPadding().encodeToString(digest).substring(0, 12);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  static String sha256(String value) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
