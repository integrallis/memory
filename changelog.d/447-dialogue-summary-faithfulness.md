- The local session summarizer's model selection was measured (#447): eleven general-qualified,
  permissively licensed ModelJars models from SmolLM2 360M to Qwen3.5 4B were run smallest first
  through `LocalSessionSummarizer`, with NLI faithfulness to the dialogue compared against the
  human references on DialogSum and SAMSum. None qualified under the frozen protocol, so no default
  model is selected and `integrallis.memory.session.summarizer.model` stays required. The record is
  `benchmark-results/2027-01-01-447-dialogue-summary-faithfulness`. It also found that Qwen3.5 2B
  Q4_K_M, on its qualified `chatml` route, returns its `<think>` reasoning as the summary.
