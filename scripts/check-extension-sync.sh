#!/usr/bin/env bash
#
# Fails when the skill packaged in the bootable-test extension (extensions/bootable-test/skills/) drifts
# apart from the canonical skill package (.agents/skills/bootable-test/).
#
# Why this check exists: the extension distributes a copy of the skill (extension content is downloaded
# into the agent's cache, so it cannot reference files outside its own directory). Two copies of a recipe
# that changes - new layers, new libraries, changed conventions - will silently diverge unless something
# enforces the re-copy, so this check turns "remember to re-copy" into a build failure; it runs in the
# build workflow.
#
# The commands (extensions/bootable-test/commands/) are deliberately NOT copies: they reference the skill
# through ${CLAUDE_PLUGIN_ROOT} and are phrased for consumer projects, so they live their own life.
set -euo pipefail

cd "$(git rev-parse --show-toplevel)"

CANONICAL=".agents/skills/bootable-test"
PACKAGED="extensions/bootable-test/skills/bootable-test"

if [[ ! -d "$CANONICAL" || ! -d "$PACKAGED" ]]; then
    echo "check-extension-sync: missing skill package ($CANONICAL or $PACKAGED)" >&2
    exit 1
fi

if diff -r -q "$CANONICAL" "$PACKAGED" > /dev/null 2>&1; then
    echo "check-extension-sync: the packaged skill matches $CANONICAL"
    exit 0
fi

echo "check-extension-sync: the extension's skill copy differs from $CANONICAL:" >&2
diff -r -q "$CANONICAL" "$PACKAGED" >&2 || true
echo "Update $CANONICAL first, then re-copy it: cp -r $CANONICAL/. $PACKAGED/" >&2
exit 1