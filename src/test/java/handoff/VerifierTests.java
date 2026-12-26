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
        check(drift.status() == VerificationStatus.REVIEW_REQUIRED
                && drift.reasons().toString().contains("RetryPolicy.java"),
                "newly modified clean tracked file outside scope is REVIEW_REQUIRED");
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
        check(!CheckpointVerifier.testEvidenceVerified(evOk, "SyncClientTest#cancelStopsPendingTransfer"),
                "manually declared test ID without parsed outcome does NOT verify");

        // Symlink hashed by target, not followed.
        Path r4 = repo();
        Files.createSymbolicLink(r4.resolve("link.java"), Path.of("SyncClient.java"));
        Checkpoint cp4 = capture(r4);
        check(cp4.repository().files().stream().anyMatch(f -> f.path().equals("link.java")
                && f.worktreeSha256() != null), "untracked symlink recorded by target hash");
        Files.delete(r4.resolve("link.java"));
        Files.createSymbolicLink(r4.resolve("link.java"), Path.of("RetryPolicy.java"));
        check(CheckpointVerifier.verify(r4, cp4).status() == VerificationStatus.REVIEW_REQUIRED,
                "symlink retarget detected");


        // ---- Named-test evidence: explicit outcomes only ----
        java.util.function.Function<List<TestOutcome>,ExecutionEvidence> evOf=outs->
            new ExecutionEvidence("exec-1","cmd",".","2026-01-01T00:00:00Z","2026-01-01T00:00:01Z",0,
                List.of("SyncClientTest#cancelStopsPendingTransfer"),outs,
                (int)outs.stream().filter(o->o.status()!=TestOutcomeStatus.SKIPPED).count(),
                (int)outs.stream().filter(o->o.status()==TestOutcomeStatus.PASSED).count(),
                (int)outs.stream().filter(o->o.status()==TestOutcomeStatus.FAILED).count(),
                (int)outs.stream().filter(o->o.status()==TestOutcomeStatus.SKIPPED).count(),
                (int)outs.stream().filter(o->o.status()==TestOutcomeStatus.ERROR).count(),
                "COMPLETE",List.of(),"");
        String req="SyncClientTest#cancelStopsPendingTransfer";
        check(CheckpointVerifier.testEvidenceVerified(evOf.apply(List.of(
            new TestOutcome(req,TestOutcomeStatus.PASSED,"surefire"))),req),
            "explicit PASSED outcome verifies required test");
        check(!CheckpointVerifier.testEvidenceVerified(evOf.apply(List.of(
            new TestOutcome(req,TestOutcomeStatus.SKIPPED,"surefire"),
            new TestOutcome("SyncClientTest#transfersQueuedChunks",TestOutcomeStatus.PASSED,"surefire"))),req),
            "required test skipped while unrelated passes does NOT verify");
        check(!CheckpointVerifier.testEvidenceVerified(evOf.apply(List.of(
            new TestOutcome("SyncClientTest#transfersQueuedChunks",TestOutcomeStatus.PASSED,"surefire"))),req),
            "required test absent does NOT verify");
        check(!CheckpointVerifier.testEvidenceVerified(evOf.apply(List.of(
            new TestOutcome(req,TestOutcomeStatus.FAILED,"surefire"))),req),
            "required test failed does NOT verify");
        check(!CheckpointVerifier.testEvidenceVerified(evOf.apply(List.of(
            new TestOutcome(req,TestOutcomeStatus.ERROR,"surefire"))),req),
            "required test errored does NOT verify");
        check(!CheckpointVerifier.testEvidenceVerified(evOf.apply(List.of(
            new TestOutcome(req,TestOutcomeStatus.UNKNOWN,"surefire"))),req),
            "required test unknown outcome does NOT verify");
        check(CheckpointVerifier.testEvidenceProblem(null,req).contains("missing"),
            "missing execution evidence is explicit");
        var zero=new ExecutionEvidence("e","cmd",".",null,null,0,List.of(req),List.of(),0,0,0,0,0,"INCOMPLETE",List.of(),"Tests run: 0");
        check(!CheckpointVerifier.testEvidenceVerified(zero,req),"zero-test unknown selector does NOT verify");

        // Surefire fixtures: attribute order, skipped, failed, malformed, multiple, XXE.
        Path fx=Path.of("src/test/resources/surefire");
        var parsed=SurefireReports.parseFiles(Path.of("."),List.of(fx.resolve("passed/TEST-SyncClientTest.xml")));
        check(parsed.status().equals("COMPLETE")&&parsed.outcomes().size()==2
            &&parsed.outcomes().get(0).status()==TestOutcomeStatus.PASSED
            &&parsed.outcomes().get(1).status()==TestOutcomeStatus.SKIPPED,
            "Surefire fixture parses passed+skipped with either attribute order");
        check(SurefireReports.parseFiles(Path.of("."),List.of(fx.resolve("skipped/TEST-SyncClientTest.xml")))
            .outcomes().get(0).status()==TestOutcomeStatus.SKIPPED,"Surefire skipped fixture");
        check(SurefireReports.parseFiles(Path.of("."),List.of(fx.resolve("failed/TEST-SyncClientTest.xml")))
            .outcomes().get(0).status()==TestOutcomeStatus.FAILED,"Surefire failed fixture");
        check(SurefireReports.parseFiles(Path.of("."),List.of(fx.resolve("malformed/TEST-Bad.xml")))
            .status().equals("MALFORMED"),"malformed Surefire XML is MALFORMED, not passed");
        var multi=SurefireReports.parseFiles(Path.of("."),List.of(
            fx.resolve("multiple/TEST-A.xml"),fx.resolve("multiple/TEST-B.xml")));
        check(multi.outcomes().size()==2&&multi.outcomes().get(1).status()==TestOutcomeStatus.ERROR,
            "multiple Surefire report files parsed");
        check(SurefireReports.parseFiles(Path.of("."),List.of(fx.resolve("xxe/TEST-Xxe.xml")))
            .status().equals("MALFORMED"),"Surefire XXE/DOCTYPE rejected");

        // Collector: plain PASS lines, stale reports excluded, malformed fresh report.
        Path rc=repo();
        var plain=CheckpointCollector.runAndRecord(rc,
            "printf 'PASS SyncClientTest#cancelStopsPendingTransfer\\nTests run: 1, Failures: 0, Errors: 0, Skipped: 0\\n'",
            List.of(req));
        check(CheckpointVerifier.testEvidenceVerified(plain,req),"collector parses plain PASS outcome");
        Files.createDirectories(rc.resolve("target/surefire-reports"));
        Files.copy(fx.resolve("passed/TEST-SyncClientTest.xml"),rc.resolve("target/surefire-reports/TEST-SyncClientTest.xml"));
        var stale=CheckpointCollector.runAndRecord(rc,"true",List.of(req));
        check(stale.testOutcomes().isEmpty()&&!CheckpointVerifier.testEvidenceVerified(stale,req),
            "stale Surefire report from previous run excluded");
        var malformedRun=CheckpointCollector.runAndRecord(rc,
            "printf '<testsuite><testcase' > target/surefire-reports/TEST-SyncClientTest.xml; printf 'Tests run: 1, Failures: 0, Errors: 0, Skipped: 0\\n'",
            List.of(req));
        check(malformedRun.evidenceStatus().equals("MALFORMED")
            &&!CheckpointVerifier.testEvidenceVerified(malformedRun,req),
            "fresh malformed Surefire report blocks verification");
        var unknownSel=CheckpointCollector.runAndRecord(rc,
            "printf 'Tests run: 0, Failures: 0, Errors: 0, Skipped: 0\\n'",List.of(req));
        check(unknownSel.evidenceStatus().equals("INCOMPLETE"),"collector zero-test run is INCOMPLETE");

        // Contradictory fresh output must never verify, even with exit 0.
        var contradictoryFailure=CheckpointCollector.runAndRecord(rc,
            "printf 'PASS SyncClientTest#cancelStopsPendingTransfer\\nTests run: 2, Failures: 1, Errors: 0, Skipped: 0\\n'",
            List.of(req));
        check(contradictoryFailure.evidenceStatus().equals("INCONSISTENT")
            &&contradictoryFailure.reportedTestsRun()==2&&contradictoryFailure.reportedTestsFailed()==1
            &&contradictoryFailure.testsRun()==1&&contradictoryFailure.testsFailed()==0
            &&!CheckpointVerifier.testEvidenceVerified(contradictoryFailure,req),
            "PASS plus summary Failures: 1 is INCONSISTENT and does NOT verify");
        var contradictoryZero=CheckpointCollector.runAndRecord(rc,
            "printf 'PASS SyncClientTest#cancelStopsPendingTransfer\\nTests run: 0, Failures: 0, Errors: 0, Skipped: 0\\n'",
            List.of(req));
        check(contradictoryZero.evidenceStatus().equals("INCONSISTENT")
            &&contradictoryZero.reportedTestsRun()==0
            &&!CheckpointVerifier.testEvidenceVerified(contradictoryZero,req),
            "PASS plus zero-test summary is INCONSISTENT and does NOT verify");
        var partialId=CheckpointCollector.runAndRecord(rc,
            "printf 'PASS SyncClientTest#cancelStopsPendingTransfer-different\\nTests run: 1, Failures: 0, Errors: 0, Skipped: 0\\n'",
            List.of(req));
        check(partialId.testOutcomes().isEmpty()
            &&!CheckpointVerifier.testEvidenceVerified(partialId,req),
            "partial test ID prefix does NOT verify exact required test");
        var inconsistentSurefire=SurefireReports.parseFiles(Path.of("."),
            List.of(fx.resolve("inconsistent/TEST-SyncClientTest.xml")));
        check(inconsistentSurefire.status().equals("INCONSISTENT")
            &&inconsistentSurefire.reportedTestsRun()==2&&inconsistentSurefire.reportedTestsFailed()==1,
            "Surefire totals contradicting testcase outcomes are INCONSISTENT");
        var inconsistentRun=CheckpointCollector.runAndRecord(rc,
            "cp '"+fx.resolve("inconsistent/TEST-SyncClientTest.xml").toAbsolutePath()
                +"' target/surefire-reports/TEST-SyncClientTest.xml",List.of(req));
        check(inconsistentRun.evidenceStatus().equals("INCONSISTENT")
            &&inconsistentRun.reportedTestsFailed()==1
            &&!CheckpointVerifier.testEvidenceVerified(inconsistentRun,req),
            "fresh inconsistent Surefire report blocks verification");
        var storedContradiction=new ExecutionEvidence("exec-x","cmd",".",null,null,0,List.of(req),
            List.of(new TestOutcome(req,TestOutcomeStatus.PASSED,"stdout")),
            1,1,0,0,0,2,1,0,0,"COMPLETE",List.of(),"Tests run: 2, Failures: 1");
        check(!CheckpointVerifier.testEvidenceVerified(storedContradiction,req),
            "stored reported summary contradicting outcomes does NOT verify");
        check(CheckpointCli.resumeAdvice(VerificationStatus.MATCH,5,req,true).contains("NOT VERIFIED (exit 5)")
            &&CheckpointCli.resumeAdvice(VerificationStatus.MATCH,5,req,true).contains("do not resume"),
            "resume advice respects exit 5 even when workspace MATCHes");

        // Scope boundary: src must not match src-backup; README review-only.
        Path rs=repo(); Files.createDirectories(rs.resolve("src")); Files.createDirectories(rs.resolve("src-backup"));
        Files.writeString(rs.resolve("src/A.java"),"class A{}\n"); Files.writeString(rs.resolve("src-backup/B.java"),"class B{}\n");
        Files.writeString(rs.resolve("README.md"),"hi\n"); sh(rs,"git","add","."); sh(rs,"git","commit","-qm","dirs");
        Checkpoint scoped=CheckpointCollector.capture(rs,"scoped","g",List.of(),List.of(),List.of(),List.of(),null,null,List.of("src"),null);
        Files.writeString(rs.resolve("src-backup/B.java"),"class B{int x;}\n");
        check(CheckpointVerifier.verify(rs,scoped).status()==VerificationStatus.REVIEW_REQUIRED,
            "scope src does not match src-backup");
        Files.writeString(rs.resolve("src/A.java"),"class A{int x;}\n");
        check(CheckpointVerifier.verify(rs,scoped).status()==VerificationStatus.DRIFT_DETECTED,
            "in-scope src change is invalidating drift");
        sh(rs,"git","checkout","--","src/A.java","src-backup/B.java");
        Files.writeString(rs.resolve("README.md"),"changed\n");
        check(CheckpointVerifier.verify(rs,scoped).status()==VerificationStatus.REVIEW_REQUIRED,
            "README outside scope is REVIEW_REQUIRED");

        // Invalid schema / missing checkpoint / changed during verification.
        Path badCp=Files.createTempFile("bad-schema",".json"); Files.writeString(badCp,"{\"schemaVersion\":99}");
        check(CheckpointCli.verifyFile(rs,badCp).status()==VerificationStatus.INDETERMINATE,
            "invalid checkpoint schema is INDETERMINATE");
        check(CheckpointCli.verifyFile(rs,rs.resolve("nope.json")).status()==VerificationStatus.INDETERMINATE,
            "missing checkpoint is INDETERMINATE");
        Checkpoint during=CheckpointCollector.capture(rs,"during","g",List.of(),List.of(),List.of(),List.of(),null,null,List.of(),null);
        var duringResult=CheckpointVerifier.verify(rs,during,null,()->{
            try{Files.writeString(rs.resolve("README.md"),"concurrent\n");}catch(Exception e){throw new RuntimeException(e);}});
        check(duringResult.status()==VerificationStatus.INDETERMINATE,
            "workspace modification during verification is INDETERMINATE");

        System.out.println("VerifierTests: all " + checks + " checks passed");
    }
}
