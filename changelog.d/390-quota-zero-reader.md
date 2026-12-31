- The retrieval-quota record adds AMENDMENT-4, a local-reader attempt with the same Qwen3 8B
  reader that measures the trust quota at 0.0 next to its own clean and quota-off arms.
  `summarize.py` judges each attempt's gates on that attempt's own arms, and reports how many of
  attempt 5's answers are identical to attempt 4's (#390).
