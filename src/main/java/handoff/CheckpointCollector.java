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
        // Plain runner lines: PASS/FAIL/SKIP/ERROR Class#method
        Matcher lines=Pattern.compile("(?m)^(PASS|FAIL|SKIP|SKIPPED|ERROR)\\s+([A-Za-z_$][\\w.$]*#[A-Za-z_$][\\w$]*)\\b").matcher(out);
        while(lines.find()){
            TestOutcomeStatus st=switch(lines.group(1)){
                case "PASS"->TestOutcomeStatus.PASSED; case "FAIL"->TestOutcomeStatus.FAILED;
                case "ERROR"->TestOutcomeStatus.ERROR; default->TestOutcomeStatus.SKIPPED;};
            byId.put(lines.group(2),new TestOutcome(lines.group(2),st,"stdout:"+executionId));
        }
        SurefireReports.Parsed surefire=SurefireReports.parseChanged(root,before);
        for(TestOutcome o:surefire.outcomes()) byId.put(o.testId(),o); // report wins over stdout
        List<TestOutcome> outcomes=new ArrayList<>(byId.values());

        int run=0,failed=0,errors=0,skipped=0; boolean summary=false;
        Matcher m=Pattern.compile("Tests run: (\\d+), Failures: (\\d+), Errors: (\\d+), Skipped: (\\d+)").matcher(out);
        while(m.find()){summary=true;run=Integer.parseInt(m.group(1));failed=Integer.parseInt(m.group(2));
            errors=Integer.parseInt(m.group(3));skipped=Integer.parseInt(m.group(4));}
        if(!outcomes.isEmpty()){
            // Individual outcomes are authoritative for counts when present.
            run=(int)outcomes.stream().filter(o->o.status()!=TestOutcomeStatus.SKIPPED).count();
            failed=(int)outcomes.stream().filter(o->o.status()==TestOutcomeStatus.FAILED).count();
            errors=(int)outcomes.stream().filter(o->o.status()==TestOutcomeStatus.ERROR).count();
            skipped=(int)outcomes.stream().filter(o->o.status()==TestOutcomeStatus.SKIPPED).count();
        }
        int passed=(int)outcomes.stream().filter(o->o.status()==TestOutcomeStatus.PASSED).count();
        String status;
        if(surefire.status().equals("MALFORMED")) status="MALFORMED";
        else if(outcomes.isEmpty()) status="INCOMPLETE"; // incl. unknown selector / zero tests
        else if(summary && run+skipped!=outcomes.size()) status="INCOMPLETE";
        else status="COMPLETE";
        List<String> reports=surefire.outcomes().stream().map(TestOutcome::source).distinct().toList();
        String tail=out.length()>2000?out.substring(out.length()-2000):out;
        if(!surefire.errors().isEmpty()) tail=(tail+"\nSurefire report errors: "+surefire.errors()).strip();
        return new ExecutionEvidence(executionId,command,root.toString(),started.toString(),finished.toString(),
            exit,List.copyOf(declaredTestIds),outcomes,run,passed,failed,skipped,errors,status,reports,tail.strip());
    }
}
