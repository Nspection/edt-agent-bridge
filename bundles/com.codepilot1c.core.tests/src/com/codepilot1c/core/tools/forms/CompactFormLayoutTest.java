// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.tools.forms;

import static org.junit.Assert.*;
import java.util.List;
import java.util.Map;
import org.junit.Test;
import com.codepilot1c.core.edt.forms.*;
import com.codepilot1c.core.edt.forms.InspectFormLayoutResult.FormItemNode;
import com.google.gson.*;

public class CompactFormLayoutTest {
    private final InspectFormLayoutTool tool = new InspectFormLayoutTool(new EdtFormService() {
        @Override public InspectFormLayoutResult inspectFormLayout(InspectFormLayoutRequest request) {
            FormItemNode field = new FormItemNode(2, 1, 0, "/1/2", "Масса", "FormField",
                    Map.of(), true, true, false, "Характеристики[0].Масса", "InputField",
                    Map.of("width", 12, "extInfo", Map.of("textSize", "Normal", "height", 3)), List.of());
            FormItemNode group = new FormItemNode(1, null, 0, "/1", "Итоги", "FormGroup",
                    Map.of(), true, true, false, null, null,
                    Map.of("extInfo", Map.of("titleDataPath", "Всего")), List.of(field));
            return new InspectFormLayoutResult("Project", "Form", "Form", Map.of(), 2, false, List.of(group));
        }
    });

    private JsonObject read(Map<String,Object> options) {
        var args = new java.util.HashMap<>(options);
        args.put("project", "Project");
        args.put("form_fqn", "Document.Order.Form.Form");
        var result = tool.execute(args).join();
        assertTrue(result.getErrorMessage(), result.isSuccess());
        return JsonParser.parseString(result.getContent()).getAsJsonObject();
    }

    @Test public void namesSelectNestedItemsWithoutChangingDefaultTree() {
        assertTrue(read(Map.of()).getAsJsonArray("items").get(0).getAsJsonObject().has("children"));
        var response = read(Map.of("item_names", List.of("масса")));
        var field = response.getAsJsonArray("items").get(0).getAsJsonObject();
        assertEquals("Масса", field.get("name").getAsString());
        assertEquals(1, field.get("parentId").getAsInt());
        assertFalse(field.has("children"));
        assertFalse(response.has("commands"));
        assertEquals(0, read(Map.of("item_names", List.of("Нет"))).getAsJsonArray("items").size());
    }

    @Test public void parentAndPropertiesIntersectBeforeLimiting() {
        var result = read(Map.of("parent_name", "Итоги", "max_items", 1,
                "properties", List.of("extInfo.textSize", "visible")));
        assertFalse(result.get("truncated").getAsBoolean());
        var row = result.getAsJsonArray("items").get(0).getAsJsonObject();
        assertEquals("Масса", row.get("name").getAsString());
        assertTrue(row.get("visible").getAsBoolean());
        assertFalse(row.has("dataPath"));
        var props = row.getAsJsonObject("properties");
        assertFalse(props.has("width"));
        assertEquals(1, props.getAsJsonObject("extInfo").size());
        assertEquals("Normal", props.getAsJsonObject("extInfo").get("textSize").getAsString());
        assertEquals(0, read(Map.of("parent_name", "Итоги", "item_names", List.of("Итоги")))
                .getAsJsonArray("items").size());
    }

    @Test public void bindingsIncludePageCountersAndIndexedFieldsWithoutLayoutNoise() {
        var rows = read(Map.of("bindings_only", true)).getAsJsonArray("items");
        assertEquals(2, rows.size());
        assertEquals("Всего", rows.get(0).getAsJsonObject().get("titleDataPath").getAsString());
        var field = rows.get(1).getAsJsonObject();
        assertEquals("Характеристики[0].Масса", field.get("dataPath").getAsString());
        assertFalse(field.has("properties"));
        assertTrue(read(Map.of("bindings_only", true, "max_items", 1)).get("truncated").getAsBoolean());
        assertFalse(tool.execute(Map.of("project", "P", "form_fqn", "F", "item_names", List.of())).join().isSuccess());
    }
}
