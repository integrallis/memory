- Evidence record `benchmark-results/2027-01-01-domain-agreement-labels` re-scores #812's retained
  domain-agreement plans under a wider, frozen source-grounded labelling rule. The rule keeps
  statements with inner periods and labels facts in either orientation. It supports far more facts
  but yields fewer eligible predicates, because its templates depend on where the extractor drew
  the object span. No cohort has a passing threshold: a null for the method. Post hoc, 20 of the 24
  predicates behind #812's one passing screen (Gemma 3 4B) are extracted in both directions, which
  #812's forward-only labeller could not see. For 18 of them the direction matters; the other two
  (`married`, `spouse`) mix only through the symmetric spouse relation (#53).
