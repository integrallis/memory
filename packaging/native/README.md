# Native image packaging

`.github/workflows/native-image.yml` builds `memory` with GraalVM 25.6 for linux-x86_64,
darwin-aarch64 and windows-x86_64. `smoke.sh` runs against a copy of the image alone in its own
directory, and the release ships that one file per platform as `memory-<tag>-<os>-<arch>`
(`.exe` on Windows), with `checksums.txt`.

`../render_templates.py` fills the Homebrew formula and Scoop manifest from a final release's tag and
`checksums.txt`; `../test/test_templates.py` checks that both install the asset the workflow
publishes, under the command name `memory`. Nothing in the release calls the renderer yet: only that
test runs it. Publishing the formula and the manifest is #405 (integrallis/tap) and #406
(integrallis/scoop-bucket).

## Why jsvml / sleef are not shipped (#615)

nativeCompile writes the JDK's vector math library beside the image: `jsvml.dll` on Windows,
`libjsvml.so` on Linux, `libsleef.dylib` on macOS. The release ships the image without it.

What the code shows (models 0.5.22, vectors 0.1.36, this repository's main sources):

- No caller reaches a transcendental lane-wise operation. The only one in the dependencies is
  models' `Simd.unary` (`models-backend-onnx/src/main/java/com/integrallis/models/backend/onnx/Simd.java:319`,
  `lanewise(op)` at :324), and nothing calls it; EXP, TANH, SIN and COS appear only in its scalar
  tail (`Simd.scalar`). The ONNX `Elementwise.exp` and `tanh` go through models' `Activations` (`Elementwise.java:78`,
  `:83`), which names no transcendental `VectorOperators`, with `java.lang.Math` as the fallback
  (`:79`, `:84`); `sin` and `cos` use `java.lang.Math` (`:105`, `:109`). The attention kernel avoids `lanewise(EXP)` on purpose
  (`backend-java/src/main/java/com/integrallis/models/backend/purejava/ops/GroupedQueryAttentionKernel.java:289`)
  and computes `e^x` from plain lane-wise arithmetic. vectors 0.1.36 and this repository's main
  sources name no transcendental `VectorOperators` at all.
- If a caller did reach one, a missing library is not an error. `VectorMathLibrary.Library.getInstance`
  (JDK 25 `jdk.incubator.vector/jdk/incubator/vector/VectorMathLibrary.java:56-68`) catches any
  `Throwable` from loading it and falls back to its Java implementation.
- With the library loaded, the native code would still not run in this image: its address is used
  only through the `VectorSupport.libraryUnaryOp` / `libraryBinaryOp` intrinsics, whose Java bodies
  run the default implementation (`java.base/jdk/internal/vm/vector/VectorSupport.java:339-344`), and
  the image is built with `-H:-VectorAPISupport` (`memory-cli/build.gradle.kts`; GraalVM refuses
  shared arenas together with its Vector API intrinsics, GR-65162).

Not tested: an image with the library beside it. Where the library is present,
`VectorMathLibrary.constructEntry` looks the symbol up through `SymbolLookup.loaderLookup()` and turns
any failure into an `InternalError` (`VectorMathLibrary.java:268-276`); how that lookup behaves inside a
native image has not been exercised. The development build directory
(`memory-cli/build/native/nativeCompile`) has the library beside the binary, so a run from there is
not the shipped configuration; the release, and the smoke test, run the image alone.

The lone-binary smoke runs an embedded remember and recall on all three platforms without the
library. `test_templates.py` fails if the image's effective `VectorAPISupport` setting (the last
uncommented one in `memory-cli/build.gradle.kts` or a `native-image.properties`) is not `-` while the
release still ships the image alone.
