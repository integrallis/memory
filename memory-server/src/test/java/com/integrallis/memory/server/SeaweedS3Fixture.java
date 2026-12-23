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

import java.net.URI;
import org.junit.jupiter.api.Assumptions;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;

/** The same pinned S3 service for backend contracts and full server cold restores. */
final class SeaweedS3Fixture {
  static final String IMAGE =
      "chrislusf/seaweedfs:4.59@sha256:99e4fa17c0e5e449e75faa67957a6216b4c342f9c5ab868474c25d5f028c3aef";
  static final String ACCESS_KEY = "memory-floor-test";
  static final String SECRET_KEY = "memory-floor-test-password";

  private SeaweedS3Fixture() {}

  static GenericContainer<?> container() {
    boolean docker = DockerClientFactory.instance().isDockerAvailable();
    if (!docker && System.getenv("CI") != null) {
      throw new IllegalStateException(
          "CI must run the S3 contract and restore tests; Docker is missing");
    }
    Assumptions.assumeTrue(docker, "Docker is not available; S3 integration runs in CI");
    return new GenericContainer<>(IMAGE)
        .withEnv("AWS_ACCESS_KEY_ID", ACCESS_KEY)
        .withEnv("AWS_SECRET_ACCESS_KEY", SECRET_KEY)
        .withCommand("mini", "-dir=/data")
        .withExposedPorts(8333)
        // The authenticated S3 endpoint must be serving requests, not merely listening on TCP.
        .waitingFor(Wait.forHttp("/").forPort(8333).forStatusCode(403));
  }

  static URI endpoint(GenericContainer<?> container) {
    return URI.create("http://" + container.getHost() + ":" + container.getMappedPort(8333));
  }

  static S3Client client(GenericContainer<?> container) {
    return S3Client.builder()
        .endpointOverride(endpoint(container))
        .region(Region.US_EAST_1)
        .credentialsProvider(
            StaticCredentialsProvider.create(AwsBasicCredentials.create(ACCESS_KEY, SECRET_KEY)))
        .forcePathStyle(true)
        .build();
  }
}
