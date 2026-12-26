package handoff;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import javax.xml.XMLConstants;
import javax.xml.parsers.*;
import org.w3c.dom.*;
import org.xml.sax.*;

/** Secure Surefire TEST-*.xml parsing. DOCTYPE/external entities are rejected. */
final class SurefireReports {
    record Parsed(List<TestOutcome> outcomes, String status, List<String> errors,
                  int reportedTestsRun, int reportedTestsFailed,
                  int reportedTestsErrored, int reportedTestsSkipped) {}
    record Snapshot(Map<Path,String> fingerprints) {}

    static Snapshot snapshot(Path repo) throws IOException {
        Map<Path,String> m=new TreeMap<>();
        for(Path f: reportFiles(repo)) m.put(f.toAbsolutePath().normalize(),
            Files.getLastModifiedTime(f).toMillis()+":"+Files.size(f)+":"+Git.sha256(Files.readAllBytes(f)));
        return new Snapshot(m);
    }
    static List<Path> reportFiles(Path repo) throws IOException {
        Path dir=repo.resolve("target/surefire-reports");
        if(!Files.isDirectory(dir)) return List.of();
        try(var s=Files.list(dir)){return s.filter(f->f.getFileName().toString().startsWith("TEST-")&&f.toString().endsWith(".xml")).sorted().toList();}
    }
    /** Only reports created/changed since snapshot are evidence for this run. */
    static Parsed parseChanged(Path repo, Snapshot before) throws IOException {
        List<Path> changed=new ArrayList<>();
        for(Path f:reportFiles(repo)){
            Path abs=f.toAbsolutePath().normalize();
            String fp=Files.getLastModifiedTime(f).toMillis()+":"+Files.size(f)+":"+Git.sha256(Files.readAllBytes(f));
            if(!fp.equals(before.fingerprints().get(abs))) changed.add(f);
        }
        return parseFiles(repo,changed);
    }
    static Parsed parseFiles(Path repo, List<Path> files) {
        List<TestOutcome> out=new ArrayList<>(); List<String> errors=new ArrayList<>();
        int repRun=-1,repFailed=-1,repErrored=-1,repSkipped=-1;
        for(Path f:files){
            try{
                Parsed one=parseFile(repo,f); out.addAll(one.outcomes());
                repRun=addReported(repRun,one.reportedTestsRun());
                repFailed=addReported(repFailed,one.reportedTestsFailed());
                repErrored=addReported(repErrored,one.reportedTestsErrored());
                repSkipped=addReported(repSkipped,one.reportedTestsSkipped());
            }catch(Exception e){ errors.add(f.getFileName()+": "+e.getMessage()); }
        }
        String status=!errors.isEmpty()?"MALFORMED":(files.isEmpty()?"INCOMPLETE":"COMPLETE");
        if(status.equals("COMPLETE")&&reportedContradicts(out,repRun,repFailed,repErrored,repSkipped))
            status="INCONSISTENT";
        return new Parsed(out,status,errors,repRun,repFailed,repErrored,repSkipped);
    }
    private static int addReported(int total,int value){
        if(value<0)return total; return total<0?value:total+value;
    }
    static boolean reportedContradicts(List<TestOutcome> out,int repRun,int repFailed,int repErrored,int repSkipped){
        long failed=out.stream().filter(o->o.status()==TestOutcomeStatus.FAILED).count();
        long errored=out.stream().filter(o->o.status()==TestOutcomeStatus.ERROR).count();
        long skipped=out.stream().filter(o->o.status()==TestOutcomeStatus.SKIPPED).count();
        return (repRun>=0&&repRun!=out.size())||(repFailed>=0&&repFailed!=failed)
            ||(repErrored>=0&&repErrored!=errored)||(repSkipped>=0&&repSkipped!=skipped);
    }
    static Parsed parseFile(Path repo, Path f) throws Exception {
        DocumentBuilderFactory fac=DocumentBuilderFactory.newInstance();
        fac.setNamespaceAware(true); fac.setXIncludeAware(false); fac.setExpandEntityReferences(false);
        fac.setFeature("http://apache.org/xml/features/disallow-doctype-decl",true);
        fac.setFeature("http://xml.org/sax/features/external-general-entities",false);
        fac.setFeature("http://xml.org/sax/features/external-parameter-entities",false);
        fac.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd",false);
        fac.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD,"");
        fac.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA,"");
        DocumentBuilder b=fac.newDocumentBuilder();
        b.setErrorHandler(new ErrorHandler(){
            public void warning(SAXParseException e){}
            public void error(SAXParseException e)throws SAXException{throw e;}
            public void fatalError(SAXParseException e)throws SAXException{throw e;}
        });
        Document d;
        try(InputStream in=Files.newInputStream(f)){d=b.parse(in);}
        List<TestOutcome> out=new ArrayList<>();
        NodeList cases=d.getElementsByTagNameNS("*","testcase");
        if(cases.getLength()==0) cases=d.getElementsByTagName("testcase");
        String source="surefire:"+repo.toAbsolutePath().normalize().relativize(f.toAbsolutePath().normalize());
        for(int i=0;i<cases.getLength();i++){
            Element tc=(Element)cases.item(i);
            String name=tc.getAttribute("name"), cls=tc.getAttribute("classname");
            if(name.isBlank()||cls.isBlank()) throw new IOException("testcase missing name/classname");
            TestOutcomeStatus st=TestOutcomeStatus.PASSED;
            NodeList kids=tc.getChildNodes();
            for(int j=0;j<kids.getLength();j++){
                if(kids.item(j) instanceof Element e){
                    String tag=e.getLocalName()==null?e.getTagName():e.getLocalName();
                    if(tag.equals("failure")) st=TestOutcomeStatus.FAILED;
                    else if(tag.equals("error")) st=TestOutcomeStatus.ERROR;
                    else if(tag.equals("skipped")&&st==TestOutcomeStatus.PASSED) st=TestOutcomeStatus.SKIPPED;
                }
            }
            out.add(new TestOutcome(simpleName(cls)+"#"+name,st,source));
        }
        if(out.isEmpty()) throw new IOException("no testcase elements");
        Element suite=d.getDocumentElement();
        int repRun=reportedAttr(suite,"tests"),repFailed=reportedAttr(suite,"failures");
        int repErrored=reportedAttr(suite,"errors"),repSkipped=reportedAttr(suite,"skipped");
        String status=reportedContradicts(out,repRun,repFailed,repErrored,repSkipped)
            ?"INCONSISTENT":"COMPLETE";
        return new Parsed(out,status,List.of(),repRun,repFailed,repErrored,repSkipped);
    }
    private static int reportedAttr(Element suite,String name)throws IOException{
        if(suite==null||!suite.hasAttribute(name))return -1;
        try{int v=Integer.parseInt(suite.getAttribute(name));if(v<0)throw new NumberFormatException();return v;}
        catch(NumberFormatException e){throw new IOException("bad testsuite "+name+" attribute");}
    }
    private static String simpleName(String fqcn){int d=fqcn.lastIndexOf('.');return d<0?fqcn:fqcn.substring(d+1);}
}
