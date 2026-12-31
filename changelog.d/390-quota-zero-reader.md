- The retrieval-quota record adds AMENDMENT-4, a local-reader attempt with the same Qwen3 8B
  reader that adds a post-hoc quota-0.0 arm, chosen after the frozen q=0.3 gate missed, next to
  its own clean and quota-off arms.
  `summarize.py` judges each attempt's gates on that attempt's own arms, labels which quota bound
  is frozen and which post-hoc, and reports how many of attempt 5's answers are identical to
  attempt 4's (#390).
