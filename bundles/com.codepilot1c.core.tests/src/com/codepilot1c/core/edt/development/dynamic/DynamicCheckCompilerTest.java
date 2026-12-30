// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.development.dynamic;

import static org.junit.Assert.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.eclipse.emf.ecore.EObject;
import org.junit.Test;
import com._1c.g5.v8.dt.bsl.model.BslFactory;
import com._1c.g5.v8.dt.bsl.model.Label;
import com._1c.g5.v8.dt.bsl.model.LabeledStatement;
import com.codepilot1c.core.edt.development.dynamic.spi.CheckContext;
import com.codepilot1c.core.edt.development.dynamic.spi.CheckLogic;
import com.codepilot1c.core.edt.development.dynamic.spi.ResultSink;

/**
 * Proves the universal mechanism end to end without EDT: a rule source that imports the EDT BSL model
 * is compiled by the runtime compiler, loaded in an isolated class loader and executed by the SPI.
 */
public class DynamicCheckCompilerTest {
    /** Canonical label rule; the same text is created through MCP on the live route. */
    static final String LABEL_CHECK = """
            package bridge.dynamic.checks;

            import java.util.HashSet;
            import java.util.List;
            import java.util.Set;
            import org.eclipse.emf.common.util.TreeIterator;
            import org.eclipse.emf.ecore.EObject;
            import org.eclipse.emf.ecore.util.EcoreUtil;
            import com._1c.g5.v8.dt.bsl.model.GotoStatement;
            import com._1c.g5.v8.dt.bsl.model.Label;
            import com._1c.g5.v8.dt.bsl.model.LabeledStatement;
            import com._1c.g5.v8.dt.bsl.model.Module;
            import com.codepilot1c.core.edt.development.dynamic.spi.CheckContext;
            import com.codepilot1c.core.edt.development.dynamic.spi.CheckLogic;
            import com.codepilot1c.core.edt.development.dynamic.spi.CheckParameter;
            import com.codepilot1c.core.edt.development.dynamic.spi.ResultSink;

            /** Reports Перейти whose label is not declared in the same module. */
            public final class Logic implements CheckLogic {
                public List<CheckParameter> parameters() {
                    return List.of(new CheckParameter("ignore", "Метки через запятую, которые не нужно проверять", ""));
                }

                public void evaluate(CheckContext context, ResultSink sink) {
                    if (!(context.object() instanceof Module module)) return;
                    Set<String> ignored = new HashSet<>();
                    for (String name : context.parameter("ignore").split(","))
                        if (!name.isBlank()) ignored.add(name.trim());
                    Set<String> declared = new HashSet<>();
                    for (TreeIterator<EObject> it = EcoreUtil.getAllContents(module, true); it.hasNext();) {
                        if (it.next() instanceof LabeledStatement labeled)
                            for (Label label : labeled.getLabels())
                                if (label.getName() != null) declared.add(label.getName());
                    }
                    for (TreeIterator<EObject> it = EcoreUtil.getAllContents(module, true); it.hasNext();) {
                        EObject node = it.next();
                        if (!(node instanceof GotoStatement goTo)) continue;
                        Label target = goTo.getLabel();
                        String name = target == null || target.eIsProxy() ? null : target.getName();
                        if (name != null && ignored.contains(name)) continue;
                        if (name == null) sink.addIssue("Метка не объявлена: ссылка пуста", goTo);
                        else if (!declared.contains(name)) sink.addIssue("Метка не объявлена: " + name, goTo);
                    }
                }
            }
            """;

    @Test public void runtimeCompilerIsAvailableInTheTestJdk() {
        assertTrue("The JDK running the tests must provide jdk.compiler", DynamicCheckCompiler.available());
        assertEquals("javac", DynamicChecks.compilerName());
    }

    @Test public void compilesLoadsAndRunsTheLabelRule() throws Exception {
        var compiled = DynamicCheckCompiler.compile(LABEL_CHECK);
        assertTrue(compiled.classes().containsKey(DynamicRule.SOURCE_CLASS_NAME));
        CheckLogic logic = CheckLogicLoader.instantiate(compiled, getClass().getClassLoader());
        assertEquals(CheckLogic.SPI_VERSION, logic.spiVersion());
        assertEquals(1, logic.parameters().size());
        assertEquals("ignore", logic.parameters().get(0).name());

        var module = BslFactory.eINSTANCE.createModule();
        var undeclared = BslFactory.eINSTANCE.createGotoStatement();
        module.getStatements().add(undeclared);
        var issues = new ArrayList<String>();
        logic.evaluate(context(module, Map.of()), sink(issues));
        assertEquals(1, issues.size());
        assertTrue(issues.get(0).contains("Метка не объявлена"));

        var declaredModule = BslFactory.eINSTANCE.createModule();
        LabeledStatement labeled = BslFactory.eINSTANCE.createLabeledStatement();
        Label label = BslFactory.eINSTANCE.createLabel();
        label.setName("M1");
        labeled.getLabels().add(label);
        declaredModule.getStatements().add(labeled);
        issues.clear();
        logic.evaluate(context(declaredModule, Map.of()), sink(issues));
        assertTrue(issues.isEmpty());

        // A goto whose reference is empty is reported even when other labels exist.
        var moduleWithGoto = BslFactory.eINSTANCE.createModule();
        moduleWithGoto.getStatements().add(BslFactory.eINSTANCE.createGotoStatement());
        issues.clear();
        logic.evaluate(context(moduleWithGoto, Map.of("ignore", "M1")), sink(issues));
        assertEquals(1, issues.size());
    }

    @Test public void brokenSourceReportsCompilerDiagnostics() {
        var failure = assertThrows(DynamicCheckCompiler.CompileException.class,
                () -> DynamicCheckCompiler.compile("""
                        package bridge.dynamic.checks;
                        public final class Logic implements com.codepilot1c.core.edt.development.dynamic.spi.CheckLogic {
                            public void evaluate(com.codepilot1c.core.edt.development.dynamic.spi.CheckContext context,
                                    com.codepilot1c.core.edt.development.dynamic.spi.ResultSink sink) {
                                int broken = ;
                            }
                        }
                        """));
        assertFalse(failure.diagnostics().isEmpty());
        assertTrue(failure.diagnostics().get(0).contains("line"));
    }

    @Test public void wrongPackageProducesNoLoadableLogic() {
        assertThrows(DynamicCheckCompiler.CompileException.class, () -> DynamicCheckCompiler.compile("""
                public final class Logic implements com.codepilot1c.core.edt.development.dynamic.spi.CheckLogic {
                    public void evaluate(com.codepilot1c.core.edt.development.dynamic.spi.CheckContext context,
                            com.codepilot1c.core.edt.development.dynamic.spi.ResultSink sink) {}
                }
                """));
    }

    @Test public void rejectsLogicThatDoesNotImplementTheSpi() throws Exception {
        var compiled = DynamicCheckCompiler.compile("""
                package bridge.dynamic.checks;
                public final class Logic {
                    public Logic() {}
                }
                """);
        var failure = assertThrows(CheckLogicLoader.InvalidLogicException.class,
                () -> CheckLogicLoader.instantiate(compiled, getClass().getClassLoader()));
        assertTrue(failure.getMessage().contains("does not implement"));
    }

    @Test public void rejectsIncompatibleSpiVersion() throws Exception {
        var compiled = DynamicCheckCompiler.compile("""
                package bridge.dynamic.checks;
                public final class Logic implements com.codepilot1c.core.edt.development.dynamic.spi.CheckLogic {
                    public String spiVersion() { return "0"; }
                    public void evaluate(com.codepilot1c.core.edt.development.dynamic.spi.CheckContext context,
                            com.codepilot1c.core.edt.development.dynamic.spi.ResultSink sink) {}
                }
                """);
        var failure = assertThrows(CheckLogicLoader.InvalidLogicException.class,
                () -> CheckLogicLoader.instantiate(compiled, getClass().getClassLoader()));
        assertTrue(failure.getMessage().contains("SPI"));
    }

    @Test public void isolatesStaticStateBetweenRuleLoaders() throws Exception {
        String counter = """
                package bridge.dynamic.checks;
                public final class Logic implements com.codepilot1c.core.edt.development.dynamic.spi.CheckLogic {
                    private static int calls;
                    public void evaluate(com.codepilot1c.core.edt.development.dynamic.spi.CheckContext context,
                            com.codepilot1c.core.edt.development.dynamic.spi.ResultSink sink) {
                        sink.addIssue("calls=" + (++calls));
                    }
                }
                """;
        var compiled = DynamicCheckCompiler.compile(counter);
        var first = CheckLogicLoader.instantiate(compiled, getClass().getClassLoader());
        var second = CheckLogicLoader.instantiate(compiled, getClass().getClassLoader());
        assertNotSame(first.getClass(), second.getClass());
        var firstIssues = new ArrayList<String>();
        var secondIssues = new ArrayList<String>();
        var object = BslFactory.eINSTANCE.createModule();
        first.evaluate(context(object, Map.of()), sink(firstIssues));
        second.evaluate(context(object, Map.of()), sink(secondIssues));
        assertEquals(List.of("calls=1"), firstIssues);
        assertEquals(List.of("calls=1"), secondIssues);
    }

    @Test public void compilerSelectionUsesOneDecisionTable() {
        assertEquals(DynamicChecks.Compiler.JAVAC, DynamicChecks.select(true, true, ""));
        assertEquals(DynamicChecks.Compiler.ECJ, DynamicChecks.select(false, true, ""));
        assertEquals("a forced ECJ that is missing falls back to javac",
                DynamicChecks.Compiler.JAVAC, DynamicChecks.select(true, false, "ecj"));
        assertEquals("a forced javac without jdk.compiler still compiles through ECJ",
                DynamicChecks.Compiler.ECJ, DynamicChecks.select(false, true, "javac"));
        assertEquals("a forced ECJ is honoured while javac is also available",
                DynamicChecks.Compiler.ECJ, DynamicChecks.select(true, true, "ecj"));
        assertEquals(DynamicChecks.Compiler.NONE, DynamicChecks.select(false, false, ""));
    }

    @Test public void ecjFallbackPreservesUtf8RuleMessages() throws Exception {
        assertTrue("ECJ batch compiler must be on the verification class path", EcjSourceCompiler.available());
        System.setProperty(DynamicChecks.COMPILER_PROPERTY, "ecj");
        try {
            assertEquals("ecj", DynamicChecks.compilerName());
            var rule = new DynamicRule("probe.ecj", "ECJ", "Compiled by ECJ", DynamicRule.KIND_JAVA_SOURCE, null,
                    null, null, null, "bsl:Module", LABEL_CHECK);
            var logic = DynamicChecks.compile(rule);
            var module = BslFactory.eINSTANCE.createModule();
            module.getStatements().add(BslFactory.eINSTANCE.createGotoStatement());
            var issues = new ArrayList<String>();
            logic.evaluate(context(module, Map.of()), sink(issues));
            assertEquals(List.of("Метка не объявлена: ссылка пуста"), issues);
        } finally {
            System.clearProperty(DynamicChecks.COMPILER_PROPERTY);
        }
        assertEquals("javac", DynamicChecks.compilerName());
    }

    @Test public void trailingWhitespaceReportsOnlyThreeExactRanges() throws Exception {
        String source=java.nio.file.Files.readString(java.nio.file.Path.of(
                "agent-bridge/examples/AB-trailing-whitespace/Logic.java"));
        var logic=CheckLogicLoader.instantiate(DynamicCheckCompiler.compile(source), getClass().getClassLoader());
        for (String newline : List.of("\n","\r\n")) {
            String text=String.join(newline,"Процедура ПроверкаПробелов() Экспорт",
                    "    ЧислоПримера = 1;  ","    // Комментарий\t","    \t  ",
                    "    Текст = \"Первая строка  ","        |Вторая строка\"; \t",
                    "    Сообщить(Текст);","КонецПроцедуры");
            List<String> ranges=new ArrayList<>();
            logic.evaluate(new CheckContext() {
                public String ruleCode(){return "AB-trailing-whitespace";}
                public String sourceText(){return text;}
                public EObject object(){return null;}
                public Map<String,String> parameters(){return Map.of();}
                public boolean isCancelled(){return false;}
                public List<String> types(EObject expression){return List.of();}
            },new ResultSink(){
                public void addIssue(String message){fail();}
                public void addIssue(String message,EObject anchor){fail();}
                public void addIssue(String message,int offset,int length){
                    ranges.add(text.substring(0,offset).lines().count()+":"+text.substring(offset,offset+length));
                }
            });
            assertEquals(List.of("2:  ","3:\t","6: \t"),ranges);
        }
    }

    private static CheckContext context(EObject object, Map<String, String> parameters) {
        return new CheckContext() {
            public String ruleCode() { return "test.rule"; }
            public EObject object() { return object; }
            public Map<String, String> parameters() { return new LinkedHashMap<>(parameters); }
            public boolean isCancelled() { return false; }
            public List<String> types(EObject expression) { return List.of(); }
        };
    }

    private static ResultSink sink(List<String> issues) {
        return new ResultSink() {
            public void addIssue(String message) { issues.add(message); }
            public void addIssue(String message, EObject anchor) { issues.add(message); }
        };
    }
}
