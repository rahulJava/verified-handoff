package handoff;

import java.nio.file.*;
import java.util.*;
import java.util.function.*;

/**
 * Publication experiment. Isolated temp Git repos, deterministic, no network.
 *
 * Part A reconstructs the article's original 4-category matrix (from the
 * pre-existing Python experiment.py: recorded file mutated / deleted / HEAD
 * moved / no change; 25 trials each = 100, of which 75 stale, 25 controls).
 * Repetitions vary file names and contents per trial, but the operations are
 * the same shape: this is a regression test matrix, not statistical evidence
 * of broad reliability, and RESULTS.md says so.
 *
 * Part B is the expanded matrix from the editorial review (16 scenarios,
 * 5 trials each, contents/names varied). Both the reconstructed original
 * verifier and the corrected verifier run on identical setups; only observed
 * outcomes are recorded.
 */
public final class Experiment {
    record Row(String scenario, int trials, String expected, String original,
               String corrected, int falseAlarms, int missed) {}
    static final List<Row> rowsA = new ArrayList<>(), rowsB = new ArrayList<>();

    static void sh(Path repo, String... cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).directory(repo.toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes());
        if (p.waitFor() != 0) throw new IllegalStateException(String.join(" ", cmd) + ": " + out);
    }
    static String gitOut(Path repo, String... cmd) throws Exception {
        List<String> c = new ArrayList<>(List.of("git", "-C", repo.toString()));
        c.addAll(List.of(cmd));
        Process p = new ProcessBuilder(c).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes());
        if (p.waitFor() != 0) throw new IllegalStateException(c + ": " + out);
        return out.strip();
    }

    /** Base repo: SyncClient.java + RetryPolicy.java + README.md committed,
     *  then SyncClient.java modified (the recorded, in-progress fix). */
    static Path baseRepo(int variant) throws Exception {
        Path r = Files.createTempDirectory("handoff-exp");
        sh(r, "git", "init", "-q");
        sh(r, "git", "config", "user.email", "test@example.com");
        sh(r, "git", "config", "user.name", "Test");
        Files.writeString(r.resolve("SyncClient.java"),
                "class SyncClient { /* v1 variant " + variant + " */ }\n");
        Files.writeString(r.resolve("RetryPolicy.java"), "class RetryPolicy { int n=" + variant + "; }\n");
        Files.writeString(r.resolve("README.md"), "# sync client " + variant + "\n");
        sh(r, "git", "add", "."); sh(r, "git", "commit", "-qm", "base " + variant);
        Files.writeString(r.resolve("SyncClient.java"),
                "class SyncClient { /* cancellation fix variant " + variant + " */ }\n");
        return r;
    }
    static Checkpoint capture(Path r) throws Exception {
        return CheckpointCollector.capture(r, "cancel-fix", "cancel stops pending transfer",
                List.of("SyncClientTest#cancelStopsPendingTransfer passes"), List.of(),
                List.of(), List.of(), "session ended", "verify then rerun test",
                List.of("SyncClient.java", "SyncClientTest.java"), null);
    }

    interface Trial { /** returns [correctedStatus, originalResumeOrNull] */ Object[] run(int variant) throws Exception; }

    static void scenario(List<Row> rows, String name, int trials, String expected, Trial t) throws Exception {
        int correctedOk = 0, origResume = 0, origBlock = 0, origNa = 0, falseAlarms = 0, missed = 0;
        Map<String, Integer> correctedCounts = new TreeMap<>();
        for (int i = 0; i < trials; i++) {
            Object[] res = t.run(i);
            String corrected = (String) res[0];
            Boolean origResumed = (Boolean) res[1];
            correctedCounts.merge(corrected, 1, Integer::sum);
            if (corrected.equals(expected)) correctedOk++;
            else if (expected.equals("MATCH")) falseAlarms++;
            else missed++;
            if (origResumed == null) origNa++;
            else if (origResumed) origResume++; else origBlock++;
        }
        String orig = origNa == trials ? "n/a"
                : "resume " + origResume + "/" + trials + ", block " + origBlock + "/" + trials
                  + (origNa > 0 ? ", n/a " + origNa : "");
        String corr = correctedCounts.toString().replaceAll("[{}]", "");
        rows.add(new Row(name, trials, expected, orig, corr, falseAlarms, missed));
        System.out.printf("%-52s trials=%d expected=%-15s original=[%s] corrected=[%s]%n",
                name, trials, expected, orig, corr);
    }

    public static void main(String[] args) throws Exception {
        Path outDir = Path.of(args.length > 0 ? args[0] : ".");
        // ---------- Part A: original 4-category matrix, 25 each ----------
        // Recorded file name/content vary per trial (SyncClient<i>.java shape
        // kept via content variant; single unstaged modified file, as original).
        scenario(rowsA, "A1 recorded file modified after checkpoint", 25, "DRIFT_DETECTED", i -> {
            Path r = baseRepo(i);
            var orig = OriginalBuggyVerifier.capture(r); Checkpoint cp = capture(r);
            Files.writeString(r.resolve("SyncClient.java"), "class SyncClient { /* teammate " + i + " */ }\n");
            return new Object[]{CheckpointVerifier.verify(r, cp).status().name(),
                    OriginalBuggyVerifier.verify(r, orig).resume()};
        });
        scenario(rowsA, "A2 recorded file deleted after checkpoint", 25, "DRIFT_DETECTED", i -> {
            Path r = baseRepo(i);
            var orig = OriginalBuggyVerifier.capture(r); Checkpoint cp = capture(r);
            Files.delete(r.resolve("SyncClient.java"));
            return new Object[]{CheckpointVerifier.verify(r, cp).status().name(),
                    OriginalBuggyVerifier.verify(r, orig).resume()};
        });
        scenario(rowsA, "A3 HEAD moved (new commit) after checkpoint", 25, "DRIFT_DETECTED", i -> {
            Path r = baseRepo(i);
            var orig = OriginalBuggyVerifier.capture(r); Checkpoint cp = capture(r);
            sh(r, "git", "add", "."); sh(r, "git", "commit", "-qm", "other " + i);
            return new Object[]{CheckpointVerifier.verify(r, cp).status().name(),
                    OriginalBuggyVerifier.verify(r, orig).resume()};
        });
        scenario(rowsA, "A4 no change (control)", 25, "MATCH", i -> {
            Path r = baseRepo(i);
            var orig = OriginalBuggyVerifier.capture(r); Checkpoint cp = capture(r);
            return new Object[]{CheckpointVerifier.verify(r, cp).status().name(),
                    OriginalBuggyVerifier.verify(r, orig).resume()};
        });

        // ---------- Part B: expanded matrix, 5 each ----------
        scenario(rowsB, "B1 no change", 5, "MATCH", i -> {
            Path r = baseRepo(100 + i);
            var orig = OriginalBuggyVerifier.capture(r); Checkpoint cp = capture(r);
            return new Object[]{CheckpointVerifier.verify(r, cp).status().name(),
                    OriginalBuggyVerifier.verify(r, orig).resume()};
        });
        scenario(rowsB, "B2 recorded file modified", 5, "DRIFT_DETECTED", i -> {
            Path r = baseRepo(110 + i);
            var orig = OriginalBuggyVerifier.capture(r); Checkpoint cp = capture(r);
            Files.writeString(r.resolve("SyncClient.java"), "class SyncClient { /* edit " + i + " */ }\n");
            return new Object[]{CheckpointVerifier.verify(r, cp).status().name(),
                    OriginalBuggyVerifier.verify(r, orig).resume()};
        });
        scenario(rowsB, "B3 recorded file deleted", 5, "DRIFT_DETECTED", i -> {
            Path r = baseRepo(120 + i);
            var orig = OriginalBuggyVerifier.capture(r); Checkpoint cp = capture(r);
            Files.delete(r.resolve("SyncClient.java"));
            return new Object[]{CheckpointVerifier.verify(r, cp).status().name(),
                    OriginalBuggyVerifier.verify(r, orig).resume()};
        });
        scenario(rowsB, "B4 HEAD changed", 5, "DRIFT_DETECTED", i -> {
            Path r = baseRepo(130 + i);
            var orig = OriginalBuggyVerifier.capture(r); Checkpoint cp = capture(r);
            sh(r, "git", "add", "."); sh(r, "git", "commit", "-qm", "moved " + i);
            return new Object[]{CheckpointVerifier.verify(r, cp).status().name(),
                    OriginalBuggyVerifier.verify(r, orig).resume()};
        });
        scenario(rowsB, "B5 previously clean tracked file modified (outside scope)", 5, "REVIEW_REQUIRED", i -> {
            Path r = baseRepo(140 + i);
            var orig = OriginalBuggyVerifier.capture(r); Checkpoint cp = capture(r);
            Files.writeString(r.resolve("RetryPolicy.java"), "class RetryPolicy { /* edit " + i + " */ }\n");
            return new Object[]{CheckpointVerifier.verify(r, cp).status().name(),
                    OriginalBuggyVerifier.verify(r, orig).resume()};
        });
        scenario(rowsB, "B6 new untracked file added", 5, "DRIFT_DETECTED", i -> {
            Path r = baseRepo(150 + i);
            var orig = OriginalBuggyVerifier.capture(r); Checkpoint cp = capture(r);
            Files.writeString(r.resolve("SyncClientTest.java"), "class SyncClientTest { /* " + i + " */ }\n");
            return new Object[]{CheckpointVerifier.verify(r, cp).status().name(),
                    OriginalBuggyVerifier.verify(r, orig).resume()};
        });
        scenario(rowsB, "B7 recorded file restored to committed state", 5, "DRIFT_DETECTED", i -> {
            Path r = baseRepo(160 + i);
            var orig = OriginalBuggyVerifier.capture(r); Checkpoint cp = capture(r);
            sh(r, "git", "checkout", "--", "SyncClient.java");
            return new Object[]{CheckpointVerifier.verify(r, cp).status().name(),
                    OriginalBuggyVerifier.verify(r, orig).resume()};
        });
        scenario(rowsB, "B8 tracked file renamed outside scope (git mv)", 5, "REVIEW_REQUIRED", i -> {
            Path r = baseRepo(170 + i);
            var orig = OriginalBuggyVerifier.capture(r); Checkpoint cp = capture(r);
            sh(r, "git", "mv", "RetryPolicy.java", "RetryPolicyRenamed" + i + ".java");
            return new Object[]{CheckpointVerifier.verify(r, cp).status().name(),
                    OriginalBuggyVerifier.verify(r, orig).resume()};
        });
        scenario(rowsB, "B9 staged content changed, worktree bytes restored", 5, "DRIFT_DETECTED", i -> {
            Path r = baseRepo(180 + i);
            sh(r, "git", "add", "SyncClient.java"); // staged fix v2
            var orig = OriginalBuggyVerifier.capture(r); Checkpoint cp = capture(r);
            String stagedBytes = Files.readString(r.resolve("SyncClient.java"));
            Files.writeString(r.resolve("SyncClient.java"), "class SyncClient { /* staged v3 " + i + " */ }\n");
            sh(r, "git", "add", "SyncClient.java");
            Files.writeString(r.resolve("SyncClient.java"), stagedBytes); // worktree back to v2
            return new Object[]{CheckpointVerifier.verify(r, cp).status().name(),
                    OriginalBuggyVerifier.verify(r, orig).resume()};
        });
        scenario(rowsB, "B10 missing regression test (green run, wrong test)", 5, "NOT_VERIFIED", i -> {
            var ev = new ExecutionEvidence("./mvnw -Dtest=SyncClientTest test", ".", 0,
                    List.of("SyncClientTest#transfersQueuedChunks"), 1, 1, 0, 0,
                    "Tests run: 1, Failures: 0 (variant " + i + ")");
            boolean ok = CheckpointVerifier.testEvidenceVerified(ev,
                    "SyncClientTest#cancelStopsPendingTransfer");
            return new Object[]{ok ? "VERIFIED" : "NOT_VERIFIED", null};
        });
        scenario(rowsB, "B11 invalid checkpoint file", 5, "INDETERMINATE", i -> {
            Path r = baseRepo(190 + i);
            Path bad = Files.createTempFile("bad-checkpoint", ".json");
            Files.writeString(bad, i % 2 == 0 ? "{not json" : "{\"schemaVersion\":1,\"taskId\":\"x\"}");
            return new Object[]{CheckpointCli.verifyFile(r, bad).status().name(), null};
        });
        scenario(rowsB, "B12 git failure (verify in non-repo directory)", 5, "INDETERMINATE", i -> {
            Path r = baseRepo(200 + i); Checkpoint cp = capture(r);
            Path notRepo = Files.createTempDirectory("not-repo-" + i);
            return new Object[]{CheckpointVerifier.verify(notRepo, cp).status().name(), null};
        });
        scenario(rowsB, "B13 legitimately clean checkpoint", 5, "MATCH", i -> {
            Path r = baseRepo(210 + i);
            sh(r, "git", "checkout", "--", "SyncClient.java"); // clean tree
            var orig = OriginalBuggyVerifier.capture(r); Checkpoint cp = capture(r);
            if (!cp.repository().files().isEmpty()) throw new IllegalStateException("expected clean");
            return new Object[]{CheckpointVerifier.verify(r, cp).status().name(),
                    OriginalBuggyVerifier.verify(r, orig).resume()};
        });
        scenario(rowsB, "B14 filename with spaces (recorded, unchanged)", 5, "MATCH", i -> {
            Path r = baseRepo(220 + i);
            Files.writeString(r.resolve("my file " + i + ".java"), "class Spaced" + i + " {}\n");
            sh(r, "git", "add", "."); sh(r, "git", "commit", "-qm", "spaced " + i);
            Files.writeString(r.resolve("SyncClient.java"), "class SyncClient { /* fix " + i + " */ }\n");
            Files.writeString(r.resolve("my file " + i + ".java"), "class Spaced" + i + " { /* edit */ }\n");
            var orig = OriginalBuggyVerifier.capture(r); Checkpoint cp = capture(r);
            return new Object[]{CheckpointVerifier.verify(r, cp).status().name(),
                    OriginalBuggyVerifier.verify(r, orig).resume()};
        });
        scenario(rowsB, "B15 unrelated file changed (outside scope)", 5, "REVIEW_REQUIRED", i -> {
            Path r = baseRepo(230 + i);
            var orig = OriginalBuggyVerifier.capture(r); Checkpoint cp = capture(r);
            Files.writeString(r.resolve("README.md"), "# edited readme " + i + "\n");
            VerificationResult v = CheckpointVerifier.verify(r, cp);
            if (!v.reasons().toString().contains("REVIEW"))
                throw new IllegalStateException("unrelated change must be REVIEW: " + v.reasons());
            return new Object[]{v.status().name(), OriginalBuggyVerifier.verify(r, orig).resume()};
        });
        scenario(rowsB, "B16 workspace changed during verification", 5, "INDETERMINATE", i -> {
            Path r = baseRepo(240 + i); Checkpoint cp = capture(r);
            VerificationResult v = CheckpointVerifier.verify(r, cp, null, () -> {
                try { Files.writeString(r.resolve("RetryPolicy.java"),
                        "class RetryPolicy { /* concurrent " + i + " */ }\n"); }
                catch (Exception e) { throw new RuntimeException(e); }
            });
            return new Object[]{v.status().name(), null};
        });

        writeResults(outDir);
        int bad=rowsA.stream().mapToInt(r->r.falseAlarms()+r.missed()).sum()
               +rowsB.stream().mapToInt(r->r.falseAlarms()+r.missed()).sum();
        if(bad>0) throw new AssertionError("experiment mismatches: "+bad);
    }

    static void writeResults(Path outDir) throws Exception {
        String javaVer = System.getProperty("java.version");
        Process gv = new ProcessBuilder("git", "--version").redirectErrorStream(true).start();
        String gitVer = new String(gv.getInputStream().readAllBytes()).strip();
        gv.waitFor();
        int aTrials = rowsA.stream().mapToInt(Row::trials).sum();
        int aStale = 75, aMissed = rowsA.stream().mapToInt(Row::missed).sum();
        int aFalse = rowsA.stream().mapToInt(Row::falseAlarms).sum();
        // Original verifier stale detection in Part A, from observed resume counts:
        // (recomputed from row text is fragile; instead derive: blocked = trials - resumed)
        StringBuilder md = new StringBuilder();
        md.append("# Experiment results (observed, generated by run-experiment.sh)\n\n");
        md.append("- Java: ").append(javaVer).append(" (OpenJDK; `java -version` recorded in README)\n");
        md.append("- ").append(gitVer).append("\n");
        md.append("- Command: `./run-experiment.sh` (compiles, then runs `handoff.Experiment`)\n");
        md.append("- Setup: isolated temporary Git repositories, deterministic, no network. ")
          .append("Repetitions vary file contents/names per trial but repeat the same operation ")
          .append("shapes: this is a regression test matrix, not statistical proof of broad reliability.\n");
        md.append("- Original verifier = reconstruction combining the two documented defects ")
          .append("(trim+substring(3) capture parsing; verify only recorded files + HEAD). ")
          .append("The pre-existing experiment code was Python; these Java numbers are newly run, ")
          .append("not a rerun of historical Java results.\n\n");
        md.append("## Part A: original 4-category matrix (100 trials: 75 stale, 25 controls)\n\n");
        table(md, rowsA);
        md.append("\nCorrected verifier, Part A: stale caught ").append(aStale - aMissed)
          .append("/").append(aStale).append(", missed ").append(aMissed)
          .append(", false alarms ").append(aFalse).append("/25 controls, ")
          .append(aTrials).append(" trials total.\n");
        md.append("Original verifier, Part A: see per-row resume/block counts above ")
          .append("(resume on a stale row = missed detection; note it still catches HEAD moves, ")
          .append("so \"approved everything\" would be inaccurate).\n\n");
        md.append("## Part B: expanded matrix (16 scenarios x 5 trials)\n\n");
        table(md, rowsB);
        int bTrials = rowsB.stream().mapToInt(Row::trials).sum();
        int bMissed = rowsB.stream().mapToInt(Row::missed).sum();
        int bFalse = rowsB.stream().mapToInt(Row::falseAlarms).sum();
        md.append("\nCorrected verifier, Part B: ").append(bTrials - bMissed - bFalse)
          .append("/").append(bTrials).append(" trials produced the expected outcome; missed=")
          .append(bMissed).append(", false alarms=").append(bFalse).append(".\n");
        md.append("\nMaven/Surefire execution is validated separately by run-maven-integration.sh when Maven is available; this matrix itself uses ")
          .append("Surefire summary parsing and TEST-*.xml outcome extraction are unit-tested against ")
          .append("the documented formats, and the plain-Java SyncClientTest prints the same summary ")
          .append("format). Submodule contents and ignored files are out of verification scope by design.\n");
        Files.writeString(outDir.resolve("RESULTS.md"), md.toString());

        Map<String, Object> json = new LinkedHashMap<>();
        json.put("javaVersion", javaVer);
        json.put("gitVersion", gitVer);
        json.put("command", "./run-experiment.sh");
        json.put("partA", rowsJson(rowsA));
        json.put("partB", rowsJson(rowsB));
        json.put("partACorrectedStaleCaught", aStale - aMissed);
        json.put("partACorrectedStaleTotal", aStale);
        json.put("partACorrectedFalseAlarms", aFalse);
        json.put("partBExpectedOutcomeTrials", bTrials - bMissed - bFalse);
        json.put("partBTrials", bTrials);
        Files.writeString(outDir.resolve("results.json"), Json.write(json) + "\n");
        System.out.println("wrote " + outDir.resolve("RESULTS.md") + " and results.json");
    }
    static List<Object> rowsJson(List<Row> rows) {
        List<Object> out = new ArrayList<>();
        for (Row r : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("scenario", r.scenario()); m.put("trials", r.trials());
            m.put("expected", r.expected()); m.put("originalVerifier", r.original());
            m.put("correctedVerifier", r.corrected());
            m.put("falseAlarms", r.falseAlarms()); m.put("missed", r.missed());
            out.add(m);
        }
        return out;
    }
    static void table(StringBuilder md, List<Row> rows) {
        md.append("| Scenario | Trials | Expected | Original verifier | Corrected verifier | False alarms | Missed |\n");
        md.append("|---|---:|---|---|---|---:|---:|\n");
        for (Row r : rows)
            md.append("| ").append(r.scenario()).append(" | ").append(r.trials()).append(" | ")
              .append(r.expected()).append(" | ").append(r.original()).append(" | ")
              .append(r.corrected()).append(" | ").append(r.falseAlarms()).append(" | ")
              .append(r.missed()).append(" |\n");
    }
}
