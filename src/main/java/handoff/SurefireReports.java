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
    record Parsed(List<TestOutcome> outcomes, String status, List<String> errors) {}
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
        for(Path f:files){
            try{ out.addAll(parseFile(repo,f)); }
            catch(Exception e){ errors.add(f.getFileName()+": "+e.getMessage()); }
        }
        String status=!errors.isEmpty()?"MALFORMED":(files.isEmpty()?"INCOMPLETE":"COMPLETE");
        return new Parsed(out,status,errors);
    }
    static List<TestOutcome> parseFile(Path repo, Path f) throws Exception {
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
        return out;
    }
    private static String simpleName(String fqcn){int d=fqcn.lastIndexOf('.');return d<0?fqcn:fqcn.substring(d+1);}
}
