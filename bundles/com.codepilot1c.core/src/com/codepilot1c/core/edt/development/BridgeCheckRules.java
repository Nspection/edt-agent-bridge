// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.development;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.file.*;
import java.util.*;
import java.util.function.Supplier;
import com.codepilot1c.core.edt.development.dynamic.*;
import com.codepilot1c.core.internal.VibeCorePlugin;
import com.e1c.g5.v8.dt.check.components.BasicCheck;
import com.e1c.g5.v8.dt.check.settings.*;
import com._1c.g5.v8.dt.core.platform.IDtProject;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.ContributorFactoryOSGi;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IConfigurationElement;
import org.eclipse.core.runtime.IExecutableExtension;
import org.eclipse.core.runtime.IExecutableExtensionFactory;
import org.eclipse.core.runtime.IExtensionRegistry;
import org.eclipse.core.runtime.Platform;
import org.eclipse.core.runtime.Status;
import org.osgi.framework.Bundle;

/**
 * Dynamic check management through MCP.
 *
 * <p>Definitions are workspace-wide ({@code dynamic-checks.json} in the Bridge workspace state);
 * project enabled flags, severities and parameters belong to the active EDT settings profile of the
 * project. Two built-in kinds ({@code metadata_name_prefix}, {@code bsl_method_call}) stay available
 * unchanged; {@code java_source} rules are compiled at startup and on change, so new check logic never
 * requires a Bridge rebuild.</p>
 *
 * <p>Failure isolation: every definition is deserialized, compiled, constructed and registered inside
 * its own {@code try/catch}. A broken rule is reported through {@code rule_status} ({@code status=error}
 * with the compiler or registration reason) while its definition stays on disk and every other rule and
 * management action keeps working.</p>
 */
public final class BridgeCheckRules {
    static final String OWNER = "com.codepilot1c.core";
    private static final CheckUid CATEGORY = new CheckUid("bridge.dynamic", "CP");
    private static final Set<ICheckRepository> tracked = Collections.newSetFromMap(new IdentityHashMap<>());
    private static final Map<ICheckRepository,List<Provider>> registered = new IdentityHashMap<>();
    private static final String EDT_CHECK_REPOSITORY =
            "com.e1c.g5.v8.dt.internal.check.repository.CheckRepository";
    private static final ClassValue<Optional<Field>> INITIALIZED_FIELD = new ClassValue<>() {
        @Override protected Optional<Field> computeValue(Class<?> type) {
            // EDT's public service and catalog API do not expose completion of CheckRepository.init().
            // Only the known implementation's volatile flag is a safe late-attachment probe.
            while (type != null && !type.getName().equals(EDT_CHECK_REPOSITORY)) {
                type = type.getSuperclass();
            }
            if (type == null) return Optional.empty();
            try {
                Field field = type.getDeclaredField("initialized");
                return field.getType() == boolean.class && Modifier.isVolatile(field.getModifiers())
                        && field.trySetAccessible() ? Optional.of(field) : Optional.empty();
            } catch (ReflectiveOperationException | RuntimeException unavailable) {
                return Optional.empty();
            }
        }
    };
    private static final Map<ICheckRepository,Map<String,String>> failures = new IdentityHashMap<>();
    private static final Map<String,Provider> built = new LinkedHashMap<>();
    private static final Map<String,DynamicRule> rules = new LinkedHashMap<>();
    private static final Set<String> deferredUntilRestart = new HashSet<>();
    private static final String RESTART_REASON = "The definition is saved; restart EDT to apply it";
    private static final String REMOVED_REASON = "The definition and source are removed; restart EDT to retire the running check";
    private static final Map<String,String> loadProblems = new LinkedHashMap<>();
    private static String sessionBackup;
    private static final String CHECKS_EXTENSION_POINT = "com.e1c.g5.v8.dt.check.checks";
    private static final String STARTUP_EXTENSION = "restoredDynamicChecks";
    private static final Map<String,DynamicRule> startupRules = new LinkedHashMap<>();
    private static final Map<String,Provider> startupProviders = new LinkedHashMap<>();
    private static final Map<String,String> startupFailures = new LinkedHashMap<>();
    private static IExtensionRegistry startupRegistry;
    private static Object startupToken;

    private static final class Provider implements ICheckProvider {
        private final DynamicRule rule;
        private final CheckInfo info;

        Provider(DynamicRule rule, CheckInfo info) {
            this.rule = rule;
            this.info = info;
        }

        DynamicRule rule() { return rule; }

        public Collection<INamedElement> getCategories() { return List.of(); }
        public Collection<CheckInfo> getChecks() { return List.of(info); }
    }

    /** Runs one registration step; used to keep a single failure boundary per rule. */
    @FunctionalInterface
    interface RuleInstaller {
        void install(DynamicRule rule) throws Exception;
    }

    private static Path file() {
        return VibeCorePlugin.getDefault().getStateLocation().toFile().toPath().resolve("dynamic-checks.json");
    }

    /**
     * Adds the saved workspace definitions to EDT's native startup scan. The extension exists only
     * in this OSGi session. The check factory is invoked by EDT while it initializes the repository,
     * before its validation services snapshot the registered checks.
     */
    public static synchronized void contributeStartupChecks(Bundle owner) {
        try {
            Path state = file();
            if (!Files.isRegularFile(state)) return;
            var loaded = DynamicRuleStore.parse(Files.readString(state));
            if (loaded.rules().isEmpty()) return;
            var registry = Platform.getExtensionRegistry();
            if (registry == null) throw new IllegalStateException("Eclipse extension registry is unavailable");
            var declared = new HashSet<String>();
            for (var element : registry.getConfigurationElementsFor(CHECKS_EXTENSION_POINT)) {
                if ("check".equals(element.getName())) declared.add(element.getAttribute("id"));
            }
            loaded.rules().forEach((code, rule) -> {
                if (!declared.contains(code)) startupRules.put(code, rule);
            });
            if (startupRules.isEmpty()) return;
            // The Eclipse registry issues a key restricted to temporary contributions.
            Object token = registry.getClass().getMethod("getTemporaryUserToken").invoke(registry);
            byte[] contribution = startupContributionXml(startupRules.values()).getBytes(StandardCharsets.UTF_8);
            boolean added = registry.addContribution(new ByteArrayInputStream(contribution),
                    ContributorFactoryOSGi.createContributor(owner), false, STARTUP_EXTENSION, null, token);
            if (!added) throw new IllegalStateException("Eclipse rejected the temporary dynamic check contribution");
            startupRegistry = registry;
            startupToken = token;
        } catch (IOException | ReflectiveOperationException | RuntimeException | LinkageError error) {
            startupRules.clear();
            VibeCorePlugin.logError("Cannot add saved checks to EDT startup", error);
        }
    }

    static String startupContributionXml(Collection<DynamicRule> definitions) {
        var xml = new StringBuilder("<plugin><extension point=\"")
                .append(CHECKS_EXTENSION_POINT).append("\" id=\"").append(STARTUP_EXTENSION).append("\">");
        for (var definition : definitions) {
            // Validation restricts code to ASCII letters, digits, dots, underscores and hyphens.
            definition.validate();
            xml.append("<check id=\"").append(definition.code()).append("\" category=\"bridge.dynamic\" class=\"")
                    .append(SavedCheckFactory.class.getName()).append(':').append(definition.code()).append("\"/>");
        }
        return xml.append("</extension></plugin>").toString();
    }

    public static synchronized void removeStartupChecks() {
        try {
            if (startupRegistry != null) {
                var extension = startupRegistry.getExtension(OWNER + "." + STARTUP_EXTENSION);
                if (extension != null && !startupRegistry.removeExtension(extension, startupToken)) {
                    VibeCorePlugin.logWarn("Eclipse did not remove the temporary dynamic check contribution", null);
                }
            }
        } catch (RuntimeException | LinkageError error) {
            VibeCorePlugin.logError("Cannot remove the temporary dynamic check contribution", error);
        } finally {
            startupRegistry = null;
            startupToken = null;
            startupRules.clear();
            startupProviders.clear();
            startupFailures.clear();
        }
    }

    public static final class SavedCheckFactory implements IExecutableExtension, IExecutableExtensionFactory {
        private String code;

        @Override public void setInitializationData(IConfigurationElement config, String property, Object data) {
            code = data instanceof String value ? value : null;
        }

        @Override public Object create() throws CoreException {
            synchronized (BridgeCheckRules.class) {
                var rule = startupRules.get(code);
                if (rule == null) throw new CoreException(Status.error("Unknown saved dynamic check: " + code));
                try {
                    Provider provider = startupProviders.get(code);
                    if (provider == null) {
                        provider = new Provider(rule, new ICheckProvider.CheckInfo(OWNER, CATEGORY, build(rule)));
                        startupProviders.put(code, provider);
                    }
                    return provider.info.getCheck();
                } catch (Exception | LinkageError error) {
                    startupFailures.put(code, describe(error));
                    throw new CoreException(Status.error("Cannot construct saved dynamic check " + code, error));
                }
            }
        }
    }

    public static synchronized void track(ICheckRepository repository) {
        tracked.add(repository);
        // If Bridge starts after LINKED, EDT has already published its completed repository.
        restoreIfReady(repository);
    }

    public static synchronized void restoreReadyRepositories() {
        // LINKED is delivered before project check metadata takes its snapshot of registered checks.
        for (var repository : List.copyOf(tracked)) {
            restoreIfReady(repository);
        }
    }

    private static void restoreIfReady(ICheckRepository repository) {
        if (!isInitialized(repository)) return;
        try {
            restore(repository, BridgeCheckRules::file);
        } catch (RuntimeException | LinkageError error) {
            VibeCorePlugin.logError("Cannot restore dynamic EDT checks", error);
        }
    }

    static boolean isInitialized(ICheckRepository repository) {
        if (repository == null) return false;
        var initialized = INITIALIZED_FIELD.get(repository.getClass());
        if (initialized.isEmpty()) return false;
        try {
            return initialized.get().getBoolean(repository);
        } catch (IllegalAccessException unavailable) {
            return false;
        }
    }

    private static void requireReady(ICheckRepository repository) {
        if (!tracked.contains(repository) || !isInitialized(repository)) {
            throw new IllegalStateException("EDT check repository is not ready; retry once EDT validation is initialized");
        }
    }

    /**
     * Restores each saved check once per tracked repository. The state file is resolved only after
     * EDT confirms initialization.
     * Errors in a definition are recorded individually.
     */
    static synchronized void restore(ICheckRepository repository, Supplier<Path> stateFile) {
        requireReady(repository);
        if (registered.containsKey(repository)) return;
        Path state = stateFile.get();
        var installed = new ArrayList<Provider>();
        registered.put(repository, installed);
        var problems = new LinkedHashMap<String,String>();
        failures.put(repository, problems);
        rules.clear();
        built.clear();
        deferredUntilRestart.clear();
        loadProblems.clear();
        DynamicRuleStore.cleanupBackups(state);
        try {
            if (Files.exists(state)) {
                var loaded = DynamicRuleStore.parse(Files.readString(state));
                rules.putAll(loaded.rules());
                loadProblems.putAll(loaded.problems());
            }
        } catch (IOException | RuntimeException unreadable) {
            // An unreadable state file must not disable the mechanism or the management actions.
            loadProblems.put("#file", "Cannot read dynamic-checks.json: " + unreadable);
        }
        if (!loadProblems.isEmpty()) {
            var detail = new StringBuilder();
            loadProblems.forEach((code, reason) -> detail.append(code).append(": ").append(reason).append("; "));
            VibeCorePlugin.logError("Cannot read dynamic check definitions",
                    new IllegalStateException(detail.toString()));
        }
        problems.putAll(installIsolated(List.copyOf(rules.values()), rule -> {
            var uid = new CheckUid(rule.code(), OWNER);
            var actual = repository.getChecksWithDescriptions();
            Provider provider = startupProviders.get(rule.code());
            if (provider != null && actual.containsKey(uid)) {
                // This instance already entered the repository through EDT's extension scan.
                if (!provider.rule().equals(rule)) deferredUntilRestart.add(rule.code());
            } else {
                String failure = startupFailures.get(rule.code());
                if (failure != null && rule.equals(startupRules.get(rule.code())))
                    throw new IllegalStateException(failure);
                if (provider != null)
                    throw new IllegalStateException("EDT did not register the startup contribution for " + rule.code());
                if (hasCreateCollision(actual.keySet(), rule.code(), false))
                    throw new IllegalStateException("Rule code already registered: " + rule.code());
                registerSavedRuleInRunningRepository(repository, rule, build(rule));
                return;
            }
            built.put(rule.code(), provider);
            installed.add(provider);
        }));
        for (var entry : problems.entrySet()) {
            VibeCorePlugin.logError("Cannot restore dynamic check " + entry.getKey(),
                    new IllegalStateException(entry.getValue()));
        }
    }

    /**
     * Builds the EDT check of a definition: the built-in adapter for the two original kinds or a
     * compiled {@link JavaSourceCheck}.
     *
     * @throws DynamicChecks.RuleException when the source does not compile or fails verification
     */
    static BasicCheck<?> build(DynamicRule rule) throws DynamicChecks.RuleException {
        rule.validate();
        if (!rule.isSourceKind()) return new BridgeDynamicCheck(rule);
        return new JavaSourceCheck(rule, DynamicChecks.compile(rule));
    }

    /**
     * Applies the installer to every rule and collects failures instead of aborting the whole loop.
     * The map is keyed by rule code and never empty for a failure.
     */
    static Map<String,String> installIsolated(List<DynamicRule> definitions, RuleInstaller installer) {
        var collected = new LinkedHashMap<String,String>();
        for (var rule : definitions) {
            try {
                installer.install(rule);
            } catch (ThreadDeath fatal) {
                throw fatal;
            } catch (Throwable error) {
                collected.put(rule.code(), describe(error));
            }
        }
        return collected;
    }

    private static String describe(Throwable error) {
        if (error instanceof DynamicChecks.RuleException rule) return rule.describe();
        String message = error.getMessage();
        return message == null || message.isBlank() ? error.getClass().getSimpleName() : message;
    }

    static synchronized void registerSavedRuleInRunningRepository(ICheckRepository repository, DynamicRule rule,
            BasicCheck<?> check) {
        requireReady(repository);
        // A project opened later can list a rule even when EDT's running check executor does not use it.
        deferredUntilRestart.add(rule.code());
        var provider = new Provider(rule, new ICheckProvider.CheckInfo(OWNER, CATEGORY, check));
        repository.registerChecks(provider);
        if (!repository.getChecksWithDescriptions().containsKey(new CheckUid(rule.code(), OWNER)))
            throw new IllegalStateException("EDT did not register " + rule.code());
        built.put(rule.code(), provider);
        registered.get(repository).add(provider);
    }

    // Under the same monitor as rule_create/update/delete. A saved definition need not
    // be the definition used by the running EDT executor until the next startup.
    static synchronized Set<String> validationRules(ICheckRepository repository) {
        if (!deferredUntilRestart.isEmpty())
            throw new IllegalStateException("diagnostics_unconfirmed: restart EDT to apply pending dynamic checks");
        if (!loadProblems.isEmpty() || !failures.getOrDefault(repository,Map.of()).isEmpty()
                || !built.keySet().containsAll(rules.keySet()))
            throw new IllegalStateException("diagnostics_unconfirmed: dynamic checks failed to load");
        return Set.copyOf(rules.keySet());
    }

    static synchronized boolean isDeferredUntilRestart(String code) {
        return deferredUntilRestart.contains(code);
    }

    public static synchronized void release(ICheckRepository repository) {
        tracked.remove(repository);
        failures.remove(repository);
        var installed = registered.remove(repository);
        if (installed != null && isInitialized(repository)) {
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

    /**
     * Writes the definitions. Unreadable previous content is copied once per EDT session, and a
     * successful write resolves the read diagnostics: {@code load_problems}/{@code state_backup} are
     * not reported after the file is valid again (issue #143 review defect D2).
     */
    private static Path save(Map<String,DynamicRule> next) throws IOException {
        String problem = loadProblems.isEmpty() ? null : String.join("; ", loadProblems.values());
        boolean copy = problem != null && sessionBackup == null;
        Path backup = DynamicRuleStore.save(file(), next.values(), copy ? problem : null);
        if (backup != null) sessionBackup = backup.toString();
        loadProblems.clear();
        return backup;
    }

    public static Map<String,Object> execute(String action, Map<String,Object> args) throws Exception {
        var plugin = VibeCorePlugin.getDefault();
        var repo = plugin.getCheckRepository();
        String projectName = string(args,"project");
        var project = ResourcesPlugin.getWorkspace().getRoot().getProject(projectName);
        if (!project.isAccessible()) throw new IllegalArgumentException("Project is not accessible: " + projectName);
        var dt = plugin.getDtProjectManager().getDtProject(project);
        if (dt == null) throw new IllegalStateException("Project model is not ready: " + projectName);
        if (action.equals("rule_settings")) {
            // EDT preferences are changed on the workbench thread. Keep read, apply and verification in one UI turn.
            var display = org.eclipse.ui.PlatformUI.getWorkbench().getDisplay();
            return display.syncCall(() -> executeLocked(action, args, repo, project, dt));
        }
        return executeLocked(action, args, repo, project, dt);
    }

    private static synchronized Map<String,Object> executeLocked(String action, Map<String,Object> args,
            ICheckRepository repo, IProject project, IDtProject dt) throws Exception {
        String code = string(args,"code");
        String owner = action.equals("rule_create") ? OWNER : string(args,"contributor_id");
        String projectName = project.getName();
        restore(repo, BridgeCheckRules::file);
        var uid = new CheckUid(code,owner);
        var result = new LinkedHashMap<String,Object>();
        result.put("code",code);
        result.put("contributor_id",owner);
        result.put("project",projectName);
        var existing = rules.get(code);
        var current = repo.getChecksWithDescriptions();
        var running = built.get(code);
        if (action.equals("rule_status")) {
            requireKeys(args,"action","project","code","contributor_id","include_source");
            if (!OWNER.equals(owner)) throw new IllegalArgumentException("Expected Bridge contributor for definition status");
            String failure = failures.get(repo).get(code);
            boolean includeSource = Boolean.TRUE.equals(args.get("include_source"));
            // The stored logic is returned only on an explicit request; source_sha256 stays for identity.
            if (existing != null) result.put("definition",includeSource ? existing : existing.redacted());
            if (existing != null) {
                result.put("kind",existing.kind());
                result.put("severity",existing.severityName());
                result.put("issue_type",existing.issueTypeName());
                if (existing.target() != null) result.put("target",existing.target());
                if (existing.source() != null) {
                    result.put("source_chars",existing.source().length());
                    result.put("source_sha256",sha256(existing.source()));
                    if (includeSource) result.put("source",existing.source());
                }
            }
            result.put("compiler",DynamicChecks.compilerName());
            var compile = new LinkedHashMap<String,Object>();
            String cacheState = DynamicChecks.cacheState(code);
            if (cacheState != null) compile.put("cache",cacheState);
            compile.put("loaders_created",com.codepilot1c.core.edt.development.dynamic.CheckLogicLoader.created());
            result.put("compile",compile);
            var classpath = new LinkedHashMap<String,Object>();
            classpath.put("entries",com.codepilot1c.core.edt.development.dynamic.DynamicClasspath.entries().size());
            classpath.put("install",String.valueOf(com.codepilot1c.core.edt.development.dynamic.DynamicClasspath.install()));
            classpath.put("install_source",com.codepilot1c.core.edt.development.dynamic.DynamicClasspath.installSource());
            classpath.put("configuration",String.valueOf(com.codepilot1c.core.edt.development.dynamic.DynamicClasspath.configuration()));
            classpath.put("unresolved",com.codepilot1c.core.edt.development.dynamic.DynamicClasspath.unresolved());
            if (com.codepilot1c.core.edt.development.dynamic.DynamicClasspath.problem() != null)
                classpath.put("problem",com.codepilot1c.core.edt.development.dynamic.DynamicClasspath.problem());
            result.put("classpath",classpath);
            result.put("spi_version",com.codepilot1c.core.edt.development.dynamic.spi.CheckLogic.SPI_VERSION);
            if (!loadProblems.isEmpty()) result.put("load_problems",new LinkedHashMap<>(loadProblems));
            boolean applicable = repo.getCheckUids().getOrDefault(dt,Set.of()).contains(uid);
            result.put("registered",running != null);
            result.put("project_applicable",applicable);
            if (existing != null && failure != null) {
                result.put("status","error");
                result.put("reason",failure);
            } else if (existing == null) {
                result.put("status","absent");
                if (running != null) result.put("reason", REMOVED_REASON);
            } else if (isDeferredUntilRestart(code)) {
                result.put("status", "restart_required");
                result.put("reason", RESTART_REASON);
            } else if (Objects.equals(existing,running == null ? null : running.rule()) && applicable) {
                result.put("status","applied");
            } else {
                result.put("status","restart_required");
                result.put("reason",running == null
                        ? "The definition is saved but its check is not registered"
                        : "The check is registered; EDT applies a new or changed dynamic check to the project after a restart");
            }
            return result;
        }
        if (action.equals("rule_settings")) {
            requireKeys(args,"action","project","code","contributor_id","enabled","severity","parameters");
            if (OWNER.equals(owner) && existing == null && deferredUntilRestart.contains(code)) {
                throw new IllegalArgumentException("Rule definition was deleted; restart EDT to retire the running check");
            }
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
                    if (OWNER.equals(owner) && running != null && "value".equals(name))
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
        var next = new LinkedHashMap<>(rules);
        if (action.equals("rule_delete")) {
            requireKeys(args,"action","project","code","contributor_id");
            next.remove(code);
            Path backup = save(next);
            // Removing a live provider in EDT can invalidate the shared category's next registration.
            // The old check remains active for this session; startup installs only saved definitions.
            deferredUntilRestart.add(code);
            rules.clear();
            rules.putAll(next);
            failures.get(repo).remove(code);
            result.put("scope","workspace");
            result.put("deleted",true);
            if (backup != null) result.put("state_backup",backup.toString());
            // EDT keeps removed checks in running executors until restart, so deletion is not final.
            result.put("status","restart_required");
            result.put("registered", running != null);
            result.put("reason", REMOVED_REASON);
            return result;
        }
        Set<String> allowed = Set.of("action","project","code","contributor_id","description","message","kind",
                "object_type","value","target","source","severity","issue_type");
        requireKeys(args,allowed.toArray(String[]::new));
        if (action.equals("rule_create")) {
            boolean retainedOwnCheck = deferredUntilRestart.contains(code)
                    && registered.get(repo).contains(running);
            if (existing != null || hasCreateCollision(current.keySet(), code, retainedOwnCheck))
                throw new IllegalArgumentException("Rule code already exists: " + code);
            for (String required : new String[]{"description","message"})
                if (!args.containsKey(required)) throw new IllegalArgumentException("Missing or invalid " + required);
        }
        var definition = definition(args,existing,action.equals("rule_create"));
        // Strict validation before persisting: a rule that does not compile is reported and not stored.
        var check = build(definition);
        next.put(code,definition);
        Path backup = save(next);
        rules.clear();
        rules.putAll(next);
        failures.get(repo).remove(code);
        result.put("scope", "workspace");
        result.put("definition", definition);
        if (backup != null) result.put("state_backup", backup.toString());

        // EDT can publish the ID of a replacement while retaining the old check in its executors.
        // Keep the live provider intact and use the saved definition on the next startup.
        if (!action.equals("rule_create") || deferredUntilRestart.contains(code)) {
            deferredUntilRestart.add(code);
            result.put("status", "restart_required");
            result.put("reason", RESTART_REASON);
            return result;
        }

        result.put("status", "restart_required");
        result.put("reason", RESTART_REASON);
        try {
            registerSavedRuleInRunningRepository(repo, definition, check);
        } catch (RuntimeException | LinkageError notApplied) {
            result.put("reason", describe(notApplied));
        }
        return result;
    }

    /** Builds the next definition from the request, keeping unspecified fields of the previous one. */
    static boolean hasCreateCollision(Set<CheckUid> current, String code, boolean retainedOwnCheck) {
        return current.stream().anyMatch(uid -> code.equals(uid.getCheckId())
                && !(retainedOwnCheck && OWNER.equals(uid.getContributorId())));
    }

    private static DynamicRule definition(Map<String,Object> args,DynamicRule old,boolean create) {
        String kind = args.containsKey("kind") ? string(args,"kind")
                : old != null ? old.kind()
                : args.containsKey("source") ? DynamicRule.KIND_JAVA_SOURCE : null;
        if (kind == null) throw new IllegalArgumentException("Missing or invalid kind");
        boolean same = old != null && kind.equals(old.kind());
        String target = args.containsKey("target") ? string(args,"target") : same ? old.target() : null;
        String source = args.containsKey("source") ? string(args,"source") : same ? old.source() : null;
        String objectType = args.containsKey("object_type") ? string(args,"object_type")
                : same && !DynamicRule.KIND_JAVA_SOURCE.equals(kind) ? old.objectType() : null;
        String value = args.containsKey("value") ? string(args,"value")
                : same && !DynamicRule.KIND_JAVA_SOURCE.equals(kind) ? old.value() : null;
        String severity = args.containsKey("severity") ? string(args,"severity") : same ? old.severity() : null;
        String issueType = args.containsKey("issue_type") ? string(args,"issue_type") : same ? old.issueType() : null;
        if (create) {
            if (DynamicRule.KIND_JAVA_SOURCE.equals(kind)) {
                if (target == null || source == null)
                    throw new IllegalArgumentException("java_source requires target and source");
            } else if (value == null) {
                throw new IllegalArgumentException("The built-in kinds require value");
            }
        }
        String description = args.containsKey("description") ? string(args,"description") : old == null ? null : old.description();
        String message = args.containsKey("message") ? string(args,"message") : old == null ? null : old.message();
        var rule = new DynamicRule(string(args,"code"),description,message,kind,
                objectType,value,severity,issueType,target,source);
        rule.validate();
        return rule;
    }

    private static String sha256(String text) {
        try {
            var digest = java.security.MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException unavailable) {
            return null;
        }
    }

    private static String string(Map<String,Object> args,String name) {
        if (args.get(name) instanceof String s && !s.isBlank()) return s;
        throw new IllegalArgumentException("Missing or invalid " + name);
    }

    private static void requireKeys(Map<String,Object> args,String... keys) {
        if (!Set.of(keys).containsAll(args.keySet())) throw new IllegalArgumentException("Unexpected arguments for " + args.get("action"));
    }
}
