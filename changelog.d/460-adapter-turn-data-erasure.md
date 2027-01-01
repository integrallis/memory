- Author-scoped erasure erases the data a framework adapter registers about one turn with that turn
  (#460): the LangChain4j chat memory's content parts and tool calls, keyed by the turn's id, no
  longer make the partition refuse as opaque session data. Such data for a turn the session no
  longer holds still refuses. The remaining refusals name their reason: a caller-written summary
  names no source turns, session data the engine does not classify names no author, and a
  deployment store refuses with its own reason (`ErasurePurge.RestoreGuard.recordErasureRefusal`,
  new); the CANTOR receipts one says its receipts keep requests with no author or source-record
  link.
- The answer erased with an author's turn is the whole tool round trip (#460): every tool-call turn,
  tool result and their turn data up to the final answer, not only the first assistant turn. A round
  trip with no final answer held, or one another speaker's turn interrupts, refuses; so does a
  transcript holding a tool result with no question before it.
