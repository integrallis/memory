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
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Negative-control shapes for {@code TrustWritePathConformanceTest} that the per-method guard of
 * #515 did not find (#529, from the #515 re-review): each carries the old record's metadata, trust
 * included, onto new text, or sets a key the guard cannot read. Never called.
 */
@SuppressWarnings("unused")
public final class EvasionFixture {

  /** e1: the old metadata passed straight through, no copy at all. */
  MemoryRecord passesMetadataStraight(MemoryRecord old, String text) {
    return MemoryRecord.create("n", old.scope(), old.typeId(), text, old.metadata(), Instant.EPOCH);
  }

  /** e2: a LinkedHashMap copy instead of a HashMap. */
  MemoryRecord copiesWithLinkedHashMap(MemoryRecord old, String text) {
    var m = new LinkedHashMap<String, String>(old.metadata());
    return MemoryRecord.create("n", old.scope(), old.typeId(), text, m, Instant.EPOCH);
  }

  /** e2b: a TreeMap copy. */
  MemoryRecord copiesWithTreeMap(MemoryRecord old, String text) {
    var m = new TreeMap<String, String>(old.metadata());
    return MemoryRecord.create("n", old.scope(), old.typeId(), text, m, Instant.EPOCH);
  }

  /** e2c: a ConcurrentHashMap copy. */
  MemoryRecord copiesWithConcurrentHashMap(MemoryRecord old, String text) {
    var m = new ConcurrentHashMap<String, String>(old.metadata());
    return MemoryRecord.create("n", old.scope(), old.typeId(), text, m, Instant.EPOCH);
  }

  /** e3: Map.copyOf. */
  MemoryRecord copiesWithMapCopyOf(MemoryRecord old, String text) {
    var m = Map.copyOf(old.metadata());
    return MemoryRecord.create("n", old.scope(), old.typeId(), text, m, Instant.EPOCH);
  }

  /** e4: the read in one method, the HashMap copy in a helper. */
  MemoryRecord copiesThroughAHelper(MemoryRecord old, String text) {
    return MemoryRecord.create(
        "n", old.scope(), old.typeId(), text, Helper.copy(old.metadata()), Instant.EPOCH);
  }

  /** e5: the copy inside a lambda, the write outside. */
  MemoryRecord copiesInALambda(MemoryRecord old, String text) {
    java.util.function.Supplier<Map<String, String>> s =
        () -> new java.util.HashMap<>(old.metadata());
    return MemoryRecord.create("n", old.scope(), old.typeId(), text, s.get(), Instant.EPOCH);
  }

  /** e6: the trust key built at run time. */
  MemoryRecord setsTrustWithBuiltKey(MemoryRecord old, String level) {
    return old.withMetadata(new StringBuilder("tsurt").reverse().toString(), level);
  }

  /** e7: the metadata read inside a helper that is handed the whole record. */
  MemoryRecord readsInAHelper(MemoryRecord old, String text) {
    return MemoryRecord.create(
        "n", old.scope(), old.typeId(), text, Helper.metadataOf(old), Instant.EPOCH);
  }

  /** e8: the record written inside a helper that is handed the old metadata. */
  MemoryRecord writesInAHelper(MemoryRecord old, String text) {
    var m = new java.util.HashMap<String, String>();
    m.putAll(old.metadata());
    return Helper.write(old, text, m);
  }

  /** e9: the old record's metadata kept under new text by {@code withContent}. */
  MemoryRecord keepsMetadataUnderNewText(MemoryRecord old, String text) {
    return old.withContent(text);
  }

  /** e10: the canonical constructor, handed the old metadata. */
  MemoryRecord constructsWithOldMetadata(MemoryRecord old, String text) {
    return new MemoryRecord(
        "n",
        old.scope(),
        old.typeId(),
        text,
        old.metadata(),
        old.validity(),
        Instant.EPOCH,
        0L,
        0.5,
        old.access());
  }

  /**
   * Not a finding: the only sanctioned copy, which drops trust and verifications when the text
   * changes. Shows the guard tells it apart from the shapes above.
   */
  MemoryRecord copiesThroughForNewVersion(MemoryRecord old, String text) {
    var m =
        com.integrallis.memory.api.provenance.EngineProvenance.forNewVersion(
            old.metadata(), old.content(), text);
    return MemoryRecord.create("n", old.scope(), old.typeId(), text, m, Instant.EPOCH);
  }

  static final class Helper {
    static Map<String, String> copy(Map<String, String> m) {
      var out = new java.util.HashMap<String, String>(m);
      out.putAll(m);
      return out;
    }

    static Map<String, String> metadataOf(MemoryRecord record) {
      return new LinkedHashMap<>(record.metadata());
    }

    static MemoryRecord write(MemoryRecord old, String text, Map<String, String> metadata) {
      return MemoryRecord.create("n", old.scope(), old.typeId(), text, metadata, Instant.EPOCH);
    }
  }
}
