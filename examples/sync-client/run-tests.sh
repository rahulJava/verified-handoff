#!/bin/sh
# Compile and run the SyncClient regression tests (plain Java, no JUnit).
# Usage: ./run-tests.sh [SyncClientTest#cancelStopsPendingTransfer]
set -eu
export LANG="${LANG:-C.UTF-8}" LC_ALL="${LC_ALL:-C.UTF-8}"
cd "$(dirname "$0")"
mkdir -p out
javac -d out src/SyncClient.java src/SyncClientTest.java
java -Dsun.jnu.encoding=UTF-8 -Dfile.encoding=UTF-8 -cp out SyncClientTest "$@"
