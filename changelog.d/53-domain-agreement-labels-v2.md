- Evidence record `benchmark-results/2027-01-01-domain-agreement-labels-v2` labels every
  FactConsolidation statement with its relation from MQuAKE's published prompts (MIT), independent
  of extractor spans, and re-scores #812's retained domain-agreement plans. No cohort has a screen
  pass that meets the coverage condition, under the frozen rule or its post-hoc
  most-specific-prompt amendment. #812's one pass (Gemma 3 4B at 0.10) does not survive: that
  cohort has at most one positive pair, and many of its predicates are used in both directions
  through an asymmetric relation. Spouse, which is symmetric, is counted apart (#53).
