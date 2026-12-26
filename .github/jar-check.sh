#!/usr/bin/env bash
# Starts summer-sample as the one jar `mvn package` makes and calls it. From the repository root (Git Bash on Windows), after
# `mvn install`:  bash .github/jar-check.sh
set -euo pipefail
cd "$(dirname "$0")/.."
# a second build over the first: nothing that Summer generates may be missing from it
mvn -B -ntp -q -pl summer-sample package -DskipTests
work=$(mktemp -d); app=
trap '[ -z "$app" ] || { kill $app 2>/dev/null; wait $app 2>/dev/null; } || true; rm -rf "$work"' EXIT
cp summer-sample/target/summer-sample.jar .github/native/SampleCheck.java "$work/"    # nothing else is there to help it
cd "$work"
java -jar summer-sample.jar > log 2>&1 & app=$!
java SampleCheck.java || { tail -40 log; exit 1; }
