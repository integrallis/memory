- memory-server's tests that open real model weights (`LocalModelsContextBoundTest`,
  `IndexRouteParityTest`) run in their own task, `realWeightsTest`: one JVM per class with a 2 GB
  heap. `check` depends on it, and `test` no longer runs them. In the shared 512 MB test JVM, beside
  every cached Spring context, whether the chat model fitted depended on which tests ran first, and
  `LocalModelsContextBoundTest` failed with `OutOfMemoryError` on CI. Such a class carries
  `@Tag("real-weights")`, and `RealWeightsTestsRunAloneTest` fails any test that opens real weights
  without it. CI now counts and retains every test task's results, not only `test`'s.
