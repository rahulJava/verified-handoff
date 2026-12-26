package handoff;

import java.nio.file.Path;
import java.util.*;

/**
 * Checkpoint data model. Field names are the contract shared by the article's
 * JSON example, the UML diagram and this code.
 *
 * Machine observations (repository state, execution evidence) are captured by
 * deterministic code. Interpretations (goal, decisions, hypotheses, nextStep)
 * are supplied by the developer/assistant and are never treated as verified.
 */
record Checkpoint(int schemaVersion, String checkpointId, String taskId, String capturedAt,
                  String goal, List<String> completionCriteria, RepositoryState repository,
                  List<ExecutionEvidence> executionEvidence, List<DecisionRecord> decisions,
                  List<Hypothesis> hypotheses, String stopReason, String nextStep,
                  List<String> verificationScope) {

    Map<String, Object> toJsonMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("schemaVersion", schemaVersion);
        m.put("checkpointId", checkpointId);
        m.put("taskId", taskId);
        m.put("capturedAt", capturedAt);
        m.put("goal", goal);
        m.put("completionCriteria", new ArrayList<>(completionCriteria));
        m.put("repository", repository.toJsonMap());
        m.put("executionEvidence", executionEvidence.stream().map(ExecutionEvidence::toJsonMap).toList());
        m.put("decisions", decisions.stream().map(DecisionRecord::toJsonMap).toList());
        m.put("hypotheses", hypotheses.stream().map(Hypothesis::toJsonMap).toList());
        m.put("stopReason", stopReason);
        m.put("nextStep", nextStep);
        m.put("verificationScope", new ArrayList<>(verificationScope));
        return m;
    }
    String toJson() { return Json.write(toJsonMap()); }

    /** Strict-ish validation: any missing/ill-typed required field is an error,
     *  so a truncated checkpoint can never be read as an empty (clean) one. */
    static Checkpoint fromJson(String text) {
        Map<String, Object> m = asMap(Json.parse(text), "checkpoint");
        int schema = reqInt(m, "schemaVersion");
        if (schema != 1 && schema != 2) throw new IllegalArgumentException("unsupported schemaVersion: " + schema);
        RepositoryState repo = RepositoryState.fromJsonMap(asMap(req(m, "repository"), "repository"));
        List<ExecutionEvidence> ev = new ArrayList<>();
        for (Object o : asList(req(m, "executionEvidence"), "executionEvidence"))
            ev.add(ExecutionEvidence.fromJsonMap(asMap(o, "executionEvidence[]")));
        List<DecisionRecord> dec = new ArrayList<>();
        for (Object o : asList(req(m, "decisions"), "decisions"))
            dec.add(DecisionRecord.fromJsonMap(asMap(o, "decisions[]")));
        List<Hypothesis> hyp = new ArrayList<>();
        for (Object o : asList(req(m, "hypotheses"), "hypotheses"))
            hyp.add(Hypothesis.fromJsonMap(asMap(o, "hypotheses[]")));
        return new Checkpoint(schema, reqStr(m, "checkpointId"), reqStr(m, "taskId"),
                reqStr(m, "capturedAt"), reqStr(m, "goal"), strList(m, "completionCriteria"),
                repo, ev, dec, hyp, optStr(m, "stopReason"), optStr(m, "nextStep"),
                strList(m, "verificationScope"));
    }

    // --- small typed-access helpers (fail loudly, never default silently) ---
    static Object req(Map<String, Object> m, String k) {
        if (!m.containsKey(k)) throw new IllegalArgumentException("missing required field: " + k);
        return m.get(k);
    }
    @SuppressWarnings("unchecked")
    static Map<String, Object> asMap(Object o, String what) {
        if (!(o instanceof Map)) throw new IllegalArgumentException(what + " must be a JSON object");
        return (Map<String, Object>) o;
    }
    @SuppressWarnings("unchecked")
    static List<Object> asList(Object o, String what) {
        if (!(o instanceof List)) throw new IllegalArgumentException(what + " must be a JSON array");
        return (List<Object>) o;
    }
    static String reqStr(Map<String, Object> m, String k) {
        Object o = req(m, k);
        if (!(o instanceof String s) || s.isBlank())
            throw new IllegalArgumentException(k + " must be a non-empty string");
        return s;
    }
    static String optStr(Map<String, Object> m, String k) {
        Object o = m.get(k);
        if (o == null) return null;
        if (!(o instanceof String s)) throw new IllegalArgumentException(k + " must be a string or null");
        return s;
    }
    static int reqInt(Map<String, Object> m, String k) {
        Object o = req(m, k);
        if (!(o instanceof Number n)) throw new IllegalArgumentException(k + " must be a number");
        return n.intValue();
    }
    static List<String> strList(Map<String, Object> m, String k) {
        List<String> out = new ArrayList<>();
        for (Object o : asList(req(m, k), k)) {
            if (!(o instanceof String s)) throw new IllegalArgumentException(k + "[] must be strings");
            out.add(s);
        }
        return out;
    }
}

/** branch == null means detached HEAD. repositoryId is the normalized origin
 *  URL, or local-root:<root commits> without origin. repositoryStorageId is a
 *  filesystem-safe slug plus hash used for repository-scoped storage. */
record RepositoryState(String repositoryId, String repositoryStorageId, String head, String branch, List<FileFingerprint> files) {
    Map<String, Object> toJsonMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("repositoryId", repositoryId);
        m.put("repositoryStorageId", repositoryStorageId);
        m.put("head", head);
        m.put("branch", branch);
        m.put("files", files.stream().map(FileFingerprint::toJsonMap).toList());
        return m;
    }
    static RepositoryState fromJsonMap(Map<String, Object> m) {
        List<FileFingerprint> files = new ArrayList<>();
        for (Object o : Checkpoint.asList(Checkpoint.req(m, "files"), "repository.files"))
            files.add(FileFingerprint.fromJsonMap(Checkpoint.asMap(o, "repository.files[]")));
        String id=Checkpoint.reqStr(m, "repositoryId");
        String storage=Checkpoint.optStr(m,"repositoryStorageId");
        if(storage==null) storage=Git.storageId(id); // schema v1 compatibility
        return new RepositoryState(id, storage,
                Checkpoint.reqStr(m, "head"), Checkpoint.optStr(m, "branch"), files);
    }
}

/** status: modified | staged | untracked | deleted | renamed.
 *  A file staged AND further modified in the worktree is "staged" with both
 *  hashes set, so the two byte streams are checked independently.
 *  worktreeSha256 is null when the file is deleted/absent (or a submodule
 *  directory); indexSha256 is null unless the index version differs from HEAD
 *  (staged change), in which case it is the SHA-256 of `git show :<path>`. */
record FileFingerprint(String path, String status, String worktreeSha256, String indexSha256) {
    static final Set<String> STATUSES = Set.of("modified", "staged", "untracked", "deleted", "renamed");
    Map<String, Object> toJsonMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("path", path); m.put("status", status);
        m.put("worktreeSha256", worktreeSha256); m.put("indexSha256", indexSha256);
        return m;
    }
    static FileFingerprint fromJsonMap(Map<String, Object> m) {
        String path = Checkpoint.reqStr(m, "path");
        validateRepoRelativePath(path);
        String status = Checkpoint.reqStr(m, "status");
        if (!STATUSES.contains(status)) throw new IllegalArgumentException("bad file status: " + status);
        return new FileFingerprint(path, status,
                Checkpoint.optStr(m, "worktreeSha256"), Checkpoint.optStr(m, "indexSha256"));
    }
    /** Reject absolute paths and ../ escapes: a checkpoint is untrusted data
     *  and must never point the verifier outside the intended repository. */
    static void validateRepoRelativePath(String path) {
        Path p = Path.of(path);
        if (p.isAbsolute() || path.contains("\0"))
            throw new IllegalArgumentException("path must be repository-relative: " + path);
        for (Path part : p)
            if (part.toString().equals(".."))
                throw new IllegalArgumentException("path escapes repository: " + path);
    }
}

enum TestOutcomeStatus { PASSED, FAILED, SKIPPED, ERROR, UNKNOWN }
record TestOutcome(String testId, TestOutcomeStatus status, String source) {
    Map<String,Object> toJsonMap(){Map<String,Object>m=new LinkedHashMap<>();m.put("testId",testId);m.put("status",status.name());m.put("source",source);return m;}
    static TestOutcome fromJsonMap(Map<String,Object>m){
      TestOutcomeStatus st; try{st=TestOutcomeStatus.valueOf(Checkpoint.reqStr(m,"status"));}catch(Exception e){throw new IllegalArgumentException("bad test outcome status");}
      return new TestOutcome(Checkpoint.reqStr(m,"testId"),st,Checkpoint.optStr(m,"source"));
    }
}

/** Execution evidence is tied to one command execution. declaredTestIds are
 * caller assertions only and are never proof. testOutcomes are parsed from
 * output/reports produced by that execution. evidenceStatus is COMPLETE only
 * when a recognizable test report/summary was parsed; otherwise INCOMPLETE or
 * MALFORMED, and required-test verification must fail. */
record ExecutionEvidence(String executionId, String command, String workingDirectory,
                         String startedAt, String finishedAt, int exitCode,
                         List<String> declaredTestIds, List<TestOutcome> testOutcomes,
                         int testsRun, int testsPassed, int testsFailed, int testsSkipped,
                         int testsErrored, int reportedTestsRun, int reportedTestsFailed,
                         int reportedTestsErrored, int reportedTestsSkipped,
                         String evidenceStatus, List<String> reportFiles, String outputTail) {
    // Compatibility constructor for old tests/callers: supplied IDs are declared, not outcomes.
    ExecutionEvidence(String command,String workingDirectory,int exitCode,List<String> testIds,
                      int testsRun,int testsPassed,int testsFailed,int testsSkipped,String outputTail){
      this("legacy-unbound",command,workingDirectory,null,null,exitCode,testIds,List.of(),
           testsRun,testsPassed,testsFailed,testsSkipped,0,-1,-1,-1,-1,"INCOMPLETE",List.of(),outputTail);
    }
    ExecutionEvidence(String executionId,String command,String workingDirectory,String startedAt,String finishedAt,
                      int exitCode,List<String> declaredTestIds,List<TestOutcome> testOutcomes,int testsRun,
                      int testsPassed,int testsFailed,int testsSkipped,int testsErrored,String evidenceStatus,
                      List<String> reportFiles,String outputTail){
      this(executionId,command,workingDirectory,startedAt,finishedAt,exitCode,declaredTestIds,testOutcomes,
           testsRun,testsPassed,testsFailed,testsSkipped,testsErrored,-1,-1,-1,-1,evidenceStatus,reportFiles,outputTail);
    }
    List<String> testIds(){return testOutcomes.stream().map(TestOutcome::testId).toList();}
    Map<String, Object> toJsonMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("executionId",executionId); m.put("command", command); m.put("workingDirectory", workingDirectory);
        m.put("startedAt",startedAt); m.put("finishedAt",finishedAt);
        m.put("exitCode", exitCode); m.put("declaredTestIds", new ArrayList<>(declaredTestIds));
        m.put("testOutcomes",testOutcomes.stream().map(TestOutcome::toJsonMap).toList());
        // Derived convenience list; consumers must use testOutcomes for proof.
        m.put("testIds", testIds());
        m.put("testsRun", testsRun); m.put("testsPassed", testsPassed);
        m.put("testsFailed", testsFailed); m.put("testsSkipped", testsSkipped); m.put("testsErrored",testsErrored);
        // Original runner/report summary, preserved separately from observed
        // outcome counts above; -1 means that summary field was not reported.
        m.put("reportedTestsRun",reportedTestsRun); m.put("reportedTestsFailed",reportedTestsFailed);
        m.put("reportedTestsErrored",reportedTestsErrored); m.put("reportedTestsSkipped",reportedTestsSkipped);
        m.put("evidenceStatus",evidenceStatus); m.put("reportFiles",new ArrayList<>(reportFiles));
        m.put("outputTail", outputTail);
        return m;
    }
    static ExecutionEvidence fromJsonMap(Map<String, Object> m) {
        List<TestOutcome> outcomes=new ArrayList<>();
        if(m.containsKey("testOutcomes")) for(Object o:Checkpoint.asList(m.get("testOutcomes"),"testOutcomes"))
            outcomes.add(TestOutcome.fromJsonMap(Checkpoint.asMap(o,"testOutcomes[]")));
        List<String> declared=m.containsKey("declaredTestIds")?Checkpoint.strList(m,"declaredTestIds")
            :(m.containsKey("testIds")?Checkpoint.strList(m,"testIds"):List.of()); // v1 IDs were assertions
        return new ExecutionEvidence(
            m.containsKey("executionId")?Checkpoint.reqStr(m,"executionId"):"legacy-unbound",
            Checkpoint.reqStr(m, "command"), Checkpoint.reqStr(m, "workingDirectory"),
            Checkpoint.optStr(m,"startedAt"),Checkpoint.optStr(m,"finishedAt"),
            Checkpoint.reqInt(m, "exitCode"), declared, outcomes,
            Checkpoint.reqInt(m, "testsRun"), Checkpoint.reqInt(m, "testsPassed"),
            Checkpoint.reqInt(m, "testsFailed"), Checkpoint.reqInt(m, "testsSkipped"),
            m.containsKey("testsErrored")?Checkpoint.reqInt(m,"testsErrored"):0,
            m.containsKey("reportedTestsRun")?Checkpoint.reqInt(m,"reportedTestsRun"):-1,
            m.containsKey("reportedTestsFailed")?Checkpoint.reqInt(m,"reportedTestsFailed"):-1,
            m.containsKey("reportedTestsErrored")?Checkpoint.reqInt(m,"reportedTestsErrored"):-1,
            m.containsKey("reportedTestsSkipped")?Checkpoint.reqInt(m,"reportedTestsSkipped"):-1,
            m.containsKey("evidenceStatus")?Checkpoint.reqStr(m,"evidenceStatus"):"INCOMPLETE",
            m.containsKey("reportFiles")?Checkpoint.strList(m,"reportFiles"):List.of(),
            Checkpoint.optStr(m, "outputTail"));
    }
}

/** outcome: rejected | accepted. Rejected approaches are kept with the evidence
 *  that rejected them, so the next session does not retry them blind. */
record DecisionRecord(String approach, String outcome, String evidence) {
    Map<String, Object> toJsonMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("approach", approach); m.put("outcome", outcome); m.put("evidence", evidence);
        return m;
    }
    static DecisionRecord fromJsonMap(Map<String, Object> m) {
        String outcome = Checkpoint.reqStr(m, "outcome");
        if (!outcome.equals("rejected") && !outcome.equals("accepted"))
            throw new IllegalArgumentException("bad decision outcome: " + outcome);
        return new DecisionRecord(Checkpoint.reqStr(m, "approach"), outcome,
                Checkpoint.optStr(m, "evidence"));
    }
}

record Hypothesis(String statement, String status) {
    Hypothesis(String statement) { this(statement, "unverified"); }
    Map<String, Object> toJsonMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("statement", statement); m.put("status", status);
        return m;
    }
    static Hypothesis fromJsonMap(Map<String, Object> m) {
        return new Hypothesis(Checkpoint.reqStr(m, "statement"), Checkpoint.reqStr(m, "status"));
    }
}

enum VerificationStatus { MATCH, REVIEW_REQUIRED, DRIFT_DETECTED, INDETERMINATE }

/** reasons are prefixed INVALIDATING: (prior evidence no longer applies) or
 *  REVIEW: (a real difference that may not invalidate the task, e.g. an
 *  unrelated file outside verificationScope). Detection != invalidation. */
record VerificationResult(VerificationStatus status, List<String> reasons,
                          List<String> checkedScope, List<String> unverified) {
    Map<String, Object> toJsonMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("status", status.name());
        m.put("reviewOnly", status==VerificationStatus.REVIEW_REQUIRED);
        m.put("invalidatingCount", reasons.stream().filter(r->r.startsWith("INVALIDATING:")).count());
        m.put("reviewCount", reasons.stream().filter(r->r.startsWith("REVIEW:")).count());
        m.put("reasons", new ArrayList<>(reasons));
        m.put("checkedScope", new ArrayList<>(checkedScope));
        m.put("unverified", new ArrayList<>(unverified));
        return m;
    }
    String toJson() { return Json.write(toJsonMap()); }
}
