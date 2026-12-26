package handoff;

import java.io.IOException;
import java.nio.channels.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/**
 * CLI: checkpoint capture|inspect|list|discover|discard|verify|resume
 * Default store: $AI_CHECKPOINT_HOME/<repository-storage-id>/<task-file>.json
 * else ~/.ai-checkpoints/... Legacy flat <task-id>.json files are read for
 * compatibility when repository identity matches, never silently selected
 * for another repository.
 * Exit: 0 MATCH (+required tests), 2 invalidating drift, 3 indeterminate/error,
 * 4 review-only differences, 5 required test evidence not verified.
 * Checkpoint commands are historical data and are never executed. Fresh test
 * execution happens only via caller-supplied --fresh-test-command.
 */
public final class CheckpointCli {
    public static void main(String[] args) throws Exception {
        if(args.length==0||args[0].equals("--help")||args[0].equals("-h")||args[0].equals("help")){usage();System.exit(args.length==0?3:0);}
        if(args[0].equals("--version")||args[0].equals("version")){System.out.println("verified-handoff checkpoint CLI (schema 2)");return;}
        Map<String,List<String>> o=parseOpts(args);
        try{
          switch(args[0]){
            case "capture"->capture(o);
            case "inspect"->System.out.println(loadCheckpoint(checkpointPath(o)).toJson());
            case "list"->listCheckpoints(o);
            case "discover"->discover(o);
            case "discard"->discard(o);
            case "verify","resume"->System.exit(verifyOrResume(o,args[0].equals("resume")));
            default->{usage();System.exit(3);}
          }
        }catch(IllegalArgumentException e){System.err.println("error: "+e.getMessage());System.exit(3);}
    }
    private static void usage(){System.err.println("usage: checkpoint capture|inspect|list|discover|discard|verify|resume [options] (see README)");}

    private static void capture(Map<String,List<String>> o)throws Exception{
        Path repo=Path.of(req(o,"repo"));
        RepositoryState observed=Git.observe(repo,null);
        String taskId=opt(o,"task-id");
        if(taskId==null){
            if(observed.branch()==null)throw new IllegalArgumentException("detached HEAD: pass --task-id explicitly");
            taskId=observed.branch(); // original identity retained; filename is hashed
        }
        Path out=o.containsKey("out")?Path.of(req(o,"out"))
            :storeDir().resolve(observed.repositoryStorageId()).resolve(taskFileName(taskId));
        List<ExecutionEvidence> evidence=new ArrayList<>();
        for(String cmd:o.getOrDefault("run-command",List.of()))
            evidence.add(CheckpointCollector.runAndRecord(repo,cmd,o.getOrDefault("test-id",List.of())));
        String required=opt(o,"require-test");
        boolean testNotVerified=false;
        if(required!=null){
            boolean ok=evidence.stream().anyMatch(ev->CheckpointVerifier.testEvidenceVerified(ev,required));
            if(!ok){
                String why=evidence.isEmpty()?"no --run-command evidence collected"
                    :CheckpointVerifier.testEvidenceProblem(evidence.get(evidence.size()-1),required);
                throw new IllegalArgumentException("required test not verified at capture: "+required+" ("+why+")");
            }
        }
        List<DecisionRecord> decisions=new ArrayList<>();
        for(String d:o.getOrDefault("decision",List.of())){
            String[] parts=d.split("\\|",3);
            if(parts.length<2)throw new IllegalArgumentException("--decision must be \"approach|rejected|evidence\": "+d);
            decisions.add(new DecisionRecord(parts[0],parts[1],parts.length>2?parts[2]:null));
        }
        Checkpoint cp=CheckpointCollector.capture(repo,taskId,req(o,"goal"),
            o.getOrDefault("criteria",List.of()),evidence,decisions,
            o.getOrDefault("hypothesis",List.of()).stream().map(Hypothesis::new).toList(),
            opt(o,"stop-reason"),opt(o,"next-step"),o.getOrDefault("scope",List.of()),excludeRel(repo,out));
        writeCheckpointLocked(out,cp);
        System.out.println("captured checkpoint "+cp.checkpointId()+" task="+cp.taskId()
            +" repository="+cp.repository().repositoryStorageId()+" head="+cp.repository().head()
            +" files="+cp.repository().files().size()+" -> "+out);
    }

    /** Serialize captures for one task; preserve every version in history and
     * atomically replace latest. Concurrent captures cannot silently lose a version. */
    static void writeCheckpointLocked(Path out,Checkpoint cp)throws IOException{
        Path parent=out.toAbsolutePath().getParent(); Files.createDirectories(parent);
        Path lockFile=parent.resolve(out.getFileName()+".lock");
        try(FileChannel ch=FileChannel.open(lockFile,StandardOpenOption.CREATE,StandardOpenOption.WRITE);
            FileLock lock=ch.lock()){
            Path history=parent.resolve("history"); Files.createDirectories(history);
            String stem=out.getFileName().toString().replaceFirst("\\.json$","");
            Path hist=history.resolve(stem+"."+cp.checkpointId()+".json");
            Files.writeString(hist,cp.toJson()+"\n",StandardOpenOption.CREATE_NEW);
            atomicWrite(out,cp.toJson()+"\n");
        }
    }
    static void atomicWrite(Path out,String text)throws IOException{
        Path parent=out.toAbsolutePath().getParent(); Files.createDirectories(parent);
        Path tmp=Files.createTempFile(parent,".checkpoint-",".tmp");
        try{
            Files.writeString(tmp,text);
            try{Files.move(tmp,out,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);}
            catch(AtomicMoveNotSupportedException e){Files.move(tmp,out,StandardCopyOption.REPLACE_EXISTING);}
        }finally{Files.deleteIfExists(tmp);}
    }
    static String taskFileName(String taskId){
        String slug=taskId.replaceAll("[^A-Za-z0-9._-]","-").replaceAll("^[-.]+","");
        if(slug.isBlank())slug="task";
        if(slug.length()>64)slug=slug.substring(0,64);
        return slug+"-"+Git.sha256(taskId.getBytes(StandardCharsets.UTF_8)).substring(0,12)+".json";
    }
    static Path storeDir(){
        String home=System.getenv("AI_CHECKPOINT_HOME");
        return home!=null&&!home.isBlank()?Path.of(home)
            :Path.of(System.getProperty("user.home"),".ai-checkpoints");
    }
    static Path defaultCheckpointPath(Path repo,String taskId)throws Exception{
        return storeDir().resolve(Git.observe(repo,null).repositoryStorageId()).resolve(taskFileName(taskId));
    }
    private static Path checkpointPath(Map<String,List<String>> o)throws Exception{
        if(o.containsKey("checkpoint"))return Path.of(req(o,"checkpoint"));
        String taskId=req(o,"task-id");
        if(o.containsKey("repo")){
            Path scoped=defaultCheckpointPath(Path.of(req(o,"repo")),taskId);
            if(Files.isRegularFile(scoped))return scoped;
            // Legacy migration read: only if identity matches this repository.
            RepositoryState now=Git.observe(Path.of(req(o,"repo")),null);
            for(Path f:legacyFiles()){
                try{Checkpoint cp=loadCheckpoint(f);
                    if(cp.taskId().equals(taskId)&&cp.repository().repositoryId().equals(now.repositoryId()))return f;
                }catch(Exception ignored){}
            }
            return scoped; // missing -> verify reports INDETERMINATE
        }
        List<Path> matches=new ArrayList<>();
        for(Path f:allCheckpointFiles()){
            try{if(loadCheckpoint(f).taskId().equals(taskId))matches.add(f);}catch(Exception ignored){}
        }
        if(matches.isEmpty())throw new IllegalArgumentException("no checkpoint for task-id "+taskId+" (pass --repo or --checkpoint)");
        if(matches.size()>1)throw new IllegalArgumentException("task-id "+taskId+" exists in multiple repositories: "+matches+" (pass --repo or --checkpoint)");
        return matches.get(0);
    }
    static List<Path> legacyFiles(){
        Path dir=storeDir(); if(!Files.isDirectory(dir))return List.of();
        try(var s=Files.list(dir)){return s.filter(Files::isRegularFile)
            .filter(f->f.getFileName().toString().endsWith(".json")).sorted().toList();}
        catch(IOException e){return List.of();}
    }
    static List<Path> allCheckpointFiles(){
        Path dir=storeDir(); if(!Files.isDirectory(dir))return List.of();
        try(var s=Files.walk(dir,2)){return s.filter(Files::isRegularFile)
            .filter(f->f.getFileName().toString().endsWith(".json"))
            .filter(f->!f.getParent().getFileName().toString().equals("history"))
            .filter(f->!f.getParent().getFileName().toString().equals("discarded"))
            .sorted().toList();}
        catch(IOException e){return List.of();}
    }
    static List<Path> checkpointFilesFor(RepositoryState now){
        Path dir=storeDir().resolve(now.repositoryStorageId());
        List<Path> out=new ArrayList<>();
        if(Files.isDirectory(dir))try(var s=Files.list(dir)){
            out.addAll(s.filter(Files::isRegularFile).filter(f->f.toString().endsWith(".json")).sorted().toList());
        }catch(IOException ignored){}
        for(Path f:legacyFiles()){
            try{if(loadCheckpoint(f).repository().repositoryId().equals(now.repositoryId()))out.add(f);}
            catch(Exception ignored){}
        }
        out.sort(Comparator.<Path,String>comparing(f->{try{return loadCheckpoint(f).capturedAt();}catch(Exception e){return "";}}).reversed());
        return out;
    }
    private static void listCheckpoints(Map<String,List<String>> o)throws Exception{
        List<Path> files=o.containsKey("repo")
            ?checkpointFilesFor(Git.observe(Path.of(req(o,"repo")),null)):allCheckpointFiles();
        if(files.isEmpty()){System.out.println("no checkpoints in "+storeDir());return;}
        for(Path f:files){
            try{Checkpoint cp=loadCheckpoint(f);
                System.out.println(cp.capturedAt()+" task="+cp.taskId()+" repository="
                    +cp.repository().repositoryStorageId()+" branch="+cp.repository().branch()
                    +" goal=\""+cp.goal()+"\" "+f);
            }catch(Exception e){System.out.println("unreadable checkpoint: "+f+" ("+e.getMessage()+")");}
        }
    }
    private static void discover(Map<String,List<String>> o)throws Exception{
        RepositoryState now=Git.observe(Path.of(req(o,"repo")),null);
        System.out.println("repository="+now.repositoryId()+" storage="+now.repositoryStorageId()
            +" branch="+now.branch()+" head="+now.head());
        List<Checkpoint> exact=new ArrayList<>(),other=new ArrayList<>();
        for(Path f:checkpointFilesFor(now)){
            Checkpoint cp; try{cp=loadCheckpoint(f);}catch(Exception e){
                System.out.println("warning: unreadable checkpoint skipped: "+f+" ("+e.getMessage()+")");continue;}
            if(!cp.repository().repositoryId().equals(now.repositoryId()))continue; // never unrelated
            if(Objects.equals(cp.repository().branch(),now.branch()))exact.add(cp);else other.add(cp);
        }
        if(exact.isEmpty())System.out.println("no active checkpoint for this repository and branch; start fresh, or choose below");
        else{
            System.out.println("candidates for this branch (developer must choose if more than one):");
            for(Checkpoint cp:exact)System.out.println("  task="+cp.taskId()+" goal=\""+cp.goal()
                +"\" captured="+cp.capturedAt()+" head="+cp.repository().head());
        }
        if(!other.isEmpty()){
            System.out.println("active checkpoints on other branches (not applied automatically):");
            for(Checkpoint cp:other)System.out.println("  task="+cp.taskId()+" branch="
                +cp.repository().branch()+" goal=\""+cp.goal()+"\" captured="+cp.capturedAt());
        }
        System.out.println("next: verify the chosen task, start fresh, discard it, or ignore it for this session");
    }
    private static void discard(Map<String,List<String>> o)throws Exception{
        Path file=checkpointPath(o);
        if(!Files.isRegularFile(file))throw new IllegalArgumentException("no active checkpoint at "+file);
        Path dir=file.toAbsolutePath().getParent().resolve("discarded");Files.createDirectories(dir);
        Path target=dir.resolve(file.getFileName());
        if(Files.exists(target))target=dir.resolve(file.getFileName()+"."+System.currentTimeMillis());
        Files.move(file,target);
        System.out.println("discarded checkpoint archived to "+target+" (workspace code was not deleted)");
    }
    static Checkpoint loadCheckpoint(Path file)throws IOException{return Checkpoint.fromJson(Files.readString(file));}
    static VerificationResult verifyFile(Path repo,Path checkpointFile){
        Checkpoint cp;
        try{cp=loadCheckpoint(checkpointFile);}
        catch(Exception e){return new VerificationResult(VerificationStatus.INDETERMINATE,
            List.of("INVALIDATING: checkpoint unreadable/invalid: "+e.getMessage()),
            List.of("checkpoint file parsing and schema validation"),
            List.of("everything else: no valid checkpoint to compare against"));}
        return CheckpointVerifier.verify(repo,cp,excludeRel(repo,checkpointFile),()->{});
    }
    private static int verifyOrResume(Map<String,List<String>> o,boolean resume)throws Exception{
        Path repo=Path.of(req(o,"repo")); Path file=checkpointPath(o);
        VerificationResult r=verifyFile(repo,file);
        System.out.println(r.toJson());
        int code=switch(r.status()){case MATCH->0;case DRIFT_DETECTED->2;
            case INDETERMINATE->3;case REVIEW_REQUIRED->4;};
        System.out.println("workspace verification: "+r.status()+" (exit "+code+")");
        String required=opt(o,"require-test");
        boolean testNotVerified=false;
        if(required!=null){
            if(r.status()==VerificationStatus.MATCH||r.status()==VerificationStatus.REVIEW_REQUIRED){
                Checkpoint cp=loadCheckpoint(file);
                Optional<ExecutionEvidence> ok=cp.executionEvidence().stream()
                    .filter(ev->CheckpointVerifier.testEvidenceVerified(ev,required)).findFirst();
                String why=cp.executionEvidence().isEmpty()?"missing execution evidence"
                    :CheckpointVerifier.testEvidenceProblem(cp.executionEvidence().get(cp.executionEvidence().size()-1),required);
                System.out.println("historical required test evidence "+required+": "
                    +(ok.isPresent()?"VERIFIED (explicit PASSED outcome at capture)":"NOT VERIFIED ("+why+")"));
                if(ok.isEmpty()){testNotVerified=true;if(code==0)code=5;}
                String freshCmd=opt(o,"fresh-test-command");
                if(freshCmd!=null){
                    // Trusted caller-supplied command only; checkpoint command is never executed.
                    ExecutionEvidence fresh=CheckpointCollector.runAndRecord(repo,freshCmd,List.of(required));
                    String fwhy=CheckpointVerifier.testEvidenceProblem(fresh,required);
                    System.out.println("fresh required test verification "+required+": "
                        +(fwhy==null?"VERIFIED (explicit PASSED outcome in receiving workspace)"
                                     :"NOT VERIFIED ("+fwhy+")"));
                    if(fwhy!=null){testNotVerified=true;if(code==0)code=5;}
                }else System.out.println("fresh required test verification: NOT RUN (pass --fresh-test-command with a trusted project command)");
            }else{
                System.out.println("historical required test evidence: NOT EVALUATED (workspace is "+r.status()+")");
                System.out.println("fresh required test verification: NOT RUN (workspace is "+r.status()+")");
            }
        }
        if(resume){
            System.out.println(resumeAdvice(r.status(),code,required,testNotVerified));
            System.out.println("note: advisory unless harness/CI enforces exit codes 2/3/4/5.");
        }
        return code;
    }
    static String resumeAdvice(VerificationStatus status,int code,String required,boolean testNotVerified){
        if(code==5||(status==VerificationStatus.MATCH&&testNotVerified))
            return "next step (advisory): workspace matches, but required test "
                +(required==null?"evidence":required)
                +" is NOT VERIFIED (exit 5); do not resume on that test evidence until it is verified fresh.";
        if(status==VerificationStatus.REVIEW_REQUIRED&&testNotVerified)
            return "next step (advisory): review-only workspace differences need human review, and required test "
                +(required==null?"evidence":required)
                +" is NOT VERIFIED; do not resume until both are resolved. CI may block or allow exit 4 by policy.";
        return switch(status){
            case MATCH->"next step (advisory): workspace matches; run the named test fresh, then resume.";
            case REVIEW_REQUIRED->"next step (advisory): only review-only differences; a human must review them before resuming. CI may block or allow exit 4 by policy.";
            case DRIFT_DETECTED->"next step (advisory): do not resume on old evidence; reconcile invalidating differences first.";
            case INDETERMINATE->"next step (advisory): verification incomplete; investigate or get explicit developer decision.";
        };
    }
    static String excludeRel(Path repo,Path checkpointFile){
        try{Path root=Git.root(repo).toAbsolutePath().normalize();
            Path abs=checkpointFile.toAbsolutePath().normalize();
            if(abs.startsWith(root))return root.relativize(abs).toString();
        }catch(Exception ignored){}
        return null;
    }
    private static Map<String,List<String>> parseOpts(String[] args){
        Map<String,List<String>> o=new LinkedHashMap<>();
        for(int i=1;i<args.length;i++){
            if(args[i].equals("--latest")){o.computeIfAbsent("latest",k->new ArrayList<>()).add("true");continue;}
            if(!args[i].startsWith("--")||i+1>=args.length)
                throw new IllegalArgumentException("expected --option value, got: "+args[i]);
            o.computeIfAbsent(args[i].substring(2),k->new ArrayList<>()).add(args[++i]);
        }return o;
    }
    private static String req(Map<String,List<String>> o,String k){
        String v=opt(o,k);if(v==null)throw new IllegalArgumentException("missing --"+k);return v;}
    private static String opt(Map<String,List<String>> o,String k){
        List<String> v=o.get(k);return v==null||v.isEmpty()?null:v.get(0);}
}
