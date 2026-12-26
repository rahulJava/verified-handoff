package handoff;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.regex.*;

/** Capture deterministic observations. runAndRecord executes only a command
 * supplied by the current caller (trusted project command), never a command
 * read from a checkpoint. Evidence is bound to that execution by executionId,
 * timestamps, pre/post Surefire report fingerprints, and parsed outcomes. */
public final class CheckpointCollector {
    public static Checkpoint capture(Path repo, String taskId, String goal,
            List<String> completionCriteria, List<ExecutionEvidence> evidence,
            List<DecisionRecord> decisions, List<Hypothesis> hypotheses,
            String stopReason, String nextStep, List<String> verificationScope,
            String excludeRel) throws IOException, InterruptedException {
        RepositoryState state = Git.observe(repo, excludeRel);
        return new Checkpoint(2, UUID.randomUUID().toString(), taskId,
                Instant.now().toString(), goal, completionCriteria, state, evidence,
                decisions, hypotheses, stopReason, nextStep, verificationScope);
    }

    public static ExecutionEvidence runAndRecord(Path repo, String command,
            List<String> declaredTestIds) throws IOException, InterruptedException {
        Path root=Git.root(repo);
        SurefireReports.Snapshot before=SurefireReports.snapshot(root);
        String executionId=UUID.randomUUID().toString();
        Instant started=Instant.now();
        Process p=new ProcessBuilder("sh","-c",command).directory(root.toFile())
                .redirectErrorStream(true).start();
        String out=new String(p.getInputStream().readAllBytes(),StandardCharsets.UTF_8);
        int exit=p.waitFor(); Instant finished=Instant.now();

        Map<String,TestOutcome> byId=new LinkedHashMap<>();
        boolean duplicateConflict=false;
        // Plain runner lines: PASS/FAIL/SKIP/ERROR Class#method. The ID must
        // be a complete token: PASS Foo#bar-different is not evidence for Foo#bar.
        Matcher lines=Pattern.compile("(?m)^(PASS|FAIL|SKIP|SKIPPED|ERROR)\\s+([A-Za-z_$][\\w.$]*#[A-Za-z_$][\\w$]*)(?=$|[\\s:;,)\\]])").matcher(out);
        while(lines.find()){
            TestOutcomeStatus st=switch(lines.group(1)){
                case "PASS"->TestOutcomeStatus.PASSED; case "FAIL"->TestOutcomeStatus.FAILED;
                case "ERROR"->TestOutcomeStatus.ERROR; default->TestOutcomeStatus.SKIPPED;};
            TestOutcome prev=byId.put(lines.group(2),new TestOutcome(lines.group(2),st,"stdout:"+executionId));
            if(prev!=null&&prev.status()!=st)duplicateConflict=true;
        }
        SurefireReports.Parsed surefire=SurefireReports.parseChanged(root,before);
        for(TestOutcome o:surefire.outcomes()){
            TestOutcome prev=byId.put(o.testId(),o); // report wins over stdout
            if(prev!=null&&prev.status()!=o.status())duplicateConflict=true;
        }
        List<TestOutcome> outcomes=new ArrayList<>(byId.values());

        // Preserve the runner's original summary separately. Observed counts
        // below are derived only from parsed individual outcomes; overwriting
        // the summary would hide contradictions such as PASS + Failures: 1.
        int reportedRun=-1,reportedFailed=-1,reportedErrors=-1,reportedSkipped=-1;
        boolean summary=false,multipleSummaries=false;
        Matcher m=Pattern.compile("Tests run: (\\d+), Failures: (\\d+), Errors: (\\d+), Skipped: (\\d+)").matcher(out);
        while(m.find()){
            int r=Integer.parseInt(m.group(1)),f=Integer.parseInt(m.group(2));
            int e=Integer.parseInt(m.group(3)),sk=Integer.parseInt(m.group(4));
            if(summary&&(r!=reportedRun||f!=reportedFailed||e!=reportedErrors||sk!=reportedSkipped)
                    &&r<reportedRun) multipleSummaries=true; // shrinking totals cannot be per-class -> total
            summary=true;reportedRun=r;reportedFailed=f;reportedErrors=e;reportedSkipped=sk;
        }
        // Surefire totals are another original summary. If stdout has none,
        // preserve those; if both exist they must agree.
        boolean summaryContradiction=multipleSummaries;
        if(surefire.reportedTestsRun()>=0||surefire.reportedTestsFailed()>=0
                ||surefire.reportedTestsErrored()>=0||surefire.reportedTestsSkipped()>=0){
            if(!summary){
                reportedRun=surefire.reportedTestsRun();reportedFailed=surefire.reportedTestsFailed();
                reportedErrors=surefire.reportedTestsErrored();reportedSkipped=surefire.reportedTestsSkipped();
                summary=true;
            }else if((surefire.reportedTestsRun()>=0&&surefire.reportedTestsRun()!=reportedRun)
                    ||(surefire.reportedTestsFailed()>=0&&surefire.reportedTestsFailed()!=reportedFailed)
                    ||(surefire.reportedTestsErrored()>=0&&surefire.reportedTestsErrored()!=reportedErrors)
                    ||(surefire.reportedTestsSkipped()>=0&&surefire.reportedTestsSkipped()!=reportedSkipped)){
                summaryContradiction=true;
            }
        }
        int passed=(int)outcomes.stream().filter(o->o.status()==TestOutcomeStatus.PASSED).count();
        int failed=(int)outcomes.stream().filter(o->o.status()==TestOutcomeStatus.FAILED).count();
        int errors=(int)outcomes.stream().filter(o->o.status()==TestOutcomeStatus.ERROR).count();
        int skipped=(int)outcomes.stream().filter(o->o.status()==TestOutcomeStatus.SKIPPED).count();
        int run=passed+failed+errors; // observed non-skipped executions
        if(summary&&SurefireReports.reportedContradicts(outcomes,reportedRun,reportedFailed,reportedErrors,reportedSkipped))
            summaryContradiction=true;
        if(exit==0&&(failed>0||errors>0||reportedFailed>0||reportedErrors>0))
            summaryContradiction=true;
        String status;
        if(surefire.status().equals("MALFORMED")) status="MALFORMED";
        else if(duplicateConflict||summaryContradiction||surefire.status().equals("INCONSISTENT")) status="INCONSISTENT";
        else if(outcomes.isEmpty()) status="INCOMPLETE"; // incl. unknown selector / zero tests
        else status="COMPLETE";
        List<String> reports=surefire.outcomes().stream().map(TestOutcome::source).distinct().toList();
        String tail=out.length()>2000?out.substring(out.length()-2000):out;
        if(!surefire.errors().isEmpty()) tail=(tail+"\nSurefire report errors: "+surefire.errors()).strip();
        return new ExecutionEvidence(executionId,command,root.toString(),started.toString(),finished.toString(),
            exit,List.copyOf(declaredTestIds),outcomes,run,passed,failed,skipped,errors,
            reportedRun,reportedFailed,reportedErrors,reportedSkipped,status,reports,tail.strip());
    }
}
