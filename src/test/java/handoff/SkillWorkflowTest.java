package handoff;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/** Executable skill workflow harness. Follows SKILL.md through the real CLI
 * in isolated repos/store and regenerates SKILL-TEST-RESULTS.md. */
public final class SkillWorkflowTest {
    static int checks=0; static List<String> lines=new ArrayList<>();
    record Res(int code,String out){}
    static void check(boolean c,String name)throws Exception{
        checks++; lines.add("- "+(c?"PASS ":"FAIL ")+name);
        System.out.println((c?"PASS ":"FAIL ")+name);
        if(!c)throw new AssertionError(name);
    }
    static Res run(Path cwd,Map<String,String> env,String...cmd)throws Exception{
        ProcessBuilder pb=new ProcessBuilder(cmd).directory(cwd.toFile()).redirectErrorStream(true);
        pb.environment().putAll(env);
        Process p=pb.start(); String out=new String(p.getInputStream().readAllBytes());
        return new Res(p.waitFor(),out);
    }
    static Res cli(Path cwd,Path store,String...args)throws Exception{
        List<String> cmd=new ArrayList<>(List.of("java","-cp",Path.of("out").toAbsolutePath().toString(),
            "handoff.CheckpointCli")); cmd.addAll(List.of(args));
        return run(cwd,Map.of("AI_CHECKPOINT_HOME",store.toString()),cmd.toArray(String[]::new));
    }
    static Path repo(String branch,String origin)throws Exception{
        Path r=Files.createTempDirectory("skill-repo");
        run(r,Map.of(),"git","init","-q","-b",branch);
        run(r,Map.of(),"git","config","user.email","test@example.com");
        run(r,Map.of(),"git","config","user.name","Test");
        if(origin!=null)run(r,Map.of(),"git","remote","add","origin",origin);
        Files.writeString(r.resolve("app.txt"),"base "+branch+" "+origin+"\n");
        run(r,Map.of(),"git","add","."); run(r,Map.of(),"git","commit","-qm","base");
        return r;
    }
    public static void main(String[] args)throws Exception{
        Path root=Path.of(args.length>0?args[0]:".").toAbsolutePath();
        String skill=Files.readString(root.resolve("skills/verified-handoff/SKILL.md"));
        check(skill.contains("checkpoint discover"),"skill instructs discovery first");
        check(skill.contains("REVIEW_REQUIRED"),"skill defines review-only outcome");
        check(skill.contains("never execute")||skill.contains("Never execute"),"skill forbids executing checkpoint commands");
        Path store=Files.createTempDirectory("skill-store");
        // Two repos, same branch main, different origins: no collision.
        Path a=repo("main","https://github.com/example/a.git");
        Path b=repo("main","https://github.com/example/b.git");
        Files.writeString(a.resolve("app.txt"),"fix a\n"); Files.writeString(b.resolve("app.txt"),"fix b\n");
        Res ca=cli(a,store,"capture","--repo",a.toString(),"--goal","task a");
        Res cb=cli(b,store,"capture","--repo",b.toString(),"--goal","task b");
        check(ca.code()==0&&cb.code()==0,"capture defaults task ID to branch in both repos");
        long repoDirs; try(var s=Files.list(store)){repoDirs=s.filter(Files::isDirectory).count();}
        check(repoDirs==2,"same branch in different repositories uses separate storage");
        Res da=cli(a,store,"discover","--repo",a.toString());
        check(da.out().contains("task a")&&!da.out().contains("task b"),"discovery never selects unrelated repository");
        check(cli(a,store,"verify","--repo",a.toString(),"--task-id","main").code()==0,"verify repo A MATCH exit 0");
        // Multiple checkpoints same branch + slash branch + collision-safe names.
        check(cli(a,store,"capture","--repo",a.toString(),"--task-id","second","--goal","second task").code()==0,
            "second checkpoint same branch captured");
        Res dm=cli(a,store,"discover","--repo",a.toString());
        check(dm.out().contains("task a")&&dm.out().contains("second task"),"discovery lists multiple same-branch candidates");
        run(a,Map.of(),"git","switch","-q","-c","feature/cancel-fix");
        check(cli(a,store,"capture","--repo",a.toString(),"--goal","slash branch","--scope","app.txt").code()==0,
            "slash branch capture supported");
        check(cli(a,store,"discover","--repo",a.toString()).out().contains("slash branch"),
            "slash branch discovery supported");
        check(cli(a,store,"capture","--repo",a.toString(),"--task-id","a/b","--goal","collision one").code()==0
           &&cli(a,store,"capture","--repo",a.toString(),"--task-id","a-b","--goal","collision two").code()==0,
            "normalized task IDs a/b and a-b do not collide");
        // No-origin repo identity + detached HEAD.
        Path local=repo("main",null); Files.writeString(local.resolve("app.txt"),"local fix\n");
        check(cli(local,store,"capture","--repo",local.toString(),"--goal","local task").code()==0,
            "repository without origin captures with root-commit identity");
        run(local,Map.of(),"git","switch","-q","--detach","HEAD");
        check(cli(local,store,"capture","--repo",local.toString(),"--goal","detached").code()!=0,
            "detached HEAD without task ID rejected");
        check(cli(local,store,"capture","--repo",local.toString(),"--task-id","detached-task","--goal","detached").code()==0,
            "detached HEAD with explicit task ID captured");
        // Drift, review, discard, missing.
        Files.writeString(a.resolve("README.md"),"unrelated\n");
        check(cli(a,store,"verify","--repo",a.toString(),"--task-id","feature/cancel-fix").code()==4,
            "review-only difference exit 4");
        Files.delete(a.resolve("README.md")); Files.writeString(a.resolve("app.txt"),"changed again\n");
        check(cli(a,store,"verify","--repo",a.toString(),"--task-id","feature/cancel-fix").code()==2,
            "invalidating drift exit 2");
        check(cli(a,store,"discard","--repo",a.toString(),"--task-id","second").code()==0,
            "discard archives checkpoint");
        check(!cli(a,store,"discover","--repo",a.toString()).out().contains("second task"),
            "discarded checkpoint no longer discovered");
        check(cli(a,store,"verify","--repo",a.toString(),"--task-id","missing-task").code()==3,
            "missing checkpoint exit 3");
        // Concurrent captures: both versions preserved in history.
        ExecutorService pool=Executors.newFixedThreadPool(2);
        Future<Res> f1=pool.submit(()->cli(a,store,"capture","--repo",a.toString(),"--task-id","race","--goal","race one"));
        Future<Res> f2=pool.submit(()->cli(a,store,"capture","--repo",a.toString(),"--task-id","race","--goal","race two"));
        check(f1.get().code()==0&&f2.get().code()==0,"concurrent captures both succeed");
        pool.shutdown();
        long history; try(var s=Files.walk(store)){history=s.filter(p->p.toString().contains("/history/")&&p.toString().contains("race-")).count();}
        check(history>=2,"concurrent captures preserve both history versions");
        // Historical vs fresh test evidence, checkpoint command never auto-run.
        Path t=repo("main","https://github.com/example/tests.git");
        Files.writeString(t.resolve("app.txt"),"fix\n");
        String passCmd="printf 'PASS SyncClientTest#cancelStopsPendingTransfer\\nTests run: 1, Failures: 0, Errors: 0, Skipped: 0\\n'";
        check(cli(t,store,"capture","--repo",t.toString(),"--goal","tests","--run-command",passCmd,
            "--require-test","SyncClientTest#cancelStopsPendingTransfer").code()==0,
            "capture collects explicit test outcome");
        Res vf=cli(t,store,"verify","--repo",t.toString(),"--task-id","main",
            "--require-test","SyncClientTest#cancelStopsPendingTransfer",
            "--fresh-test-command",passCmd);
        check(vf.code()==0&&vf.out().contains("historical required test evidence")
            &&vf.out().contains("fresh required test verification"),"historical and fresh test verification reported separately");
        Res vnf=cli(t,store,"verify","--repo",t.toString(),"--task-id","main",
            "--require-test","SyncClientTest#cancelStopsPendingTransfer");
        check(vnf.out().contains("fresh required test verification: NOT RUN"),
            "checkpoint command is not auto-executed for fresh verification");

        StringBuilder md=new StringBuilder("# Verified handoff skill test\n\n");
        md.append("Generated by `./run-skill-tests.sh` (executable harness: `src/test/java/handoff/SkillWorkflowTest.java`).\n\n");
        for(String l:lines)md.append(l).append("\n");
        md.append("\n").append(checks).append("/").append(checks).append(" checks passed.\n");
        Files.writeString(root.resolve("SKILL-TEST-RESULTS.md"),md.toString());
        System.out.println("SkillWorkflowTest: all "+checks+" checks passed");
    }
}
