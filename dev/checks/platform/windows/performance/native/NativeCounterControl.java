package com.mindtravel.reduction.perftest;
import java.nio.file.*;
import java.util.*;
import org.json.JSONObject;
import com.mindtravel.reduction.plugin.standard.chat.conversation.Conversation;

/** Positive controls execute real encoding/digest paths; no product method is replaced. */
public final class NativeCounterControl {
 public static void main(String[] args) throws Exception {
  Path output=Path.of(args[0]),data=Path.of(args[1]);Files.createDirectories(output);Files.createDirectories(data);
  if(!NativeCounters.agentActive)throw new AssertionError("Agent must be active");
  Class<?> type=Class.forName("com.mindtravel.reduction.perftest.NativePerformanceHarness$Fixture");
  var constructor=type.getDeclaredConstructor(Path.class,int.class);constructor.setAccessible(true);
  Object fixture=constructor.newInstance(data,20);
  try{
   var getter=type.getDeclaredMethod("getConversation");getter.setAccessible(true);Conversation conversation=(Conversation)getter.invoke(fixture);
   String body="native-body:"+"x".repeat(8180);
   NativeCounters.begin(output.resolve("markers").toString(),"cold-history-positive",body);
   String first=conversation.historyJson();
   Map<String,Long> cold=NativeCounters.end(output.resolve("markers").toString(),"cold-history-positive");
   if(cold.get("historyJsonCalls")!=1||cold.get("historyEncodes")!=1||cold.get("bodyDigestCalls")!=20||cold.get("bodyDigestBytes")!=20*8192)throw new AssertionError(cold);
   NativeCounters.begin(output.resolve("markers").toString(),"warm-history-positive",body);
   String second=conversation.historyJson();
   Map<String,Long> warm=NativeCounters.end(output.resolve("markers").toString(),"warm-history-positive");
   if(warm.get("historyJsonCalls")!=1||warm.get("historyEncodes")!=1||(warm.get("bodyDigestCalls")<0||warm.get("bodyDigestCalls")>20)||!first.equals(second))throw new AssertionError(warm);
   JSONObject report=new JSONObject().put("status","passed").put("native",true).put("cold",new JSONObject(cold)).put("warm",new JSONObject(warm))
      .put("meaning","Positive controls observe real history encoding and cold body digests; a warm cache legitimately produces zero body digests");
   Files.writeString(output.resolve("report.json"),report.toString(2)+"\n");System.out.println(report);
  }finally{((AutoCloseable)fixture).close();}
 }
}