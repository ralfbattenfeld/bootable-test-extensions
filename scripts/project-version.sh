#!/usr/bin/env bash
#
# Prints the current project version - the <version> of the root POM, the one `mvn versions:set` rewrites.
# Shared by scripts/check-version-references.sh and the release workflow (which compares it against the
# pushed tag), so the version parsing lives in exactly one place.
set -euo pipefail

cd "$(dirname "$0")/.."

# The project <version> sits on the line right after the root <artifactId> of the root POM.
sed -n '/<artifactId>test-bootable-extension<\/artifactId>/{n;s/.*<version>\([^<]*\)<\/version>.*/\1/p;}' pom.xml