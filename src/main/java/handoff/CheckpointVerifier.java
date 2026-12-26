package handoff;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;

/**
 * Corrected verifier. The key fix over the original: it takes a FRESH
 * inventory of the receiving workspace and compares the two inventories, so
 * changes outside the originally recorded set (a previously clean tracked
 * file edited, a new untracked test) are detected instead of approved.
 *
 * Outcomes: MATCH (identical), REVIEW_REQUIRED (only REVIEW differences;
 * human review, CI may allow or block by policy), DRIFT_DETECTED (at least
 * one INVALIDATING difference), INDETERMINATE (could not check --
 * git failure, workspace changed mid-verification; never silently MATCH).
 * Branch policy: a branch change with identical HEAD and inventory is REVIEW
 * drift, not invalidating; HEAD change is invalidating.
 */
public final class CheckpointVerifier {

    public static VerificationResult verify(Path repo, Checkpoint cp) {
        return verify(repo, cp, null, () -> {});
    }

    static VerificationResult verify(Path repo, Checkpoint cp, String excludeRel, Runnable afterFirstInventory) {
        List<String> checked = new ArrayList<>(List.of(
                "repository identity (origin remote URL, when present)",
                "HEAD commit", "branch (null = detached)",
                "fresh working-tree inventory via git status --porcelain=v1 -z --untracked-files=all",
                "SHA-256 of worktree bytes and staged (index) bytes for every inventoried path"));
        if (!cp.verificationScope().isEmpty())
            checked.add("verificationScope path prefixes: " + cp.verificationScope());
        List<String> unverified = new ArrayList<>(List.of(
                "ignored files (not reported by git status; out of scope unless un-ignored)",
                "environment variables, runtime/tool versions, external service state",
                "hypotheses and decisions (interpretation, not observation)",
                "checkpoint authenticity (a hash match proves byte equality, not authorship)",
                "submodule contents (path recorded, contents not hashed)"));

        RepositoryState now;
        try {
            now = Git.observe(repo, excludeRel);
        } catch (Exception e) {
            return new VerificationResult(VerificationStatus.INDETERMINATE,
                    List.of("INVALIDATING: could not observe receiving workspace: " + e.getMessage()),
                    checked, unverified);
        }
        afterFirstInventory.run(); // test hook: simulate concurrent modification
        try {
            RepositoryState again = Git.observe(repo, excludeRel);
            if (!again.equals(now))
                return new VerificationResult(VerificationStatus.INDETERMINATE,
                        List.of("INVALIDATING: workspace changed during verification; re-run verify"),
                        checked, unverified);
        } catch (Exception e) {
            return new VerificationResult(VerificationStatus.INDETERMINATE,
                    List.of("INVALIDATING: workspace became unreadable during verification: " + e.getMessage()),
                    checked, unverified);
        }

        RepositoryState was = cp.repository();
        List<String> reasons = new ArrayList<>();
        if (!was.repositoryId().equals(now.repositoryId()))
            reasons.add("INVALIDATING: repository mismatch: checkpoint=" + was.repositoryId()
                    + " current=" + now.repositoryId());
        if (was.repositoryId().startsWith("local-root:"))
            unverified.add("repository identity is root-commit based (no origin remote); clones/forks sharing the root commit share this identity");
        if (!was.head().equals(now.head()))
            reasons.add("INVALIDATING: HEAD moved: checkpoint=" + was.head() + " current=" + now.head());
        if (!Objects.equals(was.branch(), now.branch()))
            reasons.add("REVIEW: branch changed: checkpoint=" + was.branch() + " current=" + now.branch()
                    + " (same-HEAD branch switch does not by itself invalidate evidence)");

        Map<String, FileFingerprint> wasByPath = byPath(was.files());
        Map<String, FileFingerprint> nowByPath = byPath(now.files());
        for (FileFingerprint f : was.files()) {
            FileFingerprint cur = nowByPath.get(f.path());
            String sev = severity(cp, f.path());
            if (cur == null) {
                // Recorded as changed then, absent from inventory now: restored
                // to committed state, or deleted-and-committed, etc.
                reasons.add(sev + ": recorded file no longer differs from HEAD (restored or removed): "
                        + f.path() + " was " + f.status());
            } else if (!f.equals(cur)) {
                reasons.add(sev + ": recorded file changed since checkpoint: " + f.path()
                        + " was " + describe(f) + " now " + describe(cur));
            }
        }
        for (FileFingerprint f : now.files()) {
            if (!wasByPath.containsKey(f.path())) {
                // The original verifier's blind spot: anything outside the
                // recorded set. Now always reported.
                String kind = f.status().equals("untracked") ? "new untracked file"
                        : f.status().equals("renamed") ? "renamed/new path in inventory"
                        : "newly changed tracked file";
                reasons.add(severity(cp, f.path()) + ": " + kind + ": " + f.path() + " (" + f.status() + ")");
            }
        }
        VerificationStatus status = reasons.isEmpty() ? VerificationStatus.MATCH
                : reasons.stream().allMatch(r->r.startsWith("REVIEW:"))
                  ? VerificationStatus.REVIEW_REQUIRED : VerificationStatus.DRIFT_DETECTED;
        return new VerificationResult(status, reasons, checked, unverified);
    }

    /** Inside verificationScope (or no scope declared) => INVALIDATING.
     *  Outside a declared scope => REVIEW: detected, but may not invalidate
     *  the prior evidence. Detection is never suppressed either way. */
    private static String severity(Checkpoint cp, String path) {
        if (cp.verificationScope().isEmpty()) return "INVALIDATING";
        for (String raw : cp.verificationScope()) {
            String prefix=raw.endsWith("/")?raw.substring(0,raw.length()-1):raw;
            if (path.equals(prefix) || path.startsWith(prefix + "/")) return "INVALIDATING";
        }
        return "REVIEW";
    }

    private static Map<String, FileFingerprint> byPath(List<FileFingerprint> files) {
        Map<String, FileFingerprint> m = new LinkedHashMap<>();
        for (FileFingerprint f : files) m.put(f.path(), f);
        return m;
    }
    private static String describe(FileFingerprint f) {
        return f.status() + "/wt=" + shortHash(f.worktreeSha256()) + "/idx=" + shortHash(f.indexSha256());
    }
    private static String shortHash(String h) { return h == null ? "null" : h.substring(0, Math.min(8, h.length())); }

    /** Historical/fresh evidence proof: explicit PASSED outcome for the exact
     * test in a COMPLETE evidence record from one execution, exit 0, and no
     * failed/error outcomes. Declared IDs alone never verify. */
    public static boolean testEvidenceVerified(ExecutionEvidence ev, String requiredTestId) {
        return testEvidenceProblem(ev,requiredTestId)==null;
    }
    public static String testEvidenceProblem(ExecutionEvidence ev, String requiredTestId) {
        if(ev==null) return "missing execution evidence";
        if(!"COMPLETE".equals(ev.evidenceStatus())) return "evidence status is "+ev.evidenceStatus();
        if(ev.exitCode()!=0) return "command exit code was "+ev.exitCode();
        if(ev.testsRun()<1) return "zero tests ran (unknown selector or no execution)";
        // Defense in depth for stored evidence: observed counts, individual
        // outcomes, and the preserved original summary must all agree.
        long passed=ev.testOutcomes().stream().filter(x->x.status()==TestOutcomeStatus.PASSED).count();
        long failed=ev.testOutcomes().stream().filter(x->x.status()==TestOutcomeStatus.FAILED).count();
        long errored=ev.testOutcomes().stream().filter(x->x.status()==TestOutcomeStatus.ERROR).count();
        long skipped=ev.testOutcomes().stream().filter(x->x.status()==TestOutcomeStatus.SKIPPED).count();
        if(ev.testsPassed()!=passed||ev.testsFailed()!=failed||ev.testsErrored()!=errored
                ||ev.testsSkipped()!=skipped||ev.testsRun()!=passed+failed+errored
                ||ev.testOutcomes().size()!=ev.testsRun()+ev.testsSkipped())
            return "inconsistent test counts in execution evidence";
        if((ev.reportedTestsRun()>=0&&ev.reportedTestsRun()!=ev.testOutcomes().size())
                ||(ev.reportedTestsFailed()>=0&&ev.reportedTestsFailed()!=failed)
                ||(ev.reportedTestsErrored()>=0&&ev.reportedTestsErrored()!=errored)
                ||(ev.reportedTestsSkipped()>=0&&ev.reportedTestsSkipped()!=skipped))
            return "reported test summary contradicts parsed outcomes";
        if(ev.reportedTestsFailed()>0||ev.reportedTestsErrored()>0)
            return "reported test summary contains failures or errors";
        List<TestOutcome> requiredOutcomes=ev.testOutcomes().stream()
            .filter(x->x.testId().equals(requiredTestId)).toList();
        if(requiredOutcomes.size()>1) return "duplicate outcomes for required test";
        Optional<TestOutcome> o=requiredOutcomes.stream().findFirst();
        if(o.isEmpty()) return "required test absent from parsed outcomes";
        if(o.get().status()!=TestOutcomeStatus.PASSED) return "required test outcome was "+o.get().status();
        if(ev.testOutcomes().stream().anyMatch(x->x.status()==TestOutcomeStatus.FAILED||x.status()==TestOutcomeStatus.ERROR))
            return "another test failed or errored";
        return null;
    }
}
