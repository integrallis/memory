# Installing the `memory` command line

`install.sh`, at the root of this repository, installs the `memory` command from a GitHub
Release of integrallis/memory. It is written for POSIX `sh` (its tests run it with `/bin/sh`,
which is dash on Ubuntu), and short enough to read before you run it.

> **No release is published yet.** `install.sh` needs a GitHub Release that carries the binaries
> and a `checksums.txt`, and integrallis/memory has none so far. Until one exists the script has
> nothing to download, so build from source as the [README](../README.md#command-line) shows:
>
> ```bash
> ./gradlew :memory-cli:installDist
> memory-cli/build/install/memory/bin/memory --version
> ```

## Install

Into `~/.local/bin` (no root needed):

```bash
curl -fsSL https://raw.githubusercontent.com/integrallis/memory/main/install.sh | sh
```

Or download the script, read it, then run it:

```bash
curl -fsSLO https://raw.githubusercontent.com/integrallis/memory/main/install.sh
sh install.sh
```

A specific release, or another prefix (the command goes to `PREFIX/bin/memory`):

```bash
sh install.sh --version v0.1.0
sh install.sh --prefix "$HOME/tools"
```

Into `/usr/local/bin`, with `sudo`:

```bash
curl -fsSL https://raw.githubusercontent.com/integrallis/memory/main/install.sh | sh -s -- --sudo
```

Into another directory that needs `sudo` (the command goes to `DIR/bin/memory`):

```bash
sh install.sh --sudo --prefix /opt/memory
```

See what it would do, without downloading or writing anything:

```bash
sh install.sh --dry-run
```

## What it does

1. Detects the OS (`uname -s`: Linux, macOS, Windows through MSYS or Cygwin; WSL reports Linux)
   and the architecture (`uname -m`: x86_64 or aarch64). Any other OS or architecture is not
   refused here; it simply has no native image, so it gets the JVM build (step 2).
2. Downloads `checksums.txt` and the release's native image for that platform,
   `memory-TAG-OS-ARCH` (`.exe` on Windows). Releases build native images for linux-x86_64,
   linux-aarch64, darwin-aarch64 and windows-x86_64. Intel macOS has none (no GraalVM 25 release
   builds it), nor does Windows on ARM. When the release has no native image for the platform, it
   installs the JVM build instead, `memory-TAG-jvm.tar.gz`, if Java 25 or later is installed: the
   `java` in `JAVA_HOME` when that is set, otherwise `java` on `PATH`, which is the one the
   installed launcher runs. Without it the script stops with exit 2 and names the JDK to install,
   before downloading the archive.
3. Checks the download's SHA-256 against the line `checksums.txt` lists for it, using
   `sha256sum`, `shasum -a 256` or `openssl dgst -sha256`.
4. Installs the native image as `~/.local/bin/memory` (mode 755), creating the directory if needed, or as
   `PREFIX/bin/memory` with `--prefix`. With `--sudo` it installs into that same directory with
   `sudo`; `--sudo` without `--prefix` installs to `/usr/local/bin/memory`, since the default
   `~/.local` never needs `sudo`. If the directory is not writable and `--sudo` was not given, the
   script stops with exit 3 before downloading, and installs nothing. The JVM build is unpacked
   into `PREFIX/lib/memory-cli`, staged beside it and renamed into place so a failed copy leaves
   an earlier install working (if the rename fails or the run is interrupted between the two
   renames, the earlier tree is moved back, at once or by the next run), and `PREFIX/bin/memory` is a small wrapper that runs its launcher;
   the launcher passes the JVM flags the CLI needs (`--add-modules=jdk.incubator.vector`,
   `--enable-native-access=ALL-UNNAMED`). Installing a native image removes an earlier JVM build,
   and on Windows switching between the two leaves one command, `memory.exe` or `memory`.
5. Runs `memory --version`, and adds the directory to `PATH` in your shell's rc file
   (`~/.bashrc`, `~/.zshrc`, ...) when that file exists and the directory is not on `PATH` already.

Verification fails closed. A release with no `checksums.txt`, an artifact `checksums.txt` does not
list, a machine with no SHA-256 tool, and a checksum that does not match all stop the install
before anything is written. No flag skips the check.

## Exit codes

| Code | Meaning |
| --- | --- |
| 0 | Installed (with `--dry-run`: the plan was printed). |
| 1 | The download could not be verified: a checksum mismatch, or no way to check it. |
| 2 | The release has no native image for this OS and architecture and Java 25 or later is not installed, or an option is wrong. |
| 3 | Anything else: a download failed, the install directory could not be written, `sudo` is missing. |

## Options and environment

| Option | Environment | Default | |
| --- | --- | --- | --- |
| `--version TAG` | `VERSION` | the latest release | The release to install. |
| `--prefix DIR` | `PREFIX` | `~/.local` (`/usr/local` with `--sudo`) | Install to `DIR/bin/memory`. |
| `--sudo` | | off | Install into the chosen directory with `sudo`. |
| `--dry-run` | | off | Print the plan; download and write nothing. |
| | `MEMORY_INSTALL_BASE_URL` | `https://github.com/integrallis/memory/releases/download` | Where release assets are fetched from, as `BASE/TAG/FILE`. A `file://` URL installs from a release copied to a local directory. |

## Uninstall

```bash
rm ~/.local/bin/memory          # or: sudo rm /usr/local/bin/memory
rm -rf ~/.local/lib/memory-cli  # the JVM build, if that is what was installed
```

The CLI's data (profiles, the embedded store, shell history) lives in `$MEMORY_HOME`, which
defaults to `~/.memory`, and is left in place.
