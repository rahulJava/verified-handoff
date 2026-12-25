package handoff;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/**
 * Faithful reconstruction of the ORIGINAL verifier, kept only so the
 * experiment can compare before/after on identical scenarios.
 *
 * Provenance, stated plainly: the pre-existing code in the article folder was
 * Python (checkpoint.py / experiment.py) plus a small Java snippet
 * (CheckpointVerifier.java) whose verify() checked HEAD and iterated only the
 * recorded changedFiles map. The article describes the first version's bug as
 * fixed-column parsing of `git status --porcelain` after a helper stripped
 * leading whitespace. This class combines those two documented defects:
 *  1. capture trims the whole status output, then takes substring(3) as the
 *     path -- " M SyncClient.java" -> trimmed "M SyncClient.java" ->
 *     "yncClient.java", which does not exist and is silently dropped;
 *  2. verify compares only the recorded map (plus HEAD), so anything outside
 *     that set is approved unseen.
 * It is a reconstruction for comparison, not a claim about historical runs.
 */
final class OriginalBuggyVerifier {
    record OriginalCheckpoint(String head, Map<String, String> changedFiles) {}
    record OriginalResult(boolean resume, List<String> problems) {}

    static OriginalCheckpoint capture(Path repo) throws IOException, InterruptedException {
        Path root = Git.root(repo);
        String head = Git.head(root);
        Git.ProcResult r = Git.run(root, "status", "--porcelain");
        if (r.exitCode() != 0) throw new IOException("git status failed: " + r.stderr());
        String trimmed = new String(r.stdout(), StandardCharsets.UTF_8).strip(); // the bug
        Map<String, String> changed = new LinkedHashMap<>();
        if (!trimmed.isEmpty()) {
            for (String line : trimmed.split("\n")) {
                if (line.length() < 4) continue;
                String path = line.substring(3); // fixed-column offset, now wrong on line 1
                Path p = root.resolve(path);
                if (Files.isRegularFile(p)) changed.put(path, Git.worktreeSha(root, path));
                // non-existent mangled names silently dropped, as in the original
            }
        }
        return new OriginalCheckpoint(head, changed);
    }

    static OriginalResult verify(Path repo, OriginalCheckpoint cp)
            throws IOException, InterruptedException {
        Path root = Git.root(repo);
        List<String> problems = new ArrayList<>();
        if (!Git.head(root).equals(cp.head())) problems.add("HEAD moved");
        for (Map.Entry<String, String> e : cp.changedFiles().entrySet()) {
            Path p = root.resolve(e.getKey());
            if (!Files.isRegularFile(p)) problems.add("missing: " + e.getKey());
            else if (!Git.worktreeSha(root, e.getKey()).equals(e.getValue()))
                problems.add("changed since checkpoint: " + e.getKey());
        }
        return new OriginalResult(problems.isEmpty(), problems);
    }
}
