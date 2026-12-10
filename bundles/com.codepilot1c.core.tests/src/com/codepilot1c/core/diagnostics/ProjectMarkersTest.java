// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.diagnostics;

import static org.junit.Assert.*;

import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.Map;
import org.eclipse.core.resources.IMarker;
import org.junit.Test;
import com._1c.g5.v8.dt.validation.marker.IExtraInfoMap;
import com._1c.g5.v8.dt.validation.marker.Marker;
import com._1c.g5.v8.dt.validation.marker.MarkerSeverity;
import com._1c.g5.v8.dt.validation.marker.StandardExtraInfo;
import com.e1c.g5.v8.dt.check.settings.CheckUid;
import com.e1c.g5.v8.dt.check.settings.ICheckRepository;
import com.e1c.g5.v8.dt.check.settings.ICheckSettings;
import com.e1c.g5.v8.dt.check.settings.IssueType;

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
        public String getLocation() {
            return "Module.bsl:5";
        }

        @Override
        public String getObjectPresentation() {
            return "Common module Example";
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
        assertEquals(5, problem.line());
        assertEquals(IMarker.SEVERITY_WARNING, problem.severity());
        assertEquals("MINOR", problem.nativeSeverity());
    }

    @Test public void resolvesCheckPresentationAndSourceCodeIndependently() {
        Info info = new Info();
        TestMarker marker = new TestMarker(info);
        marker.setCheckId("SU196");
        marker.setMessage(" Query diagnostic ");
        marker.setSeverity(MarkerSeverity.MAJOR);
        var settings = (ICheckSettings) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] { ICheckSettings.class }, (proxy, method, args) -> {
                    assertEquals("getType", method.getName());
                    return IssueType.ERROR;
                });
        var reads = new AtomicInteger();
        var repository = (ICheckRepository) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] { ICheckRepository.class }, (proxy, method, args) -> switch (method.getName()) {
                    case "getUidForShortUid" -> {
                        assertEquals("SU196", args[0]);
                        reads.incrementAndGet();
                        yield new CheckUid("displayed-check-code", "test.contributor");
                    }
                    case "getSettings" -> settings;
                    default -> throw new AssertionError(method);
                });
        var cache = new HashMap<String, ProjectMarkers.CheckLabels>();
        var problem = ProjectMarkers.configurationProblem(marker, null, repository, cache, Map.of());
        assertEquals("displayed-check-code", problem.checkCode());
        assertEquals("SU196", problem.problem().checkId());
        assertEquals("SU196", problem.sourceDiagnosticId());
        assertEquals("test.contributor", problem.problem().contributorId());
        assertEquals(IssueType.ERROR, problem.category());
        assertEquals(IMarker.SEVERITY_ERROR, problem.problem().severity());
        assertEquals("MAJOR", problem.problem().nativeSeverity());
        assertEquals(" Query diagnostic ", problem.problem().message());
        assertEquals("Common module Example", problem.object());
        assertEquals("Module.bsl:5", problem.location());
        assertEquals(problem, ProjectMarkers.configurationProblem(marker, null, repository, cache, Map.of()));
        assertEquals(1, reads.get());
    }

    @Test public void retainsUniqueRegisteredContributorForPublicIdWithoutChangingPresentation() {
        var settingsReads = new AtomicInteger();
        var repository = (ICheckRepository) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] { ICheckRepository.class }, (proxy, method, args) -> switch (method.getName()) {
                    case "getChecksWithDescriptions" -> Map.of(
                            new CheckUid("public-unique", "vendor.first"), true,
                            new CheckUid("public-ambiguous", "vendor.first"), true,
                            new CheckUid("public-ambiguous", "vendor.second"), true);
                    case "getUidForShortUid" -> null;
                    case "getSettings" -> {
                        settingsReads.incrementAndGet();
                        yield null;
                    }
                    default -> throw new AssertionError(method);
                });
        var contributors = ProjectMarkers.contributors(repository);
        var cache = new HashMap<String, ProjectMarkers.CheckLabels>();
        var marker = new TestMarker(new Info());
        marker.setMessage("Source diagnostic");
        marker.setSeverity(MarkerSeverity.ERRORS);
        marker.setCheckId("public-unique");
        var unique = ProjectMarkers.configurationProblem(marker, null, repository, cache, contributors);
        assertEquals("public-unique", unique.checkCode());
        assertEquals("vendor.first", unique.problem().contributorId());
        assertEquals(IssueType.ERROR, unique.category());

        marker.setCheckId("public-ambiguous");
        var ambiguous = ProjectMarkers.configurationProblem(marker, null, repository, cache, contributors);
        assertEquals("public-ambiguous", ambiguous.checkCode());
        assertNull(ambiguous.problem().contributorId());
        assertEquals(IssueType.ERROR, ambiguous.category());
        assertEquals(0, settingsReads.get());
    }

    @Test public void preservesConfigurationMarkerWithoutAnAssignedCheckCodeOrMessage() {
        var marker = new TestMarker(new Info());
        marker.setMessage("");
        marker.setSeverity(MarkerSeverity.ERRORS);
        var problem = ProjectMarkers.configurationProblem(marker, null, null, new HashMap<>(), Map.of());
        assertNull(problem.checkCode());
        assertNull(problem.sourceDiagnosticId());
        assertEquals("", problem.problem().message());
        assertEquals(IssueType.ERROR, problem.category());
    }

    @Test public void skipsMarkersWithoutMessage() {
        TestMarker marker = new TestMarker(new Info());
        marker.setMessage("  ");
        marker.setSeverity(MarkerSeverity.MAJOR);
        assertNull(ProjectMarkers.fromMarker(marker, null, Map.of()));
    }
}
