#!/usr/bin/env bash
# The libraries of Pageboard as another developer uses them, built by the separate build of
# consumer-checks/ (see its settings.gradle.kts):
#   check.sh              every library of the checkout, published to mavenLocal()
#   check.sh --release    a release (VERSION_NAME and gradle/module-versions.properties): checkRelease, then
#                         the modules it publishes with the others from Maven Central
#   check.sh --no-ios-link leaves out the link of the iOS framework, the slow part of these checks;
#                         its sources are compiled all the same (docs/plans/ci-pr-wait.md).
# Other arguments are given to both builds.
set -euo pipefail
cd "$(dirname "$0")/.."

RELEASE=false
IOS_LINK=true
GRADLE_ARGS=()
for arg in "$@"; do
  case "$arg" in
    --release) RELEASE=true ;;
    --no-ios-link) IOS_LINK=false ;;
    *) GRADLE_ARGS+=("$arg") ;;
  esac
done

# The PDFium of the iOS applications, which library-ios links (macOS only)
PDFIUM=()
if [[ "$IOS_LINK" == true && "$(uname -s)" == "Darwin" ]]; then PDFIUM=(assemblePdfiumXcframework); fi
CHECK_ARGS=()
if [[ "$IOS_LINK" == false ]]; then CHECK_ARGS+=(-x :library-ios:linkDebugFrameworkIosSimulatorArm64); fi

if [[ "$RELEASE" == true ]]; then
    ./gradlew checkRelease ${PDFIUM[@]+"${PDFIUM[@]}"} ${GRADLE_ARGS[@]+"${GRADLE_ARGS[@]}"}
    ./gradlew -p consumer-checks check "-Ppageboard.releaseRepository=$PWD/build/release/repository" ${CHECK_ARGS[@]+"${CHECK_ARGS[@]}"} ${GRADLE_ARGS[@]+"${GRADLE_ARGS[@]}"}
else
    ./gradlew publishToMavenLocal ${PDFIUM[@]+"${PDFIUM[@]}"} ${GRADLE_ARGS[@]+"${GRADLE_ARGS[@]}"}
    ./gradlew -p consumer-checks check ${CHECK_ARGS[@]+"${CHECK_ARGS[@]}"} ${GRADLE_ARGS[@]+"${GRADLE_ARGS[@]}"}
fi
