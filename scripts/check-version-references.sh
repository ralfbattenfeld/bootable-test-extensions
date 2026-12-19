#!/usr/bin/env bash
#
# Fails when any tracked file references a version of this project's own artifacts that differs from the
# current project version (the <version> of the root POM).
#
# Why this check exists: `mvn versions:set` rewrites every POM, but it cannot touch the references the
# plugin does not know about - the DEPLOYMENT_NAME constants that bake the versioned jar name into the
# integration tests, the versioned snippets in the README / docs / skill assets, the parent versions of the
# template POMs. A release that bumps the version without sweeping those ships tests that deploy a jar name
# that does not exist, so this check turns "remember to grep" into a build failure; it runs in the build
# workflow and again in the release workflow.
#
# The three mechanical reference shapes it checks - each must carry the current version:
#   1. jar / deployment names:  test-bootable-<module>-<version>... (the *IT constants and the doc snippets);
#   2. POM / XML snippets:      an <artifactId>test-bootable-...</artifactId> line followed by a literal
#                               <version>...</version> line - the parent block of every POM and the snippets
#                               of the README, the docs and the skill assets;
#   3. the "latest release `<version>`" line of the agent skill.
#
# Placeholder versions (${...} in the POMs, the {project-version} attribute of the docs - anything with a
# brace) are not literals and are not checked. A line that must keep another version on purpose can opt out
# by carrying the marker "check-version-references:allow".
set -euo pipefail

cd "$(git rev-parse --show-toplevel)"

CURRENT_VERSION="$(bash scripts/project-version.sh)"
if [[ -z "$CURRENT_VERSION" ]]; then
    echo "check-version-references: could not read the project version from pom.xml" >&2
    exit 1
fi

violations="$(
    git ls-files -z | CURRENT_VERSION="$CURRENT_VERSION" xargs -0 awk '
        function report(version, lineno, text) {
            if (version == current) {
                return
            }
            if (index(text, "check-version-references:allow") > 0) {
                return
            }
            printf "%s:%d: version %s, but the project version is %s\n", FILENAME, lineno, version, current
            found = 1
        }
        BEGIN {
            current = ENVIRON["CURRENT_VERSION"]
            found = 0
        }
        {
            line = $0

            # 1. jar / deployment names, e.g. test-bootable-<module>-<version>.jar
            rest = line
            while (match(rest, /test-bootable-[A-Za-z0-9_-]*-[0-9]+\.[0-9]+\.[0-9]+(-SNAPSHOT)?/)) {
                start = RSTART
                len = RLENGTH
                hit = substr(rest, start, len)
                # the version is the tail of the hit, anchored at its end (so -SNAPSHOT stays part of it)
                match(hit, /[0-9]+\.[0-9]+\.[0-9]+(-SNAPSHOT)?$/)
                report(substr(hit, RSTART, RLENGTH), FNR, line)
                rest = substr(rest, start + len)
            }

            # 3. the skill prose: latest release `X.Y.Z`
            rest = line
            while (match(rest, /latest release `[0-9]+\.[0-9]+\.[0-9]+(-SNAPSHOT)?`/)) {
                report(substr(rest, RSTART + 16, RLENGTH - 17), FNR, line)
                rest = substr(rest, RSTART + RLENGTH)
            }

            # 2. our artifactId on the previous line, a literal version on this one
            if (prev ~ /<artifactId>test-bootable[A-Za-z0-9_-]*<\/artifactId>[ \t]*$/) {
                if (match(line, /<version>[^<]*<\/version>/)) {
                    version = substr(line, RSTART, RLENGTH)
                    sub(/^<version>/, "", version)
                    sub(/<\/version>$/, "", version)
                    if (index(version, "{") == 0) {
                        report(version, FNR, line)
                    }
                }
            }
            prev = line
        }
    '
)"

if [[ -n "$violations" ]]; then
    echo "check-version-references: stale version references found (the project version is $CURRENT_VERSION):" >&2
    echo "$violations" >&2
    echo "Run 'mvn versions:set -DnewVersion=$CURRENT_VERSION -DgenerateBackupPoms=false' and update the listed references." >&2
    exit 1
fi

echo "check-version-references: all references carry the project version $CURRENT_VERSION"