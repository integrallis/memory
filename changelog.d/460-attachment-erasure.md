- Author-scoped erasure erases session attachments with their turns (#460). An attachment is put
  for a turn (`WorkingMemorySessions.putAttachment(session, turnId, content)`, which replaces the
  unlinked `putAttachment(session, content)`; the LangChain4j chat memory links every large part to
  its turn) and is linked to each turn that puts it: it is deleted once no turn the session holds
  links it, and kept while another speaker's turn still does. A restored copy is hidden, reopens the
  purge and is deleted by it. An attachment an earlier build wrote, linked to no turn, still makes
  the erasure refuse.
