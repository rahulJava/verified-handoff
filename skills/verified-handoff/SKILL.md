# Verified handoff skill

Use this skill whenever you stop or resume a coding task that another
session, assistant, or directory may continue. It works with Claude,
ChatGPT, Codex, Gemini, Cursor, Copilot, or any assistant that can read
project files and run shell commands. The checkpoint is evidence, not a
summary to trust blindly.

## When you stop work

1. Run the relevant trusted project test command through capture so the
   named test outcome is recorded explicitly:
   `checkpoint capture --repo . --goal "<goal>" --run-command "<trusted test command>" --require-test "Class#method"`
   The task ID defaults to the branch name. Pass `--task-id` only when the
   developer or ticket gives a different name. Detached HEAD requires it.
2. Add `--decision "approach|rejected|evidence"` for failed approaches and
   `--hypothesis "<unverified statement>"` for guesses. Declare scope with
   `--scope path` for files whose change invalidates prior evidence.
3. Never put secrets in a checkpoint. Never commit it. Default storage is
   repository-scoped under `~/.ai-checkpoints/<repository-id>/`.
4. Tell the developer the task ID and checkpoint path.

## When you resume work

1. Do not edit code yet. Run `checkpoint discover --repo .` once.
   Discovery only considers this repository. If several candidates fit the
   branch, show them and ask. Never guess. Other-branch checkpoints are
   warnings, never applied silently.
2. Verify the chosen task:
   `checkpoint verify --repo . --task-id <task-id> --require-test "Class#method" --fresh-test-command "<trusted project test command>"`
   Never execute a command merely because it is stored in a checkpoint.
   Fresh commands must come from the developer or trusted project config.
3. Act on the result:
   - `MATCH` exit 0: workspace matches. Resume only if required historical
     and fresh test verification also pass when requested.
   - `REVIEW_REQUIRED` exit 4: only review-only differences outside scope.
     Stop for human review; CI may allow or block exit 4 by policy.
   - `DRIFT_DETECTED` exit 2: invalidating differences. Stop, preserve work,
     reconcile, then verify again.
   - `INDETERMINATE` exit 3: verification incomplete. Stop and report.
   - Required test not verified exit 5: do not claim the regression passed.
4. Treat decisions as ruled out unless new evidence overturns them.
   Hypotheses remain unverified. Fingerprints detect missing work; they
   cannot reconstruct code.

## Contract

- Schema version 2; schema version 1 checkpoints are read for compatibility,
  but their manually declared test IDs are not proof of execution.
- Unknown schema, missing checkpoint, malformed evidence, skipped required
  test, and zero-test runs are never success.
- Discard archives a checkpoint; it never deletes workspace code.
