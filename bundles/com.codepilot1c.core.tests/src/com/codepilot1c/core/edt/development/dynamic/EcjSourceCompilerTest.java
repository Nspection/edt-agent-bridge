// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.development.dynamic;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.nio.file.Path;
import java.util.List;
import org.junit.Test;

public class EcjSourceCompilerTest {
    @Test
    public void utf8RuleSourceSurvivesEcjCompilation() throws Exception {
        assertTrue("ECJ must be present on the target classpath", EcjSourceCompiler.available());
        String source = """
                package bridge.dynamic.checks;
                public class Logic {
                    public String message() {
                        return "Проверка кириллицы";
                    }
                }
                """;
        var compiled = EcjSourceCompiler.compile(source, List.of(), Path.of(System.getProperty("java.io.tmpdir")));
        byte[] bytes = compiled.classes().get(DynamicRule.SOURCE_CLASS_NAME);
        var loader = new ClassLoader() {
            Class<?> loadRule() {
                return defineClass(DynamicRule.SOURCE_CLASS_NAME, bytes, 0, bytes.length);
            }
        };
        Class<?> logic = loader.loadRule();
        assertEquals("Проверка кириллицы", logic.getMethod("message").invoke(logic.getConstructor().newInstance()));
    }
}
