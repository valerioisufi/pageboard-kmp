#!/usr/bin/env bash
# Writes the notes of the release of GitHub of the libraries: how to take them, and the section of the
# version in CHANGELOG.md. Fails when there is no such section.
#
# Usage: notes.sh <version>
set -euo pipefail

VERSION="${1:?usage: notes.sh <version>}"
cd "$(dirname "$0")/../.."

# From "## <version> (<date>)" up to the next section, each paragraph and item on one line: GitHub
# shows every line break of the notes
CHANGES="$(awk -v version="$VERSION" '
    /^## / { found = ($2 == version); next }
    !found { next }
    /^[[:space:]]*$/ { if (line != "") print line; line = ""; if (some) print ""; next }
    /^[[:space:]]*[*-] / { if (line != "") print line; line = $0; some = 1; next }
    { some = 1; text = $0; sub(/^[[:space:]]+/, "", text); line = (line == "" ? text : line " " text) }
    END { if (line != "") print line }
' CHANGELOG.md)"
if [[ -z "${CHANGES//[[:space:]]/}" ]]; then
    echo "CHANGELOG.md has no section ## $VERSION" >&2
    exit 1
fi

cat <<EOF
The libraries are on [Maven Central](https://central.sonatype.com/namespace/io.github.valerioisufi):

\`\`\`kotlin
implementation(platform("io.github.valerioisufi:pageboard-bom:$VERSION"))
implementation("io.github.valerioisufi:pageboard-explorer")
\`\`\`

[Documentation](https://valerioisufi.github.io/pageboard-kmp/)

## Changes

$CHANGES

## Files

\`PDFium.xcframework.zip\` is for the iOS applications that use \`pageboard-pdf\`, \`pageboard-export\` or \`pageboard-export-ui\`: they embed it. The file \`.sha256\` beside it is its checksum.
EOF
