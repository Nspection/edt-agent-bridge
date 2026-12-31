// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.development;
import java.util.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.concurrent.TimeUnit;
import org.eclipse.core.resources.*;
import org.eclipse.core.runtime.jobs.Job;
import com._1c.g5.v8.dt.common.localization.LocalizedEnumProvider;
import com.codepilot1c.core.diagnostics.DiagnosticStandards;
import com.codepilot1c.core.diagnostics.ProjectMarkers;

import static com.codepilot1c.core.edt.development.ChangeCheckSnapshots.JSON;
import static com.codepilot1c.core.edt.development.ChangeCheckSnapshots.rows;

/** Read-only project inspection. A marker snapshot is never a runtime acceptance. */
public final class ChangeCheckService {
    public interface Backend {Map<String,Object> capture(String project,List<String> files)throws Exception;Map<String,Object> run(String id)throws Exception;default Map<String,Object> sourceReceipt(String project)throws Exception{return Map.of("complete",false);}}
    public static class NativeBackend implements Backend {
        public Map<String,Object> capture(String name,List<String> explicit)throws Exception {
            IProject project=ResourcesPlugin.getWorkspace().getRoot().getProject(name);if(!project.isOpen() || project.getLocation()==null)throw new IllegalArgumentException("Open local project required");
            if(!project.isSynchronized(IResource.DEPTH_INFINITE))project.refreshLocal(IResource.DEPTH_INFINITE,null);Path path=project.getLocation().toFile().toPath().toRealPath();
            Map<String,Object> out=new LinkedHashMap<>();out.put("project",name);out.put("project_location",path.toString());
            List<Map<String,Object>> files=new ArrayList<>();String gitState="available",branch="";Set<String> candidates=new TreeSet<>();
            if(explicit!=null && !explicit.isEmpty()){candidates.addAll(explicit);gitState="explicit_files";}
            else try{String prefix=git(path,"rev-parse","--show-prefix").trim();String status=git(path,"status","--porcelain=v1","-z","--untracked-files=all","--",".");String[] entries=status.split("\\u0000");for(int i=0;i<entries.length;i++){String entry=entries[i];if(entry.length()<4)continue;String rel=entry.substring(3);if(prefix.isEmpty() || rel.startsWith(prefix)){candidates.add(rel.substring(prefix.length()));}if(entry.charAt(0)=='R' || entry.charAt(0)=='C')i++;}branch=git(path,"branch","--show-current").trim();}catch(Exception e){gitState="unavailable";}
            if(candidates.size()>2000)throw new IllegalStateException("More than 2000 changed files; pass an explicit scope");
            files=inspectFiles(path,candidates);
            var edtCodes = DiagnosticStandards.edtCodeMap();
            List<Map<String,Object>> markers = ProjectMarkers.readConfigurationProblems(project).stream()
                    .map(problem -> diagnosticRow(problem, edtCodes)).toList();
            // Serialize each ordering key once, including the check identity and UI location.
            markers = markers.stream().map(marker -> Map.entry(JSON.toJson(marker), marker))
                    .sorted(Map.Entry.comparingByKey()).map(Map.Entry::getValue).toList();
            boolean busy=false;for(Job j:Job.getJobManager().find(null))if((j.belongsTo(ResourcesPlugin.FAMILY_AUTO_BUILD)||j.belongsTo(ResourcesPlugin.FAMILY_MANUAL_BUILD))&&j.getState()!=Job.NONE)busy=true;
            out.put("files",files);out.put("diagnostics",markers);out.put("builders_busy",busy);out.put("git_state",gitState);if(!"unavailable".equals(gitState))out.put("branch",branch);return out;
        }
        private String git(Path dir,String... args)throws Exception {List<String> cmd=new ArrayList<>(List.of("git","-c","core.fsmonitor=false","-C",dir.toString()));cmd.addAll(List.of(args));ProcessBuilder builder=new ProcessBuilder(cmd).redirectError(ProcessBuilder.Redirect.DISCARD);builder.environment().keySet().removeIf(k->k.startsWith("GIT_"));builder.environment().put("GIT_OPTIONAL_LOCKS","0");Process p=builder.start();var reader=java.util.concurrent.CompletableFuture.supplyAsync(()->{try{return p.getInputStream().readNBytes(2*1024*1024+1);}catch(Exception e){throw new java.util.concurrent.CompletionException(e);}});if(!p.waitFor(15,TimeUnit.SECONDS)){p.destroyForcibly();throw new IllegalStateException("Git inspection timed out");}byte[] bytes=reader.get(2,TimeUnit.SECONDS);if(p.exitValue()!=0||bytes.length>2*1024*1024)throw new IllegalStateException("Git inspection unavailable/too large");return new String(bytes,StandardCharsets.UTF_8);}
        public Map<String,Object> sourceReceipt(String project)throws Exception{return SourceReceipt.workspace(project);}
        public Map<String,Object> run(String id)throws Exception{return DevelopmentRunService.getInstance().status(id,0);}
    }
    static Map<String,Object> diagnosticRow(ProjectMarkers.ConfigurationProblem diagnostic, Map<String,String> edtCodes) {
        var problem = diagnostic.problem();
        var row = new LinkedHashMap<String,Object>();
        row.put("path", problem.projectRelativePath());
        row.put("line", problem.line());
        row.put("severity", problem.severity());
        row.put("message", problem.message());
        row.put("marker_type", problem.markerType());
        row.put("diagnostic_source", "edt");
        if (problem.checkId() != null) row.put("check_id", problem.checkId());
        if (problem.contributorId() != null) row.put("contributor_id", problem.contributorId());
        if (problem.nativeSeverity() != null) row.put("native_severity", problem.nativeSeverity());
        String mapped = problem.checkId() == null ? null : edtCodes.get(problem.checkId());
        if (mapped != null) row.put("diagnostic_code", mapped);
        row.put("edt_category", LocalizedEnumProvider.getLocalizedString(diagnostic.category()));
        row.put("edt_check_code", diagnostic.checkCode());
        row.put("source_diagnostic_id", diagnostic.sourceDiagnosticId());
        row.put("marker_severity", problem.nativeSeverity());
        row.put("object", diagnostic.object());
        row.put("location", diagnostic.location());
        return row;
    }

    private final ChangeCheckSnapshots snapshots;
    private final Backend backend;

    public ChangeCheckService(Path storage, Backend backend) throws Exception {
        this.snapshots = new ChangeCheckSnapshots(storage);
        this.backend = backend;
    }

    public static ChangeCheckService workspace()throws Exception{return new ChangeCheckService(ResourcesPlugin.getWorkspace().getRoot().getLocation().toFile().toPath().resolve(".metadata/.plugins/com.codepilot1c.core/checks"),new NativeBackend());}
    public Map<String,Object> baseline(String project,List<String> files)throws Exception{Map<String,Object> snapshot=backend.capture(project,files);String id=snapshots.save("baseline",snapshot);return Map.of("baseline_id",id,"project",project,"diagnostics",rows(snapshot,"diagnostics").size(),"builders_busy",snapshot.get("builders_busy"),"writes_database",false);}
    public Map<String,Object> changes(String project,List<String> files,String baseline,String runId)throws Exception {
        return changes(project,files,baseline,runId, ignored -> {});
    }

    Map<String,Object> changes(String project, List<String> files, String baseline, String runId,
            java.util.function.Consumer<List<Map<String,Object>>> verify) throws Exception {
        Map<String,Object> now = new LinkedHashMap<>(backend.capture(project, files));
        verify.accept(rows(now, "diagnostics"));
        var savedBaseline = baseline == null ? null : snapshots.baseline(baseline, project);
        Map<String,Object> before = savedBaseline == null ? null : savedBaseline.snapshot();
        if (before != null && !Objects.equals(before.get("project_location"), now.get("project_location"))) {
            throw new IllegalArgumentException("Baseline project location changed");
        }

        boolean baselineBusy = before != null && Boolean.TRUE.equals(before.get("builders_busy"));
        String diagnosticStatus = savedBaseline == null ? "unknown_without_baseline"
                : !savedBaseline.completeDiagnostics() ? "unknown_legacy_baseline"
                : baselineBusy || Boolean.TRUE.equals(now.get("builders_busy")) ? "unknown_builders_running"
                : "known";
        List<Map<String,Object>> added = new ArrayList<>(), removed = new ArrayList<>();
        if ("known".equals(diagnosticStatus)) {
            var old = new HashSet<String>();
            for (var row : rows(before, "diagnostics")) old.add(markerKey(row));
            var current = new HashSet<String>();
            for (var row : rows(now, "diagnostics")) {
                String key = markerKey(row);
                current.add(key);
                if (!old.contains(key)) added.add(row);
            }
            for (var row : rows(before, "diagnostics")) {
                if (!current.contains(markerKey(row))) removed.add(row);
            }
        }

        var hashes = new HashMap<String,Object>();
        if (before != null) {
            for (var row : rows(before, "files")) hashes.put((String) row.get("path"), row.get("sha256"));
        }
        var currentFiles = new ArrayList<Map<String,Object>>();
        boolean hasGit = "available".equals(now.get("git_state"));
        for (var original : rows(now, "files")) {
            var row = new LinkedHashMap<>(original);
            currentFiles.add(row);
            Object path = row.get("path");
            Object currentHash = row.get("sha256");
            Object previousHash = hashes.get(path);
            row.put("changed", hasGit ? true : before == null ? "unknown_without_baseline"
                    : !hashes.containsKey(path) ? "unknown_not_in_baseline"
                    : "omitted".equals(currentHash) || "omitted".equals(previousHash) ? "unknown_hash_omitted"
                    : !Objects.equals(previousHash, currentHash));
        }
        if (baseline != null) now.put("baseline_id", baseline);
        now.put("files", currentFiles);
        now.put("baseline_builders_busy", baselineBusy);
        now.put("new_diagnostics_known", "known".equals(diagnosticStatus));
        now.put("diagnostic_delta_status", diagnosticStatus);
        now.put("diagnostics_added", added);
        now.put("diagnostics_removed", removed);
        if(runId!=null){Map<String,Object> run=backend.run(runId);if(!project.equals(run.get("project")))throw new IllegalArgumentException("Scenario belongs to another project");now.put("scenario",AgentBrief.run(run,0));
            Map<?,?> receipts=run.get("source_receipts") instanceof Map<?,?> m?m:Map.of();
            try{now.put("scenario_sources_match",SourceReceipt.compare(receiptMap(receipts.get("before")),receiptMap(receipts.get("launch")),receiptMap(receipts.get("finished")),backend.sourceReceipt(project)));}catch(Exception | LinkageError e){now.put("scenario_sources_match","unknown_capture_failed");}}
        String id=snapshots.save("report",now);return brief(id,now);
    }
    private static Map<?,?> receiptMap(Object value){return value instanceof Map<?,?> m?m:Map.of();}
    private Map<String,Object> brief(String id, Map<String,Object> map) {
        var diagnostics = rows(map, "diagnostics");
        var files = rows(map, "files");
        long errors = errorCount(diagnostics);
        long knownChanged = files.stream().filter(row -> Boolean.TRUE.equals(row.get("changed"))).count();
        long unknown = files.stream().filter(row -> row.get("changed") instanceof String).count();
        Object gitState = map.get("git_state");
        boolean fileScopeKnown = !"unavailable".equals(gitState)
                || map.containsKey("baseline_id") && !files.isEmpty();

        var out = new LinkedHashMap<String,Object>();
        out.put("check_id", id);
        out.put("total", diagnostics.size());
        out.put("project", map.get("project"));
        out.put("git_state", gitState);
        if (map.get("branch") != null && !"unavailable".equals(gitState)) out.put("branch", map.get("branch"));
        out.put("inspected_files", files.size());
        out.put("changed_files", unknown > 0 ? "unknown_incomplete_comparison"
                : fileScopeKnown && ("available".equals(gitState) || map.containsKey("baseline_id"))
                        ? knownChanged : "unknown_without_baseline");
        out.put("known_changed_files", knownChanged);
        out.put("unknown_file_changes", unknown);
        out.put("file_comparison_complete", fileScopeKnown && unknown == 0);
        out.put("objects", files.stream().map(row -> row.get("object")).filter(Objects::nonNull)
                .distinct().limit(20).toList());
        out.put("errors", errors);
        String diagnosticStatus = (String) map.get("diagnostic_delta_status");
        out.put("new_errors", "known".equals(diagnosticStatus)
                ? errorCount(rows(map, "diagnostics_added")) : diagnosticStatus);
        addDiagnosticDeltaStatus(out, diagnosticStatus);
        out.put("baseline_builders_busy", map.get("baseline_builders_busy"));
        out.put("builders_busy", map.get("builders_busy"));
        out.put("static_verdict", Boolean.TRUE.equals(map.get("builders_busy"))
                ? "builders_running" : errors > 0 ? "errors_present" : "current_markers_clear");
        out.put("runtime_verified", false);
        if (map.containsKey("scenario")) out.put("scenario", map.get("scenario"));
        out.put("scenario_sources_match", map.getOrDefault("scenario_sources_match", "not_verified"));
        var sample = diagnostics.stream().limit(5).toList();
        out.put("diagnostics_sample", sample.stream().map(row -> {
            var summary = new LinkedHashMap<>(row);
            String message = String.valueOf(summary.get("message"));
            if (message.length() > 400) {
                summary.put("message", message.substring(0, 400));
                summary.put("message_truncated", true);
            }
            return summary;
        }).toList());
        out.put("standards", DiagnosticStandards.advisory(sample));
        out.put("next_tool", "edt_check");
        out.put("next_actions", List.of("details", "start", "baseline"));
        out.put("writes_database", false);
        return out;
    }

    private static long errorCount(List<Map<String,Object>> rows) {
        return rows.stream().filter(row -> ((Number) row.get("severity")).intValue() == IMarker.SEVERITY_ERROR).count();
    }

    private static void addDiagnosticDeltaStatus(Map<String,Object> result, String status) {
        boolean known = "known".equals(status);
        result.put("new_diagnostics_known", known);
        if (!known) result.put("new_diagnostics_unknown_reason", status);
        if ("unknown_legacy_baseline".equals(status)) {
            result.put("diagnostic_next_action", "Capture a new baseline with edt_check action=baseline.");
        }
    }

    public Map<String,Object> details(String project, String id, String section, int offset, int limit)
            throws Exception {
        if (offset < 0 || limit < 1 || limit > ChangeCheckSnapshots.PAGE_SIZE
                || !ChangeCheckSnapshots.SECTIONS.contains(section)) {
            throw new IllegalArgumentException("Invalid detail page");
        }
        var page = snapshots.page(id, project, section, offset, limit);
        var result = new LinkedHashMap<String,Object>(Map.of("check_id", id, "section", section,
                "total", page.total(), "items", page.items(), "offset", offset,
                "has_more", (long) offset + page.items().size() < page.total()));
        if (!"files".equals(section)) result.put("standards", DiagnosticStandards.advisory(page.items()));
        if (("diagnostics_added".equals(section) || "diagnostics_removed".equals(section))
                && page.diagnosticDeltaStatus() != null) {
            addDiagnosticDeltaStatus(result, page.diagnosticDeltaStatus());
        }
        return result;
    }

    private static String markerKey(Map<String,Object> r){return JSON.toJson(List.of(r.get("path"),((Number)r.get("line")).intValue(),((Number)r.get("severity")).intValue(),r.get("message")));}
    static List<Map<String,Object>> inspectFiles(Path root,Collection<String> paths)throws Exception {
        if(paths.size()>2000)throw new IllegalArgumentException("Too many files");List<Map<String,Object>> rows=new ArrayList<>();long remaining=64L*1024*1024;
        for(String rel:paths){Path file=root.resolve(rel).normalize();if(rel.isBlank()||Path.of(rel).isAbsolute()||!file.startsWith(root)||Arrays.asList(rel.replace('\\','/').split("/")).contains(".."))throw new IllegalArgumentException("Use project-relative source paths");if(Files.exists(file)&&!file.toRealPath().startsWith(root))throw new IllegalArgumentException("Source link escapes project");String hash="missing",state="absent";long size=0;
            if(Files.isRegularFile(file)){size=Files.size(file);long allowance=Math.min(8L*1024*1024,remaining);hash="omitted";state="omitted_size_limit";
                if(size<=allowance){MessageDigest digest=MessageDigest.getInstance("SHA-256");long read=0;boolean complete=false;try(var in=Files.newInputStream(file)){byte[] buffer=new byte[65536];while(read<=allowance){int n=in.read(buffer,0,(int)Math.min(buffer.length,allowance-read+1));if(n<0){complete=true;break;}read+=n;digest.update(buffer,0,n);}}remaining=Math.max(0,remaining-read);if(complete){hash=HexFormat.of().formatHex(digest.digest());state="hashed";}}
            }
            Map<String,Object> row=new LinkedHashMap<>();row.put("path",rel);row.put("sha256",hash);row.put("hash_state",state);row.put("size_bytes",size);String[] parts=rel.replace('\\','/').split("/");if(parts.length>=3&&parts[0].equals("src"))row.put("object",parts[1]+"/"+parts[2]);rows.add(row);
        }return rows;
    }
}
