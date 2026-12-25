package handoff;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;

/**
 * Deterministic repository observation via the git CLI (runtime dependency:
 * git on PATH; everything else is the Java standard library).
 *
 * Inventory uses `git status --porcelain=v1 -z --untracked-files=all`:
 * NUL-delimited, no quoting, leading status columns preserved exactly.
 * (Trimming that output is the original bug this project demonstrates:
 * " M SyncClient.java" trimmed becomes "M SyncClient.java", and a fixed
 * substring(3) then yields "yncClient.java" -- a file that does not exist,
 * silently dropped from the checkpoint.)
 *
 * Scope, stated plainly: ignored files are NOT inventoried (git status does
 * not report them), generated files are inventoried only if not ignored,
 * submodule contents are not hashed (the submodule path is recorded with
 * null hashes), and symlinks are hashed by link-target text, never followed.
 * Any git failure throws; a failed collection is never an empty inventory.
 */
final class Git {
    record ProcResult(int exitCode, byte[] stdout, String stderr) {}

    static ProcResult run(Path repo, String... args) throws IOException, InterruptedException {
        List<String> cmd = new ArrayList<>(List.of("git", "-C", repo.toString()));
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).start();
        byte[] out = p.getInputStream().readAllBytes();
        String err = new String(p.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
        int code = p.waitFor();
        return new ProcResult(code, out, err);
    }

    static String runChecked(Path repo, String... args) throws IOException, InterruptedException {
        ProcResult r = run(repo, args);
        if (r.exitCode() != 0)
            throw new IOException("git " + String.join(" ", args) + " failed (exit "
                    + r.exitCode() + "): " + r.stderr().strip());
        return new String(r.stdout(), StandardCharsets.UTF_8);
    }

    static Path root(Path repo) throws IOException, InterruptedException {
        return Path.of(runChecked(repo, "rev-parse", "--show-toplevel").strip());
    }

    static String head(Path root) throws IOException, InterruptedException {
        // Fails on a repository with no commits: that is a collection failure,
        // not a clean workspace.
        return runChecked(root, "rev-parse", "HEAD").strip();
    }

    static String branch(Path root) throws IOException, InterruptedException {
        ProcResult r = run(root, "symbolic-ref", "--short", "-q", "HEAD");
        if (r.exitCode() == 0) return new String(r.stdout(), StandardCharsets.UTF_8).strip();
        if (r.exitCode() == 1) return null; // detached HEAD
        throw new IOException("git symbolic-ref failed: " + r.stderr().strip());
    }

    static String repositoryId(Path root) throws IOException, InterruptedException {
        ProcResult r = run(root, "remote", "get-url", "origin");
        if (r.exitCode() == 0) return normalizeRemote(new String(r.stdout(), StandardCharsets.UTF_8).strip());
        return "local-root:" + rootCommits(root);
    }
    /** Normalize equivalent origin spellings; credentials are never retained. */
    static String normalizeRemote(String url) {
        String u=url.strip();
        u=u.replaceFirst("^[a-zA-Z][a-zA-Z0-9+.-]*://[^@/]+@","https://");
        u=u.replaceFirst("^git@([^:]+):","https://$1/");
        u=u.replaceFirst("^ssh://git@","https://");
        if(u.endsWith(".git")) u=u.substring(0,u.length()-4);
        while(u.endsWith("/")) u=u.substring(0,u.length()-1);
        int scheme=u.indexOf("://");
        if(scheme>=0){int slash=u.indexOf('/',scheme+3); if(slash>0) u=u.substring(0,slash).toLowerCase(Locale.ROOT)+u.substring(slash);}
        return u;
    }
    static String rootCommits(Path root) throws IOException, InterruptedException {
        ProcResult r=run(root,"rev-list","--max-parents=0","HEAD");
        if(r.exitCode()==0){
          List<String> roots=new String(r.stdout(),StandardCharsets.UTF_8).lines().map(String::strip).filter(x->!x.isBlank()).sorted().toList();
          if(!roots.isEmpty()) return String.join(",",roots);
        }
        return "path:"+root.toAbsolutePath().normalize();
    }
    static String storageId(String repositoryId){
        String slug=repositoryId.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+","-").replaceAll("^-+|-+$","");
        if(slug.length()>48) slug=slug.substring(0,48).replaceAll("-+$","");
        if(slug.isBlank()) slug="repository";
        return slug+"-"+sha256(repositoryId.getBytes(StandardCharsets.UTF_8)).substring(0,16);
    }

    static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    /** Hash worktree bytes. Symlinks: hash the target text, do not follow.
     *  Directories (submodules): null, contents out of scope. Missing: null. */
    static String worktreeSha(Path root, String rel) throws IOException {
        Path p = root.resolve(rel);
        if (Files.isSymbolicLink(p))
            return sha256(("symlink:" + Files.readSymbolicLink(p)).getBytes(StandardCharsets.UTF_8));
        if (!Files.isRegularFile(p)) return null;
        MessageDigest d;
        try { d = MessageDigest.getInstance("SHA-256"); }
        catch (Exception e) { throw new IllegalStateException(e); }
        try (InputStream in = Files.newInputStream(p)) {
            byte[] buf = new byte[65536];
            for (int n; (n = in.read(buf)) != -1; ) d.update(buf, 0, n);
        }
        return HexFormat.of().formatHex(d.digest());
    }

    /** Hash the staged (index) bytes via `git show :<path>`; null if the path
     *  is not in the index (staged deletion). */
    static String indexSha(Path root, String rel) throws IOException, InterruptedException {
        ProcResult r = run(root, "show", ":" + rel);
        if (r.exitCode() != 0) return null;
        return sha256(r.stdout());
    }

    /**
     * Fresh inventory of every path git reports as changed, staged, untracked,
     * deleted or renamed. An empty list means git succeeded and reported a
     * clean tree within scope -- distinguishable from failure, which throws.
     * excludeRel (nullable) drops one repo-relative path, e.g. the checkpoint
     * file itself when stored inside the tree, so it never fingerprints itself.
     */
    static List<FileFingerprint> inventory(Path root, String excludeRel)
            throws IOException, InterruptedException {
        ProcResult r = run(root, "status", "--porcelain=v1", "-z", "--untracked-files=all");
        if (r.exitCode() != 0)
            throw new IOException("git status failed (exit " + r.exitCode() + "): " + r.stderr().strip());
        // -z entries are NUL-terminated; rename/copy entries are followed by an
        // extra NUL-terminated field holding the original path.
        String[] fields = new String(r.stdout(), StandardCharsets.UTF_8).split("\0", -1);
        List<FileFingerprint> out = new ArrayList<>();
        for (int i = 0; i < fields.length; i++) {
            String e = fields[i];
            if (e.isEmpty()) continue;
            if (e.length() < 4 || e.charAt(2) != ' ')
                throw new IOException("unparseable git status entry: " + e);
            char x = e.charAt(0), y = e.charAt(1); // index status, worktree status
            String path = e.substring(3);          // exact; spaces/unicode preserved
            boolean renamed = x == 'R' || x == 'C' || y == 'R' || y == 'C';
            if (renamed) i++; // skip original-path field (origin not stored in schema)
            if (path.equals(excludeRel)) continue;
            FileFingerprint.validateRepoRelativePath(path);
            String status;
            if (x == '?' && y == '?') status = "untracked";
            else if (renamed) status = "renamed";
            else if (x == 'D' || y == 'D') status = "deleted";
            else if (x != ' ') status = "staged";       // includes staged+modified (both hashes set)
            else status = "modified";
            String wt = status.equals("deleted") && y == 'D' ? null : worktreeSha(root, path);
            String idx = (x != ' ' && x != '?') ? indexSha(root, path) : null;
            out.add(new FileFingerprint(path, status, wt, idx));
        }
        out.sort(Comparator.comparing(FileFingerprint::path));
        return out;
    }

    static RepositoryState observe(Path repo, String excludeRel)
            throws IOException, InterruptedException {
        Path root = root(repo);
        String id=repositoryId(root); return new RepositoryState(id, storageId(id), head(root), branch(root),
                inventory(root, excludeRel));
    }
}
