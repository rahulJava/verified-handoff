package handoff;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

/**
 * CLI: checkpoint capture | inspect | verify | resume
 *
 *   capture --repo DIR [--out FILE] --task-id ID --goal TEXT
 *           (default out: $AI_CHECKPOINT_HOME/<task-id>.json, else
 *            ~/.ai-checkpoints/<task-id>.json, outside the tracked tree)
 *           [--criteria TEXT]... [--decision "approach|rejected|evidence"]...
 *           [--hypothesis TEXT]... [--stop-reason TEXT] [--next-step TEXT]
 *           [--scope PATH_PREFIX]... [--run-command "CMD"] [--test-id Class#method]...
 *   inspect (--checkpoint FILE | --task-id ID)
 *   verify  --repo DIR (--checkpoint FILE | --task-id ID) [--require-test Class#method]
 *   resume  --repo DIR (--checkpoint FILE | --task-id ID) [--require-test Class#method]
 *
 * Exit codes: 0 MATCH (and required test evidence verified, if asked),
 * 2 DRIFT_DETECTED / test evidence not verified, 3 INDETERMINATE or error.
 * Verification is ADVISORY: resume prints a structured result and a next
 * step; it cannot force an AI assistant (or a human) to stop. Enforcement,
 * if wanted, belongs in the harness/CI gate that invokes this tool.
 * Store checkpoints outside the tracked tree where possible; if the file is
 * inside the repo it is excluded from its own inventory.
 */
public final class CheckpointCli {
    public static void main(String[] args) throws Exception {
        if (args.length == 0) { usage(); System.exit(3); }
        Map<String, List<String>> opts = parseOpts(args);
        switch (args[0]) {
            case "capture" -> capture(opts);
            case "inspect" -> System.out.println(loadCheckpoint(checkpointPath(opts)).toJson());
            case "list" -> listCheckpoints();
            case "discover" -> discover(opts);
            case "discard" -> discard(opts);
            case "verify", "resume" -> System.exit(verifyOrResume(opts, args[0].equals("resume")));
            default -> { usage(); System.exit(3); }
        }
    }

    private static void usage() {
        System.err.println("usage: checkpoint capture|inspect|list|discover|discard|verify|resume [options] (see README)");
    }

    private static void capture(Map<String, List<String>> o) throws Exception {
        Path repo = Path.of(req(o, "repo"));
        String taskId = opt(o, "task-id");
        if (taskId == null) {
            String branch = Git.observe(repo, null).branch();
            if (branch == null) throw new IllegalArgumentException(
                    "detached HEAD: pass --task-id explicitly");
            taskId = branch.replaceAll("[^A-Za-z0-9._-]", "-");
        }
        Path out = o.containsKey("out") ? Path.of(req(o, "out")) : defaultCheckpointPath(taskId);
        List<ExecutionEvidence> evidence = new ArrayList<>();
        for (String cmd : o.getOrDefault("run-command", List.of()))
            evidence.add(CheckpointCollector.runAndRecord(repo, cmd, o.getOrDefault("test-id", List.of())));
        List<DecisionRecord> decisions = new ArrayList<>();
        for (String d : o.getOrDefault("decision", List.of())) {
            String[] parts = d.split("\\|", 3);
            if (parts.length < 2) throw new IllegalArgumentException(
                    "--decision must be \"approach|rejected|evidence\": " + d);
            decisions.add(new DecisionRecord(parts[0], parts[1], parts.length > 2 ? parts[2] : null));
        }
        List<Hypothesis> hyps = o.getOrDefault("hypothesis", List.of()).stream().map(Hypothesis::new).toList();
        String exclude = excludeRel(repo, out);
        Checkpoint cp = CheckpointCollector.capture(repo, taskId, req(o, "goal"),
                o.getOrDefault("criteria", List.of()), evidence, decisions, hyps,
                opt(o, "stop-reason"), opt(o, "next-step"), o.getOrDefault("scope", List.of()), exclude);
        if (out.getParent() != null) Files.createDirectories(out.getParent());
        Files.writeString(out, cp.toJson() + "\n");
        // Keep every version: <task-id>.json is always the latest pointer,
        // history/<task-id>.<checkpointId>.json preserves earlier captures
        // so a stale or overwritten checkpoint can be audited, not lost.
        Path history = out.getParent() == null ? Path.of("history")
                : out.getParent().resolve("history");
        Files.createDirectories(history);
        Files.writeString(history.resolve(cp.taskId() + "." + cp.checkpointId() + ".json"),
                cp.toJson() + "\n");
        System.out.println("captured checkpoint " + cp.checkpointId() + " task=" + cp.taskId()
                + " head=" + cp.repository().head() + " files=" + cp.repository().files().size()
                + " -> " + out);
    }

    /** Default checkpoint store: outside every repository, never committed.
     *  $AI_CHECKPOINT_HOME/<task-id>.json, else ~/.ai-checkpoints/<task-id>.json. */
    static Path defaultCheckpointPath(String taskId) {
        if (!taskId.matches("[A-Za-z0-9][A-Za-z0-9._-]*"))
            throw new IllegalArgumentException("task-id must be a safe file name: " + taskId);
        String home = System.getenv("AI_CHECKPOINT_HOME");
        Path dir = home != null && !home.isBlank() ? Path.of(home)
                : Path.of(System.getProperty("user.home"), ".ai-checkpoints");
        return dir.resolve(taskId + ".json");
    }

    private static Path checkpointPath(Map<String, List<String>> o) {
        if (o.containsKey("checkpoint")) return Path.of(req(o, "checkpoint"));
        if (o.containsKey("latest")) {
            List<Path> all = checkpointFiles();
            if (all.isEmpty()) throw new IllegalArgumentException(
                    "no checkpoints in store; nothing to resume from");
            return all.get(0);
        }
        return defaultCheckpointPath(req(o, "task-id"));
    }

    static Path storeDir() {
        String home = System.getenv("AI_CHECKPOINT_HOME");
        return home != null && !home.isBlank() ? Path.of(home)
                : Path.of(System.getProperty("user.home"), ".ai-checkpoints");
    }

    /** Checkpoint files in the store, most recently captured first.
     *  Discovery must not depend on a human remembering a task ID. */
    static List<Path> checkpointFiles() {
        Path dir = storeDir();
        if (!Files.isDirectory(dir)) return List.of();
        try (var stream = Files.list(dir)) {
            List<Path> files = stream
                    .filter(f -> f.getFileName().toString().endsWith(".json"))
                    .filter(Files::isRegularFile)
                    .collect(java.util.stream.Collectors.toCollection(ArrayList::new));
            files.sort(Comparator.<Path,String>comparing(f -> {
                try { return loadCheckpoint(f).capturedAt(); }
                catch (Exception e) { return ""; }
            }).reversed());
            return files;
        } catch (IOException e) {
            return List.of();
        }
    }

    private static void listCheckpoints() {
        List<Path> files = checkpointFiles();
        if (files.isEmpty()) {
            System.out.println("no checkpoints in " + storeDir());
            return;
        }
        for (Path f : files) {
            try {
                Checkpoint cp = loadCheckpoint(f);
                System.out.println(cp.capturedAt() + "  task=" + cp.taskId()
                        + "  goal=\"" + cp.goal() + "\"  head=" + cp.repository().head()
                        + "  files=" + cp.repository().files().size() + "  " + f);
            } catch (Exception e) {
                System.out.println("unreadable checkpoint: " + f + " (" + e.getMessage() + ")");
            }
        }
    }


    /** Branch-keyed discovery for a new session. Exact repository+branch
     *  matches are candidates; same-repository checkpoints from other
     *  branches are warnings, never silently applied. The developer picks
     *  when several candidates fit. */
    private static void discover(Map<String, List<String>> o) throws Exception {
        Path repo = Path.of(req(o, "repo"));
        RepositoryState now = Git.observe(repo, null);
        System.out.println("repository=" + now.repositoryId() + " branch=" + now.branch()
                + " head=" + now.head());
        List<Checkpoint> exact = new ArrayList<>(), otherBranch = new ArrayList<>();
        for (Path f : checkpointFiles()) {
            Checkpoint cp;
            try { cp = loadCheckpoint(f); } catch (Exception e) { continue; }
            boolean sameRepo = cp.repository().repositoryId().equals(now.repositoryId())
                    || cp.repository().repositoryId().equals("unidentified:no-remote")
                    || now.repositoryId().equals("unidentified:no-remote");
            if (!sameRepo) continue;
            if (Objects.equals(cp.repository().branch(), now.branch())) exact.add(cp);
            else otherBranch.add(cp);
        }
        if (exact.isEmpty()) {
            System.out.println("no active checkpoint for this branch; start fresh, or choose below");
        } else {
            System.out.println("candidates for this branch (developer must choose if more than one):");
            for (Checkpoint cp : exact)
                System.out.println("  task=" + cp.taskId() + " goal=\"" + cp.goal()
                        + "\" captured=" + cp.capturedAt() + " head=" + cp.repository().head());
        }
        if (!otherBranch.isEmpty()) {
            System.out.println("active checkpoints on other branches (not applied automatically):");
            for (Checkpoint cp : otherBranch)
                System.out.println("  task=" + cp.taskId() + " branch=" + cp.repository().branch()
                        + " goal=\"" + cp.goal() + "\" captured=" + cp.capturedAt());
        }
        System.out.println("next: verify the chosen task, start fresh, discard it, or ignore it for this session");
    }

    /** Discard removes a checkpoint from the active store by archiving it
     *  under discarded/. It never deletes workspace code. */
    private static void discard(Map<String, List<String>> o) throws Exception {
        Path file = checkpointPath(o);
        if (!Files.isRegularFile(file))
            throw new IllegalArgumentException("no active checkpoint at " + file);
        Path dir = file.getParent().resolve("discarded");
        Files.createDirectories(dir);
        Path target = dir.resolve(file.getFileName());
        Files.move(file, target, StandardCopyOption.REPLACE_EXISTING);
        System.out.println("discarded checkpoint archived to " + target
                + " (workspace code was not deleted)");
    }

    static Checkpoint loadCheckpoint(Path file) throws IOException {
        return Checkpoint.fromJson(Files.readString(file));
    }

    /** Verify from files; an unreadable/invalid checkpoint is INDETERMINATE,
     *  never an exception the caller might mistake for success. */
    static VerificationResult verifyFile(Path repo, Path checkpointFile) {
        Checkpoint cp;
        try {
            cp = loadCheckpoint(checkpointFile);
        } catch (Exception e) {
            return new VerificationResult(VerificationStatus.INDETERMINATE,
                    List.of("INVALIDATING: checkpoint unreadable/invalid: " + e.getMessage()),
                    List.of("checkpoint file parsing and schema validation"),
                    List.of("everything else: no valid checkpoint to compare against"));
        }
        return CheckpointVerifier.verify(repo, cp, excludeRel(repo, checkpointFile), () -> {});
    }

    private static int verifyOrResume(Map<String, List<String>> o, boolean resume) throws Exception {
        Path repo = Path.of(req(o, "repo"));
        Path file = checkpointPath(o);
        VerificationResult r = verifyFile(repo, file);
        System.out.println(r.toJson());
        int code = switch (r.status()) {
            case MATCH -> 0;
            case DRIFT_DETECTED -> 2;
            case INDETERMINATE -> 3;
        };
        String requiredTest = opt(o, "require-test");
        if (requiredTest != null && r.status() == VerificationStatus.MATCH) {
            Checkpoint cp = loadCheckpoint(file);
            boolean ok = cp.executionEvidence().stream()
                    .anyMatch(ev -> CheckpointVerifier.testEvidenceVerified(ev, requiredTest));
            System.out.println("required test evidence " + requiredTest + ": "
                    + (ok ? "VERIFIED (named test ran and passed)"
                          : "NOT VERIFIED (exit code alone does not prove the named test ran)"));
            if (!ok) code = 2;
        }
        if (resume) {
            System.out.println(switch (r.status()) {
                case MATCH -> "next step (advisory): state matches the checkpoint; rerun the smallest "
                        + "relevant test for fresh evidence, then resume the recorded nextStep.";
                case DRIFT_DETECTED -> "next step (advisory): do not resume on the old evidence; "
                        + "inspect each difference above, preserve existing work, reconcile, then "
                        + "capture or verify again.";
                case INDETERMINATE -> "next step (advisory): verification could not be completed; "
                        + "investigate the reason above or get an explicit developer decision. "
                        + "Incomplete verification is not success.";
            });
            System.out.println("note: this tool is advisory. It reports; it cannot force an "
                    + "assistant to stop. Gate in your harness/CI if you need enforcement.");
        }
        return code;
    }

    /** Repo-relative path of the checkpoint file if it lives inside the repo. */
    static String excludeRel(Path repo, Path checkpointFile) {
        try {
            Path root = Git.root(repo).toAbsolutePath().normalize();
            Path abs = checkpointFile.toAbsolutePath().normalize();
            if (abs.startsWith(root)) return root.relativize(abs).toString();
        } catch (Exception ignored) { /* verify() will surface the git failure */ }
        return null;
    }

    private static Map<String, List<String>> parseOpts(String[] args) {
        Map<String, List<String>> o = new LinkedHashMap<>();
        for (int i = 1; i < args.length; i++) {
            if (args[i].equals("--latest")) {
                o.computeIfAbsent("latest", k -> new ArrayList<>()).add("true");
                continue;
            }
            if (!args[i].startsWith("--") || i + 1 >= args.length)
                throw new IllegalArgumentException("expected --option value, got: " + args[i]);
            o.computeIfAbsent(args[i].substring(2), k -> new ArrayList<>()).add(args[++i]);
        }
        return o;
    }
    private static String req(Map<String, List<String>> o, String k) {
        String v = opt(o, k);
        if (v == null) throw new IllegalArgumentException("missing --" + k);
        return v;
    }
    private static String opt(Map<String, List<String>> o, String k) {
        List<String> v = o.get(k);
        return v == null || v.isEmpty() ? null : v.get(0);
    }
}
