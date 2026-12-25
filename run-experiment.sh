#!/bin/sh
# Runs the full experiment in isolated temp Git repos and (re)writes
# RESULTS.md and results.json next to this script with observed numbers.
set -eu
export LANG="${LANG:-C.UTF-8}" LC_ALL="${LC_ALL:-C.UTF-8}"
cd "$(dirname "$0")"
./build.sh
mkdir -p out-test
javac -cp out -d out-test $(find src/test/java -name '*.java')
java -Dsun.jnu.encoding=UTF-8 -Dfile.encoding=UTF-8 -cp out:out-test handoff.Experiment "$(pwd)"
