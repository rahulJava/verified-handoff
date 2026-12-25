package handoff;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.regex.*;

/** Capture: deterministic observation (repository + execution evidence) plus
 *  caller-supplied interpretation (goal, decisions, hypotheses). Throws on any
 *  git failure; never emits a checkpoint for a repository it could not read. */
public final class CheckpointCollector {

    public static Checkpoint capture(Path repo, String taskId, String goal,
            List<String> completionCriteria, List<ExecutionEvidence> evidence,
            List<DecisionRecord> decisions, List<Hypothesis> hypotheses,
            String stopReason, String nextStep, List<String> verificationScope,
            String excludeRel) throws IOException, InterruptedException {
        RepositoryState state = Git.observe(repo, excludeRel);
        return new Checkpoint(1, UUID.randomUUID().toString(), taskId,
                Instant.now().toString(), goal, completionCriteria, state, evidence,
                decisions, hypotheses, stopReason, nextStep, verificationScope);
    }

    /**
     * Actually run a command in the repository and record what happened.
     * Test counts are parsed from a Maven Surefire-style summary line
     * ("Tests run: N, Failures: F, Errors: E, Skipped: S") when present, and
     * testIds are taken from surefire TEST-*.xml reports when they exist;
     * otherwise counts stay 0 and testIds stay as supplied. Exit code 0 alone
     * is recorded as exactly that -- not as proof a named test ran.
     */
    public static ExecutionEvidence runAndRecord(Path repo, String command,
            List<String> suppliedTestIds) throws IOException, InterruptedException {
        Process p = new ProcessBuilder("sh", "-c", command).directory(repo.toFile())
                .redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int exit = p.waitFor();
        int run = 0, failed = 0, skipped = 0;
        Matcher m = Pattern.compile(
                "Tests run: (\\d+), Failures: (\\d+), Errors: (\\d+), Skipped: (\\d+)").matcher(out);
        while (m.find()) { // last summary wins (per-class lines precede the total in some setups)
            run = Integer.parseInt(m.group(1));
            failed = Integer.parseInt(m.group(2)) + Integer.parseInt(m.group(3));
            skipped = Integer.parseInt(m.group(4));
        }
        List<String> testIds = new ArrayList<>(suppliedTestIds);
        for (String id : surefireTestIds(repo)) if (!testIds.contains(id)) testIds.add(id);
        String tail = out.length() > 2000 ? out.substring(out.length() - 2000) : out;
        return new ExecutionEvidence(command, repo.toAbsolutePath().toString(), exit,
                testIds, run, Math.max(0, run - failed - skipped), failed, skipped, tail.strip());
    }

    /** Testcase ids ("ClassName#method") from target/surefire-reports/TEST-*.xml. */
    static List<String> surefireTestIds(Path repo) throws IOException {
        Path dir = repo.resolve("target/surefire-reports");
        if (!Files.isDirectory(dir)) return List.of();
        List<String> ids = new ArrayList<>();
        Pattern tc = Pattern.compile("<testcase[^>]*name=\"([^\"]+)\"[^>]*classname=\"([^\"]+)\"");
        Pattern tc2 = Pattern.compile("<testcase[^>]*classname=\"([^\"]+)\"[^>]*name=\"([^\"]+)\"");
        try (var stream = Files.list(dir)) {
            for (Path f : stream.filter(f -> f.getFileName().toString().startsWith("TEST-")
                    && f.toString().endsWith(".xml")).sorted().toList()) {
                String xml = Files.readString(f);
                Matcher a = tc.matcher(xml);
                while (a.find()) ids.add(simpleName(a.group(2)) + "#" + a.group(1));
                if (ids.isEmpty()) {
                    Matcher b = tc2.matcher(xml);
                    while (b.find()) ids.add(simpleName(b.group(1)) + "#" + b.group(2));
                }
            }
        }
        return ids;
    }
    private static String simpleName(String fqcn) {
        int dot = fqcn.lastIndexOf('.');
        return dot < 0 ? fqcn : fqcn.substring(dot + 1);
    }
}
