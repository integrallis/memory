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
package com.integrallis.memory.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * {@link SecretRedactor} on its own (#463, review of #591): every well-known shape is caught, and
 * the ordinary strings that look random to a naive rule (identifiers with digits, data URIs and
 * long base64, integrity hashes, object-store paths, playlist ids, wallet addresses, dated or
 * numeric {@code sk-} names, hashes and ids) are left exactly as written. The secrets are invented
 * and assembled from pieces.
 */
class SecretRedactorTest {

  private final SecretRedactor redactor = new SecretRedactor();

  static Stream<Arguments> secrets() {
    return Stream.of(
        Arguments.of("aws-key", "AKIA" + "QX4M2N7RT5Y3W8ZB"),
        Arguments.of("github-token", "ghp" + "_" + "Zx9Qe4Lm2Rt7Vb1Nc8Kp3Wd6Hs5Jf0Gy2Ua7T"),
        Arguments.of(
            "github-token", "github" + "_pat_" + "11ABCDE2Q0aZx9Qe4Lm2Rt_7Vb1Nc8Kp3Wd6Hs5"),
        Arguments.of("anthropic-key", "sk-" + "ant-" + "api03-Zx9Qe4Lm2Rt7Vb1Nc8Kp3Wd6Hs5Jf0Gy"),
        Arguments.of("openai-key", "sk-" + "proj-" + "Zx9Qe4Lm2Rt7Vb1Nc8Kp3Wd6Hs5Jf0Gy2Ua7"),
        Arguments.of("openai-key", "sk-" + "Zx9Qe4Lm2Rt7Vb1Nc8Kp3Wd6Hs5Jf0Gy2Ua7Ti4Ww8Pq3Rs6Kd"),
        Arguments.of("stripe-key", "sk-" + "live-" + "4f9c2b7e1a0d"),
        Arguments.of("stripe-key", "sk" + "_live_" + "51HxQe4Lm2Rt7Vb1Nc8Kp3Wd"),
        Arguments.of(
            "jwt",
            "eyJ"
                + "hbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJ"
                + "zdWIiOiIxMjM0NTY3ODkwIn0.dozjgNryP4J3jVmNHl0w5N_XgL0n3I9PlFUP0THsR8U"),
        Arguments.of("high-entropy-token", "Zx9Qe4Lm2Rt7Vb1Nc8Kp" + "3Wd6Hs5Jf0Gy2Ua7Ti4W"),
        Arguments.of(
            "high-entropy-token",
            "q8Rt2ZxV5bN1cK7pW3dH9sJ4fG6yU0aT" + "i2Lm8Qe5Xr1Bn7Vk3Cp9Ds4Fh6Gj0Wy"));
  }

  @ParameterizedTest(name = "{0}: {1}")
  @MethodSource("secrets")
  void aWellKnownShapeIsReplacedByItsTypedPlaceholder(String type, String secret) {
    assertThat(redactor.redact("the value is " + secret + " today").text())
        .isEqualTo("the value is [REDACTED:" + type + "] today");
  }

  static Stream<String> ordinary() {
    return Stream.of(
        // Identifiers that carry digits: camel/pascal word sequences, not keys.
        "Base64EncodedPayloadDeserializerFactory",
        "HttpClient5ConnectionManagerBuilder",
        "Utf8StringToByteArrayConverterImpl2",
        "AbstractSingletonProxyFactoryBeanConfigurationHolder",
        // A data URI and long base64 text.
        "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk"
            + "YPhfDwAChwGA60e6kgAAAABJRU5ErkJggg==",
        "VGhlIHF1YXJ0ZXJseSByZXBvcnQgY292ZXJzIHJldmVudWUsIGNodXJuIGFuZCBoaXJpbmcgYWNyb3NzIGFsb"
            + "CB0aHJlZSByZWdpb25zLCBhbmQgdGhlIGFwcGVuZGl4IGxpc3RzIGV2ZXJ5IGFzc3VtcHRpb24gdGhlIGZvc"
            + "mVjYXN0IG1ha2VzIGFib3V0IG5leHQgeWVhci4=",
        // npm/SRI integrity hashes.
        "sha512-pYlR0Xcp9Kk0KbQ7sQ3a2Ue3Lb5T1WjcFzB6x9ZtQaVnK2oP8mH4dRs1uY7eC0fGhJkLm3NoPqRsTuVwXy"
            + "ZaBcDeFg==",
        "sha384-oqVuAfXRKap7fdgcCY5uykM6+R9GqQ8K/uxy9rx7HNQlGYl1kPzQho1wx4JwY8wC",
        // Object-store paths.
        "s3://my-Bucket-2024/Data/Exports2024/Daily/Report5Final.parquet",
        // A YouTube playlist id and Bitcoin addresses.
        "PLrAXtmErZgOeiKm4sgNOknGvNjby9efdf",
        "1A1zP1eP5QGefi2DMPTfTL5SLmv7DivfNa",
        "3J98t1WpEZ73CNmQviecrnyiWrnqRhWNLy",
        "bc1qar0srrr7xfkvy5l643lydnw9re59gtzzwf5mdq",
        // sk- names that are not keys.
        "sk-2024-12-06-release",
        "sk-12345678901234567",
        "sk-learn",
        // Hashes and ids.
        "4249cc77a1b2c3d4e5f60718293a4b5c6d7e8f90",
        "71b5e501-28ca-4bae-9d6d-9789231db06d",
        "01ARZ3NDEKTSV4RRFFQ69G5FAV",
        "507f1f77bcf86cd799439011");
  }

  @ParameterizedTest
  @MethodSource("ordinary")
  void ordinaryStringsAreLeftAsWritten(String text) {
    var sentence = "see " + text + " for details";
    assertThat(redactor.redact(sentence).text()).isEqualTo(sentence);
    assertThat(redactor.redact(text).findings()).isEmpty();
  }
}
