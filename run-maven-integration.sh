#!/bin/sh
# Real Maven/Surefire integration: capture evidence from a selective test run,
# then verify historical + fresh evidence. Requires mvn on PATH and network
# on first run to download plugins/dependencies.
set -eu
cd "$(dirname "$0")"
command -v mvn >/dev/null 2>&1 || { echo "mvn not found; Maven integration not run" >&2; exit 3; }
./build.sh
TMP="$(mktemp -d)"; export AI_CHECKPOINT_HOME="$TMP/store"
cp -R examples/maven-sync-client "$TMP/project"
cd "$TMP/project"; git init -q -b main; git config user.email test@example.com; git config user.name Test
printf 'target/\n' > .gitignore; git add .; git commit -qm base; echo "// fix" >> src/main/java/example/SyncClient.java
java -cp "$OLDPWD/out" handoff.CheckpointCli capture --repo . --goal "maven surefire evidence" \
  --scope src/main/java/example/SyncClient.java \
  --run-command "mvn -q -Dtest=SyncClientTest#cancelStopsPendingTransfer test" \
  --require-test "SyncClientTest#cancelStopsPendingTransfer"
java -cp "$OLDPWD/out" handoff.CheckpointCli verify --repo . --task-id main \
  --require-test "SyncClientTest#cancelStopsPendingTransfer" \
  --fresh-test-command "mvn -q -Dtest=SyncClientTest#cancelStopsPendingTransfer test"
echo "Maven/Surefire integration passed"
