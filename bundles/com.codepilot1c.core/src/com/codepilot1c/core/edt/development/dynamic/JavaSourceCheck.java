// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.development.dynamic;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.emf.ecore.EClass;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.xtext.resource.IResourceServiceProvider;
import com._1c.g5.v8.dt.bsl.model.BslPackage;
import com._1c.g5.v8.dt.bsl.resource.TypesComputer;
import com._1c.g5.v8.dt.mcore.Environmental;
import com._1c.g5.v8.dt.mcore.TypeItem;
import com._1c.g5.v8.dt.mcore.util.Environments;
import com._1c.g5.v8.dt.metadata.mdclass.MdClassPackage;
import com.codepilot1c.core.edt.development.dynamic.spi.CheckContext;
import com.codepilot1c.core.edt.development.dynamic.spi.CheckLogic;
import com.codepilot1c.core.edt.development.dynamic.spi.ResultSink;
import com.codepilot1c.core.internal.VibeCorePlugin;
import com.e1c.g5.v8.dt.check.ICheckParameters;
import com.e1c.g5.v8.dt.check.components.BasicCheck;
import com.e1c.g5.v8.dt.check.settings.IssueSeverity;
import com.e1c.g5.v8.dt.check.settings.IssueType;

/**
 * EDT check backed by a compiled rule from {@code edt_check action=rule_create kind=java_source}.
 *
 * <p>The adapter owns the whole per-rule failure boundary: target resolution, parameter declaration,
 * one invocation of the user logic and the marker sink. A failing rule logs once and stops producing
 * issues; it never throws into the EDT check executor and never affects other rules.</p>
 */
public final class JavaSourceCheck extends BasicCheck<Void> {
    private final DynamicRule rule;
    private final CheckLogic logic;
    private final EClass target;
    private final boolean metadataScope;
    private final java.util.List<com.codepilot1c.core.edt.development.dynamic.spi.CheckParameter> parameters;
    private final java.util.concurrent.atomic.AtomicBoolean failureLogged = new java.util.concurrent.atomic.AtomicBoolean();

    public JavaSourceCheck(DynamicRule rule, CheckLogic logic) {
        this.rule = rule;
        this.logic = logic;
        this.metadataScope = "metadata".equals(rule.targetScope());
        this.target = resolveTarget(rule);
        // Declare parameters early: EDT validates the name set when the check is registered.
        this.parameters = List.copyOf(logic.parameters());
    }

    public DynamicRule rule() {
        return rule;
    }

    @Override
    public String getCheckId() {
        return rule.code();
    }

    private static EClass resolveTarget(DynamicRule rule) {
        String name = rule.targetClass();
        if (name == null) throw new IllegalArgumentException("Rule target is missing");
        EClass type = switch (rule.targetScope()) {
            case "bsl" -> BslPackage.eINSTANCE.getEClassifier(name) instanceof EClass found ? found : null;
            case "metadata" -> MdClassPackage.eINSTANCE.getEClassifier(name) instanceof EClass found ? found : null;
            default -> null;
        };
        if (type == null) throw new IllegalArgumentException("Unknown EDT EClass in rule target: " + rule.target());
        return type;
    }

    @Override
    protected void configureCheck(CheckConfigurer builder) {
        builder.title(rule.code()).description(rule.description())
                .severity(IssueSeverity.valueOf(rule.severityName())).issueType(IssueType.valueOf(rule.issueTypeName()));
        for (var parameter : parameters)
            builder.parameter(parameter.name(), String.class, parameter.defaultValue(), parameter.description());
        if (metadataScope) builder.topObject(target).checkTop();
        else builder.module().checkedObjectType(target);
    }

    @Override
    protected void check(Object object, ResultAcceptor acceptor, ICheckParameters parameters, IProgressMonitor monitor) {
        if (monitor != null && monitor.isCanceled()) return;
        if (!(object instanceof EObject current)) return;
        try {
            logic.evaluate(new Context(current, values(parameters), monitor), new Sink(acceptor, current));
        } catch (ThreadDeath fatal) {
            throw fatal;
        } catch (Throwable failure) {
            // Isolation boundary: a broken rule must not cancel EDT checks, other rules or the UI.
            if (failureLogged.compareAndSet(false, true))
                VibeCorePlugin.logError("Dynamic check " + rule.code() + " failed and is skipped", failure);
        }
    }

    private static Map<String, String> values(ICheckParameters parameters) {
        if (parameters == null) return Map.of();
        var values = new LinkedHashMap<String, String>();
        for (String name : parameters.keySet()) {
            try {
                String value = parameters.getString(name);
                if (value != null) values.put(name, value);
            } catch (RuntimeException ignored) {
                // A parameter that EDT reports as wrong is simply absent for the rule.
            }
        }
        return values;
    }

    private static org.eclipse.xtext.nodemodel.ICompositeNode root(EObject object) {
        if (object.eResource() instanceof org.eclipse.xtext.resource.XtextResource resource
                && resource.getParseResult() != null) return resource.getParseResult().getRootNode();
        throw new IllegalArgumentException("BSL source text is unavailable");
    }

    static com.e1c.g5.v8.dt.check.DirectLocation location(EObject object, int offset, int length) {
        var node = root(object);
        if (offset < 0 || length <= 0 || offset > node.getTotalLength() - length)
            throw new IllegalArgumentException("Range outside BSL source");
        int line = org.eclipse.xtext.nodemodel.util.NodeModelUtils.getLineAndColumn(node, offset).getLine();
        return new com.e1c.g5.v8.dt.check.DirectLocation(offset, length, line, object);
    }

    private final class Sink implements ResultSink {
        private final ResultAcceptor acceptor;
        private final EObject current;

        Sink(ResultAcceptor acceptor, EObject current) {
            this.acceptor = acceptor;
            this.current = current;
        }

        @Override
        public void addIssue(String message) {
            acceptor.addIssue(text(message), current);
        }

        @Override
        public void addIssue(String message, EObject anchor) {
            acceptor.addIssue(text(message), anchor == null ? current : anchor);
        }

        @Override
        public void addIssue(String message, int offset, int length) {
            acceptor.addIssue(new com.e1c.g5.v8.dt.check.BslDirectLocationIssue(
                    text(message), location(current, offset, length)));
        }

        private String text(String message) {
            if (message == null || message.isBlank()) return rule.message();
            return message.length() > 2000 ? message.substring(0, 2000) : message;
        }
    }

    private final class Context implements CheckContext {
        private final EObject object;
        private final Map<String, String> parameters;
        private final IProgressMonitor monitor;

        Context(EObject object, Map<String, String> parameters, IProgressMonitor monitor) {
            this.object = object;
            this.parameters = parameters;
            this.monitor = monitor;
        }

        @Override
        public String sourceText() {
            return root(object).getText();
        }

        @Override
        public String ruleCode() {
            return rule.code();
        }

        @Override
        public EObject object() {
            return object;
        }

        @Override
        public Map<String, String> parameters() {
            return parameters;
        }

        @Override
        public boolean isCancelled() {
            return monitor != null && monitor.isCanceled();
        }

        @Override
        public List<String> types(EObject expression) {
            if (expression == null) return List.of();
            try {
                var resource = expression.eResource();
                if (resource == null || resource.getURI() == null) return List.of();
                IResourceServiceProvider provider = IResourceServiceProvider.Registry.INSTANCE
                        .getResourceServiceProvider(resource.getURI());
                if (provider == null) return List.of();
                TypesComputer computer = provider.get(TypesComputer.class);
                if (computer == null) return List.of();
                var environments = Environments.ALL;
                for (EObject node = expression; node != null; node = node.eContainer()) {
                    if (node instanceof Environmental environmental) {
                        environments = environmental.environments();
                        break;
                    }
                }
                List<TypeItem> items = computer.computeTypes(expression, environments);
                if (items == null || items.isEmpty()) return List.of();
                var names = new ArrayList<String>();
                for (TypeItem item : items) {
                    if (item == null) continue;
                    String name = item.getName() == null || item.getName().isBlank() ? item.getNameRu() : item.getName();
                    if (name != null && !name.isBlank() && !names.contains(name)) names.add(name);
                }
                return names;
            } catch (RuntimeException | LinkageError unavailable) {
                return List.of();
            }
        }
    }
}
