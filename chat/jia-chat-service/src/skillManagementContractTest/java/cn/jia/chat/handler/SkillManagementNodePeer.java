package cn.jia.chat.handler;

import cn.jia.agent.service.SkillCapabilityLookup;
import cn.jia.agent.service.impl.AgentCommandCanonicalCodec;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import static cn.jia.agent.skill.SkillManagementCodec.*;
import static org.junit.jupiter.api.Assertions.*;

/** Shared test transport to the pinned external Runtime manager and registry; never a fallback executor. */
public final class SkillManagementNodePeer implements AutoCloseable {
    final Process process;
    final BufferedWriter input;
    final BufferedReader output;
    final Path diagnostics;
    int sequence;
    public SkillManagementNodePeer(Path nodeScratch) throws Exception {
        String binary=System.getenv("CYF_SM_NODE_BIN"),entry=System.getenv("CYF_SM_NODE_PEER");
        assertNotNull(binary,"Required absolute CYF_SM_NODE_BIN; no skipped Node evidence");
        assertNotNull(entry,"Required absolute CYF_SM_NODE_PEER at pinned Runtime source");
        Path executable=Path.of(binary),script=Path.of(entry);
        assertTrue(executable.isAbsolute()&&Files.isExecutable(executable));assertTrue(script.isAbsolute()&&Files.isRegularFile(script));
        String entrySha=HexFormat.of().formatHex(AgentCommandCanonicalCodec.sha256(Files.readAllBytes(script)));
        assertEquals("fc16273caad69d7f3da690519fa3d390ade9c1d9c77dbf8a8976f11000ee337b",entrySha,"Pinned native Runtime peer input changed");
        System.out.println("CYF_SM_NODE_PEER entrySha256="+entrySha);
        diagnostics=nodeScratch.resolve("node-stderr.log");
        process=new ProcessBuilder(executable.toString(),script.toString()).redirectError(diagnostics.toFile()).start();
        input=new BufferedWriter(new OutputStreamWriter(process.getOutputStream(),StandardCharsets.UTF_8));
        output=new BufferedReader(new InputStreamReader(process.getInputStream(),StandardCharsets.UTF_8));
    }
    public List<Map<String,Object>> call(Map<String,Object> operation) throws Exception {
        var request=new LinkedHashMap<>(operation);String id="java-control-"+(++sequence);request.put("id",id);
        input.write(json(request));input.newLine();input.flush();var rows=new ArrayList<Map<String,Object>>();
        while(true) {
            String line=output.readLine();assertNotNull(line,"Node peer exited; diagnostics="+diagnostics);
            var row=read(line.getBytes(StandardCharsets.UTF_8),null);rows.add(row);
            assertNotEquals("error",row.get("kind"),()->"Node rejected control: "+row);
            if("done".equals(row.get("kind"))){assertEquals(id,row.get("id"));return rows;}
        }
    }
    public List<Map<String,Object>> receive(byte[] wire) throws Exception {
        return call(map("op","receive","wireBase64",Base64.getEncoder().encodeToString(wire)));
    }
    public static SkillCapabilityLookup.Catalog catalog(Map<String,Object> adapter) {
        validate("CapabilityAdapterInput",adapter);
        var parsed=SkillExecutionDeclaration.parse(adapter.get("skillExecution"));
        assertNotNull(parsed,"Runtime published an invalid skill declaration");
        return parsed;
    }
    @Override public void close() throws Exception {
        try {input.close();} finally {
            // Only our own child process is controlled. EOF normally terminates the bridge.
            if (!process.waitFor(15,java.util.concurrent.TimeUnit.SECONDS)) {
                process.destroy();process.waitFor();
            }
            output.close();assertEquals(0,process.exitValue(),"Node peer must exit cleanly");
        }
    }
}
