#!/usr/bin/env bash
# The libraries of Pageboard as another developer uses them: published to mavenLocal(), then
# resolved by the separate build of consumer-checks/ (see its settings.gradle.kts).
# --no-ios-link leaves out the link of the iOS framework, the slow part of these checks; its sources
# are compiled all the same (docs/plans/ci-pr-wait.md).
set -euo pipefail
cd "$(dirname "$0")/.."

ios_link=true
for option in "$@"; do
  case "$option" in
    --no-ios-link) ios_link=false ;;
    *) echo "usage: consumer-checks/check.sh [--no-ios-link]" >&2; exit 1 ;;
  esac
done

./gradlew publishToMavenLocal
if [[ "$ios_link" == true ]]; then
  # The PDFium of the iOS applications, which library-ios links (macOS only)
  if [[ "$(uname -s)" == "Darwin" ]]; then ./gradlew assemblePdfiumXcframework; fi
  ./gradlew -p consumer-checks check
else
  ./gradlew -p consumer-checks check -x :library-ios:linkDebugFrameworkIosSimulatorArm64
fi
