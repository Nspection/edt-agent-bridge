// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.development;
import static org.junit.Assert.*;
import org.junit.Test;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import com.google.gson.JsonObject;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;
public class NativeHostVerificationTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    @Test public void originalCustomNativeArchiveAndVerifierRemainUsableForLegacyCleanup() throws Exception {
        Path host = temp.newFolder("owned-host").toPath();
        Path epf = temp.newFile("original-verifier.epf").toPath();
        Path archive = host.resolve("native.zip");
        Files.writeString(epf, "older verified host form");
        Files.writeString(archive, "caller-supplied native archive fixture");
        var state = new JsonObject();
        state.addProperty("mode", "metadata");
        state.addProperty("metadata_created", true);
        state.addProperty("artifact_path", epf.toString());
        state.addProperty("artifact_sha256", NativePackageService.sha(epf));
        state.addProperty("native_sha256", NativePackageService.sha(archive));
        assertNotEquals(NativePackageService.bundled().zipSha256(), state.get("native_sha256").getAsString());
        assertEquals(epf, NativeHostVerification.requireLegacyArtifacts(host, state));

        state.addProperty("host_layout_version", 2);
        assertThrows(IllegalStateException.class, () -> NativeHostVerification.requireLegacyArtifacts(host, state));
        state.addProperty("host_layout_version", 1);
        state.addProperty("mode", "external");
        assertThrows(IllegalStateException.class, () -> NativeHostVerification.requireLegacyArtifacts(host, state));
        state.addProperty("mode", "metadata");
        Files.writeString(epf, "tampered EPF");
        assertThrows(IllegalStateException.class, () -> NativeHostVerification.requireLegacyArtifacts(host, state));
        Files.writeString(epf, "older verified host form");
        Files.writeString(archive, "tampered archive");
        assertThrows(IllegalStateException.class, () -> NativeHostVerification.requireLegacyArtifacts(host, state));
        Files.delete(archive);
        assertThrows(IllegalStateException.class, () -> NativeHostVerification.requireLegacyArtifacts(host, state));
    }

    @Test public void sameConnectionWithDifferentUuidCannotCertifyCleanup(){
        try{NativeHostVerification.requireSameBase("owned-uuid","connection",Map.of("base_uuid","other-uuid","base_identity_sha256","connection"));fail();}catch(IllegalArgumentException expected){}
    }
    @Test public void reusedUuidWithDifferentConnectionCannotCertifyCleanup(){
        try{NativeHostVerification.requireSameBase("owned-uuid","original",Map.of("base_uuid","owned-uuid","base_identity_sha256","replacement"));fail();}catch(IllegalArgumentException expected){}
    }
    @Test public void missingIdentityCannotCertifyCleanup(){
        try{NativeHostVerification.requireSameBase("","",Map.of("base_uuid","","base_identity_sha256",""));fail();}catch(IllegalArgumentException expected){}
        NativeHostVerification.requireSameBase("uuid","hash",Map.of("base_uuid","uuid","base_identity_sha256","hash"));
    }
    @Test public void onlyCompletedTypedTrueAbsenceIsAccepted(){
        var positive=Map.<String,Object>of("success",true,"value",true);
        for(String state:new String[]{"queued","delivered","failed","cancelled","outcome_unknown"}){
            try{NativeHostVerification.requireAbsent(Map.of("terminal",true,"state",state,"execution",positive));fail(state);}catch(IllegalStateException expected){}
        }
        NativeHostVerification.requireAbsent(Map.of("terminal",true,"state","completed","execution",positive));
        try{NativeHostVerification.requireAbsent(Map.of("terminal",false,"state","completed","execution",positive));fail();}catch(IllegalStateException expected){}
    }
    @Test public void malformedFailedOrPresentResultsCannotCertifyCleanup(){
        for(Object execution:new Object[]{"true",Map.of("success",false,"value",true),Map.of("success",true,"value",false),Map.of("success",true,"value","true"),Map.of("value",true)}){
            try{NativeHostVerification.requireAbsent(Map.of("terminal",true,"state","completed","execution",execution));fail();}catch(IllegalStateException expected){}
        }
    }
}
