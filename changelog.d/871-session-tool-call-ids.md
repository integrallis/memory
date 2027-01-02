- Spring AI Session tool chats are erasable by author (#871). The module keeps each tool call's and
  tool result's call id with its turn, through a new facade `Memory.append(who, session, message,
  turnData)`, and registers them with `WorkingMemorySessions.registerToolCallIds`, so author erasure
  binds results to calls as #861 does. Its session log is now a selected-erasure store:
  `Memory.Builder.erasureStep` takes an `ErasurePurge.RestoreGuard` (it took a
  `Consumer<ErasureCertificate>`; a lambda returning the count it erased is an epoch-only step, as
  before), and `ErasurePurge.RestoreGuard.requireRecordErasure` (new) is a store's pre-check; the principal's erasure takes from the log the events it selects, the events working
  memory does not hold, and the recall, summary and compaction events made before it, leaving a
  tombstone per erased event; another principal's sessions are untouched, and a log event of an
  unclassified kind refuses the request.
