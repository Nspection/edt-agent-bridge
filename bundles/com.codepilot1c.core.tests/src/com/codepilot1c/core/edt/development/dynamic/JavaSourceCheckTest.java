// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.development.dynamic;

import static org.junit.Assert.*;

import java.util.ArrayList;
import java.util.List;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.NullProgressMonitor;
import org.junit.Test;
import com._1c.g5.v8.dt.bsl.model.BslFactory;
import com._1c.g5.v8.dt.bsl.model.Module;
import com.codepilot1c.core.edt.development.dynamic.spi.CheckContext;
import com.codepilot1c.core.edt.development.dynamic.spi.CheckLogic;
import com.codepilot1c.core.edt.development.dynamic.spi.ResultSink;
import com.e1c.g5.v8.dt.check.ICheckParameters;
import com.e1c.g5.v8.dt.check.ICheckResultAcceptor;
import com.e1c.g5.v8.dt.check.Issue;

/**
 * Runtime behaviour of the compiled-rule adapter: issues reach the EDT acceptor and a throwing rule is
 * swallowed at the per-invocation boundary.
 */
public class JavaSourceCheckTest {
    private static final String SOURCE = """
            package bridge.dynamic.checks;

            import com.codepilot1c.core.edt.development.dynamic.spi.CheckContext;
            import com.codepilot1c.core.edt.development.dynamic.spi.CheckLogic;
            import com.codepilot1c.core.edt.development.dynamic.spi.ResultSink;

            public final class Logic implements CheckLogic {
                public void evaluate(CheckContext context, ResultSink sink) {
                    if ("throw".equals(context.parameter("mode"))) throw new IllegalStateException("rule failure");
                    sink.addIssue("issue for " + context.parameter("mode"));
                }
            }
            """;

    private static JavaSourceCheck check(String mode) throws Exception {
        var rule = new DynamicRule("probe.adapter", "Adapter", "Message", DynamicRule.KIND_JAVA_SOURCE, null, null,
                null, null, "bsl:Module", SOURCE);
        var logic = DynamicChecks.compile(rule);
        return new JavaSourceCheck(rule, logic);
    }

    private static Object acceptor(List<Issue> issues) throws Exception {
        var type = Class.forName("com.e1c.g5.v8.dt.check.components.BasicCheck$ResultAcceptor");
        var constructor = type.getDeclaredConstructor(Object.class, ICheckResultAcceptor.class);
        constructor.setAccessible(true);
        ICheckResultAcceptor origin = new ICheckResultAcceptor() {
            public void addIssue(Object target, Issue issue) { issues.add(issue); }
            public void delegateChecks(Iterable<?> checks) { }
        };
        return constructor.newInstance(BslFactory.eINSTANCE.createModule(), origin);
    }

    private static ICheckParameters parameters(String mode) {
        return new ICheckParameters() {
            public boolean getBoolean(String name) { return false; }
            public double getDouble(String name) { return 0; }
            public int getInt(String name) { return 0; }
            public long getLong(String name) { return 0; }
            public String getString(String name) {
                return "mode".equals(name) ? mode : "";
            }
            public java.util.Set<String> keySet() { return java.util.Set.of("mode"); }
        };
    }

    private static void invoke(JavaSourceCheck check, Object acceptor, String mode) throws Exception {
        var method = JavaSourceCheck.class.getDeclaredMethod("check", Object.class,
                Class.forName("com.e1c.g5.v8.dt.check.components.BasicCheck$ResultAcceptor"),
                ICheckParameters.class, IProgressMonitor.class);
        method.setAccessible(true);
        Module module = BslFactory.eINSTANCE.createModule();
        method.invoke(check, module, acceptor, parameters(mode), new NullProgressMonitor());
    }

    @Test public void reportsIssuesThroughTheEdtAcceptor() throws Exception {
        var issues = new ArrayList<Issue>();
        invoke(check("ok"), acceptor(issues), "ok");
        assertEquals(1, issues.size());
        assertEquals("issue for ok", issues.get(0).getMessage());
        assertEquals("probe.adapter", check("ok").getCheckId());
    }

    @Test public void swallowsRuleFailuresAtTheInvocationBoundary() throws Exception {
        var issues = new ArrayList<Issue>();
        invoke(check("throw"), acceptor(issues), "throw");
        assertTrue("a failing rule must not escape into EDT check execution", issues.isEmpty());
    }

    @Test public void declaredParametersComeFromTheRule() throws Exception {
        var rule = new DynamicRule("probe.adapter", "Adapter", "Message", DynamicRule.KIND_JAVA_SOURCE, null, null,
                null, null, "bsl:Module", SOURCE);
        CheckLogic logic = DynamicChecks.compile(rule);
        assertTrue(logic.parameters().isEmpty());
    }

    @Test public void contextExposesRuleCodeAndParameters() throws Exception {
        var rule = new DynamicRule("probe.context", "Adapter", "Message", DynamicRule.KIND_JAVA_SOURCE, null, null,
                null, null, "bsl:Module", SOURCE);
        var logic = new CheckLogic() {
            public void evaluate(CheckContext context, ResultSink sink) {
                sink.addIssue(context.ruleCode() + ":" + context.parameter("mode"));
            }
        };
        var captured = new ArrayList<Issue>();
        var check = new JavaSourceCheck(rule, logic);
        invoke(check, acceptor(captured), "ok");
        assertEquals("probe.context:ok", captured.get(0).getMessage());
    }
}
