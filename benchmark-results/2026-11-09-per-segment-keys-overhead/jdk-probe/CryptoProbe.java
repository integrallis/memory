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
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.Security;
import java.util.Arrays;
import java.util.TreeSet;
import javax.crypto.Cipher;
import javax.crypto.KDF;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.HKDFParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** Lists the JDK's own crypto services the design relies on and round-trips each one. */
public class CryptoProbe {
  public static void main(String[] args) throws Exception {
    System.out.println("java.version=" + System.getProperty("java.version"));
    var wanted = new TreeSet<String>();
    for (var provider : Security.getProviders()) {
      for (var service : provider.getServices()) {
        var t = service.getType();
        var a = service.getAlgorithm();
        if ((t.equals("Cipher") && (a.startsWith("AES") || a.startsWith("ChaCha20")))
            || t.equals("KDF")
            || (t.equals("Mac") && a.equals("HmacSHA256"))
            || (t.equals("KeyStore") && a.equals("PKCS12"))
            || (t.equals("SecureRandom"))) {
          wanted.add(provider.getName() + " " + t + " " + a);
        }
      }
    }
    wanted.forEach(System.out::println);

    var random = new SecureRandom();
    var kg = KeyGenerator.getInstance("AES");
    kg.init(256, random);
    SecretKey kek = kg.generateKey();
    SecretKey dek = kg.generateKey();

    // AES-GCM value encryption with AAD binding the ciphertext to its key.
    var iv = new byte[12];
    random.nextBytes(iv);
    var gcm = Cipher.getInstance("AES/GCM/NoPadding");
    gcm.init(Cipher.ENCRYPT_MODE, dek, new GCMParameterSpec(128, iv));
    gcm.updateAAD("rec\u001fbench\u001fu0000001\u001f00000001".getBytes(StandardCharsets.UTF_8));
    var plain = "a memory".getBytes(StandardCharsets.UTF_8);
    var sealed = gcm.doFinal(plain);
    var open = Cipher.getInstance("AES/GCM/NoPadding");
    open.init(Cipher.DECRYPT_MODE, dek, new GCMParameterSpec(128, iv));
    open.updateAAD("rec\u001fbench\u001fu0000001\u001f00000001".getBytes(StandardCharsets.UTF_8));
    System.out.println("gcm roundtrip=" + Arrays.equals(plain, open.doFinal(sealed))
        + " overhead_bytes=" + (sealed.length - plain.length) + " (+12 IV stored beside it)");

    // AES key wrap (RFC 3394) of the DEK under the KEK.
    var kw = Cipher.getInstance("AES/KW/NoPadding");
    kw.init(Cipher.WRAP_MODE, kek);
    var wrapped = kw.wrap(dek);
    var kwu = Cipher.getInstance("AES/KW/NoPadding");
    kwu.init(Cipher.UNWRAP_MODE, kek);
    var unwrapped = (SecretKey) kwu.unwrap(wrapped, "AES", Cipher.SECRET_KEY);
    System.out.println("kw roundtrip=" + Arrays.equals(dek.getEncoded(), unwrapped.getEncoded())
        + " wrapped_bytes=" + wrapped.length);

    // HKDF (javax.crypto.KDF, final in JDK 25 if this compiles without --enable-preview).
    var hkdf = KDF.getInstance("HKDF-SHA256");
    var derived = hkdf.deriveKey("AES", HKDFParameterSpec.ofExtract().addIKM(kek)
        .addSalt("store-id".getBytes(StandardCharsets.UTF_8))
        .thenExpand("segment-key-name-mac".getBytes(StandardCharsets.UTF_8), 32));
    System.out.println("hkdf derived_bytes=" + derived.getEncoded().length);

    // A keyed name for a segment key, so persisted keys need not carry the identifier.
    var mac = javax.crypto.Mac.getInstance("HmacSHA256");
    mac.init(derived);
    System.out.println("hmac name_bytes=" + mac.doFinal("bench\u001fu0000001".getBytes(StandardCharsets.UTF_8)).length);

    // Can a key be destroyed in place?
    var spec = new SecretKeySpec(dek.getEncoded(), "AES");
    try {
      spec.destroy();
      System.out.println("SecretKeySpec.destroy ok, isDestroyed=" + spec.isDestroyed());
    } catch (javax.security.auth.DestroyFailedException e) {
      System.out.println("SecretKeySpec.destroy threw " + e);
    }
    try {
      dek.destroy();
      System.out.println("KeyGenerator key destroy ok, isDestroyed=" + dek.isDestroyed());
    } catch (javax.security.auth.DestroyFailedException e) {
      System.out.println("KeyGenerator key destroy threw " + e);
    }

    // PKCS12 can hold a secret key entry (the KEK at rest, password-protected).
    var ks = KeyStore.getInstance("PKCS12");
    ks.load(null, null);
    var pw = new KeyStore.PasswordProtection("x".toCharArray());
    ks.setEntry("kek-1", new KeyStore.SecretKeyEntry(kek), pw);
    System.out.println("pkcs12 secret entry=" + (ks.getEntry("kek-1", pw) instanceof KeyStore.SecretKeyEntry));
  }
}
