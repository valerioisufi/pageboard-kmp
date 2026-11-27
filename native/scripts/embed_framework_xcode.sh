#!/usr/bin/env bash
# Copies a dynamic framework (the slice of the current SDK of an xcframework) into the Frameworks
# folder of the app being built by Xcode and signs it with the app identity:
#   embed_framework_xcode.sh <path of the .xcframework> <name of the framework>
# Run from the "Compile Kotlin Framework" build phase through ./gradlew :embedPdfiumForXcode and
# :embedLiteRtLmForXcode.
set -euo pipefail

: "${PLATFORM_NAME:?must be run from an Xcode build phase}"
: "${TARGET_BUILD_DIR:?}" "${FRAMEWORKS_FOLDER_PATH:?}"
XCFRAMEWORK="${1:?the path of the xcframework}"
NAME="${2:?the name of the framework}"

case "$PLATFORM_NAME" in
    iphoneos) SLICE="ios-arm64" ;;
    iphonesimulator) SLICE="ios-arm64-simulator" ;;
    *) echo "Unsupported platform: $PLATFORM_NAME" >&2; exit 1 ;;
esac

SOURCE="$XCFRAMEWORK/$SLICE/$NAME.framework"
DEST_DIR="$TARGET_BUILD_DIR/$FRAMEWORKS_FOLDER_PATH"
mkdir -p "$DEST_DIR"
rsync -a --delete --exclude Headers --exclude Modules --exclude _CodeSignature "$SOURCE" "$DEST_DIR/"

IDENTITY="${EXPANDED_CODE_SIGN_IDENTITY:--}"
if [[ "${CODE_SIGNING_ALLOWED:-YES}" == "YES" ]]; then
    codesign --force --sign "${IDENTITY:--}" --timestamp=none --preserve-metadata=identifier,entitlements "$DEST_DIR/$NAME.framework"
fi
echo "Embedded $DEST_DIR/$NAME.framework"
