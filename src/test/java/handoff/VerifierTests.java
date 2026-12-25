package handoff;

import java.nio.file.*;
import java.util.*;

/** Regression tests for the verifier itself (plain main + assertions). */
public final class VerifierTests {
    static int checks = 0;
    static void check(boolean cond, String name) {
        checks++;
        if (!cond) throw new AssertionError("FAILED: " + name);
        System.out.println("ok - " + name);
    }
    static void sh(Path repo, String... cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).directory(repo.toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes());
        if (p.waitFor() != 0) throw new IllegalStateException(String.join(" ", cmd) + ": " + out);
    }
    static Path repo() throws Exception {
        Path r = Files.createTempDirectory("verifier-test");
        sh(r, "git", "init", "-q");
        sh(r, "git", "config", "user.email", "test@example.com");
        sh(r, "git", "config", "user.name", "Test");
        Files.writeString(r.resolve("SyncClient.java"), "class SyncClient { /* v1 */ }\n");
        Files.writeString(r.resolve("RetryPolicy.java"), "class RetryPolicy {}\n");
        sh(r, "git", "add", "."); sh(r, "git", "commit", "-qm", "base");
        return r;
    }
    static Checkpoint capture(Path r) throws Exception {
        return CheckpointCollector.capture(r, "task-1", "fix cancellation",
                List.of("cancelStopsPendingTransfer passes"), List.of(),
                List.of(new DecisionRecord("check cancel only between retries", "rejected",
                        "regression test still failed")),
                List.of(new Hypothesis("cancel is checked before next write")),
                "session ended", "rerun regression test",
                List.of("SyncClient.java", "SyncClientTest.java"), null);
    }

    public static void main(String[] args) throws Exception {
        // JSON round-trip + strict validation
        Path r = repo();
        Files.writeString(r.resolve("SyncClient.java"), "class SyncClient { /* fix */ }\n");
        Checkpoint cp = capture(r);
        Checkpoint back = Checkpoint.fromJson(cp.toJson());
        check(back.equals(cp), "checkpoint JSON round-trips");
        boolean threw = false;
        try { Checkpoint.fromJson("{\"schemaVersion\":1}"); } catch (Exception e) { threw = true; }
        check(threw, "incomplete checkpoint rejected, not read as clean");
        threw = false;
        try { FileFingerprint.validateRepoRelativePath("../outside.java"); }
        catch (Exception e) { threw = true; }
        check(threw, "../ path escape rejected");

        check(CheckpointVerifier.verify(r, cp).status() == VerificationStatus.MATCH,
                "unchanged workspace MATCHes");

        // The original blind spot: previously clean tracked file edited.
        Files.writeString(r.resolve("RetryPolicy.java"), "class RetryPolicy { /* edit */ }\n");
        VerificationResult drift = CheckpointVerifier.verify(r, cp);
        check(drift.status() == VerificationStatus.DRIFT_DETECTED
                && drift.reasons().toString().contains("RetryPolicy.java"),
                "newly modified clean tracked file detected");
        check(drift.reasons().toString().contains("REVIEW"),
                "out-of-scope change is REVIEW, not silently dropped");
        sh(r, "git", "checkout", "--", "RetryPolicy.java");

        // New untracked regression test appearing.
        Files.writeString(r.resolve("SyncClientTest.java"), "class SyncClientTest {}\n");
        drift = CheckpointVerifier.verify(r, cp);
        check(drift.status() == VerificationStatus.DRIFT_DETECTED
                && drift.reasons().toString().contains("INVALIDATING: new untracked"),
                "new untracked file in scope is INVALIDATING drift");
        Files.delete(r.resolve("SyncClientTest.java"));

        // Filename with spaces + unicode, recorded and unchanged.
        Path r2 = repo();
        Files.writeString(r2.resolve("my file ü.java"), "class X {}\n");
        sh(r2, "git", "add", "."); sh(r2, "git", "commit", "-qm", "add spaced");
        Files.writeString(r2.resolve("my file ü.java"), "class X { /* edit */ }\n");
        Checkpoint cp2 = capture(r2);
        check(cp2.repository().files().stream().anyMatch(f -> f.path().equals("my file ü.java")),
                "filename with spaces/unicode parsed exactly (-z porcelain)");
        check(CheckpointVerifier.verify(r2, cp2).status() == VerificationStatus.MATCH,
                "spaced filename unchanged MATCHes");

        // Original buggy capture mangles the first unstaged entry.
        var orig = OriginalBuggyVerifier.capture(r);
        check(orig.changedFiles().isEmpty(),
                "original trim+substring(3) capture records no files (yncClient.java dropped)");

        // Clean tree: empty inventory is valid and MATCHes; non-repo is INDETERMINATE.
        Path r3 = repo();
        Checkpoint clean = capture(r3);
        check(clean.repository().files().isEmpty(), "clean tree captures empty inventory");
        check(CheckpointVerifier.verify(r3, clean).status() == VerificationStatus.MATCH,
                "legitimately clean checkpoint MATCHes");
        Path notRepo = Files.createTempDirectory("not-a-repo");
        check(CheckpointVerifier.verify(notRepo, clean).status() == VerificationStatus.INDETERMINATE,
                "git failure is INDETERMINATE, never MATCH");
        threw = false;
        try { capture(notRepo); } catch (Exception e) { threw = true; }
        check(threw, "capture in non-repo fails loudly");

        // Test evidence: green exit code without the named test is not verified.
        var evMissing = new ExecutionEvidence("./mvnw -Dtest=SyncClientTest test", ".", 0,
                List.of("SyncClientTest#transfersQueuedChunks"), 1, 1, 0, 0, "Tests run: 1");
        check(!CheckpointVerifier.testEvidenceVerified(evMissing, "SyncClientTest#cancelStopsPendingTransfer"),
                "exit 0 + 1 unrelated test does NOT verify the regression test");
        var evOk = new ExecutionEvidence("./mvnw -Dtest=SyncClientTest#cancelStopsPendingTransfer test",
                ".", 0, List.of("SyncClientTest#cancelStopsPendingTransfer"), 1, 1, 0, 0, "Tests run: 1");
        check(CheckpointVerifier.testEvidenceVerified(evOk, "SyncClientTest#cancelStopsPendingTransfer"),
                "named test present, run and passed verifies");

        // Symlink hashed by target, not followed.
        Path r4 = repo();
        Files.createSymbolicLink(r4.resolve("link.java"), Path.of("SyncClient.java"));
        Checkpoint cp4 = capture(r4);
        check(cp4.repository().files().stream().anyMatch(f -> f.path().equals("link.java")
                && f.worktreeSha256() != null), "untracked symlink recorded by target hash");
        Files.delete(r4.resolve("link.java"));
        Files.createSymbolicLink(r4.resolve("link.java"), Path.of("RetryPolicy.java"));
        check(CheckpointVerifier.verify(r4, cp4).status() == VerificationStatus.DRIFT_DETECTED,
                "symlink retarget detected");

        System.out.println("VerifierTests: all " + checks + " checks passed");
    }
}
