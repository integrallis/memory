#!/bin/sh
# POSIX sh installer for the memory CLI (#404).
# Usage: curl -sSL https://raw.githubusercontent.com/integrallis/memory/main/install.sh | sh
#   or:  sh install.sh [--dry-run] [--prefix DIR] [--version VERSION] [--sudo]
#
# Detects OS and architecture, downloads the matching artifact from a GitHub Release, verifies its
# SHA-256 against the release's checksums.txt, and installs it as PREFIX/bin/memory (PREFIX
# defaults to ~/.local, which never needs sudo). Where the release has no native image for the
# platform (Intel macOS, or any OS or architecture no release builds), it installs the JVM build
# instead when Java JAVA_MAJOR (below) or later is installed: the archive unpacked into
# PREFIX/lib/memory-cli, and PREFIX/bin/memory a wrapper that runs its launcher, which passes the
# JVM flags the CLI needs. Without that Java it stops with exit 2. With --sudo it installs into
# that same directory with sudo; --sudo without --prefix or PREFIX means the system prefix, /usr/local. A directory
# that is not writable without --sudo stops the install (exit 3); it never switches to another.
#
# Verification fails closed: a release without checksums.txt, an artifact checksums.txt does not
# list, a host without a SHA-256 tool (sha256sum, shasum or openssl) and a mismatch all stop the
# install before anything is written.
#
# Exit codes:
#   0  installed (or, with --dry-run, the plan printed)
#   1  the artifact could not be verified: a checksum mismatch, a release without checksums.txt
#      (HTTP 404, or no such file under a file:// URL), an artifact checksums.txt does not list,
#      or no SHA-256 tool
#   2  the release has no native image for this OS and architecture and no Java JAVA_MAJOR or
#      later is installed, uname names no OS or architecture, or the command line is wrong
#   3  any other failure: a download that failed (any other HTTP status, a server that cannot be
#      reached, a local file that cannot be read), the install directory, sudo
#
# Environment:
#   PREFIX                    the install prefix when --prefix is not given (default ~/.local;
#                             /usr/local with --sudo)
#   VERSION                   the release tag when --version is not given (default: the latest)
#   MEMORY_INSTALL_BASE_URL   where release assets are fetched from, as BASE/TAG/FILE (default
#                             https://github.com/integrallis/memory/releases/download); a file://
#                             URL installs from a release copied to a local directory

set -eu

REPO="integrallis/memory"
# The Java feature version the JVM build targets: the build's toolchain (build.gradle.kts,
# JavaLanguageVersion.of). InstallScriptTest reads both, so they cannot drift apart.
JAVA_MAJOR=25
SYSTEM_PREFIX="/usr/local"

DRY_RUN=""
USE_SUDO=""
PREFIX="${PREFIX:-}"
VERSION="${VERSION:-}"
BASE_URL="${MEMORY_INSTALL_BASE_URL:-https://github.com/$REPO/releases/download}"

fail() {
  code="$1"
  shift
  echo "install.sh: $*" >&2
  exit "$code"
}

while [ "$#" -gt 0 ]; do
  case "$1" in
    --dry-run) DRY_RUN="1"; shift ;;
    --sudo) USE_SUDO="1"; shift ;;
    --prefix)
      [ "$#" -ge 2 ] || fail 2 "--prefix needs a directory"
      PREFIX="$2"; shift 2 ;;
    --version)
      [ "$#" -ge 2 ] || fail 2 "--version needs a release tag"
      VERSION="$2"; shift 2 ;;
    -h|--help)
      sed -n '2,36p' "$0" 2>/dev/null | sed 's/^# \{0,1\}//' || true
      exit 0 ;;
    *) echo "Unknown option: $1" >&2; exit 2 ;;
  esac
done

# A uname value as an asset-name part: lower case, anything but a-z 0-9 _ dropped.
name_part() {
  printf '%s' "$1" | tr 'A-Z' 'a-z' | tr -cd 'a-z0-9_'
}

# Detect OS and architecture. A platform these arms do not name is not refused here: it has no
# native image, so it gets the JVM build when Java is installed (#509).
SYSTEM="$(uname -s)"
case "$SYSTEM" in
  Linux*) OS="linux" ;;
  Darwin*) OS="darwin" ;;
  MINGW*|MSYS*|CYGWIN*) OS="windows" ;;
  *) OS="$(name_part "$SYSTEM")" ;;
esac

MACHINE="$(uname -m)"
case "$MACHINE" in
  x86_64|amd64) ARCH="x86_64" ;;
  arm64|aarch64) ARCH="aarch64" ;;
  *) ARCH="$(name_part "$MACHINE")" ;;
esac
[ -n "$OS" ] && [ -n "$ARCH" ] || fail 2 "uname names no OS or architecture ('$SYSTEM', '$MACHINE'); build from source instead: https://github.com/$REPO#readme"

# Where to install: PREFIX/bin. Without --sudo, the nearest directory that exists on the way to
# it (or the directory itself) must be writable, or the install stops before downloading.
writable() {
  dir="$1"
  while [ ! -d "$dir" ]; do
    dir="$(dirname "$dir")"
  done
  [ -w "$dir" ]
}

if [ -z "$PREFIX" ]; then
  if [ -n "$USE_SUDO" ]; then
    PREFIX="$SYSTEM_PREFIX"
  else
    PREFIX="$HOME/.local"
  fi
fi
BINDIR="$PREFIX/bin"
SUDO=""
if [ -n "$USE_SUDO" ]; then
  if [ "$(id -u)" != "0" ]; then
    SUDO="sudo"
  fi
elif ! writable "$BINDIR"; then
  fail 3 "$BINDIR is not writable; rerun with --sudo to install there with sudo, or pass --prefix DIR with a writable DIR; nothing was installed"
fi

TARGET_NAME="memory"
if [ "$OS" = "windows" ]; then
  TARGET_NAME="memory.exe"
fi
TARGET="$BINDIR/$TARGET_NAME"

fetch() {
  # fetch URL FILE: writes the asset at URL to FILE. Status 0 when fetched; 1 when the release
  # does not have it (HTTP 404, or no such file under a file:// URL); 2 for any other failure
  # (another HTTP status, a server that cannot be reached, a local file that cannot be read).
  case "$1" in
    file://*)
      [ -e "${1#file://}" ] || return 1
      cp "${1#file://}" "$2" 2>/dev/null || return 2 ;;
    *)
      if command -v curl >/dev/null 2>&1; then
        http_status=$(curl -sSL -o "$2" -w '%{http_code}' "$1") || http_status="000"
      elif command -v wget >/dev/null 2>&1; then
        if wget -q -S -O "$2" "$1" 2>"$2.response"; then
          http_status="200"
        elif grep -q 'HTTP/[0-9.]* 404' "$2.response" 2>/dev/null; then
          http_status="404"
        else
          http_status="000"
        fi
      else
        fail 3 "curl or wget is required to download $1"
      fi
      case "$http_status" in
        2??) return 0 ;;
        404) return 1 ;;
        *) return 2 ;;
      esac ;;
  esac
}

# Resolve version: latest release if not pinned.
if [ -z "$VERSION" ]; then
  command -v curl >/dev/null 2>&1 || fail 3 "curl is required to find the latest release; pass --version TAG"
  VERSION=$(curl -fsSL "https://api.github.com/repos/$REPO/releases/latest" \
    | sed -n 's/.*"tag_name": *"\([^"]*\)".*/\1/p') || true
  [ -n "$VERSION" ] || fail 3 "could not determine the latest release; pass --version TAG"
fi

# Artifact names: prefer the native image, fall back to the JVM build's archive.
if [ "$OS" = "windows" ]; then
  BINARY="memory-${VERSION}-${OS}-${ARCH}.exe"
else
  BINARY="memory-${VERSION}-${OS}-${ARCH}"
fi
FALLBACK="memory-${VERSION}-jvm.tar.gz"
DOWNLOAD_URL="$BASE_URL/$VERSION"
LIBDIR="$PREFIX/lib/memory-cli"

if [ -n "$DRY_RUN" ]; then
  if [ -n "$SUDO" ]; then
    echo "[dry-run] Would install $BINARY (or, without one, $FALLBACK with Java $JAVA_MAJOR or later) from $DOWNLOAD_URL to $TARGET with sudo"
  else
    echo "[dry-run] Would install $BINARY (or, without one, $FALLBACK with Java $JAVA_MAJOR or later) from $DOWNLOAD_URL to $TARGET"
  fi
  exit 0
fi

# The java the installed launcher runs: JAVA_HOME's when it is set, otherwise java on PATH (the
# Gradle start script's rule). Succeeds when it is Java JAVA_MAJOR or later; otherwise JAVA_FOUND
# says what was found.
suitable_java() {
  if [ -n "${JAVA_HOME:-}" ]; then
    java="$JAVA_HOME/bin/java"
    [ -x "$java" ] || { JAVA_FOUND="no java at JAVA_HOME ($java)"; return 1; }
  else
    java=$(command -v java 2>/dev/null) || { JAVA_FOUND="no java found on PATH"; return 1; }
  fi
  # 'openjdk version "25.0.1" ...'. The old scheme ('java version "1.8.0_392"') reads as 1,
  # which is below JAVA_MAJOR as its real feature version would be.
  java_version=$("$java" -version 2>&1 | sed -n 's/.* version "\([^"]*\)".*/\1/p' | head -n 1)
  major="${java_version%%[.+_-]*}"
  case "$major" in
    ''|*[!0-9]*) JAVA_FOUND="found $java, whose version could not be read"; return 1 ;;
  esac
  JAVA_FOUND="found Java $java_version ($java)"
  [ "$major" -ge "$JAVA_MAJOR" ]
}

if [ -n "$SUDO" ] && ! command -v sudo >/dev/null 2>&1; then
  fail 3 "installing to $BINDIR needs sudo, which is not installed; pass --prefix DIR with a writable DIR"
fi

# A cleanup that fails after the install succeeded is reported, never the exit status.
warn_unless() {
  "$@" || echo "install.sh: warning: could not run: $*" >&2
}

# An upgrade of the JVM build moves LIBDIR aside as LIBDIR.old before renaming the new tree in.
# Whenever LIBDIR is missing and LIBDIR.old exists (a rename that failed, a run interrupted
# between the two renames, or an earlier run that was), the old tree goes back, so a broken
# install is never left in place of a working one.
restore_old() {
  if [ ! -e "$LIBDIR" ] && [ -e "$LIBDIR.old" ]; then
    $SUDO mv "$LIBDIR.old" "$LIBDIR" \
      || echo "install.sh: warning: could not restore $LIBDIR from $LIBDIR.old; move it back by hand" >&2
  fi
}
restore_old

WORK="$(mktemp -d 2>/dev/null || mktemp -d -t memory-install)" || fail 3 "cannot create a temporary directory"
trap 'restore_old; rm -rf "$WORK"' EXIT
trap 'exit 3' HUP INT TERM

echo "Downloading memory $VERSION for $OS/$ARCH..."

status=0
fetch "$DOWNLOAD_URL/checksums.txt" "$WORK/checksums.txt" || status=$?
if [ "$status" -eq 1 ]; then
  fail 1 "cannot verify the download: the release has no checksums.txt at $DOWNLOAD_URL; nothing was installed"
elif [ "$status" -ne 0 ]; then
  fail 3 "download failed: could not fetch checksums.txt from $DOWNLOAD_URL; nothing was installed"
fi

ASSET="$BINARY"
status=0
fetch "$DOWNLOAD_URL/$BINARY" "$WORK/asset" || status=$?
if [ "$status" -eq 1 ]; then
  echo "No native image $BINARY in $VERSION; looking for Java $JAVA_MAJOR or later for the JVM build..." >&2
  JAVA_FOUND=""
  if ! suitable_java; then
    fail 2 "$VERSION has no native image for $OS/$ARCH, and its JVM build needs Java $JAVA_MAJOR or later: $JAVA_FOUND. Install a JDK $JAVA_MAJOR or later (java on PATH, or JAVA_HOME set to it) and rerun; nothing was installed"
  fi
  ASSET="$FALLBACK"
  status=0
  fetch "$DOWNLOAD_URL/$FALLBACK" "$WORK/asset" || status=$?
fi
if [ "$status" -eq 1 ]; then
  fail 3 "download failed: the release has neither $BINARY nor $FALLBACK at $DOWNLOAD_URL"
elif [ "$status" -ne 0 ]; then
  fail 3 "download failed: could not fetch $ASSET from $DOWNLOAD_URL"
fi

# The checksum checksums.txt lists for the asset: lines are "HASH  NAME" (or "HASH *NAME").
EXPECTED=$(awk -v name="$ASSET" '$2 == name || $2 == "*" name { print $1; exit }' "$WORK/checksums.txt")
[ -n "$EXPECTED" ] || fail 1 "cannot verify the download: checksums.txt does not list $ASSET; nothing was installed"

if command -v sha256sum >/dev/null 2>&1; then
  ACTUAL=$(sha256sum "$WORK/asset" | awk '{ print $1 }')
elif command -v shasum >/dev/null 2>&1; then
  ACTUAL=$(shasum -a 256 "$WORK/asset" | awk '{ print $1 }')
elif command -v openssl >/dev/null 2>&1; then
  ACTUAL=$(openssl dgst -sha256 "$WORK/asset" | awk '{ print $NF }')
else
  fail 1 "cannot verify the download: no SHA-256 tool (sha256sum, shasum or openssl) found; nothing was installed"
fi

EXPECTED=$(echo "$EXPECTED" | tr 'A-F' 'a-f')
if [ "$ACTUAL" != "$EXPECTED" ]; then
  fail 1 "checksum mismatch for $ASSET: checksums.txt lists $EXPECTED, the download is $ACTUAL; nothing was installed"
fi

# Install.
$SUDO mkdir -p "$BINDIR" || fail 3 "cannot create $BINDIR"
if [ "$ASSET" = "$FALLBACK" ]; then
  # The JVM build: the archive's single top directory goes to LIBDIR, replacing an earlier one,
  # and PREFIX/bin/memory runs its launcher (no .exe: under MSYS or Cygwin it is a shell script).
  # tar sees relative paths only: Git Bash's GNU tar reads "C:" in a Windows path as a host.
  mkdir "$WORK/jvm" || fail 3 "cannot create a temporary directory"
  (cd "$WORK/jvm" && tar -xzf ../asset) || fail 3 "cannot unpack $ASSET"
  set -- "$WORK/jvm"/*/bin/memory
  [ "$#" -eq 1 ] && [ -f "$1" ] || fail 3 "$ASSET does not hold one bin/memory launcher"
  DIST="${1%/bin/memory}"
  TARGET="$BINDIR/memory"
  quoted=$(printf '%s' "$LIBDIR/bin/memory" | sed "s/'/'\\\\''/g")
  printf '#!/bin/sh\n# The memory CLI JVM build %s, installed by install.sh.\nexec '\''%s'\'' "$@"\n' \
    "$VERSION" "$quoted" > "$WORK/wrapper" || fail 3 "cannot write the launcher wrapper"
  $SUDO mkdir -p "$PREFIX/lib" || fail 3 "cannot create $PREFIX/lib"
  # Staged beside LIBDIR and renamed into place, so a copy that fails leaves the old install whole.
  $SUDO rm -rf "$LIBDIR.new" "$LIBDIR.old" || fail 3 "cannot clear $LIBDIR.new"
  $SUDO cp -R "$DIST" "$LIBDIR.new" || { $SUDO rm -rf "$LIBDIR.new"; fail 3 "cannot write $LIBDIR.new; the earlier install is unchanged"; }
  if [ -e "$LIBDIR" ]; then
    $SUDO mv "$LIBDIR" "$LIBDIR.old" || fail 3 "cannot move $LIBDIR aside"
  fi
  if ! $SUDO mv "$LIBDIR.new" "$LIBDIR"; then
    warn_unless $SUDO rm -rf "$LIBDIR.new"
    restore_old
    fail 3 "cannot move $LIBDIR.new into place; the earlier install was put back"
  fi
  warn_unless $SUDO rm -rf "$LIBDIR.old"
  $SUDO install -m 755 "$WORK/wrapper" "$TARGET" || fail 3 "cannot write $TARGET"
  # Under MSYS or Cygwin an earlier native memory.exe would shadow the wrapper.
  if [ "$OS" = "windows" ]; then
    warn_unless $SUDO rm -f "$BINDIR/memory.exe"
  fi
else
  $SUDO install -m 755 "$WORK/asset" "$TARGET" || fail 3 "cannot write $TARGET"
  # A native image replaces an earlier JVM build: its tree, and under MSYS or Cygwin its wrapper,
  # which is bin/memory beside memory.exe.
  warn_unless $SUDO rm -rf "$LIBDIR" "$LIBDIR.new" "$LIBDIR.old"
  if [ "$OS" = "windows" ]; then
    warn_unless $SUDO rm -f "$BINDIR/memory"
  fi
fi

echo "Installed memory $VERSION to $TARGET"
if [ "$ASSET" = "$FALLBACK" ]; then
  echo "Installed the JVM build into $LIBDIR; it runs on $JAVA_FOUND."
fi

# Smoke test.
if "$TARGET" --version 2>/dev/null; then
  :
else
  echo "Warning: '$TARGET --version' failed" >&2
fi

# Add the directory to PATH in the shell's rc file, unless it is already on PATH or in that file.
case ":$PATH:" in
  *":$BINDIR:"*) ;;
  *)
    RC="$HOME/.bashrc"
    if [ -n "${SHELL:-}" ]; then
      RC="$HOME/.${SHELL##*/}rc"
    fi
    if [ -f "$RC" ] && ! grep -q "$BINDIR" "$RC" 2>/dev/null; then
      echo "export PATH=\"$BINDIR:\$PATH\"" >> "$RC"
      echo "Added $BINDIR to PATH in $RC"
    fi ;;
esac

exit 0
