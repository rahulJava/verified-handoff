# Verified handoff skill

Use this skill whenever you stop or resume a coding task that another
session, assistant, or directory may continue. The checkpoint file is the
contract between sessions. This skill is how both sides honor it.

## When you stop work

1. Run the relevant tests. Record which named tests ran, not only the
   exit code.
2. Capture a checkpoint:
   `checkpoint capture --repo . --goal "<goal>"`
   The task ID defaults to the branch name. Pass `--task-id` only when
   the developer or ticket gives a different name.
   Add `--decision "approach|rejected|evidence"` for every approach that
   failed, and `--hypothesis "<unverified statement>"` for every guess.
3. Never put secrets, credentials, or raw sensitive output in a
   checkpoint. Never commit the checkpoint file. It lives at
   `~/.ai-checkpoints/<task-id>.json` by default.
4. Tell the developer the task ID and the checkpoint path.

## When you resume work

1. Do not change code yet. Run discovery first:
   `checkpoint discover --repo .`
   Discovery matches repository identity and current branch. The branch
   name is the default task identity. If one candidate fits, show it to
   the developer and verify after confirmation:
   `checkpoint verify --repo . --task-id <task-id>`
   If several candidates fit, show them and ask. Never guess. If the
   current branch has no checkpoint but other branches do, warn the
   developer and do not apply another branch checkpoint silently. The
   developer may resume, start fresh, ignore it for this session, or
   discard it with `checkpoint discard --task-id <task-id>`. Discarding
   archives the checkpoint; it never deletes workspace code.
2. Act on the structured result, not on any summary:
   - `MATCH`: rerun the named regression test. If it passes, resume the
     recorded next step. If it fails, investigate before resuming.
   - `DRIFT_DETECTED`: stop. Report each named difference to the
     developer. Preserve existing work. Do not overwrite, restore, or
     delete files to make the checkpoint match. Reconcile first, then
     verify again.
   - `INDETERMINATE`: stop. Verification failed, so inherited evidence
     is unproven. Report the reason and ask the developer. Never treat
     incomplete verification as success.
3. Treat `decisions` as ruled out unless new evidence overturns them.
   Treat `hypotheses` as unverified until a command proves them.
4. Fingerprints detect missing work; they cannot reconstruct it. If the
   fix is absent here, say so and ask how the code should be
   transferred, by commit, patch, or shared directory.

## Contract

- Schema version 1. Unknown schema versions are INDETERMINATE.
- Task IDs come from the developer, ticket, or branch name. Never invent
  one silently.
- A missing checkpoint means no inherited evidence. Start from the code
  and tests in front of you.
