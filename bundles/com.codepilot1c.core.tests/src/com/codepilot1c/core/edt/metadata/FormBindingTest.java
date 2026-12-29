// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.metadata;

import static org.junit.Assert.*;
import java.util.List;
import java.util.Map;
import org.junit.Test;

public class FormBindingTest {
    private final EdtMetadataService service = new EdtMetadataService();

    private void validateField(String path) {
        service.validateNewGroupProperties(List.of(Map.of(
                "op", "add_field", "name", "План", "data_path", path)));
    }

    @Test public void indexedFieldsRequireANonNegativeRowAndAColumn() {
        validateField("Характеристики[0].Масса");
        validateField("Характеристики[123].Объем");
        validateField("Объект.Дата");
        for (String path : List.of("Строки[-1].Поле", "Строки[0]", "Строки[].Поле",
                "Строки[1].", "Строки[1]..Поле", "Строки[1.5].Поле")) {
            assertThrows(path, MetadataOperationException.class, () -> validateField(path));
        }
    }

    @Test public void pageCounterAndDividerSupportTypedReferences() {
        service.validateNewGroupProperties(List.of(
                Map.of("op", "add_group", "name", "Orders", "group_type", "Page"),
                Map.of("op", "set_item", "item_name", "Orders", "set", Map.of("extInfo.titleDataPath", "Count"))));
        service.validateNewGroupProperties(List.of(
                Map.of("op", "add_decoration", "name", "Divider", "type", "Picture", "picture", "CommonPicture.Line"),
                Map.of("op", "set_item", "item_name", "Divider", "set",
                        Map.of("pictureSize", "Stretch", "extInfo.picture", "CommonPicture.Gray"))));
    }

    @Test public void wrongReferenceKindIsRejected() {
        assertThrows(MetadataOperationException.class, () -> service.validateNewGroupProperties(List.of(
                Map.of("op", "add_decoration", "name", "Divider", "type", "Picture", "picture", "CommonPicture.Line"),
                Map.of("op", "set_item", "item_name", "Divider", "set", Map.of("picture", "Catalog.Line")))));
    }
}
