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
package com.integrallis.memory.facade;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import java.time.Instant;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Secrets are redacted on write (#463; owner decision: redact on write), on by default: before a
 * memory or a conversation turn is stored, each detected secret is replaced by a typed placeholder
 * such as {@code [REDACTED:aws-key]}, so nothing reads it back. Ordinary prose and code are stored
 * as written.
 *
 * <p>The secrets are invented, and assembled from pieces so this file itself holds none in the
 * shape a scanner looks for.
 */
class SecretRedactionFacadeTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal SELF = Principal.user("jordan", "acme");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[4];
          vector[Math.floorMod(text.hashCode(), 4)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 4;
        }
      };

  static final String AWS_KEY = "AKIA" + "QX4M2N7RT5Y3W8ZB";
  static final String AWS_SECRET = "wJalrXUtnFEMI/K7MDENG/" + "bPxRfiCYzq7Lk2Vd9H";
  static final String GITHUB_TOKEN = "ghp" + "_" + "Zx9Qe4Lm2Rt7Vb1Nc8Kp3Wd6Hs5Jf0Gy2Ua7T";
  static final String GITHUB_PAT = "github" + "_pat_" + "11ABCDE2Q0aZx9Qe4Lm2Rt_7Vb1Nc8Kp3Wd6Hs5";
  static final String ANTHROPIC_KEY = "sk-" + "ant-" + "api03-Zx9Qe4Lm2Rt7Vb1Nc8Kp3Wd6Hs5Jf0Gy";
  static final String OPENAI_KEY = "sk-" + "proj-" + "Zx9Qe4Lm2Rt7Vb1Nc8Kp3Wd6Hs5Jf0Gy2Ua7";
  static final String STRIPE_STYLE_KEY = "sk-" + "live-" + "4f9c2b7e1a0d";
  static final String JWT =
      "eyJ"
          + "hbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9"
          + ".eyJ"
          + "zdWIiOiIxMjM0NTY3ODkwIiwibmFtZSI6IkpvaG4gRG9lIn0"
          + "."
          + "dozjgNryP4J3jVmNHl0w5N_XgL0n3I9PlFUP0THsR8U";
  static final String HIGH_ENTROPY = "Zx9Qe4Lm2Rt7Vb1Nc8Kp" + "3Wd6Hs5Jf0Gy2Ua7Ti4W";
  static final String PRIVATE_KEY =
      "-----BEGIN "
          + "RSA PRIVATE KEY-----\n"
          + "MIIEowIBAAKCAQEAu1SU1LfVLPHCozMxH2Mo4lgOEePzNm0tRgeLezV6ffAt0gun\n"
          + "VTLw7onLRnrq0/IzW7yWR7QkrmBL7jTKEn5u+qKhbwKfBstIs+bMY2Zkp18gnTxK\n"
          + "-----END "
          + "RSA PRIVATE KEY-----";

  private final Memory memory = Memory.builder().embedder(EMBEDDER).build();

  @AfterEach
  void tearDown() {
    memory.close();
  }

  private String stored(String id, String text) {
    memory.remember(
        SELF, MemoryRecord.create(id, JORDAN, "semantic", text, Map.of("authority", "HUMAN"), T0));
    return memory.get(SELF, JORDAN, id).orElseThrow().content();
  }

  static Stream<Arguments> secrets() {
    return Stream.of(
        Arguments.of("aws-key", AWS_KEY),
        Arguments.of("github-token", GITHUB_TOKEN),
        Arguments.of("github-token", GITHUB_PAT),
        Arguments.of("anthropic-key", ANTHROPIC_KEY),
        Arguments.of("openai-key", OPENAI_KEY),
        Arguments.of("stripe-key", STRIPE_STYLE_KEY),
        Arguments.of("jwt", JWT),
        Arguments.of("high-entropy-token", HIGH_ENTROPY));
  }

  @ParameterizedTest(name = "{0}: {1}")
  @MethodSource("secrets")
  void aSecretInAMemoryIsReplacedByItsTypedPlaceholder(String type, String secret) {
    var content = stored("m1", "The production credential is " + secret + ", use it for staging.");

    assertThat(content)
        .doesNotContain(secret)
        .isEqualTo("The production credential is [REDACTED:" + type + "], use it for staging.");
  }

  @Test
  void anAwsSecretAccessKeyAssignedByNameIsRedacted() {
    var content = stored("m1", "aws_secret_access_key = " + AWS_SECRET + " in the CI vault");

    assertThat(content)
        .doesNotContain(AWS_SECRET)
        .isEqualTo("aws_secret_access_key = [REDACTED:aws-secret-key] in the CI vault");
  }

  @Test
  void aPrivateKeyBlockIsRedactedWhole() {
    var content = stored("m1", "Deploy key:\n" + PRIVATE_KEY + "\nRotate it monthly.");

    assertThat(content)
        .doesNotContain("MIIEowIBAAKCAQEA")
        .isEqualTo("Deploy key:\n[REDACTED:private-key]\nRotate it monthly.");
  }

  @Test
  void anUnterminatedPrivateKeyBlockIsRedactedToTheEnd() {
    var truncated = PRIVATE_KEY.substring(0, PRIVATE_KEY.indexOf("-----END"));
    var content = stored("m1", "Pasted half a key: " + truncated);

    assertThat(content).isEqualTo("Pasted half a key: [REDACTED:private-key]");
  }

  @Test
  void twoSecretsInOneTextAreEachRedacted() {
    var content = stored("m1", "key " + AWS_KEY + " and token " + GITHUB_TOKEN);

    assertThat(content).isEqualTo("key [REDACTED:aws-key] and token [REDACTED:github-token]");
  }

  static Stream<String> ordinaryText() {
    return Stream.of(
        "Jordan prefers email and moved to Lisbon in 2024.",
        "The task-force met; the risk-assessment for v2.3.1 ships 2026-12-05T21:31:10Z.",
        "We use sk-learn style pipelines and a scikit model.",
        "public static void main(String[] args) { var config = loadConfiguration(\"app.yml\"); }",
        "def compute_embedding_vector(text: str) -> list[float]: return model.encode(text)",
        "See https://github.com/integrallis/memory/blob/main/docs/proposals/credential-identity.md",
        "Record mem-71b5e501-28ca-4bae-9d6d-9789231db06d was superseded.",
        "Fixed in commit 4249cc77a1b2c3d4e5f60718293a4b5c6d7e8f90 on main.",
        "The class AbstractSingletonProxyFactoryBeanConfigurationHolder is deprecated.",
        "Open src/main/java/com/example/Service2Impl.java to edit.",
        "Read how-to-configure-the-memory-server-for-production-2026 first.",
        "Hello in base64 is SGVsbG8= and that is fine.",
        "Call 415-555-0100 or write to jordan@example.com about the BEGIN/END markers.",
        "The header reads -----BEGIN CERTIFICATE----- and is public.");
  }

  @ParameterizedTest
  @MethodSource("ordinaryText")
  void ordinaryProseAndCodeAreStoredAsWritten(String text) {
    assertThat(stored("m1", text)).isEqualTo(text);
  }

  @Test
  void aSecretInAConversationTurnIsRedactedBeforeTheTurnIsStored() {
    var session = JORDAN.withSession("s-1");
    memory.append(
        SessionOwner.of(session), session, MemoryMessage.user("my key is " + AWS_KEY, T0));

    assertThat(memory.session(SELF, session).orElseThrow().messages())
        .extracting(MemoryMessage::content)
        .containsExactly("my key is [REDACTED:aws-key]");
  }

  @Test
  void aSecretStagedInASessionIsRedactedWhenPromoted() {
    var session = JORDAN.withSession("s-1");
    memory.append(
        SessionOwner.of(session), session, MemoryMessage.user("Note the deploy token.", T0));
    memory
        .sessions()
        .stage(
            session,
            MemoryRecord.create(
                "staged-1",
                session,
                "semantic",
                "The deploy token is " + GITHUB_TOKEN,
                Map.of("authority", "AGENT"),
                T0),
            Instant.now(),
            java.util.Map.of());

    var promoted = memory.promote(SELF, session);

    assertThat(promoted.admitted()).isEqualTo(1);
    assertThat(memory.since(SELF, JORDAN, Instant.MIN))
        .extracting(MemoryRecord::content)
        .containsExactly("The deploy token is [REDACTED:github-token]");
  }

  @TempDir java.nio.file.Path dir;

  /**
   * An import keeps a concept's text verbatim or refuses it (OkfImport: a policy that would store
   * it rewritten refuses it), so a concept carrying a secret is refused, not stored redacted.
   */
  @Test
  void aConceptCarryingASecretIsRefusedByAnImportAndNothingStoresIt() throws Exception {
    var root = dir.resolve("in");
    OkfInterchangeTest.write(
        root.resolve("index.md"),
        """
        ---
        okf_version: "0.2"
        ---

        # Ops

        * [CI access](facts/ci-access.md) - How CI reaches the bucket.
        """);
    OkfInterchangeTest.write(
        root.resolve("facts/ci-access.md"),
        """
        ---
        type: Fact
        title: CI access
        description: How CI reaches the bucket.
        generated: { by: human/riley, at: 2026-10-01T09:00:00Z }
        ---

        # CI access

        CI signs in with access key %s.
        """
            .formatted(AWS_KEY));

    var report = memory.importOkf(SELF, JORDAN, root);

    assertThat(report.of(com.integrallis.memory.core.okf.OkfImport.Outcome.REFUSED))
        .extracting(com.integrallis.memory.core.okf.OkfImport.Item::conceptId)
        .containsExactly("facts/ci-access");
    assertThat(memory.since(SELF, JORDAN, Instant.MIN))
        .extracting(MemoryRecord::content)
        .noneMatch(content -> content.contains(AWS_KEY));
  }

  /** A caller-chosen id of 40 random base62 characters: shaped like a key, but a link target. */
  private static final String LONG_ID = "Q7xK2mP9vR4tL8nW3zB6" + "yC1dF5gH0jS2aE7uI4oT";

  /**
   * Review of #591, round 2: an id-bearing metadata value is a link, not text. Redacting it in
   * derivedFrom while the record's own id stays as written broke the link, and the derived-source
   * cascade never fired. Engine-owned and id-bearing keys are exempt.
   */
  @Test
  void aLongIdInDerivedFromSurvivesAndTheCascadeStillFires() {
    memory
        .engine()
        .derivedSourcePolicy(com.integrallis.memory.api.model.DerivedSourcePolicy.RETIRE_EXCLUSIVE);
    memory.remember(
        SELF,
        MemoryRecord.create(
            LONG_ID,
            JORDAN,
            "episodic",
            "Jordan's locker is 12.",
            Map.of("authority", "HUMAN"),
            T0));
    memory.remember(
        SELF,
        MemoryRecord.create(
            "summary-1",
            JORDAN,
            "semantic",
            "Locker 12.",
            Map.of("authority", "HUMAN", "derivedFrom", LONG_ID),
            T0));
    assertThat(memory.get(SELF, JORDAN, "summary-1").orElseThrow().metadata())
        .containsEntry("derivedFrom", LONG_ID);

    memory.invalidate(
        SELF, JORDAN, LONG_ID, com.integrallis.memory.api.temporal.InvalidationReason.RETRACTED);

    assertThat(memory.get(SELF, JORDAN, "summary-1").orElseThrow().validity().isOpenValidity())
        .as("the derived summary is retired with its only source")
        .isFalse();
  }

  @Test
  void aLongIdInAStagedMemorysDerivedFromSurvivesPromotion() {
    var session = JORDAN.withSession("s-1");
    memory.append(SessionOwner.of(session), session, MemoryMessage.user("Note it.", T0));
    memory
        .sessions()
        .stage(
            session,
            MemoryRecord.create(
                "staged-2",
                session,
                "semantic",
                "Locker 12.",
                Map.of("authority", "AGENT", "derivedFrom", LONG_ID),
                T0),
            Instant.now(),
            java.util.Map.of());

    assertThat(memory.sessions().get(session, Instant.now()).orElseThrow().staged())
        .singleElement()
        .satisfies(r -> assertThat(r.metadata()).containsEntry("derivedFrom", LONG_ID));
  }
}
