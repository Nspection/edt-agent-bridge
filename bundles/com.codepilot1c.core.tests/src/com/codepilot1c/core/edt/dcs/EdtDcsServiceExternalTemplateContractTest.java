package com.codepilot1c.core.edt.dcs;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.Test;

public class EdtDcsServiceExternalTemplateContractTest {

    @Test
    public void createSchemaDoesNotPersistEmbeddedDcsThroughTemplateReference() throws Exception {
        String source = Files.readString(servicePath());

        assertFalse(source.contains("template.setTemplate(schema)")); //$NON-NLS-1$
        assertFalse(source.contains("DcsFactory.eINSTANCE.createDataCompositionSchema()")); //$NON-NLS-1$
    }

    @Test
    public void serviceUsesExternalTemplateDcsArtifact() throws Exception {
        String source = Files.readString(servicePath());

        assertTrue(source.contains("Template.dcs")); //$NON-NLS-1$
        assertTrue(source.contains("http://g5.1c.ru/v8/dt/data-composition-system/schema")); //$NON-NLS-1$
    }

    private static Path servicePath() {
        Path current = Path.of(System.getProperty("user.dir")).toAbsolutePath(); //$NON-NLS-1$
        while (current != null) {
            Path candidate = current.resolve(
                    "bundles/com.codepilot1c.core/src/com/codepilot1c/core/edt/dcs/EdtDcsService.java"); //$NON-NLS-1$
            if (Files.exists(candidate)) {
                return candidate;
            }
            current = current.getParent();
        }
        throw new IllegalStateException("EdtDcsService.java not found from working directory"); //$NON-NLS-1$
    }

    @Test
    public void nativeRemovalKeepsSiblingFieldsAndDefaultSelection() throws Exception {
        var parser = javax.xml.parsers.DocumentBuilderFactory.newInstance();
        parser.setNamespaceAware(true);
        String xml = """
                <DataCompositionSchema xmlns="http://v8.1c.ru/8.1/data-composition-system/schema"
                        xmlns:s="http://v8.1c.ru/8.1/data-composition-system/settings"
                        xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance">
                    <dataSet><name>Nodes</name>
                        <field><dataPath>Code</dataPath><field>SourceCode</field></field>
                        <field><dataPath>Code2</dataPath><field>Code2</field></field>
                        <query>SELECT 1 AS SourceCode, 2 AS Code2</query>
                    </dataSet>
                    <settingsVariant><s:settings><s:selection>
                        <s:item xsi:type="s:SelectedItemField"><s:field>Code</s:field></s:item>
                        <s:item xsi:type="s:SelectedItemField"><s:field>Code2</s:field></s:item>
                    </s:selection></s:settings></settingsVariant>
                </DataCompositionSchema>
                """;
        var root = parser.newDocumentBuilder().parse(
                new org.xml.sax.InputSource(new java.io.StringReader(xml))).getDocumentElement();
        var dataset = (org.w3c.dom.Element) root.getElementsByTagName("dataSet").item(0);
        assertTrue(DcsFieldRemoval.matches(dataset, "dataSets"));
        var result = DcsFieldRemoval.apply(root, dataset, "Code", (query, alias) -> {
            org.junit.Assert.assertEquals("SourceCode", alias);
            return "SELECT 2 AS Code2";
        });
        org.junit.Assert.assertEquals(result, DcsFieldRemoval.text(dataset, "query"));
        org.junit.Assert.assertEquals(1, root.getElementsByTagName("dataPath").getLength());
        org.junit.Assert.assertEquals("Code2", root.getElementsByTagName("dataPath").item(0).getTextContent());
        org.junit.Assert.assertEquals(1, root.getElementsByTagName("s:field").getLength());
        org.junit.Assert.assertEquals("Code2", root.getElementsByTagName("s:field").item(0).getTextContent());
        org.junit.Assert.assertThrows(com.codepilot1c.core.edt.metadata.MetadataOperationException.class,
                () -> DcsFieldRemoval.apply(root, dataset, "Code", (query, alias) -> query));
    }

    @Test
    public void fieldRemovalRequiresExplicitNamedTemplate() {
        var request = new DcsUpsertQueryDatasetRequest("Demo", "Enum.TestDataSources", "Nodes",
                null, null, null, null, null, "Code");
        org.junit.Assert.assertThrows(com.codepilot1c.core.edt.metadata.MetadataOperationException.class,
                request::validate);
    }
}
