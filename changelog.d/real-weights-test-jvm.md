- memory-server's tests that open real model weights (`LocalModelsContextBoundTest`,
  `IndexRouteParityTest`) run in their own task, `realWeightsTest`: one JVM per class, 2 GB heap,
  native access. `check` depends on it, and `test` no longer runs them. In the shared 512 MB test
  JVM, beside every cached Spring context, whether the chat model fitted depended on which tests ran
  first, and `LocalModelsContextBoundTest` failed with `OutOfMemoryError` on CI.
  - A class goes there by carrying the JUnit tag `real-weights`, in any form JUnit honours. That
    includes a superclass, a `@Nested` or static nested class, a meta-annotation, `value =` or a
    constant. `realWeightsTest` runs the classes JUnit's own discovery resolves the tag on, so it
    and `test` cannot disagree.
  - In the shared JVM, ModelJars' weights-cache property is read through a trap. It records the
    running test and answers with a path no cache can be created under. A test there that reaches
    real weights by any route fails the `test` task, whatever it did with the load failure.
  - `verifyRealWeightsSplit` reads both tasks' results. It requires that no class ran in both,
    that every tagged class ran in `realWeightsTest`, and that one fixture of each tag shape ran
    where expected.
  - CI now counts and retains every test task's results, not only `test`'s, and jacoco includes
    `realWeightsTest`'s execution data.
