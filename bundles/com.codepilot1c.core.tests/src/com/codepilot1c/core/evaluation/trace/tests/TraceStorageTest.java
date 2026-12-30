// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.evaluation.trace.tests;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.Assert.*;
import org.junit.*;
import com.codepilot1c.core.evaluation.trace.*;

public class TraceStorageTest extends AbstractTraceTest {
    private String limit,content;
    @Before public void configure() {
        limit=System.setProperty(TraceStorage.LIMIT,"1");
        content=System.setProperty(TraceStorage.CONTENT,"false");
    }
    @After public void reset() {
        restore(TraceStorage.LIMIT,limit);
        restore(TraceStorage.CONTENT,content);
    }
    private static void restore(String k,String v) {
        if(v==null)System.clearProperty(k); else System.setProperty(k,v);
    }
    private AgentTraceSession session() {
        return AgentTraceSession.startMcpSession("sample","http","localhost","/mcp");
    }
    @Test public void omittedBeforeSerializationAndWithoutChangingCallerData() throws Exception {
        var a=session();
        var input=new LinkedHashMap<String,Object>();
        input.put("method","tools/call");
        input.put("tool_name","edt_check");
        for (String key:List.of("params","arguments","content","result","error","error_message","exception_message","extra"))
            input.put(key,"MARKER"+"x".repeat(160000));
        for (int i=0;i<10;i++) {
            var parent=a.writeMcpEvent(TraceEventType.MCP_REQUEST,null,input);
            a.writeMcpEvent(TraceEventType.MCP_RESPONSE,parent,input);
        }
        var path=a.getLayout().getMcpFile();
        assertTrue(Files.size(path)<12000);
        assertEquals(20,Files.readAllLines(path).size());
        assertFalse(Files.readString(path).contains("MARKER"));
        assertTrue(Files.readString(path).contains("content_omitted"));
        assertEquals(160006,input.get("result").toString().length());
        System.setProperty(TraceStorage.CONTENT,"true");
        a.writeMcpEvent(TraceEventType.MCP_RESPONSE,null,Map.of("result","detail-visible"));
        assertTrue(Files.readString(path).contains("detail-visible"));
    }
    @Test public void priorRunsAndOversizedRecordsRespectSharedBudget() throws Exception {
        var old=session().getLayout();
        Files.write(old.getMcpFile(),new byte[1048576]);
        var stranger=Files.createDirectories(old.getRunDirectory().resolveSibling("run-12345678"));
        var extra=Files.writeString(stranger.resolve("mcp.jsonl"),"foreign");
        var artifact=Files.writeString(old.getArtifactsDirectory().resolve("keep.txt"),"retain");
        var current=session();
        current.writeMcpEvent(TraceEventType.MCP_REQUEST,null,Map.of());
        assertFalse(Files.exists(old.getMcpFile()));
        assertTrue(Files.exists(old.getRunMetadataFile()));
        assertEquals("foreign",Files.readString(extra));
        assertEquals("retain",Files.readString(artifact));
        System.setProperty(TraceStorage.CONTENT,"true");
        current.writeMcpEvent(TraceEventType.MCP_RESPONSE,null,Map.of("content","x".repeat(1100000)));
        assertEquals(1,Files.readAllLines(current.getLayout().getMcpFile()).size());
    }
    @Test public void temporarilyUnverifiableTraceKeepsItsBytesInTheBudget() throws Exception {
        System.setProperty(TraceStorage.CONTENT, "true");
        int budget = 1024 * 1024;
        var a = session();
        Path aLog = a.getLayout().getMcpFile();
        Path aMetadata = a.getLayout().getRunMetadataFile();
        a.writeMcpEvent(TraceEventType.MCP_RESPONSE, null, Map.of("content", "x".repeat(budget - 16 * 1024)));
        long aBytes = Files.size(aLog);
        assertTrue("Session A should nearly fill the budget", aBytes >= budget - 16 * 1024 && aBytes <= budget);

        byte[] savedMetadata = Files.readAllBytes(aMetadata);
        Files.write(aMetadata, new byte[0]);
        var b = session();
        Path bLog = b.getLayout().getMcpFile();
        var payload = Map.<String,Object>of("content", "y".repeat(32 * 1024));
        b.writeMcpEvent(TraceEventType.MCP_RESPONSE, null, payload);

        assertTrue("A's log should remain while its ownership cannot be verified", Files.exists(aLog));
        assertEquals(aBytes, Files.size(aLog));
        long firstBBytes = Files.exists(bLog) ? Files.size(bLog) : 0;
        assertTrue("A's retained bytes still count toward the budget", Files.size(aLog) + firstBBytes <= budget);

        Files.write(aMetadata, savedMetadata);
        String retry = b.writeMcpEvent(TraceEventType.MCP_RESPONSE, null, payload);
        assertFalse("A should be evicted after its metadata is restored", Files.exists(aLog));
        assertTrue(readJsonLines(bLog).stream().anyMatch(row -> retry.equals(row.get("eventId").getAsString())));
        assertTrue("The accepted retry should fit in the budget", Files.size(bLog) <= budget);
    }
    @Test public void parallelSessionsRotateAtUtf8ByteBoundary() throws Exception {
        System.setProperty(TraceStorage.CONTENT,"true");
        var pool=Executors.newFixedThreadPool(3);
        var sessions=List.of(session(),session(),session());
        try {
            List<Future<?>> jobs=new ArrayList<>();
            for(var a:sessions) jobs.add(pool.submit(()->{
                for(int i=0;i<6;i++)a.writeMcpEvent(TraceEventType.MCP_RESPONSE,null,Map.of("content","Я".repeat(48000)));
            }));
            for(var job:jobs) job.get();
            long bytes=0;
            for(var a:sessions) {
                var p=a.getLayout().getMcpFile();
                if(Files.exists(p)) {bytes+=Files.size(p);assertFalse(readJsonLines(p).isEmpty());}
            }
            assertTrue(bytes>0 && bytes<=1048576);
        } finally {pool.shutdownNow();}
    }
}
