- The vectors-backed index no longer serves a deleted record from its write log while a collection
  commit is in progress (#460): `commitCollection` cleared the staged deletes before the log, so a
  search in between returned a record that `contains` already reported gone, an erased record
  among them. The log is now dropped first, and a logged record that is no longer live is skipped.
