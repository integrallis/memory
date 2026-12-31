- Author-scoped erasure also erases the author's own session turns (#460): every turn stamped
  with the author, raw or folded into a traced summary, in every stored session of the partition,
  whether or not a record was extracted from it. A typed request keeps a turn whose only retained
  citers are the author's own records; a turn another author's retained record cites (a
  restatement merge) refuses the request, typed or not. The request also refuses while the
  partition holds an unstamped user turn or a summary folding an unstamped turn, and while the
  session store holds a key of a kind author erasure does not classify. A partition whose sessions
  hold only stamped turns, traced summaries and engine-owned staging no longer refuses; task
  state, attachments, opaque summaries/data and CANTOR receipts still refuse before mutation. The
  answer to an erased user turn is erased with it and frozen in the certificate's source turns:
  the assistant turn an adapter linked to that question when it recorded the answer
  (`wm.replyTo.<turn>`; the Spring AI advisor and the LangChain4j listener record the link), or,
  unlinked, the next assistant turn only when no other speaker's user turn, no tool turn, no other
  question's linked answer and no second assistant turn makes that doubtful; an unlinked assistant
  turn after a question's linked answers, before the next user turn, is doubtful too. Otherwise the
  request refuses. Stamps and reply links
  are engine-owned: a save cannot set or change them, a stamp cannot name a turn not in the
  session or re-attribute a stamped one, and a turn's stamp and link leave with the turn. The
  Spring AI capture advisor and the LangChain4j capture listener stamp a user turn only when
  configured to: with a speaker hook (`speaker`), which names each turn's principal, or with
  `speakerIsScopeSubject()`, which declares each conversation its scope subject's alone (asserted
  identity). Without either, their user turns are not stamped and author erasure refuses the
  partition. A new turn reusing an erased turn's identity answers 409, not 500. Library API:
  `MemoryStore.selectForErasure` and `MemoryStore.eraseRecords` (the coverage-validating form)
  take the authored turns and the `WorkingMemorySessions.Replies` that
  `WorkingMemorySessions.replies` returns; the three-argument `selectForErasure` and the
  seven-argument `eraseRecords` are removed. `WorkingMemorySessions.recordExchange` takes the
  asking turn's authorship, `append` gains a form taking the question an answer answers,
  `authoredTurns` and `replies` are added, and `hasStoredState` is removed.
