#!/usr/bin/env bash
# Gives every pom.xml a version, for a release:  bash .github/set-version.sh 0.1.0
set -euo pipefail
cd "$(dirname "$0")/.."
version=${1:-}
[[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || { echo "not a version: '$version' (0.1.0 is one)"; exit 1; }

# the website shows the pages, and people copy from them: they must name the version that is released
for page in README.md summer-docs/pages/start/getting-started.md summer-docs/pages/live/packaging.md; do
    grep -qF ">$version</version>" "$page" || { echo "$page does not name version $version"; exit 1; }
done
for page in README.md summer-docs/pages/start/getting-started.md; do
    grep -qF -- "-DarchetypeVersion=$version " "$page" || { echo "$page makes projects with another version than $version"; exit 1; }
done

mvn -B -ntp -q org.codehaus.mojo:versions-maven-plugin:2.21.0:set -DnewVersion="$version" -DprocessAllModules=true -DgenerateBackupPoms=false
# summer-app writes it a second time
sed -i "s|<summer.version>[^<]*<|<summer.version>$version<|" summer-app/pom.xml

if grep -rn --include=pom.xml --exclude-dir=target -e '-SNAPSHOT<' pom.xml summer-*; then echo "still a SNAPSHOT"; exit 1; fi
