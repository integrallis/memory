#!/bin/sh
# POSIX sh installer for the memory CLI (#404).
# Usage: curl -sSL https://raw.githubusercontent.com/integrallis/memory/main/install.sh | sh
#   or:  sh install.sh [--dry-run] [--prefix DIR] [--version VERSION]
#
# Detects OS and architecture, downloads the matching artifact from the latest GitHub Release,
# verifies its checksum, and installs to ~/.local/bin by default.

set -e

DRY_RUN=""
PREFIX="${PREFIX:-$HOME/.local}"
VERSION="${VERSION:-}"
SUDO=""

while [ "$#" -gt 0 ]; do
  case "$1" in
    --dry-run) DRY_RUN="1"; shift ;;
    --prefix) PREFIX="$2"; shift 2 ;;
    --version) VERSION="$2"; shift 2 ;;
    *) echo "Unknown option: $1" >&2; exit 2 ;;
  esac
done

REPO="integrallis/memory"
BINDIR="$PREFIX/bin"

# Detect OS.
OS=""
case "$(uname -s)" in
  Linux*) OS="linux" ;;
  Darwin*) OS="darwin" ;;
  MINGW*|MSYS*|CYGWIN*) OS="windows" ;;
  *) echo "Unsupported OS: $(uname -s)" >&2; exit 2 ;;
esac

# Detect architecture.
ARCH=""
case "$(uname -m)" in
  x86_64|amd64) ARCH="x86_64" ;;
  arm64|aarch64) ARCH="aarch64" ;;
  *) echo "Unsupported architecture: $(uname -m)" >&2; exit 2 ;;
esac

# Resolve version: latest release if not pinned.
if [ -z "$VERSION" ]; then
  if ! command -v curl >/dev/null 2>&1; then
    echo "curl is required" >&2; exit 2
  fi
  VERSION=$(curl -fsSL "https://api.github.com/repos/$REPO/releases/latest" \
    | sed -n 's/.*"tag_name": "\([^"]*\)".*/\1/p')
  if [ -z "$VERSION" ]; then
    echo "Could not determine latest release" >&2; exit 2
  fi
fi

# Artifact names: prefer native image, fall back to JVM jar.
if [ "$OS" = "windows" ]; then
  BINARY="memory-${VERSION}-${OS}-${ARCH}.exe"
  FALLBACK="memory-cli-${VERSION}.jar"
else
  BINARY="memory-${VERSION}-${OS}-${ARCH}"
  FALLBACK="memory-cli-${VERSION}.jar"
fi

CHECKSUMS="checksums.txt"
DOWNLOAD_URL="https://github.com/$REPO/releases/download/$VERSION"
ARTIFACT_URL="$DOWNLOAD_URL/$BINARY"
CHECKSUM_URL="$DOWNLOAD_URL/$CHECKSUMS"

mkdir -p "$BINDIR"

download() {
  if command -v curl >/dev/null 2>&1; then
    curl -fsSL "$1"
  else
    wget -qO- "$1"
  fi
}

# Try the native image first, then the JVM jar.
TMPDIR="${TMPDIR:-/tmp}"
TMPFILE="$TMPDIR/memory-install-$$"

if [ -n "$DRY_RUN" ]; then
  echo "[dry-run] Would install $BINARY to $BINDIR/memory"
  exit 0
fi

echo "Downloading $VERSION for $OS/$ARCH..."

# Download checksums.
if ! download "$CHECKSUM_URL" > "$TMPFILE.checksums" 2>/dev/null; then
  echo "Warning: no checksums.txt found; skipping verification" >&2
  CHECKSUM=""
else
  CHECKSUM=$(grep "$BINARY" "$TMPFILE.checksums" | awk '{print $1}' || true)
fi

# Download the artifact.
if ! download "$ARTIFACT_URL" > "$TMPFILE"; then
  echo "Native image not found, trying JVM jar..." >&2
  ARTIFACT_URL="$DOWNLOAD_URL/$FALLBACK"
  if ! download "$ARTIFACT_URL" > "$TMPFILE"; then
    echo "Could not download artifact" >&2
    rm -f "$TMPFILE" "$TMPFILE.checksums"
    exit 2
  fi
  # Re-check checksum for fallback.
  if [ -n "$CHECKSUM" ]; then
    CHECKSUM=$(grep "$FALLBACK" "$TMPFILE.checksums" | awk '{print $1}' || true)
  fi
  BINARY="$FALLBACK"
fi

# Verify checksum if available.
if [ -n "$CHECKSUM" ]; then
  if command -v sha256sum >/dev/null 2>&1; then
    GOT=$(sha256sum "$TMPFILE" | awk '{print $1}')
  elif command -v shasum >/dev/null 2>&1; then
    GOT=$(shasum -a 256 "$TMPFILE" | awk '{print $1}')
  else
    echo "Warning: no sha256 tool found; skipping verification" >&2
    GOT=""
  fi
  if [ -n "$GOT" ] && [ "$GOT" != "$CHECKSUM" ]; then
    echo "Checksum mismatch! Expected $CHECKSUM, got $GOT" >&2
    rm -f "$TMPFILE" "$TMPFILE.checksums"
    exit 1
  fi
fi

# Install.
if [ "$OS" = "windows" ]; then
  install -m 755 "$TMPFILE" "$BINDIR/memory.exe"
else
  install -m 755 "$TMPFILE" "$BINDIR/memory"
fi

rm -f "$TMPFILE" "$TMPFILE.checksums"

echo "Installed $VERSION to $BINDIR/memory"

# JVM fallback warning.
if [ "$BINARY" = "$FALLBACK" ]; then
  echo "Note: installed the JVM jar. A native image is faster; check if one is available for your platform."
fi

# Smoke test.
if "$BINDIR/memory" --version >/dev/null 2>&1; then
  "$BINDIR/memory" --version
else
  echo "Warning: smoke test failed; check that Java is installed" >&2
fi

# Add to PATH if the directory is not already there.
if [ -n "${SHELL##*/}" ]; then
  RC="$HOME/.${SHELL##*/}rc"
else
  RC="$HOME/.bashrc"
fi
if [ -f "$RC" ] && ! grep -q "$BINDIR" "$RC" 2>/dev/null; then
  echo "export PATH=\"$BINDIR:\$PATH\"" >> "$RC"
  echo "Added $BINDIR to PATH in $RC"
fi

exit 0
