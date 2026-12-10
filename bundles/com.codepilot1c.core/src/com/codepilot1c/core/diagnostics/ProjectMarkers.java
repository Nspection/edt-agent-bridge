// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.diagnostics;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.NoSuchElementException;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.eclipse.core.resources.IMarker;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.IResource;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.CoreException;
import org.osgi.framework.FrameworkUtil;
import com._1c.g5.v8.dt.validation.marker.IExtraInfoMap;
import com._1c.g5.v8.dt.validation.marker.IMarkerManager;
import com._1c.g5.v8.dt.validation.marker.Marker;
import com._1c.g5.v8.dt.validation.marker.MarkerFilter;
import com._1c.g5.v8.dt.validation.marker.MarkerSeverity;
import com._1c.g5.v8.dt.validation.marker.StandardExtraInfo;
import com._1c.g5.v8.dt.validation.marker.v2.IMarkerManagerV2;
import com.codepilot1c.core.internal.VibeCorePlugin;
import com.e1c.g5.v8.dt.check.settings.ICheckRepository;
import com.e1c.g5.v8.dt.check.settings.IssueType;

/**
 * Single source of EDT problems for Bridge tools and MCP resources.
 *
 * <p>1C:EDT 2026.1 keeps check results in the versioned marker store
 * ({@code com._1c.g5.v8.dt.validation}). The legacy {@link IResource#findMarkers} API only sees the
 * Eclipse resource subset, so {@code edt_check action=changes}, {@code edt_get_problem_summary},
 * {@code edt_change_set} and the diagnostics resource reported an empty project while
 * {@code get_diagnostics} showed real errors. This adapter reads the runtime store through
 * {@link IMarkerManager#markers} and keeps {@code findMarkers} only as a fallback for environments
 * without the marker manager (plain JUnit, headless).</p>
 *
 * <p>Severity is mapped exactly like the UI diagnostics collector, so counts in Bridge tools and in
 * {@code get_diagnostics} agree. {@link Problem#nativeSeverity()} keeps the DT severity name.</p>
 */
public final class ProjectMarkers {
    /** Upper bound shared by the callers that used to guard the Eclipse marker array. */
    public static final int MAX_PROBLEMS = 10_000;

    private static final String RESOURCE_PREFIX = "platform:/resource/";

    private ProjectMarkers() {}

    /**
     * One EDT problem normalized for the Bridge contracts.
     *
     * @param projectRelativePath path inside the project, for example {@code src/.../Module.bsl}
     * @param fullPath workspace path, for example {@code /Project/src/.../Module.bsl}
     * @param severity Eclipse severity constant: 2 error, 1 warning, 0 information
     * @param nativeSeverity DT severity name ({@code ERRORS}, {@code MAJOR}, ...) or {@code null}
     * @param source {@code marker_manager} for the DT store, {@code find_markers} for the fallback
     */
    public record Problem(String projectRelativePath, String fullPath, int line, int severity,
            String severityName, String nativeSeverity, String message, String checkId, String contributorId,
            String markerType, String source) {}

    public record ConfigurationProblem(Problem problem, String object, String location, IssueType category,
            String checkCode, String sourceDiagnosticId) {}

    /**
     * Reads the same unfiltered project marker stream as EDT's configuration problems export.
     * The V2 reader sees committed markers without asking the legacy manager to commit pending work.
     */
    public static List<ConfigurationProblem> readConfigurationProblems(IProject project) {
        try {
            return readConfigurationStore(project);
        } catch (LinkageError unavailable) {
            throw new IllegalStateException("EDT configuration problems reader is unavailable", unavailable);
        }
    }

    private static List<ConfigurationProblem> readConfigurationStore(IProject project) {
        var context = FrameworkUtil.getBundle(ProjectMarkers.class).getBundleContext();
        var reference = context.getServiceReference(IMarkerManagerV2.class);
        var manager = reference == null ? null : context.getService(reference);
        if (manager == null) throw new IllegalStateException("EDT configuration problems reader is unavailable");
        try {
            var repository = VibeCorePlugin.getDefault().getCheckRepository();
            if (repository == null) throw new IllegalStateException("EDT check repository is unavailable");
            var checks = new HashMap<String, CheckLabels>();
            Map<String,String> registeredContributors = contributors(repository);
            try (Stream<Marker> stream = manager.createReader(project).markers(MarkerFilter.createProjectFilter(project))) {
                return stream.map(marker -> configurationProblem(marker, project, repository, checks, registeredContributors)).toList();
            }
        } finally {
            context.ungetService(reference);
        }
    }

    record CheckLabels(String code, String contributor, IssueType type) {}

    static ConfigurationProblem configurationProblem(Marker marker, IProject project,
            ICheckRepository repository, Map<String, CheckLabels> checks, Map<String,String> registeredContributors) {
        String rawId = marker.getCheckId();
        CheckLabels labels = rawId == null || rawId.isEmpty() ? new CheckLabels(null, null, null)
                : checks.computeIfAbsent(rawId, id -> checkLabels(repository, project, id, registeredContributors));
        MarkerSeverity markerSeverity = marker.getSeverity();
        IssueType type = labels.type();
        if (type == null) type = markerSeverity == MarkerSeverity.ERRORS ? IssueType.ERROR : IssueType.WARNING;
        String location = marker.getLocation();
        IExtraInfoMap extra = marker.getExtraInfo();
        Problem problem = fromMarker(marker, project, labels.contributor(), extra, location,
                java.util.Objects.toString(marker.getMessage(), ""), markerSeverity);
        // Preserve EDT's project-local marker identifier (for example SU196) before the
        // check repository resolves it to the displayed code. Model diagnostics may carry
        // an original code in extra info even when no check UID was assigned.
        String sourceId = problem.checkId();
        if (sourceId == null && extra != null) {
            String modelCode = extra.get(StandardExtraInfo.MODEL_CODE.getKey());
            if (modelCode != null && !modelCode.isBlank()) sourceId = modelCode;
        }
        return new ConfigurationProblem(problem, marker.getObjectPresentation(), location, type, labels.code(),
                sourceId);
    }

    private static CheckLabels checkLabels(ICheckRepository repository, IProject project, String id,
            Map<String,String> registeredContributors) {
        var uid = repository.getUidForShortUid(id, project);
        if (uid == null) return new CheckLabels(id, registeredContributors.get(id), null);
        IssueType type = null;
        try {
            var settings = repository.getSettings(uid, project);
            if (settings != null) type = settings.getType();
        } catch (NoSuchElementException missingSettings) {
            // EDT falls back to the marker's issue type when active settings are unavailable.
        }
        return new CheckLabels(uid.getCheckId(), uid.getContributorId(), type);
    }

    /** Reads problems of one project; empty list when the project is inaccessible. */
    public static List<Problem> readProject(IProject project) {
        if (project == null || !project.isAccessible()) return List.of();
        List<Problem> fromStore = fromStore(project);
        return fromStore != null ? fromStore : fromEclipse(project);
    }

    /** Reads problems of a resource scope: one project, or every accessible project for the workspace. */
    public static List<Problem> read(IResource scope) {
        if (scope instanceof IProject project) return readProject(project);
        var problems = new ArrayList<Problem>();
        for (IProject project : ResourcesPlugin.getWorkspace().getRoot().getProjects()) {
            if (!project.isAccessible()) continue;
            problems.addAll(readProject(project));
            if (problems.size() >= MAX_PROBLEMS) break;
        }
        return problems;
    }

    /** Problems from the DT marker store; {@code null} when the store is unavailable. */
    private static List<Problem> fromStore(IProject project) {
        IMarkerManager manager;
        try {
            var plugin = VibeCorePlugin.getDefault();
            manager = plugin == null ? null : plugin.getMarkerManager();
        } catch (RuntimeException | LinkageError unavailable) {
            return null;
        }
        if (manager == null) return null;
        Map<String,String> contributors = contributors();
        var problems = new ArrayList<Problem>();
        try (Stream<Marker> stream = manager.markers(MarkerFilter.createProjectFilter(project))) {
            stream.forEach(marker -> {
                if (problems.size() >= MAX_PROBLEMS) return;
                Problem problem = fromMarker(marker, project, contributors);
                if (problem != null) problems.add(problem);
            });
        } catch (RuntimeException | LinkageError failure) {
            return null;
        }
        return problems;
    }

    /** Maps one DT marker; the DT severity wins over any name in the extra info. */
    static Problem fromMarker(Marker marker, IProject project, Map<String,String> contributors) {
        if (marker == null) return null;
        String message = text(marker.getMessage());
        if (message.isBlank()) return null;
        IExtraInfoMap extra;
        try {
            extra = marker.getExtraInfo();
        } catch (RuntimeException unavailable) {
            extra = null;
        }
        String location = "";
        try {
            location = text(marker.getLocation());
        } catch (RuntimeException unavailable) {
            // Markers created without a project have no location; the URI remains the primary source.
        }
        String checkId = text(marker.getCheckId());
        MarkerSeverity severity;
        try {
            severity = marker.getSeverity();
        } catch (RuntimeException unavailable) {
            severity = null;
        }
        return fromMarker(marker, project, checkId.isEmpty() ? null : contributors.get(checkId), extra, location,
                message, severity);
    }

    private static Problem fromMarker(Marker marker, IProject project, String contributor, IExtraInfoMap extra,
            String location, String message, MarkerSeverity severity) {
        String uri = extra == null ? "" : text(StandardExtraInfo.TEXT_URI_TO_PROBLEM.get(extra));
        int line = extra == null ? -1 : intOr(extra, StandardExtraInfo.TEXT_LINE, -1);
        if (line < 0) line = lineFromLocation(location);
        String relative = relativePath(uri, project);
        if (relative.isEmpty()) relative = relativeFromLocation(location, project);
        return problem(relative, project, line, fromRuntimeSeverity(severity),
                severity == null ? null : severity.name(), message, text(marker.getCheckId()), contributor,
                text(marker.getSourceType()), "marker_manager");
    }

    /** Eclipse resource fallback: the legacy subset, used only when the DT store is unavailable. */
    private static List<Problem> fromEclipse(IProject project) {
        var problems = new ArrayList<Problem>();
        Map<String,String> contributors = contributors();
        try {
            for (IMarker marker : project.findMarkers(IMarker.PROBLEM, true, IResource.DEPTH_INFINITE)) {
                if (problems.size() >= MAX_PROBLEMS) break;
                String message = text(marker.getAttribute(IMarker.MESSAGE, ""));
                if (message.isBlank()) continue;
                String checkId = text(marker.getAttribute("checkId", ""));
                if (checkId.isEmpty()) checkId = text(marker.getAttribute("check_id", ""));
                if (checkId.isEmpty()) checkId = text(marker.getAttribute("diagnostic_code", ""));
                String severityName = switch (marker.getAttribute(IMarker.SEVERITY, IMarker.SEVERITY_INFO)) {
                    case IMarker.SEVERITY_ERROR -> "ERRORS";
                    case IMarker.SEVERITY_WARNING -> "MINOR";
                    default -> "NONE";
                };
                problems.add(problem(marker.getResource() == null ? ""
                                : marker.getResource().getProjectRelativePath().toString(), project,
                        marker.getAttribute(IMarker.LINE_NUMBER, -1),
                        marker.getAttribute(IMarker.SEVERITY, IMarker.SEVERITY_INFO), severityName, message, checkId,
                        checkId.isEmpty() ? null : contributors.get(checkId), marker.getType(), "find_markers"));
            }
        } catch (CoreException | RuntimeException unavailable) {
            return problems;
        }
        return problems;
    }

    private static Problem problem(String relative, IProject project, int line, int severity, String nativeSeverity,
            String message, String checkId, String contributorId, String markerType, String source) {
        String path = relative == null ? "" : relative;
        String full = path.isEmpty() || project == null ? path : "/" + project.getName() + "/" + path;
        String identity = checkId == null || checkId.isBlank() ? null : checkId;
        return new Problem(path, full, line, severity, severityName(severity), nativeSeverity, message, identity,
                contributorId, markerType, source);
    }

    /** Eclipse severity of a DT severity, identical to {@code EdtDiagnosticsCollector.fromRuntimeSeverity}. */
    public static int fromRuntimeSeverity(MarkerSeverity severity) {
        if (severity == null) return IMarker.SEVERITY_INFO;
        return switch (severity) {
            case BLOCKER, CRITICAL, ERRORS, MAJOR -> IMarker.SEVERITY_ERROR;
            case MINOR -> IMarker.SEVERITY_WARNING;
            case TRIVIAL, NONE -> IMarker.SEVERITY_INFO;
        };
    }

    /** {@code platform:/resource/<project>/src/x.bsl} to {@code src/x.bsl}. */
    static String relativePath(String uri, IProject project) {
        if (uri == null || uri.isBlank()) return "";
        String value = uri.trim();
        if (value.startsWith(RESOURCE_PREFIX)) {
            value = value.substring(RESOURCE_PREFIX.length());
            int slash = value.indexOf('/');
            if (slash >= 0) value = value.substring(slash + 1);
            return value;
        }
        if (value.startsWith("platform:/plugin/")) {
            int name = value.indexOf('/', "platform:/plugin/".length());
            return name >= 0 ? value.substring(name + 1) : "";
        }
        String projectName = project == null ? "" : project.getName();
        if (!projectName.isEmpty() && value.startsWith("/" + projectName + "/"))
            return value.substring(projectName.length() + 2);
        if (value.startsWith("/")) {
            int slash = value.indexOf('/', 1);
            if (slash > 0) return value.substring(slash + 1);
            return value.substring(1);
        }
        return value;
    }

    /** DT location is usually {@code file.bsl:12}; keep the line when TEXT_LINE is absent. */
    static int lineFromLocation(String location) {
        if (location == null || location.isBlank()) return -1;
        int colon = location.lastIndexOf(':');
        if (colon < 0 || colon == location.length() - 1) return -1;
        try {
            return Integer.parseInt(location.substring(colon + 1).trim());
        } catch (NumberFormatException malformed) {
            return -1;
        }
    }

    private static String relativeFromLocation(String location, IProject project) {
        if (location == null || location.isBlank()) return "";
        String value = location;
        int colon = value.lastIndexOf(':');
        if (colon > 1) value = value.substring(0, colon);
        value = value.replace('\\', '/');
        String projectName = project == null ? "" : project.getName();
        int index = projectName.isEmpty() ? -1 : value.indexOf("/" + projectName + "/");
        if (index >= 0) return value.substring(index + projectName.length() + 2);
        int src = value.indexOf("/src/");
        return src >= 0 ? value.substring(src + 1) : "";
    }

    private static int intOr(IExtraInfoMap extra, StandardExtraInfo key, int fallback) {
        try {
            return extra.getIntOrDefault(key, fallback);
        } catch (RuntimeException malformed) {
            String value = extra.get(key);
            if (value == null || value.isBlank()) return fallback;
            try {
                return Integer.parseInt(value.trim());
            } catch (NumberFormatException invalid) {
                return fallback;
            }
        }
    }

    /** Unique contributor per check id; used only when the repository answers. */
    private static Map<String,String> contributors() {
        try {
            var plugin = VibeCorePlugin.getDefault();
            return contributors(plugin == null ? null : plugin.getCheckRepository());
        } catch (RuntimeException | LinkageError unavailable) {
            return Map.of();
        }
    }

    static Map<String,String> contributors(ICheckRepository repository) {
        var contributors = new LinkedHashMap<String,String>();
        var ambiguous = new java.util.HashSet<String>();
        try {
            if (repository == null) return contributors;
            for (var uid : repository.getChecksWithDescriptions().keySet()) {
                if (uid == null || uid.getCheckId() == null || uid.getContributorId() == null) continue;
                String previous = contributors.putIfAbsent(uid.getCheckId(), uid.getContributorId());
                if (previous != null && !previous.equals(uid.getContributorId())) ambiguous.add(uid.getCheckId());
            }
        } catch (RuntimeException | LinkageError unavailable) {
            return Map.of();
        }
        ambiguous.forEach(contributors::remove);
        return contributors;
    }

    /** {@code error}/{@code warning}/{@code info} name of an Eclipse severity. */
    public static String severityName(int severity) {
        return switch (severity) {
            case IMarker.SEVERITY_ERROR -> "error";
            case IMarker.SEVERITY_WARNING -> "warning";
            default -> "info";
        };
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }
}
