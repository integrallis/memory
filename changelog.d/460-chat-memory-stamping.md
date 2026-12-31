- The LangChain4j chat-memory store, the provider's store and the provider's chat memories stamp
  each new user turn when configured to, under the same rule as the capture adapters (#460): a
  speaker hook (`MemoryChatMemoryProvider.Builder.speaker`, the store constructor taking a speaker)
  or the single-person declaration (`MemoryChatMemoryProvider.Builder.speakerIsScopeSubject()`,
  `MemoryChatMemoryStore.speakerIsScopeSubject(scopes)`); unconfigured, they stay unstamped and
  author erasure refuses the partition. This covers window saves, `replaceMessages`, appends and a
  `set` that replaces a shown message. A capture listener built on a provider takes the provider's
  setting. A hidden-turn mark is no longer opaque session data to author erasure, and is removed
  with its turn. A fresh turn repeating words the session already held (a window appended whole
  because it does not continue what is stored) is left unstamped, so author erasure refuses rather
  than attribute an earlier speaker's words to the current one; `update` refuses to stamp a turn
  the change does not hold, or a held turn's words under a new id. Library API:
  `WorkingMemorySessions.replaceMessages`, `extendWindow`, `saveWindowChange` and `appendTurn`
  take the authorship of each new turn, and `update` gains a form that stamps the turns it adds.
