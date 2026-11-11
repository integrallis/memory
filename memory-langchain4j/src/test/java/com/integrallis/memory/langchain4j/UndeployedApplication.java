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

import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.WorkingMemorySessions;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;

/**
 * Loaded in a throwaway class loader by {@link NoSweeperThreadTest}: an application that builds a
 * provider and uses it, then is undeployed.
 */
public final class UndeployedApplication implements Runnable {
  @Override
  public void run() {
    var engine =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(8),
            new Bm25TextIndex(),
            RetrievalSettings.defaults());
    var sessions = new WorkingMemorySessions(new InMemoryDocumentStore(), engine);
    var provider =
        MemoryChatMemoryProvider.builder().sessions(sessions).conversationScoped("a", "b").build();
    provider.get("a/b/c").add(dev.langchain4j.data.message.UserMessage.from("hello"));
    provider.sweep();
    engine.close();
  }
}
