- The LangChain4j chat-memory store, the provider's store and the provider's chat memories stamp
  each new user turn when configured to, under the same rule as the capture adapters (#460): a
  speaker hook (`MemoryChatMemoryProvider.Builder.speaker`, the store constructor taking a speaker)
  or the single-person declaration (`MemoryChatMemoryProvider.Builder.speakerIsScopeSubject()`,
  `MemoryChatMemoryStore.speakerIsScopeSubject(scopes)`); unconfigured, they stay unstamped and
  author erasure refuses the partition. This covers window saves, `replaceMessages`, appends and a
  `set` that replaces a shown message. A capture listener built on a provider takes the provider's
  setting. A hidden-turn mark is no longer opaque session data to author erasure, and is removed
  with its turn. When a window does not continue what is stored and is appended whole, only its tail
  after the last turn it shares with the stored transcript (failed and hidden turns included) is
  stamped; the rest, a window sharing no turn, and any window once compaction has folded turns are
  left unstamped, so author erasure refuses rather than attribute an earlier speaker's words to the
  current one; so are a continuing window's new turns that re-send a stored failed or hidden turn,
  which a framework's window never shows. Repeated words otherwise are stamped each time. `update`
  refuses to stamp a turn the change does not hold, and leaves unstamped a turn that re-adds the
  words of a turn the change removed. Library API: `WorkingMemorySessions.replaceMessages`,
  `extendWindow`, `saveWindowChange` and `appendTurn` take the authorship of each new turn, and
  `update` gains a form that stamps the turns it adds. Author erasure also refuses when an unlinked
  assistant turn falls between a question and the next user turn after its last linked answer, since
  it may be one more of that question's answers. Erased words are not fingerprinted: application
  code that keeps its own history and re-saves it after an erasure (`updateMessages` or `set` with
  its own list) can have an erased turn stamped as the current speaker (re-saved in a continuing
  window, re-sent after the last turn a non-continuing window shares, or a folded turn's words
  re-sent after every stored turn). LangChain4j and Spring AI window memories do not re-send erased
  turns; an application holding its own history must drop erased turns from it.
