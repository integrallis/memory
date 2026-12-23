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

import com.integrallis.vectors.storage.backend.S3StorageBackend;
import com.integrallis.vectors.storage.testkit.StorageBackendContract;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.containers.GenericContainer;
import software.amazon.awssdk.services.s3.S3Client;

/** Qualifies the real endpoint against the released Vectors storage contract. */
class SeaweedStorageContractTest implements StorageBackendContract {
  private static final String BUCKET = "memory-storage-contract";
  private static GenericContainer<?> service;
  private static S3Client client;

  @BeforeAll
  static void start() {
    service = SeaweedS3Fixture.container();
    service.start();
    client = SeaweedS3Fixture.client(service);
    client.createBucket(request -> request.bucket(BUCKET));
  }

  @AfterAll
  static void stop() {
    try {
      if (client != null) client.close();
    } finally {
      if (service != null) service.close();
    }
  }

  @Override
  public S3StorageBackend backend() {
    return new S3StorageBackend(client, BUCKET);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void onlyOneConcurrentConditionalWriteWins(boolean replace) throws Exception {
    var backend = backend();
    String key = key("concurrent-cas");
    if (replace) backend.put(key, new byte[] {0});
    String expectedEtag = replace ? backend.getWithEtag(key).etag() : null;
    int contenders = 8;
    var ready = new CountDownLatch(contenders);
    var start = new CountDownLatch(1);
    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var writes = new ArrayList<Future<Integer>>();
      for (int i = 1; i <= contenders; i++) {
        final int value = i;
        writes.add(
            executor.submit(
                () -> {
                  ready.countDown();
                  if (!start.await(30, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Conditional-write start barrier timed out");
                  }
                  return backend
                          .conditionalPut(key, new byte[] {(byte) value}, expectedEtag)
                          .succeeded()
                      ? value
                      : 0;
                }));
      }
      try {
        assertThat(ready.await(30, TimeUnit.SECONDS)).isTrue();
      } finally {
        start.countDown();
      }
      var winners = new ArrayList<Integer>();
      for (var write : writes) {
        int result = write.get(30, TimeUnit.SECONDS);
        if (result != 0) winners.add(result);
      }
      assertThat(winners).hasSize(1);
      assertThat(backend.get(key)).containsExactly(winners.getFirst().byteValue());
    }
  }
}
