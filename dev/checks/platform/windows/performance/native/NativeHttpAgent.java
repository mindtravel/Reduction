package com.mindtravel.reduction.perftest;

import com.sun.net.httpserver.HttpExchange;
import java.lang.instrument.*;
import java.nio.file.*;
import java.security.ProtectionDomain;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONObject;
import org.objectweb.asm.*;
import org.objectweb.asm.commons.AdviceAdapter;

/** Test-only request attribution. It observes the unchanged real Desktop.handle entry. */
public final class NativeHttpAgent {
    public static void premain(String ignored,Instrumentation instrumentation){
        instrumentation.addTransformer(new ClassFileTransformer(){
            @Override public byte[] transform(ClassLoader loader,String name,Class<?> changed,ProtectionDomain domain,byte[] bytes){
                if(!name.equals("com/mindtravel/reduction/desktop/Desktop"))return null;
                ClassReader reader=new ClassReader(bytes);ClassWriter writer=new ClassWriter(reader,ClassWriter.COMPUTE_MAXS);
                reader.accept(new ClassVisitor(Opcodes.ASM9,writer){
                    @Override public MethodVisitor visitMethod(int access,String method,String desc,String signature,String[] exceptions){
                        MethodVisitor base=super.visitMethod(access,method,desc,signature,exceptions);
                        if(!method.equals("handle")||!desc.equals("(Lcom/sun/net/httpserver/HttpExchange;)V"))return base;
                        return new AdviceAdapter(Opcodes.ASM9,base,access,method,desc){
                            @Override protected void onMethodEnter(){loadArg(0);visitMethodInsn(INVOKESTATIC,
                                "com/mindtravel/reduction/perftest/NativeHttpAgent$Observer","enter","(Ljava/lang/Object;)V",false);}
                            @Override protected void onMethodExit(int opcode){visitInsn(opcode==ATHROW?ICONST_1:ICONST_0);visitMethodInsn(INVOKESTATIC,
                                "com/mindtravel/reduction/perftest/NativeHttpAgent$Observer","exit","(Z)V",false);}
                        };
                    }
                },ClassReader.EXPAND_FRAMES);
                return writer.toByteArray();
            }
        });
    }
    public static final class Observer {
        private static final ThreadLocal<ArrayDeque<JSONObject>> calls=ThreadLocal.withInitial(ArrayDeque::new);
        private static final AtomicLong next=new AtomicLong();
        private static String now(){Instant x=Instant.now();return Long.toString(x.getEpochSecond()*1_000_000_000L+x.getNano());}
        private static long tid() throws Exception {return Long.parseLong(Path.of("/proc/thread-self").toRealPath().getFileName().toString());}
        private static synchronized void append(JSONObject row) throws Exception {
            String file=System.getProperty("reduction.perf.httpLog");
            if(file==null)throw new IllegalStateException("Missing private HTTP observation destination");
            Files.writeString(Path.of(file),row.toString()+"\n",StandardOpenOption.CREATE,StandardOpenOption.APPEND);
        }
        public static void enter(Object value){
            try {
                HttpExchange exchange=(HttpExchange)value;
                String id=exchange.getRequestHeaders().getFirst("X-Native-Perf-Id");
                boolean marked=id!=null&&id.matches("[A-Za-z0-9._-]{1,160}");
                if(!marked)id="unmarked-"+next.incrementAndGet();
                JSONObject row=new JSONObject().put("id",id).put("marked",marked).put("path",exchange.getRequestURI().getPath())
                    .put("pid",ProcessHandle.current().pid()).put("tid",tid()).put("beginEpochNs",now());
                calls.get().push(row);
                append(new JSONObject(row.toString()).put("kind","enter"));
            }catch(Throwable failure){System.err.println("NATIVE_PERF_PROBE_ERROR enter: "+failure.getClass().getName());}
        }
        public static void exit(boolean failed){
            try {
                JSONObject row=calls.get().poll();
                if(row==null)throw new IllegalStateException("Unobserved HTTP exit");
                append(row.put("kind","exit").put("endEpochNs",now()).put("failed",failed));
            }catch(Throwable failure){System.err.println("NATIVE_PERF_PROBE_ERROR exit: "+failure.getClass().getName());}
        }
    }
}