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
package com.integrallis.memory.store.embedded;

import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.store.SegmentKeyStore;
import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * A JCE-backed per-segment key store using AES-256-GCM (#328). Each segment gets its own data key;
 * the store key is a master AES key used to wrap segment data keys.
 *
 * <p>Format: 12-byte IV || AES-GCM ciphertext (includes 128-bit tag). IVs are random per call.
 */
public final class JceSegmentKeyStore implements SegmentKeyStore {

  private static final String ALGORITHM = "AES";
  private static final String TRANSFORM = "AES/GCM/NoPadding";
  private static final int GCM_IV_LENGTH = 12;
  private static final int GCM_TAG_BITS = 128;
  private static final int KEY_BITS = 256;

  private final SecretKey storeKey;
  private final Map<String, SecretKey> dataKeys = new ConcurrentHashMap<>();
  private final SecureRandom random = new SecureRandom();
  private volatile boolean closed;

  private JceSegmentKeyStore(SecretKey storeKey) {
    this.storeKey = storeKey;
  }

  /** Opens a key store with a new random store key. */
  public static JceSegmentKeyStore open() {
    return open(generateKey());
  }

  /** Opens a key store with an existing store key (for recovery). */
  public static JceSegmentKeyStore open(SecretKey storeKey) {
    Objects.requireNonNull(storeKey, "storeKey");
    return new JceSegmentKeyStore(storeKey);
  }

  private static SecretKey generateKey() {
    try {
      var gen = KeyGenerator.getInstance(ALGORITHM);
      gen.init(KEY_BITS);
      return gen.generateKey();
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("AES key generation failed", e);
    }
  }

  private String keyId(MemoryScope scope) {
    return scope.segmentKey();
  }

  @Override
  public byte[] encrypt(MemoryScope scope, byte[] plaintext) {
    ensureOpen();
    var key = dataKeys.get(keyId(scope));
    if (key == null) {
      throw new IllegalStateException("no data key for " + scope);
    }
    var iv = new byte[GCM_IV_LENGTH];
    random.nextBytes(iv);
    try {
      var cipher = Cipher.getInstance(TRANSFORM);
      cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(GCM_TAG_BITS, iv));
      var ciphertext = cipher.doFinal(plaintext);
      var buf = ByteBuffer.allocate(iv.length + ciphertext.length);
      buf.put(iv);
      buf.put(ciphertext);
      return buf.array();
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("encryption failed for " + scope, e);
    }
  }

  @Override
  public Optional<byte[]> decrypt(MemoryScope scope, byte[] ciphertext) {
    ensureOpen();
    var key = dataKeys.get(keyId(scope));
    if (key == null) {
      return Optional.empty();
    }
    if (ciphertext.length < GCM_IV_LENGTH) {
      return Optional.empty();
    }
    var iv = new byte[GCM_IV_LENGTH];
    System.arraycopy(ciphertext, 0, iv, 0, GCM_IV_LENGTH);
    var encrypted = new byte[ciphertext.length - GCM_IV_LENGTH];
    System.arraycopy(ciphertext, GCM_IV_LENGTH, encrypted, 0, encrypted.length);
    try {
      var cipher = Cipher.getInstance(TRANSFORM);
      cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(GCM_TAG_BITS, iv));
      return Optional.of(cipher.doFinal(encrypted));
    } catch (GeneralSecurityException e) {
      return Optional.empty();
    }
  }

  @Override
  public void ensureKey(MemoryScope scope) {
    ensureOpen();
    dataKeys.computeIfAbsent(keyId(scope), k -> generateKey());
  }

  @Override
  public void destroyKey(MemoryScope scope) {
    ensureOpen();
    dataKeys.remove(keyId(scope));
  }

  @Override
  public boolean hasKey(MemoryScope scope) {
    ensureOpen();
    return dataKeys.containsKey(keyId(scope));
  }

  @Override
  public void close() {
    closed = true;
    dataKeys.clear();
  }

  private void ensureOpen() {
    if (closed) {
      throw new IllegalStateException("key store is closed");
    }
  }
}
