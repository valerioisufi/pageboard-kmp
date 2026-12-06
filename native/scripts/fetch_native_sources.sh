#!/usr/bin/env bash
# Downloads, verifies (SHA-256), and extracts the third-party native packages required by
# native/scripts/build_desktop.sh (PDFium, whisper.cpp, libopus, vo-aacenc) without invoking
# Gradle. Used in minimal CI containers (e.g. manylinux_2_28) to avoid booting Gradle and
# downloading Java plugin dependencies.
#
# Usage: native/scripts/fetch_native_sources.sh [platform] [env-file]
#   platform: darwin-aarch64, darwin-x86_64, linux-x86_64, linux-aarch64, windows-x86_64 or
#             windows-aarch64 (default: the host).
#   env-file: optional path where PAGEBOARD_*_DIR=... assignments are written (defaults to stdout).
set -euo pipefail

NATIVE_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ROOT_DIR="$(cd "$NATIVE_DIR/.." && pwd)"

case "$(uname -s)" in
    Darwin) HOST_OS="darwin" ;;
    Linux) HOST_OS="linux" ;;
    MINGW* | MSYS* | CYGWIN*) HOST_OS="windows" ;;
    *) echo "Unsupported host: $(uname -s)" >&2; exit 1 ;;
esac
case "$(uname -m)" in
    arm64 | aarch64) HOST_ARCH="aarch64" ;;
    *) HOST_ARCH="x86_64" ;;
esac

PLATFORM="${1:-$HOST_OS-$HOST_ARCH}"
ENV_FILE="${2:-}"

case "$PLATFORM" in
    darwin-aarch64) PDFIUM_PACKAGE="mac-arm64" ;;
    darwin-x86_64)  PDFIUM_PACKAGE="mac-x64" ;;
    linux-x86_64)   PDFIUM_PACKAGE="linux-x64" ;;
    linux-aarch64)  PDFIUM_PACKAGE="linux-arm64" ;;
    windows-x86_64) PDFIUM_PACKAGE="win-x64" ;;
    windows-aarch64) PDFIUM_PACKAGE="win-arm64" ;;
    *)
        echo "Unsupported platform: $PLATFORM" >&2
        exit 1
        ;;
esac

prop() {
    local file="$1" key="$2"
    local val
    val="$(awk -F= -v k="$key" '$1 == k { sub(/^[^=]*=/, ""); gsub(/\r$/, ""); print; exit }' "$file")"
    if [[ -z "$val" ]]; then
        echo "Missing property '$key' in $file" >&2
        exit 1
    fi
    printf '%s\n' "$val"
}

sha256_file() {
    local file="$1"
    if command -v sha256sum >/dev/null 2>&1; then
        sha256sum "$file" | awk '{ print tolower($1) }'
    elif command -v shasum >/dev/null 2>&1; then
        shasum -a 256 "$file" | awk '{ print tolower($1) }'
    else
        echo "Neither sha256sum nor shasum is installed" >&2
        exit 1
    fi
}

download_verified() {
    local url="$1" expected="$2" dest="$3"
    expected="$(printf '%s' "$expected" | tr '[:upper:]' '[:lower:]')"
    mkdir -p "$(dirname "$dest")"
    if [[ -f "$dest" ]]; then
        local present
        present="$(sha256_file "$dest")"
        if [[ "$present" == "$expected" ]]; then
            return 0
        fi
        rm -f "$dest"
    fi

    local partial="${dest}.part"
    local attempt=1 delay=5
    while true; do
        if curl --fail --location --silent --show-error -o "$partial" "$url"; then
            break
        fi
        rm -f "$partial"
        if [[ $attempt -ge 6 ]]; then
            echo "Failed to download $url after $attempt attempts" >&2
            return 1
        fi
        echo "Download of $url failed (attempt $attempt of 6); retrying in ${delay}s..." >&2
        sleep "$delay"
        delay=$((delay * 2))
        attempt=$((attempt + 1))
    done

    local actual
    actual="$(sha256_file "$partial")"
    if [[ "$actual" != "$expected" ]]; then
        rm -f "$partial"
        echo "Checksum mismatch for $url: expected $expected, got $actual" >&2
        return 1
    fi
    mv -f "$partial" "$dest"
}

# 1. PDFium prebuilt package
PDFIUM_PROPS="$NATIVE_DIR/pdfium/pdfium.properties"
PDFIUM_VERSION="$(prop "$PDFIUM_PROPS" version)"
PDFIUM_SHA256="$(prop "$PDFIUM_PROPS" "sha256.$PDFIUM_PACKAGE")"
PDFIUM_ARCHIVE="$ROOT_DIR/build/pdfium/downloads/$PDFIUM_VERSION/pdfium-$PDFIUM_PACKAGE.tgz"
PDFIUM_URL="https://github.com/bblanchon/pdfium-binaries/releases/download/chromium%2F${PDFIUM_VERSION}/pdfium-${PDFIUM_PACKAGE}.tgz"
PDFIUM_DIR="$ROOT_DIR/build/pdfium/$PDFIUM_PACKAGE"

download_verified "$PDFIUM_URL" "$PDFIUM_SHA256" "$PDFIUM_ARCHIVE"
rm -rf "$PDFIUM_DIR"
mkdir -p "$PDFIUM_DIR"
tar -xzf "$PDFIUM_ARCHIVE" -C "$PDFIUM_DIR"
if [[ "$PDFIUM_PACKAGE" == mac-* && "$HOST_OS" == "darwin" ]]; then
    install_name_tool -id "@rpath/libpdfium.dylib" "$PDFIUM_DIR/lib/libpdfium.dylib"
    codesign --force --sign - "$PDFIUM_DIR/lib/libpdfium.dylib"
fi
test -d "$PDFIUM_DIR/include"

# 2. whisper.cpp source
WHISPER_PROPS="$NATIVE_DIR/whisper/whisper.properties"
WHISPER_VERSION="$(prop "$WHISPER_PROPS" version)"
WHISPER_SHA256="$(prop "$WHISPER_PROPS" sha256)"
WHISPER_ARCHIVE="$ROOT_DIR/build/whisper/downloads/whisper.cpp-$WHISPER_VERSION.tar.gz"
WHISPER_URL="https://github.com/ggml-org/whisper.cpp/archive/refs/tags/v${WHISPER_VERSION}.tar.gz"
WHISPER_SRC_ROOT="$ROOT_DIR/build/whisper/src"
WHISPER_DIR="$WHISPER_SRC_ROOT/whisper.cpp-$WHISPER_VERSION"

download_verified "$WHISPER_URL" "$WHISPER_SHA256" "$WHISPER_ARCHIVE"
rm -rf "$WHISPER_DIR"
mkdir -p "$WHISPER_SRC_ROOT"
tar -xzf "$WHISPER_ARCHIVE" -C "$WHISPER_SRC_ROOT"
test -f "$WHISPER_DIR/LICENSE"

# 3. libopus source
OPUS_PROPS="$NATIVE_DIR/opus/opus.properties"
OPUS_VERSION="$(prop "$OPUS_PROPS" version)"
OPUS_SHA256="$(prop "$OPUS_PROPS" sha256)"
OPUS_ARCHIVE="$ROOT_DIR/build/opus/downloads/opus-$OPUS_VERSION.tar.gz"
OPUS_URL="https://downloads.xiph.org/releases/opus/opus-${OPUS_VERSION}.tar.gz"
OPUS_SRC_ROOT="$ROOT_DIR/build/opus/src"
OPUS_DIR="$OPUS_SRC_ROOT/opus-$OPUS_VERSION"

download_verified "$OPUS_URL" "$OPUS_SHA256" "$OPUS_ARCHIVE"
rm -rf "$OPUS_DIR"
mkdir -p "$OPUS_SRC_ROOT"
tar -xzf "$OPUS_ARCHIVE" -C "$OPUS_SRC_ROOT"
test -f "$OPUS_DIR/COPYING"

# 4. vo-aacenc source
AAC_PROPS="$NATIVE_DIR/aac/aac.properties"
AAC_VERSION="$(prop "$AAC_PROPS" version)"
AAC_SHA256="$(prop "$AAC_PROPS" sha256)"
AAC_ARCHIVE="$ROOT_DIR/build/aac/downloads/vo-aacenc-$AAC_VERSION.tar.gz"
AAC_URL="https://github.com/mstorsjo/vo-aacenc/archive/refs/tags/v${AAC_VERSION}.tar.gz"
AAC_SRC_ROOT="$ROOT_DIR/build/aac/src"
AAC_DIR="$AAC_SRC_ROOT/vo-aacenc-$AAC_VERSION"

download_verified "$AAC_URL" "$AAC_SHA256" "$AAC_ARCHIVE"
rm -rf "$AAC_DIR"
mkdir -p "$AAC_SRC_ROOT"
tar -xzf "$AAC_ARCHIVE" -C "$AAC_SRC_ROOT"
test -f "$AAC_DIR/COPYING"

output=$(cat <<EOF
PAGEBOARD_PDFIUM_DIR=$PDFIUM_DIR
PAGEBOARD_WHISPER_DIR=$WHISPER_DIR
PAGEBOARD_OPUS_DIR=$OPUS_DIR
PAGEBOARD_AAC_DIR=$AAC_DIR
EOF
)

if [[ -n "$ENV_FILE" ]]; then
    mkdir -p "$(dirname "$ENV_FILE")"
    printf '%s\n' "$output" > "$ENV_FILE"
else
    printf '%s\n' "$output"
fi
