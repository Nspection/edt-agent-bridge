// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.development;

import java.util.*;
import org.junit.Test;
import static org.junit.Assert.*;

public class InfobaseSessionsTest {
    private final String base=java.nio.file.Path.of("base").toAbsolutePath().toString();
    private final String target=ClientBindingVerifier.targetHash("File=\""+base+"\";");
    private InfobaseSessions.Session agent(boolean child) {
        return InfobaseSessions.parse(1,"1cv8.exe",List.of("DESIGNER","/AgentMode","/F",base,"/P","secret"),child);
    }
    @Test public void relativeClientPathsCannotExcludeABlocker() {
        for (var args : List.of(List.of("/F",".\\db"),
                List.of("/IBConnectionString","File=\".\\db\";"),
                List.of("/IBConnectionStringFile=\".\\db\";"))) {
            var unknown=InfobaseSessions.parse(2,"1cv8c.exe",args,false);
            var result=InfobaseSessions.report(target,true,List.of(agent(true),unknown),true);
            assertEquals(false,result.get("session_evidence_complete"));
            assertEquals(false,result.get("incremental_update_ready"));
        }
        var absolute=InfobaseSessions.parse(3,"1cv8c.exe",
                List.of("/IBConnectionString","File=\""+base+"\";"),false);
        assertEquals(target,absolute.target());
    }
    @Test public void ownAgentAndOtherBase() {
        var other=InfobaseSessions.parse(2,"1cv8c.exe",List.of("ENTERPRISE","/F",base+"-other"),false);
        var report=InfobaseSessions.report(target,true,List.of(agent(true),other),true);
        assertEquals(List.of(1L),report.get("owned_designer_agent"));
        assertEquals(true,report.get("incremental_update_ready"));
        assertFalse(report.toString().contains("secret"));
        assertEquals(1,((List<?>)report.get("active_sessions")).size());
    }
    @Test public void ambiguousAgentOrArgumentValueCannotProveOwnership() {
        var fake=InfobaseSessions.parse(2,"1cv8.exe",List.of("DESIGNER","/F",base,"/P","/AgentMode"),true);
        assertFalse(fake.agent());
        var another=InfobaseSessions.parse(3,"1cv8.exe",List.of("DESIGNER","/F",base,"/AgentMode"),true);
        var ambiguous=InfobaseSessions.report(target,true,List.of(agent(true),another),true);
        assertEquals(false,ambiguous.get("incremental_update_ready"));
        assertEquals(List.of(),ambiguous.get("owned_designer_agent"));
    }
    @Test public void ownershipAndCompletenessAreRequired() {
        var user=InfobaseSessions.parse(3,"1cv8c.exe",List.of("ENTERPRISE","/F",base),true);
        assertEquals(List.of(3L),InfobaseSessions.report(target,true,List.of(agent(true),user),true).get("blocking_sessions"));
        assertEquals(false,InfobaseSessions.report(target,true,List.of(agent(false)),true).get("incremental_update_ready"));
        assertEquals(false,InfobaseSessions.report(target,true,List.of(agent(true)),false).get("incremental_update_ready"));
        assertEquals(false,InfobaseSessions.report(target,false,List.of(agent(true)),true).get("incremental_update_ready"));
        assertEquals(false,InfobaseSessions.report(null,false,List.of(),false).get("incremental_update_ready"));
        assertFalse(InfobaseSessions.afterStart("20240101000000.000000+180",java.time.Instant.parse("2024-01-01T00:00:00Z")));
    }
}
