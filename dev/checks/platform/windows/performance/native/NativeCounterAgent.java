package com.mindtravel.reduction.perftest;

import java.lang.instrument.*;
import java.security.ProtectionDomain;
import java.util.Set;
import org.objectweb.asm.*;
import org.objectweb.asm.commons.AdviceAdapter;

/** Adds counting calls at existing operations without changing branches, flags, arguments or return values. */
public final class NativeCounterAgent {
    static final String COUNTERS="com/mindtravel/reduction/perftest/NativeCounters";
    static final String LOG="com/mindtravel/reduction/logging/diagnostics/DiagnosticLog";
    static final String CONVERSATION="com/mindtravel/reduction/checks/application/feature/chat/ui/Conversation";
    static final String MATERIALS="com/mindtravel/reduction/runtime/api/model/DiagnosticMaterials";
    public static void premain(String ignored,Instrumentation instrumentation){
        NativeCounters.agentActive=true;
        instrumentation.addTransformer(new ClassFileTransformer(){
            @Override public byte[] transform(ClassLoader loader,String name,Class<?> changed,ProtectionDomain domain,byte[] bytes){
                if(!Set.of(LOG,CONVERSATION,MATERIALS).contains(name))return null;
                try{
                    ClassReader reader=new ClassReader(bytes);ClassWriter writer=new ClassWriter(reader,ClassWriter.COMPUTE_MAXS);
                    reader.accept(new ClassVisitor(Opcodes.ASM9,writer){
                        @Override public MethodVisitor visitMethod(int access,String method,String desc,String signature,String[] exceptions){
                            MethodVisitor base=super.visitMethod(access,method,desc,signature,exceptions);
                            NativeCounters.covered(name+"."+method+desc);
                            return new AdviceAdapter(Opcodes.ASM9,base,access,method,desc){
                                void call(String m,String d){super.visitMethodInsn(INVOKESTATIC,COUNTERS,m,d,false);}
                                void count(String k){visitLdcInsn(k);call("inc","(Ljava/lang/String;)V");}
                                @Override protected void onMethodEnter(){
                                    if(name.equals(CONVERSATION)){
                                        if(method.equals("historyJson"))count("historyJsonCalls");
                                        if(method.equals("encodeTranscript"))count("historyEncodes");
                                        if(method.equals("recordChatDraft"))count("draftCalls");
                                    }
                                    if(name.equals(MATERIALS)&&method.equals("digest")&&desc.equals("(Ljava/lang/String;)Ljava/lang/String;")){
                                        loadArg(0);call("digest","(Ljava/lang/String;)V");
                                    }
                                    if(name.equals(LOG)&&method.equals("publishPrepared"))call("enteringPublish","()V");
                                    if(name.equals(LOG)&&method.equals("indexEvent")){loadArg(0);call("indexed","(Ljava/lang/Object;)V");}
                                }
                                @Override protected void onMethodExit(int opcode){
                                    if(name.equals(LOG)&&method.equals("atomic")&&opcode==RETURN){
                                        loadArg(0);loadArg(1);call("atomic","(Ljava/io/File;[B)V");
                                    }
                                    if(name.equals(LOG)&&method.equals("publishPrepared")&&opcode!=ATHROW)call("leavingPublish","()V");
                                }
                                @Override public void visitMethodInsn(int opcode,String owner,String target,String descriptor,boolean iface){
                                    boolean force=name.equals(LOG)&&owner.equals("java/nio/channels/FileChannel")&&target.equals("force");
                                    boolean sync=name.equals(LOG)&&owner.equals("java/io/FileDescriptor")&&target.equals("sync");
                                    if(force)count("appForceCalls");if(sync)count("appFdSyncCalls");
                                    super.visitMethodInsn(opcode,owner,target,descriptor,iface);
                                    if(force)count("appForceCompleted");if(sync)count("appFdSyncCompleted");
                                }
                            };
                        }
                    },ClassReader.EXPAND_FRAMES);
                    return writer.toByteArray();
                }catch(Throwable problem){throw new IllegalStateException("Native counter instrumentation failed for "+name,problem);}
            }
        });
    }
}
