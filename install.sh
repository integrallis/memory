#!/bin/sh
# POSIX sh installer for the memory CLI (#404).
# Usage: curl -sSL https://raw.githubusercontent.com/integrallis/memory/main/install.sh | sh
#   or:  sh install.sh [--dry-run] [--prefix DIR] [--version VERSION] [--sudo]
#
# Detects OS and architecture, downloads the matching artifact from a GitHub Release, verifies its
# SHA-256 against the release's checksums.txt, and installs it as PREFIX/bin/memory (PREFIX
# defaults to ~/.local, which never needs sudo). With --sudo it installs into that same directory
# with sudo; --sudo without --prefix or PREFIX means the system prefix, /usr/local. A directory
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
#   2  this OS or architecture is not supported, or the command line is wrong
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
      sed -n '2,32p' "$0" 2>/dev/null | sed 's/^# \{0,1\}//' || true
      exit 0 ;;
    *) echo "Unknown option: $1" >&2; exit 2 ;;
  esac
done

# Detect OS.
SYSTEM="$(uname -s)"
case "$SYSTEM" in
  Linux*) OS="linux" ;;
  Darwin*) OS="darwin" ;;
  MINGW*|MSYS*|CYGWIN*) OS="windows" ;;
  *) fail 2 "unsupported OS: $SYSTEM (supported: Linux, macOS, Windows through MSYS, Cygwin or WSL); build from source instead: https://github.com/$REPO#readme" ;;
esac

# Detect architecture.
MACHINE="$(uname -m)"
case "$MACHINE" in
  x86_64|amd64) ARCH="x86_64" ;;
  arm64|aarch64) ARCH="aarch64" ;;
  *) fail 2 "unsupported architecture: $MACHINE (supported: x86_64, aarch64); build from source instead: https://github.com/$REPO#readme" ;;
esac
# No GraalVM 25 release builds for Intel macOS, so there is no darwin-x86_64 image (#509).
if [ "$OS" = "darwin" ] && [ "$ARCH" = "x86_64" ]; then
  fail 2 "Intel Macs are not supported: the native build is Apple Silicon only on macOS; build from source instead: https://github.com/$REPO#readme"
fi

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

# Artifact names: prefer the native image, fall back to the JVM jar.
if [ "$OS" = "windows" ]; then
  BINARY="memory-${VERSION}-${OS}-${ARCH}.exe"
else
  BINARY="memory-${VERSION}-${OS}-${ARCH}"
fi
FALLBACK="memory-cli-${VERSION}.jar"
DOWNLOAD_URL="$BASE_URL/$VERSION"

if [ -n "$DRY_RUN" ]; then
  if [ -n "$SUDO" ]; then
    echo "[dry-run] Would install $BINARY from $DOWNLOAD_URL to $TARGET with sudo"
  else
    echo "[dry-run] Would install $BINARY from $DOWNLOAD_URL to $TARGET"
  fi
  exit 0
fi

if [ -n "$SUDO" ] && ! command -v sudo >/dev/null 2>&1; then
  fail 3 "installing to $BINDIR needs sudo, which is not installed; pass --prefix DIR with a writable DIR"
fi

WORK="$(mktemp -d 2>/dev/null || mktemp -d -t memory-install)" || fail 3 "cannot create a temporary directory"
trap 'rm -rf "$WORK"' EXIT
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
  echo "No native image $BINARY in $VERSION; trying the JVM jar..." >&2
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
$SUDO install -m 755 "$WORK/asset" "$TARGET" || fail 3 "cannot write $TARGET"

echo "Installed memory $VERSION to $TARGET"
if [ "$ASSET" = "$FALLBACK" ]; then
  echo "Note: installed the JVM jar. A native image is faster; check if one is available for your platform."
fi

# Smoke test.
if "$TARGET" --version 2>/dev/null; then
  :
else
  echo "Warning: '$TARGET --version' failed; check that Java is installed" >&2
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
