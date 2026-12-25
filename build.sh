#!/bin/sh
# Build the companion (Java 21+, standard library only; git required at runtime).
set -eu
cd "$(dirname "$0")"
mkdir -p out
javac -d out $(find src/main/java -name '*.java')
echo "built: out/ (run: java -cp out handoff.CheckpointCli capture|inspect|verify|resume ...)"
