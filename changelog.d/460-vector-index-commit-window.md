- The vectors-backed index no longer serves a record whose delete returned before a search began
  when a collection commit lands mid-read (#460). `commitCollection` cleared the staged deletes
  before the write log, so a search in between returned a logged record that `contains` already
  reported gone; and the engine search, cache hydration and membership load read the collection
  first and filtered against the staged deletes only afterwards, by which time a commit or
  compaction could have cleared them. The log is now dropped first, each of those reads filters
  against the deletes staged when it began as well as against what is live now, and a logged record
  that is no longer live is skipped.
