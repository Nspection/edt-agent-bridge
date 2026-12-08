// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.diagnostics;

import static org.junit.Assert.*;

import java.util.LinkedHashMap;
import java.util.Map;
import org.eclipse.core.resources.IMarker;
import org.junit.Test;
import com._1c.g5.v8.dt.validation.marker.IExtraInfoMap;
import com._1c.g5.v8.dt.validation.marker.Marker;
import com._1c.g5.v8.dt.validation.marker.MarkerSeverity;
import com._1c.g5.v8.dt.validation.marker.StandardExtraInfo;

/**
 * Mapping rules of the shared problem adapter (issue #143 review defect D1). The live wiring with
 * {@code IMarkerManager} is covered by the MCP route; here the pure mapping is pinned.
 */
public class ProjectMarkersTest {
    private static final class Info extends LinkedHashMap<String,String> implements IExtraInfoMap {
    }

    private static final class TestMarker extends Marker {
        private final IExtraInfoMap extra;

        TestMarker(IExtraInfoMap extra) {
            this.extra = extra;
        }

        @Override
        public IExtraInfoMap getExtraInfo() {
            return extra;
        }

        @Override
        public String getMarkerId() {
            return "test-marker";
        }
    }

    @Test public void mapsPlatformResourceUriToProjectRelativePath() {
        assertEquals("src/DataProcessors/X/Module.bsl",
                ProjectMarkers.relativePath("platform:/resource/Demo/src/DataProcessors/X/Module.bsl", null));
        assertEquals("src/a.bsl", ProjectMarkers.relativePath("/Demo/src/a.bsl", null));
        assertEquals("path/file.bsl", ProjectMarkers.relativePath("platform:/plugin/bundle/path/file.bsl", null));
        assertEquals("", ProjectMarkers.relativePath(null, null));
    }

    @Test public void readsLineFromLocationWhenTextLineIsAbsent() {
        assertEquals(12, ProjectMarkers.lineFromLocation("Module.bsl:12"));
        assertEquals(-1, ProjectMarkers.lineFromLocation("Module.bsl"));
        assertEquals(-1, ProjectMarkers.lineFromLocation(""));
        assertEquals(-1, ProjectMarkers.lineFromLocation(null));
    }

    @Test public void severityMatchesTheUiCollector() {
        assertEquals(IMarker.SEVERITY_ERROR, ProjectMarkers.fromRuntimeSeverity(MarkerSeverity.BLOCKER));
        assertEquals(IMarker.SEVERITY_ERROR, ProjectMarkers.fromRuntimeSeverity(MarkerSeverity.CRITICAL));
        assertEquals(IMarker.SEVERITY_ERROR, ProjectMarkers.fromRuntimeSeverity(MarkerSeverity.ERRORS));
        assertEquals(IMarker.SEVERITY_ERROR, ProjectMarkers.fromRuntimeSeverity(MarkerSeverity.MAJOR));
        assertEquals(IMarker.SEVERITY_WARNING, ProjectMarkers.fromRuntimeSeverity(MarkerSeverity.MINOR));
        assertEquals(IMarker.SEVERITY_INFO, ProjectMarkers.fromRuntimeSeverity(MarkerSeverity.TRIVIAL));
        assertEquals(IMarker.SEVERITY_INFO, ProjectMarkers.fromRuntimeSeverity(MarkerSeverity.NONE));
        assertEquals(IMarker.SEVERITY_INFO, ProjectMarkers.fromRuntimeSeverity(null));
        assertEquals("error", ProjectMarkers.severityName(IMarker.SEVERITY_ERROR));
        assertEquals("warning", ProjectMarkers.severityName(IMarker.SEVERITY_WARNING));
        assertEquals("info", ProjectMarkers.severityName(IMarker.SEVERITY_INFO));
    }

    @Test public void mapsOneRuntimeMarkerToTheBridgeRow() {
        Info info = new Info();
        StandardExtraInfo.TEXT_URI_TO_PROBLEM.put(info, "platform:/resource/Demo/src/module.bsl");
        StandardExtraInfo.TEXT_LINE.put(info, 5);
        TestMarker marker = new TestMarker(info);
        marker.setCheckId("com.example.check");
        marker.setMessage("Проверьте вызов");
        marker.setSeverity(MarkerSeverity.MAJOR);
        marker.setSourceType("dt.check");

        ProjectMarkers.Problem problem = ProjectMarkers.fromMarker(marker, null,
                Map.of("com.example.check", "com.e1c.v8codestyle.bsl"));
        assertNotNull(problem);
        assertEquals("src/module.bsl", problem.projectRelativePath());
        assertEquals(5, problem.line());
        assertEquals(IMarker.SEVERITY_ERROR, problem.severity());
        assertEquals("error", problem.severityName());
        assertEquals("MAJOR", problem.nativeSeverity());
        assertEquals("Проверьте вызов", problem.message());
        assertEquals("com.example.check", problem.checkId());
        assertEquals("com.e1c.v8codestyle.bsl", problem.contributorId());
        assertEquals("dt.check", problem.markerType());
        assertEquals("marker_manager", problem.source());
    }

    @Test public void fallsBackToTheLocationLineAndKeepsMissingCheckIdEmpty() {
        Info info = new Info();
        StandardExtraInfo.TEXT_URI_TO_PROBLEM.put(info, "platform:/resource/Demo/src/other.bsl");
        TestMarker marker = new TestMarker(info);
        marker.setMessage("Ошибка");
        marker.setSeverity(MarkerSeverity.MINOR);
        ProjectMarkers.Problem problem = ProjectMarkers.fromMarker(marker, null, Map.of());
        assertNotNull(problem);
        assertNull(problem.checkId());
        assertNull(problem.contributorId());
        assertEquals(-1, problem.line());
        assertEquals(IMarker.SEVERITY_WARNING, problem.severity());
        assertEquals("MINOR", problem.nativeSeverity());
    }

    @Test public void skipsMarkersWithoutMessage() {
        TestMarker marker = new TestMarker(new Info());
        marker.setMessage("  ");
        marker.setSeverity(MarkerSeverity.MAJOR);
        assertNull(ProjectMarkers.fromMarker(marker, null, Map.of()));
    }
}
