// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.development;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import com.google.gson.Gson;
import com.codepilot1c.core.internal.VibeCorePlugin;
import com.e1c.g5.v8.dt.check.settings.*;
import org.eclipse.core.resources.ResourcesPlugin;

/** Definitions are workspace-wide. The active EDT settings profile belongs to the project. */
public final class BridgeCheckRules {
    static final String OWNER = "com.codepilot1c.core";
    private static final CheckUid CATEGORY = new CheckUid("bridge.dynamic", OWNER);
    private static final Gson JSON = new Gson();
    private static final Map<ICheckRepository,List<Provider>> registered = new IdentityHashMap<>();
    private static final Map<ICheckRepository,Map<String,String>> failures = new IdentityHashMap<>();
    private static final Map<String,Provider> providers = new LinkedHashMap<>();

    private record Provider(BridgeDynamicCheck.Definition rule, CheckInfo info) implements ICheckProvider {
        Provider(BridgeDynamicCheck.Definition rule) {
            this(rule, new CheckInfo(OWNER, CATEGORY, new BridgeDynamicCheck(rule)));
        }
        public Collection<INamedElement> getCategories() { return List.of(); }
        public Collection<CheckInfo> getChecks() { return List.of(info); }
    }
    private static Path file() {
        return VibeCorePlugin.getDefault().getStateLocation().toFile().toPath().resolve("dynamic-checks.json");
    }
    public static synchronized void restore(ICheckRepository repository) throws IOException {
        if (registered.containsKey(repository)) return;
        var restored = new LinkedHashMap<String,Provider>();
        if (Files.exists(file())) {
            var rules = JSON.fromJson(Files.readString(file()), BridgeDynamicCheck.Definition[].class);
            for (var rule : rules) {
                if (restored.put(rule.code(), new Provider(rule)) != null)
                    throw new IOException("Duplicate persisted check code: " + rule.code());
            }
        }
        var installed = new ArrayList<Provider>();
        registered.put(repository, installed);
        var errors = new LinkedHashMap<String,String>();
        failures.put(repository,errors);
        for (var provider : restored.values()) {
            String code = provider.rule().code();
            try {
                if (repository.getChecksWithDescriptions().keySet().stream().anyMatch(k -> code.equals(k.getCheckId())))
                    throw new IllegalStateException("Rule code already registered: " + code);
                installed.add(provider);
                repository.registerChecks(provider);
                if (!repository.getChecksWithDescriptions().containsKey(new CheckUid(code, OWNER)))
                    throw new IllegalStateException("EDT did not register " + code);
            } catch (RuntimeException error) {
                if (installed.remove(provider)) unregister(repository,provider);
                errors.put(code,error.toString());
                VibeCorePlugin.logError("Cannot restore dynamic check " + code,error);
            }
        }
        providers.clear();
        providers.putAll(restored);
    }
    public static synchronized void release(ICheckRepository repository) {
        failures.remove(repository);
        var installed = registered.remove(repository);
        if (installed != null) {
            for (var provider : installed) unregister(repository,provider);
        }
    }
    private static void unregister(ICheckRepository repository,Provider provider) {
        String code = provider.rule().code();
        // EDT removes runtime registrations by check ID alone. Preserve a later foreign registration on collision.
        boolean collision = repository.getChecksWithDescriptions().keySet().stream()
                .anyMatch(uid -> uid.getCheckId().equals(code) && !OWNER.equals(uid.getContributorId()));
        if (!collision) repository.unregisterChecks(provider);
        else VibeCorePlugin.logError("Dynamic check removal deferred until restart: " + code,
                new IllegalStateException("Code shared by another contributor"));
    }
    private static void save(Map<String,Provider> next) throws IOException {
        Path target = file();
        Path tmp = Files.createTempFile(target.getParent(), "checks-", ".tmp");
        try {
            Files.writeString(tmp, JSON.toJson(next.values().stream().map(Provider::rule).toList()));
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally { Files.deleteIfExists(tmp); }
    }
    public static Map<String,Object> execute(String action, Map<String,Object> args) throws Exception {
        if (action.equals("rule_settings")) {
            // EDT preferences are changed on the workbench thread. Keep read, apply and verification in one UI turn.
            var display = org.eclipse.ui.PlatformUI.getWorkbench().getDisplay();
            return display.syncCall(() -> executeLocked(action, args));
        }
        return executeLocked(action, args);
    }
    private static synchronized Map<String,Object> executeLocked(String action, Map<String,Object> args) throws IOException {
        var plugin = VibeCorePlugin.getDefault();
        String code = string(args,"code");
        String owner = action.equals("rule_create") ? OWNER : string(args,"contributor_id");
        String projectName = string(args,"project");
        var project = ResourcesPlugin.getWorkspace().getRoot().getProject(projectName);
        if (!project.isAccessible()) throw new IllegalArgumentException("Project is not accessible: " + projectName);
        var dt = plugin.getDtProjectManager().getDtProject(project);
        if (dt == null) throw new IllegalStateException("Project model is not ready: " + projectName);
        var repo = plugin.getCheckRepository();
        restore(repo);
        var uid = new CheckUid(code,owner);
        var result = new LinkedHashMap<String,Object>();
        result.put("code",code);
        result.put("contributor_id",owner);
        result.put("project",projectName);
        var existing = providers.get(code);
        var current = repo.getChecksWithDescriptions();
        var running = registered.get(repo).stream().filter(provider -> provider.rule().code().equals(code)).findFirst();
        if (action.equals("rule_status")) {
            requireKeys(args,"action","project","code","contributor_id");
            if (!OWNER.equals(owner)) throw new IllegalArgumentException("Expected Bridge contributor for definition status");
            String failure = failures.get(repo).get(code);
            if (existing != null) result.put("definition",existing.rule());
            if (existing != null && failure != null) {
                result.put("status","error");
                result.put("reason",failure);
            } else if (Objects.equals(existing == null ? null : existing.rule(),running.map(Provider::rule).orElse(null))) {
                result.put("status",existing == null ? "absent" : "applied");
            } else result.put("status","restart_required");
            return result;
        }
        if (action.equals("rule_settings")) {
            requireKeys(args,"action","project","code","contributor_id","enabled","severity","parameters");
            if (!repo.getCheckUids().getOrDefault(dt,Set.of()).contains(uid))
                throw new IllegalArgumentException("Rule is unavailable in project: " + uid);
            var settings = repo.getSettings(uid,project);
            if (settings == null) throw new IllegalStateException("Project settings unavailable: " + uid);
            if (args.size() == 4) throw new IllegalArgumentException("Supply enabled, severity or parameters");
            if (args.containsKey("enabled") && !(args.get("enabled") instanceof Boolean))
                throw new IllegalArgumentException("enabled must be boolean");
            var severity = args.containsKey("severity") ? IssueSeverity.valueOf(string(args,"severity")) : null;
            var parameters = new LinkedHashMap<String,String>();
            if (args.containsKey("parameters")) {
                if (!(args.get("parameters") instanceof Map<?,?> input) || input.isEmpty())
                    throw new IllegalArgumentException("parameters must be a nonempty object");
                for (var entry : input.entrySet()) {
                    if (!(entry.getKey() instanceof String name) || !(entry.getValue() instanceof String value)
                            || !settings.getParameters().containsKey(name))
                        throw new IllegalArgumentException("Invalid parameter: " + entry.getKey());
                    if (OWNER.equals(owner) && running.isPresent() && name.equals("value"))
                        BridgeDynamicCheck.requireText(value);
                    String reason = repo.validateParameterValue(value,name,settings);
                    if (reason != null && !reason.isEmpty()) throw new IllegalArgumentException(reason);
                    parameters.put(name,value);
                }
            }
            if (severity != null) settings.setSeverity(severity);
            if (args.containsKey("enabled")) settings.setEnabled((Boolean)args.get("enabled"));
            parameters.forEach((name,value) -> settings.getParameters().get(name).setValue(value));
            repo.applyChanges(List.of(settings),project);
            var applied = repo.getSettings(uid,project);
            if ((severity != null && severity != applied.getSeverity())
                    || (args.containsKey("enabled") && !args.get("enabled").equals(applied.isEnabled()))
                    || !parameters.entrySet().stream().allMatch(e -> e.getValue().equals(applied.getParameters().get(e.getKey()).getValue())))
                throw new IllegalStateException("EDT did not confirm requested settings for " + uid);
            result.put("profile",repo.getActiveSettingsProfile(project));
            result.put("settings",EdtCheckCatalog.row(uid,current.get(uid),applied));
            result.put("status","applied");
            return result;
        }
        if (!action.equals("rule_create") && (!OWNER.equals(owner) || existing == null))
            throw new IllegalArgumentException("Only a dynamic rule created by Bridge may be redefined or deleted: " + uid);
        var next = new LinkedHashMap<>(providers);
        if (action.equals("rule_delete")) {
            requireKeys(args,"action","project","code","contributor_id");
            next.remove(code);
        } else {
            if (action.equals("rule_create")) {
                requireKeys(args,"action","project","code","description","message","kind","object_type","value");
                if (existing != null || current.keySet().stream().anyMatch(k -> code.equals(k.getCheckId())))
                    throw new IllegalArgumentException("Rule code already exists: " + code);
            } else requireKeys(args,"action","project","code","contributor_id","description","message","kind","object_type","value");
            var old = existing == null ? null : existing.rule();
            String kind = field(args,"kind",old == null ? null : old.kind());
            var definition = new BridgeDynamicCheck.Definition(code,field(args,"description",old == null ? null : old.description()),
                field(args,"message",old == null ? null : old.message()),kind,
                field(args,"object_type",old == null || !old.kind().equals(kind) ? null : old.objectType()),
                field(args,"value",old == null ? null : old.value()));
            next.put(code,new Provider(definition));
        }
        // Project check executors retain the old checks until reopening EDT. Keep the running set intact.
        save(next);
        providers.clear();
        providers.putAll(next);
        result.put("scope","workspace");
        result.put("status","restart_required");
        return result;
    }
    private static String field(Map<String,Object> args,String name,String fallback) {
        return args.containsKey(name) ? string(args,name) : fallback;
    }
    private static String string(Map<String,Object> args,String name) {
        if (args.get(name) instanceof String s && !s.isBlank()) return s;
        throw new IllegalArgumentException("Missing or invalid " + name);
    }
    private static void requireKeys(Map<String,Object> args,String... keys) {
        if (!Set.of(keys).containsAll(args.keySet())) throw new IllegalArgumentException("Unexpected arguments for " + args.get("action"));
    }
}
