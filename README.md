# Verified AI coding handoff — companion implementation

Small, self-contained companion for the article *"Same Repository, Different
Reality: Why AI Coding Handoffs Fail"*. It captures a checkpoint of an
interrupted coding session (repository state, execution evidence, rejected
approaches, unverified hypotheses) and lets the receiving session verify —
against a **fresh inventory** of its own workspace — whether that evidence
still applies before resuming.

## Requirements

- **Java 21+** (standard library only; no external dependencies, no JSON
  library — a minimal parser/writer is included). Developed and tested with
  OpenJDK 21.0.13.1 (`javac 21.0.13.1`).
- **git on PATH** at runtime (tested with git 2.43.0). The tool shells out to
  `git status --porcelain=v1 -z --untracked-files=all`, `git rev-parse`,
  `git symbolic-ref`, `git remote get-url` and `git show :<path>`.
- A UTF-8 locale for non-ASCII filenames (the scripts set
  `LANG/LC_ALL=C.UTF-8` if unset and pass `-Dsun.jnu.encoding=UTF-8`).
- Maven is **not** required and was not used to produce the results here. In a
  Maven project, the selective regression run from the article is
  `./mvnw -Dtest=SyncClientTest#cancelStopsPendingTransfer test`; the
  collector parses Surefire's `Tests run: …` summary line and
  `target/surefire-reports/TEST-*.xml` testcase ids when present. Actual
  Maven/Surefire execution was not tested on the authoring machine (no Maven
  installed); the bundled example uses a plain-Java test runner that prints
  the same summary format.

## Reproduce

```sh
./build.sh            # compile to out/
./run-tests.sh        # 18 regression checks for the verifier itself
./run-experiment.sh   # full experiment; rewrites RESULTS.md and results.json
./examples/demo-two-workspaces.sh   # same commit, two workspaces, 2 tests vs 1
./examples/sync-client/run-tests.sh # SyncClient regression tests (2 tests)
./examples/sync-client/run-tests.sh 'SyncClientTest#cancelStopsPendingTransfer'
```

The experiment takes ~80 seconds (180 isolated temp Git repositories).
Observed results are in `RESULTS.md` / `results.json`; rerunning regenerates
them from actual runs, never from stored claims.

## Checkpoint store

By default checkpoints live outside every repository at
`~/.ai-checkpoints/<task-id>.json` (override the directory with
`AI_CHECKPOINT_HOME`). They are never committed or pushed. Capture writes
there when `--out` is omitted; inspect/verify/resume find the file from
`--task-id` alone. Put a standing instruction in your project's
`AGENTS.md` ("before resuming a task, run checkpoint verify --task-id
<id> and report drift"), or run verify from a session-start hook, so the
receiving assistant does not depend on a human remembering.

## CLI

```sh
java -cp out handoff.CheckpointCli capture --repo DIR --out checkpoint.json \
  --task-id cancel-fix --goal "cancel stops pending transfer" \
  --criteria "SyncClientTest#cancelStopsPendingTransfer passes" \
  --decision "check cancel only between retries|rejected|regression test still failed" \
  --hypothesis "cancel must clear the pending queue" \
  --stop-reason "switching assistants" --next-step "verify, rerun test, commit" \
  --scope src/SyncClient.java --scope src/SyncClientTest.java \
  --run-command "./mvnw -Dtest=SyncClientTest#cancelStopsPendingTransfer test" \
  --test-id "SyncClientTest#cancelStopsPendingTransfer"

java -cp out handoff.CheckpointCli inspect --checkpoint checkpoint.json
java -cp out handoff.CheckpointCli verify  --repo DIR --checkpoint checkpoint.json \
  --require-test "SyncClientTest#cancelStopsPendingTransfer"
java -cp out handoff.CheckpointCli resume  --repo DIR --checkpoint checkpoint.json
```

Exit codes: `0` MATCH (and required test evidence verified), `2`
DRIFT_DETECTED or required test not verified, `3` INDETERMINATE/error.

**Verification is advisory.** `resume` prints a structured result and a next
step; it cannot force an AI assistant or a human to stop. If you need an
enforced gate, invoke `verify` from your harness/CI and act on the exit code.
A checkpoint also does not transfer code: hashes identify missing work, they
cannot reconstruct it. The patch/commit still has to reach the receiving
workspace by normal means.

Typical receiving-assistant instruction: *"Before resuming task cancel-fix,
run `checkpoint verify` against checkpoint.json in this workspace. If the
result is not MATCH, stop, show me the reasons, and do not edit files."*
(With this build, `checkpoint` = `java -cp out handoff.CheckpointCli`.)

## What is captured / verified

Checkpoint fields (schemaVersion 1): `checkpointId`, `taskId`, `capturedAt`,
`goal`, `completionCriteria[]`, `repository` (`repositoryId`, `head`,
`branch` — null means detached HEAD — `files[]` of `path`, `status`
(modified|staged|untracked|deleted|renamed), `worktreeSha256`,
`indexSha256`), `executionEvidence[]` (`command`, `workingDirectory`,
`exitCode`, `testIds[]`, `testsRun/Passed/Failed/Skipped`, `outputTail`),
`decisions[]` (`approach`, `outcome` rejected|accepted, `evidence`),
`hypotheses[]` (`statement`, `status="unverified"`), `stopReason`,
`nextStep`, `verificationScope[]`. See `examples/example-checkpoint.json`
(a real capture from the two-workspace demo; its HEAD/timestamp are from
that generated fixture repo).

Machine observations (repository state, execution evidence) are captured by
deterministic code. Interpretations (goal, decisions, hypotheses, next step)
are supplied by the developer/assistant and are never treated as verified.

Verification takes a **fresh inventory** of the receiving workspace and
compares inventories, so it detects: HEAD movement, repository mismatch
(origin remote URL; if either side has no remote, identity is reported
unverified rather than failing two local clones for living at different
paths), branch change (REVIEW severity when HEAD/inventory are identical),
recorded files changed/deleted/restored-to-clean, previously clean tracked
files newly modified, new untracked files, renames, staged-content changes
even when worktree bytes are restored (`indexSha256` from `git show :path`),
invalid/incomplete checkpoints, and git failures. Outcomes are `MATCH`,
`DRIFT_DETECTED`, `INDETERMINATE` with structured `reasons` (prefixed
`INVALIDATING:` or `REVIEW:` — detection is not the same as invalidation;
changes outside a declared `verificationScope` are REVIEW), `checkedScope`,
and `unverified`. A second inventory is taken before returning; if the
workspace changed during verification the result is INDETERMINATE.

An empty `files[]` means git succeeded and reported a clean tree. A failed
collection throws / returns INDETERMINATE — it is never silently read as
clean. Likewise a green test exit code is not proof the named test ran:
`--require-test` checks the test id is present, at least one test ran, and
none failed.

## The original bug (kept for comparison)

`OriginalBuggyVerifier` reconstructs the first version's two defects:
capture trimmed the whole `git status --porcelain` output and then took
`substring(3)` as the path (`" M SyncClient.java"` → `"yncClient.java"`,
silently dropped), and verify compared only the recorded file map plus HEAD,
approving anything outside that set unseen. Provenance: the pre-existing
experiment code for the article was Python (`checkpoint.py`/`experiment.py`,
100 trials); these Java results are a new implementation, newly run — see
`RESULTS.md`. Note the original still caught HEAD moves, so "approved
everything" would be inaccurate.

## Limitations and trade-offs

- **Scope:** ignored files are not inventoried (git status does not report
  them), so ignored generated files/config are unverified unless un-ignored.
  Submodule contents are not hashed (path recorded, hashes null). Symlinks
  are hashed by link-target text, never followed. Environment variables,
  runtime/tool versions, dependency caches and external service state are
  not verified; matching working tree + rerun test ≠ environmental
  equivalence. Rename origin paths are not stored (the new path and status
  are; a rename after capture still shows as drift).
- **Cost:** inventory is O(changed + untracked files) plus hashing their
  bytes; on huge repos with many untracked files this is real work. Declare
  a `verificationScope` to separate invalidating drift from review noise,
  but detection is never suppressed.
- **Freshness:** verification is a point-in-time check. Changes after it
  (including by the receiving assistant itself) need a new capture/verify.
  Hypotheses cannot be verified by hashing; they stay labeled unverified.
- **Trust:** checkpoints can contain sensitive paths, command arguments and
  output excerpts. The collector does not deliberately capture credentials,
  but it cannot guarantee a command's output contains none — sanitize before
  sharing, store checkpoints outside the tracked tree where possible (if
  inside, the file is excluded from its own inventory), treat recorded
  commands as untrusted historical evidence and never execute them blindly,
  and remember a hash match proves byte equality, not who authored the
  checkpoint. Paths in a checkpoint are validated repository-relative;
  `../` escapes are rejected.
- **When not to bother:** if the work is committed, pushed, and described in
  a PR/issue with CI evidence, a checkpoint adds little. It earns its keep
  for uncommitted, mid-investigation state handed between sessions/tools.

## Layout

```
src/main/java/handoff/   Model, Json, Git, CheckpointCollector,
                         CheckpointVerifier, OriginalBuggyVerifier, CheckpointCli
src/test/java/handoff/   VerifierTests (regression checks), Experiment
examples/sync-client/    SyncClient + SyncClientTest (plain-Java runner)
examples/demo-two-workspaces.sh, examples/example-checkpoint.json
RESULTS.md, results.json observed experiment output
```
