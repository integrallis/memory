- Spring AI Session tool chats are erasable by author (#871). The module keeps each tool call's and
  tool result's call id with its turn, through a new facade `Memory.append(who, session, message,
  turnData)`, and registers them with `WorkingMemorySessions.registerToolCallIds`, so author erasure
  binds results to calls as #861 does. Its session log is now a selected-erasure store:
  `Memory.Builder.erasureStep` takes an `ErasurePurge.RestoreGuard` (it took a
  `Consumer<ErasureCertificate>`; a lambda returning the count it erased is an epoch-only step, as
  before), and `ErasurePurge.RestoreGuard.requireRecordErasure` (new) is a store's pre-check. Log
  events are stamped with the tenant's event count and attributed to the owner they were written
  under, a watermark is frozen with the selection, and log writes and capture wait while an erasure
  holds the segment. The principal's erasure takes their events below the watermark (selected, not
  held by working memory, or recall, summary and compaction events) from every session, restored
  ones included, leaving a tombstone per erased event; capture refuses an erased or pre-erasure
  event; another principal's events and later writes stay, and a log event of an unclassified kind
  refuses the request.
