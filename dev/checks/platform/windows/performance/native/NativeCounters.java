package com.mindtravel.reduction.perftest;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Test-only observation. Loaded by the harness, never shipped in a production jar. */
public final class NativeCounters {
    public static volatile boolean agentActive;
    private static volatile boolean enabled;
    private static volatile String expectedBody;
    private static final Map<String,Long> values=new LinkedHashMap<>();
    private static final Set<String> coverage=new TreeSet<>();
    private static final ThreadLocal<Integer> publishing=ThreadLocal.withInitial(()->0);
    private static final String[] KEYS={"appForceCalls","appForceCompleted","appFdSyncCalls","appFdSyncCompleted",
        "atomicWrites","atomicBytes","evidenceFiles","evidenceBytes","indexWrites","indexBytes",
        "diagnosticEvents","draftEvents","historyJsonCalls","historyEncodes","draftCalls",
        "bodyDigestCalls","bodyDigestBytes","metadataDigestCalls","metadataDigestBytes"};
    public static synchronized void covered(String name){coverage.add(name);}
    public static synchronized List<String> coverage(){return new ArrayList<>(coverage);}
    public static synchronized void begin(String markers,String name,String body) throws Exception {
        enabled=false;values.clear();for(String k:KEYS)values.put(k,0L);expectedBody=body;publishing.set(0);
        Files.createDirectories(Path.of(markers));
        Files.writeString(Path.of(markers,name+".begin"),"begin");
        enabled=agentActive;
    }
    public static synchronized Map<String,Long> end(String markers,String name) throws Exception {
        enabled=false;
        Files.writeString(Path.of(markers,name+".end"),"end");
        return new LinkedHashMap<>(values);
    }
    public static synchronized void inc(String name){if(enabled)values.merge(name,1L,Long::sum);}
    private static void add(String name,long n){values.merge(name,n,Long::sum);}
    public static synchronized void atomic(File target,byte[] bytes){
        if(!enabled)return;add("atomicWrites",1);add("atomicBytes",bytes.length);
        String path=target.toString().replace(File.separatorChar,'/');
        if(path.contains("/evidence/")){add("evidenceFiles",1);add("evidenceBytes",bytes.length);}
        if(path.endsWith("/index/references.json")){add("indexWrites",1);add("indexBytes",bytes.length);}
    }
    public static synchronized void digest(String body){
        if(!enabled)return;
        boolean content=expectedBody!=null&&expectedBody.equals(body);
        add(content?"bodyDigestCalls":"metadataDigestCalls",1);
        add(content?"bodyDigestBytes":"metadataDigestBytes",body.getBytes(StandardCharsets.UTF_8).length);
    }
    public static void enteringPublish(){publishing.set(publishing.get()+1);}
    public static void leavingPublish(){publishing.set(Math.max(0,publishing.get()-1));}
    public static synchronized void indexed(Object row){
        if(!enabled||publishing.get()==0)return;
        add("diagnosticEvents",1);
        try{
            String type=(String)row.getClass().getMethod("optString",String.class).invoke(row,"eventType");
            if(type.startsWith("draft."))add("draftEvents",1);
        }catch(ReflectiveOperationException error){throw new IllegalStateException("Cannot observe diagnostic event",error);}
    }
}
