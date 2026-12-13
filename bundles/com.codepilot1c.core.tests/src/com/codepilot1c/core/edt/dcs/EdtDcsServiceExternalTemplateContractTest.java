package com.codepilot1c.core.edt.dcs;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.Test;
import org.w3c.dom.Document;

import com.codepilot1c.core.edt.metadata.MetadataOperationException;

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

    private static Document parse(String xml) throws Exception {
        var factory = javax.xml.parsers.DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        return factory.newDocumentBuilder().parse(new org.xml.sax.InputSource(new java.io.StringReader(xml)));
    }

    @Test
    public void unsupportedSettingsReferencesRejectRemovalBeforeEditingTheDocument() throws Exception {
        for (String dependency : java.util.List.of(
                "<s:order><s:item xsi:type='s:OrderItemField'><s:field>Code</s:field></s:item></s:order>",
                "<s:filter><s:item><s:left xsi:type='s:Field'>CODE</s:left></s:item></s:filter>",
                "<s:selection><s:item><s:item xsi:type='s:SelectedItemField'><s:field>Code</s:field></s:item></s:item></s:selection>")) {
            var document = parse("""
                    <DataCompositionSchema xmlns="http://v8.1c.ru/8.1/data-composition-system/schema"
                            xmlns:s="http://v8.1c.ru/8.1/data-composition-system/settings"
                            xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance">
                        <dataSet><field><dataPath>Code</dataPath><field>Code</field></field>
                            <query>SELECT 1 AS Code, 2 AS Code2</query></dataSet>
                        <settingsVariant><s:settings><s:selection>
                            <s:item xsi:type="s:SelectedItemField"><s:field>Code</s:field></s:item>
                        </s:selection>%s</s:settings></settingsVariant>
                    </DataCompositionSchema>
                    """.formatted(dependency));
            var before = document.cloneNode(true);
            var dataset = (org.w3c.dom.Element) document.getElementsByTagName("dataSet").item(0);
            var error = assertThrows(MetadataOperationException.class, () -> DcsFieldRemoval.apply(
                    document.getDocumentElement(), dataset, "Code", (query, alias) -> "SELECT 2 AS Code2"));
            assertTrue(error.getMessage().contains("dependency"));
            assertTrue(before.isEqualNode(document));
        }
    }

    @Test
    public void nativeUpsertsFailBeforeChangesAndG5UpdatesReadBackNewValues() throws Exception {
        var service = new EdtDcsService();
        var field = new DcsUpsertCalculatedFieldRequest("Demo", "Report.Sample", "Total", "2", null);
        var param = new DcsUpsertParameterRequest("Demo", "Report.Sample", "Rate", "3", true, null, null, null);
        var nativeDoc = parse("""
                <DataCompositionSchema xmlns="http://v8.1c.ru/8.1/data-composition-system/schema">
                    <calculatedField><dataPath>Total</dataPath><expression>1</expression></calculatedField>
                    <parameter><name>Rate</name><expression>1</expression></parameter>
                </DataCompositionSchema>
                """);
        var before = nativeDoc.cloneNode(true);
        assertThrows(MetadataOperationException.class, () -> service.updateCalculatedField(nativeDoc, field));
        assertThrows(MetadataOperationException.class, () -> service.updateParameter(nativeDoc, param));
        assertTrue(before.isEqualNode(nativeDoc));
        var g5 = parse("""
                <DataCompositionSchema xmlns="http://g5.1c.ru/v8/dt/data-composition-system/schema">
                    <calculatedFields dataPath="Total" expression="1"/>
                    <parameters name="Rate" expression="1"/>
                </DataCompositionSchema>
                """);
        assertEquals("2", service.updateCalculatedField(g5, field).expression());
        assertEquals("3", service.updateParameter(g5, param).expression());
        assertEquals(1, g5.getElementsByTagName("calculatedFields").getLength());
        assertEquals(1, g5.getElementsByTagName("parameters").getLength());
        assertEquals("2", g5.getElementsByTagName("calculatedFields").item(0)
                .getAttributes().getNamedItem("expression").getNodeValue());
        assertEquals("3", g5.getElementsByTagName("parameters").item(0)
                .getAttributes().getNamedItem("expression").getNodeValue());
    }
}
