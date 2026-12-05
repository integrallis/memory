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
package com.integrallis.memory.guardfixture;

import com.integrallis.memory.api.model.MemoryRecord;
import java.time.Instant;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.example.guardfixture.ForeignCopier;

/**
 * Negative-control shapes for {@code TrustWritePathConformanceTest} from the #533 review (#537):
 * each carries the old record's metadata, trust included, onto new text. Never called. n1 to n4, n9
 * and n13 were not found before #537.
 */
@SuppressWarnings({"unused", "unchecked"})
public final class EvasionFixture2 {

  private Map<String, String> stash;

  private void stashIt(MemoryRecord old) {
    stash = old.metadata();
  }

  /** n1: through an instance field. */
  MemoryRecord n1ThroughAField(MemoryRecord old, String text) {
    stashIt(old);
    return MemoryRecord.create("n", old.scope(), old.typeId(), text, stash, Instant.EPOCH);
  }

  static final class Builder {
    private Map<String, String> metadata = Map.of();
    private String text = "";
    private MemoryRecord base;

    Builder from(MemoryRecord r) {
      base = r;
      metadata = r.metadata();
      return this;
    }

    Builder text(String t) {
      text = t;
      return this;
    }

    MemoryRecord build() {
      return MemoryRecord.create("n", base.scope(), base.typeId(), text, metadata, Instant.EPOCH);
    }
  }

  /** n2: a builder holding the metadata in a field. */
  MemoryRecord n2ThroughABuilder(MemoryRecord old, String text) {
    return new Builder().from(old).text(text).build();
  }

  /** n3: reflection. */
  MemoryRecord n3Reflection(MemoryRecord old, String text) throws Exception {
    var m =
        MemoryRecord.class.getMethod(
            "create",
            String.class,
            com.integrallis.memory.api.model.MemoryScope.class,
            String.class,
            String.class,
            Map.class,
            Instant.class);
    return (MemoryRecord)
        m.invoke(null, "n", old.scope(), old.typeId(), text, old.metadata(), Instant.EPOCH);
  }

  /** n4: instance helper outside com/integrallis. */
  MemoryRecord n4ForeignInstanceHelper(MemoryRecord old, String text) {
    return new ForeignCopier().copy(old, text);
  }

  /** n5: Map.ofEntries. */
  MemoryRecord n5MapOfEntries(MemoryRecord old, String text) {
    var m = Map.ofEntries(Map.entry("trust", old.metadata().get("trust")));
    return MemoryRecord.create("n", old.scope(), old.typeId(), text, m, Instant.EPOCH);
  }

  /** n6: a stream with Collectors.toMap. */
  MemoryRecord n6StreamToMap(MemoryRecord old, String text) {
    Map<String, String> m =
        old.metadata().entrySet().stream()
            .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    return MemoryRecord.create("n", old.scope(), old.typeId(), text, m, Instant.EPOCH);
  }

  /** n7: withMetadata on a record built elsewhere, value from old. */
  MemoryRecord n7WithMetadataOnFresh(MemoryRecord old, String text) {
    var fresh = MemoryRecord.create("n", old.scope(), old.typeId(), text, Map.of(), Instant.EPOCH);
    return fresh.withMetadata("trust", old.metadata().get("trust"));
  }

  /** n8: implicit flow: a branch on the old trust picks a constant. */
  MemoryRecord n8ImplicitFlow(MemoryRecord old, String text) {
    var fresh = MemoryRecord.create("n", old.scope(), old.typeId(), text, Map.of(), Instant.EPOCH);
    if ("AUTHORITATIVE".equals(old.metadata().get("trust"))) {
      return fresh.withMetadata("trust", "AUTHORITATIVE");
    }
    return fresh;
  }

  /** n9: an anonymous class (not a lambda) supplying the copy. */
  MemoryRecord n9AnonymousClass(MemoryRecord old, String text) {
    Supplier<Map<String, String>> s =
        new Supplier<>() {
          @Override
          public Map<String, String> get() {
            return new java.util.HashMap<>(old.metadata());
          }
        };
    return MemoryRecord.create("n", old.scope(), old.typeId(), text, s.get(), Instant.EPOCH);
  }

  /** n10: a codec round trip: the record, not its metadata, is what flows. */
  MemoryRecord n10CodecRoundTrip(MemoryRecord old, String text) {
    var encoded = com.integrallis.memory.core.codec.MemoryRecordCodec.encode(old);
    return com.integrallis.memory.core.codec.MemoryRecordCodec.decode(
        encoded.replace(old.content(), text));
  }

  /** n11: Trust.of then declared(). */
  MemoryRecord n11TrustOf(MemoryRecord old, String text) {
    var t = com.integrallis.memory.api.provenance.Trust.of(old.metadata());
    return MemoryRecord.create(
        "n", old.scope(), old.typeId(), text, Map.of("trust", t.declared()), Instant.EPOCH);
  }

  /** n12: through an array. */
  MemoryRecord n12ThroughAnArray(MemoryRecord old, String text) {
    Object[] a = {old.metadata()};
    return MemoryRecord.create(
        "n", old.scope(), old.typeId(), text, (Map<String, String>) a[0], Instant.EPOCH);
  }

  /** n13: a MethodHandle. */
  MemoryRecord n13MethodHandle(MemoryRecord old, String text) throws Throwable {
    var mh =
        java.lang.invoke.MethodHandles.lookup()
            .findStatic(
                MemoryRecord.class,
                "create",
                java.lang.invoke.MethodType.methodType(
                    MemoryRecord.class,
                    String.class,
                    com.integrallis.memory.api.model.MemoryScope.class,
                    String.class,
                    String.class,
                    Map.class,
                    Instant.class));
    return (MemoryRecord)
        mh.invoke("n", old.scope(), old.typeId(), text, old.metadata(), Instant.EPOCH);
  }

  /** n14: an Optional map chain. */
  MemoryRecord n14OptionalChain(MemoryRecord old, String text) {
    var m = java.util.Optional.of(old).map(MemoryRecord::metadata).orElseThrow();
    return MemoryRecord.create("n", old.scope(), old.typeId(), text, m, Instant.EPOCH);
  }

  /** n15: copy into a local loop of withMetadata with the key from the old entries. */
  MemoryRecord n15SupplierFieldOnRecordType(MemoryRecord old, String text) {
    Supplier<MemoryRecord> s = () -> old;
    var m = s.get().metadata();
    return MemoryRecord.create("n", old.scope(), old.typeId(), text, m, Instant.EPOCH);
  }
}
