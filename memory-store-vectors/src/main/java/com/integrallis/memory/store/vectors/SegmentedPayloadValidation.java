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
package com.integrallis.memory.store.vectors;

import com.integrallis.vectors.db.storage.Checksums;
import com.integrallis.vectors.db.storage.Manifest;
import com.integrallis.vectors.db.storage.SegmentedPayload;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;

/** Content validation for immutable parts, keeping access failures distinct from corruption. */
final class SegmentedPayloadValidation {
  private SegmentedPayloadValidation() {}

  static String readable(Path directory, Manifest manifest) {
    for (var kind : SegmentedPayload.Kind.values()) {
      Path descriptor = directory.resolve(kind.descriptorName());
      byte[] bytes;
      try (var input = Files.newInputStream(descriptor)) {
        // Bound the actual read, including a concurrently extended file, before parsing it.
        bytes = input.readNBytes(SegmentedPayload.MAX_BYTES + 1);
      } catch (NoSuchFileException missing) {
        return kind.descriptorName() + " missing";
      } catch (IOException failure) {
        throw cannotRead(descriptor, failure);
      }
      long length =
          kind == SegmentedPayload.Kind.VECTORS
              ? manifest.vectorsBinLength()
              : manifest.metadataBinLength();
      long crc =
          kind == SegmentedPayload.Kind.VECTORS
              ? manifest.vectorsBinCrc32()
              : manifest.metadataBinCrc32();
      if (bytes.length != length || bytes.length > SegmentedPayload.MAX_BYTES) {
        return kind.descriptorName() + " invalid descriptor length";
      }
      if (Checksums.ofBytes(bytes) != crc) {
        return kind.descriptorName() + " CRC mismatch";
      }
      SegmentedPayload payload;
      try {
        payload = SegmentedPayload.decode(bytes, kind);
        payload.verifyShape(manifest);
      } catch (IOException invalid) {
        // Only parsing in-memory bytes occurs here; filesystem failures never reach this catch.
        return kind.descriptorName() + " invalid descriptor: " + invalid.getMessage();
      }
      for (int i = 0; i < payload.parts().size(); i++) {
        var expected = payload.parts().get(i);
        Path part = directory.resolve(kind.partName(i));
        Checksums.FileChecksum actual;
        try {
          actual = Checksums.ofFile(part);
        } catch (NoSuchFileException missing) {
          return kind.partName(i) + " missing";
        } catch (IOException failure) {
          throw cannotRead(part, failure);
        }
        if (actual.length() != expected.length()) {
          return kind.partName(i) + " length mismatch";
        }
        if (actual.crc32() != expected.crc32()) {
          return kind.partName(i) + " CRC mismatch";
        }
      }
    }
    return null;
  }

  private static UncheckedIOException cannotRead(Path file, IOException failure) {
    return new UncheckedIOException(
        "cannot read "
            + file
            + " ("
            + failure.getClass().getSimpleName()
            + "); the vectors collection is not treated as damaged and nothing was deleted."
            + " Fix the file's access and reopen.",
        failure);
  }
}
