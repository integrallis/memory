- Author-scoped erasure covers task state (#460). A task's structural session data is declared
  through `WorkingMemorySessions.registerSessionData` (new). A note is staged stamped with its writer
  (`WorkingMemorySessions.stage` now takes the writer's authorship), promoted as its writer's whoever
  settles the task, and erased with them; a settled task's status is stamped with the principal that
  settled it (`recordSettled` now takes that authorship) and is deleted by that author's later
  erasure. Notes and statuses an earlier build wrote, unstamped, still make the erasure refuse.
  `MemoryStore.selectForErasure` and the coordinated `eraseRecords` take the authored staged ids.
