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
package com.integrallis.memory.langchain4j;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A synchronized map of at most a limit of entries: one more forgets the oldest, and each one
 * forgotten is counted (#349).
 */
final class Bounded<K, V> {

  private final int limit;
  private final AtomicLong forgotten;

  /** Guarded by {@code this}. */
  private final LinkedHashMap<K, V> entries = new LinkedHashMap<>();

  /** A map of at most {@code limit} entries; each one forgotten is added to {@code forgotten}. */
  Bounded(int limit, AtomicLong forgotten) {
    if (limit < 1) {
      throw new IllegalArgumentException("limit must be positive");
    }
    this.limit = limit;
    this.forgotten = forgotten;
  }

  synchronized void put(K key, V value) {
    entries.put(key, value);
    Iterator<K> oldest = entries.keySet().iterator();
    while (entries.size() > limit) {
      oldest.next();
      oldest.remove();
      forgotten.incrementAndGet();
    }
  }

  synchronized V remove(K key) {
    return entries.remove(key);
  }

  synchronized int size() {
    return entries.size();
  }
}
