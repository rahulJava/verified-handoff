# Verified Handoff

Companion implementation for **“Same Repository, Different Reality: Verify AI Coding Handoffs Before You Resume.”**

## 1. Project overview

Verified Handoff captures a checkpoint when an AI coding session stops and verifies the receiving workspace before another session resumes. It is a plain-Markdown assistant skill plus a Java 21 command-line verifier. It works with Claude, ChatGPT, Codex, Gemini, Cursor, Copilot, or any assistant that can read project files and run shell commands.

## 2. Problem being solved

Same repository and same commit do not always mean the same workspace. One directory may contain an uncommitted fix and a new regression test; another may contain neither, yet its smaller test suite still passes. A summary saying “tests pass” is not evidence that the receiving workspace contains the work or ran the named test.

## 3. Architecture

Three parts connect sessions: the skill tells the receiving assistant to check, the checkpoint records repository fingerprints and explicit test outcomes, and the verifier compares a fresh Git inventory with the checkpoint. Assistants never need to talk directly. Checkpoints are stored outside the repository, scoped by repository identity. Historical test evidence and fresh receiving-workspace test execution are reported separately. Commands stored in checkpoints are never executed automatically.

## 4. Requirements

- Java 21 or newer, including `javac`
- Git on `PATH`
- Bash/sh for scripts
- Optional: Maven for `run-maven-integration.sh` and Maven projects
- Supported: Linux and macOS-style environments with Java 21 and Git. Windows is not tested.

## 5. Installation

One command:

```sh
curl -fsSL https://raw.githubusercontent.com/rahulJava/verified-handoff/main/install.sh | bash
```

Safer alternative: clone, read the installer, then run it locally.

```sh
git clone https://github.com/rahulJava/verified-handoff.git
cd verified-handoff
./install.sh
```

The installer checks Java/Git, installs source and skill under `~/.local/share/verified-handoff` (or `$XDG_DATA_HOME/verified-handoff`), builds the CLI, and installs `~/.local/bin/checkpoint` without sudo. If `~/.local/bin` is not on `PATH`, it prints the export command. Options: `./install.sh --project /path/to/project`, `--prefix DIR`, `--install-dir DIR`, `--help`.

## 6. Quick start

Run this complete example from the cloned repository root. It creates a temporary Git project from the bundled SyncClient example, captures explicit test evidence, discovers the checkpoint, and verifies historical plus fresh evidence.

```sh
export AI_CHECKPOINT_HOME="$(mktemp -d)/store"
DEMO="$(mktemp -d)/sync-demo"
mkdir -p "$DEMO/src"
cp examples/sync-client/src/SyncClient.java examples/sync-client/src/SyncClientTest.java "$DEMO/src/"
cd "$DEMO"
git init -q -b main
git config user.email test@example.com
git config user.name Test
printf 'out/\n' > .gitignore
git add . && git commit -qm base
echo '// local fix marker' >> src/SyncClient.java

checkpoint capture --repo . \
  --goal "cancel stops pending transfer" \
  --scope src/SyncClient.java --scope src/SyncClientTest.java \
  --run-command "javac -d out src/SyncClient.java src/SyncClientTest.java && java -cp out SyncClientTest" \
  --require-test "SyncClientTest#cancelStopsPendingTransfer"

checkpoint discover --repo .

checkpoint verify --repo . --task-id main \
  --require-test "SyncClientTest#cancelStopsPendingTransfer" \
  --fresh-test-command "javac -d out src/SyncClient.java src/SyncClientTest.java && java -cp out SyncClientTest SyncClientTest#cancelStopsPendingTransfer"
```

Expected: capture succeeds, discovery lists task `main`, workspace verification is `MATCH`, historical evidence is `VERIFIED`, fresh verification is `VERIFIED`, exit code `0`. If you installed from source without the wrapper, replace `checkpoint` with `java -cp /path/to/verified-handoff/out handoff.CheckpointCli` after running `./build.sh` there.

## 7. Installing the assistant skill

Install into a project during setup:

```sh
./install.sh --project /path/to/project
```

Or copy manually:

```sh
mkdir -p /path/to/project/skills/verified-handoff
cp skills/verified-handoff/SKILL.md /path/to/project/skills/verified-handoff/SKILL.md
```

Add to the project `AGENTS.md`: “Before resuming work from another AI session, follow `skills/verified-handoff/SKILL.md`. Run checkpoint discovery first. Do not edit code until verification returns MATCH, or the developer explicitly chooses how to handle REVIEW_REQUIRED or drift.” A skill file alone does nothing; it needs an `AGENTS.md` instruction, session-start hook, or developer instruction.

## 8. Checkpoint discovery and lifecycle

Default storage is `~/.ai-checkpoints/<repository-storage-id>/<task-file>.json`, or `$AI_CHECKPOINT_HOME/...`. Repository identity is the normalized origin URL when present; otherwise it is root-commit based. Task filenames include a hash of the original task ID, so slash branches and names such as `a/b` versus `a-b` cannot collide. Branch name is the default task ID; detached HEAD requires `--task-id`. Discovery considers only the current repository, lists multiple same-branch candidates, and warns about other branches without applying them. Every capture is preserved under `history/`; latest replacement is atomic and captures for one task are file-locked. `checkpoint discard --repo . --task-id <id>` archives under `discarded/` and never deletes code. Schema v2 is written; schema v1 checkpoints and legacy flat-store files are read when repository identity matches, but v1 declared test IDs are not execution proof.

## 9. Verification outcomes and exit codes

| Outcome | Exit | Meaning |
|---|---:|---|
| `MATCH` | 0 | Checked workspace identical; required tests also verified if requested |
| `DRIFT_DETECTED` | 2 | At least one invalidating difference, including HEAD/repository change or in-scope change |
| `INDETERMINATE` | 3 | Verification incomplete: invalid/missing checkpoint, Git failure, or workspace changed during verification |
| `REVIEW_REQUIRED` | 4 | Only review-only differences outside declared scope; human review required, CI may allow or block |
| Required test not verified | 5 | Workspace matched/review-only, but historical or fresh named-test proof failed |

Scope matching respects directory boundaries: scope `src` matches `src/A.java`, not `src-backup/B.java`. A changed README outside scope is review-only; a changed in-scope source file is invalidating. Named-test proof requires an explicit `PASSED` outcome from parsed stdout or fresh Surefire reports tied to that command execution. Skipped, absent, failed, errored, unknown, malformed, stale-report, manually declared, zero-test, partial-ID, and internally inconsistent evidence never verify. The original runner/Surefire summary totals are preserved separately from observed outcome counts and must agree with them.

## 10. Running tests

```sh
./run-tests.sh
./run-skill-tests.sh
./examples/demo-two-workspaces.sh
./run-maven-integration.sh
```

Current local results: verifier regression tests **49/49**, skill workflow harness **25/25**, two-workspace demo passes with drift in workspace B and match plus historical/fresh test verification in workspace A. Maven integration requires `mvn` and network on first run; it was attempted locally on 2026-12-25 but Maven Central plugin download failed with an SSL error in this environment, so a real Maven/Surefire execution remains untested locally and is exercised by GitHub Actions.

## 11. Reproducing experiments

```sh
./run-experiment.sh
```

This regenerates `RESULTS.md` and `results.json` from actual isolated Git-repository trials and exits nonzero if observed outcomes differ from expected outcomes. Part A: original verifier caught 25/75 stale cases; corrected verifier caught 75/75 with 0/25 false alarms. Part B: 80/80 expanded trials produced expected outcomes, including review-only outcomes where applicable. Repetitions vary contents/names but repeat operation shapes; this is a regression matrix, not statistical proof.

## 12. Example checkpoint

See `examples/example-checkpoint.json`, regenerated by the two-workspace demo. It is schema v2 and includes repository storage identity, file fingerprints, execution ID/timestamps, explicit per-test outcomes, evidence status, decisions, hypotheses, and verification scope. Its paths, HEAD, and timestamps come from the generated demo fixture.

## 13. Limitations and trust boundaries

A checkpoint does not move or reconstruct code. Ignored files, submodule contents, environment variables, tool versions, dependency caches, and external service state are not verified. Hash equality proves byte equality, not authorship; forged checkpoints are possible. Keep secrets out of goals, commands, and output. Fresh test commands must be trusted project/developer commands; never execute checkpoint-stored commands. Surefire XML parsing rejects DOCTYPE/external entities. Stale Surefire reports are excluded by pre/post-run fingerprints. Verification is advisory unless a harness or CI enforces exit codes.

## 14. Repository structure

```text
install.sh                         one-command installer
build.sh                           compile CLI
run-tests.sh                       verifier regression tests
run-skill-tests.sh                 executable skill workflow harness
run-experiment.sh                  experiment matrix
run-maven-integration.sh           real Maven/Surefire integration
skills/verified-handoff/SKILL.md   assistant skill
src/main/java/handoff/             CLI, collector, verifier, model, Git, Surefire parser
src/test/java/handoff/             regression tests, skill harness, experiment
src/test/resources/surefire/       Surefire XML fixtures
examples/sync-client/              plain-Java SyncClient example
examples/maven-sync-client/         Maven/JUnit SyncClient example
examples/demo-two-workspaces.sh    same-commit/different-workspace demo
examples/example-checkpoint.json   generated schema-v2 checkpoint
RESULTS.md, results.json           generated experiment results
SKILL-TEST-RESULTS.md              generated skill harness results
.github/workflows/ci.yml           GitHub Actions validation
```
