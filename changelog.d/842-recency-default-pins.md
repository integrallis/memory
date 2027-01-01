- The server profile's built-in retrieval defaults report recency `off` (#842):
  `MemoryProfile.Retrieval.defaults()` and the profile's recency fallback matched the old `0.80`
  after the library and property defaults changed. Tests now pin the recency-off default in
  `RetrievalSettings`, the facade, the Spring AI auto-configuration and the CLI's embedded store.
  E2E scenarios 275 and 276 tell off from on through recall.
