# Native image packaging

`.github/workflows/native-image.yml` builds `memory` with GraalVM 25.6 for linux-x86_64,
darwin-aarch64 and windows-x86_64. `smoke.sh` runs against a copy of the image alone in its own
directory, and the release ships that one file per platform as `memory-<tag>-<os>-<arch>`
(`.exe` on Windows), with `checksums.txt`.

`../render_templates.py` fills the Homebrew formula and Scoop manifest from a release's tag and
`checksums.txt`. `../test/test_templates.py` checks that both install the asset the workflow
publishes, under the command name `memory`.

## Why jsvml / sleef are not shipped (#615)

nativeCompile writes the JDK's vector math library beside the image: `jsvml.dll` on Windows,
`libjsvml.so` on Linux, `libsleef.dylib` on macOS. The release does not ship it, and the image never
calls it.

- The code can reach it. Models' ONNX backend (`models-backend-onnx` 0.5.22, `Simd.unary`) calls
  `FloatVector.lanewise` with `EXP`, `TANH`, `SIN` and `COS`. Those operators go through the JDK's
  `VectorMathLibrary`, which on first use loads `jsvml` (x86_64) or `sleef` (aarch64) with
  `System.loadLibrary`.
- A load failure is not an error. `VectorMathLibrary.Library.getInstance` (JDK 25
  `jdk.incubator.vector/jdk/incubator/vector/VectorMathLibrary.java:56-68`) catches any `Throwable`
  from loading the library and falls back to its pure Java implementation.
- A loaded library would not be called either. The native address is used only through
  `VectorSupport.libraryUnaryOp` / `libraryBinaryOp`, which are intrinsics. Their Java bodies
  (`java.base/jdk/internal/vm/vector/VectorSupport.java:339-344`) run the default implementation.
  The image is built with `-H:-VectorAPISupport` (see `memory-cli/build.gradle.kts`: GraalVM refuses
  shared arenas together with its Vector API intrinsics), so nothing intrinsifies them and the Java
  default runs whether the library is present or not.

So shipping the library would change nothing. The lone-binary smoke runs an embedded remember and
recall on all three platforms, which runs the embedder without the library beside it.

This holds only while the intrinsics are off. `test_templates.py` fails if
`-H:-VectorAPISupport` is removed from the build while the release still ships the image alone.
