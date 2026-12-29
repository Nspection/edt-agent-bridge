// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.metadata;

import static org.junit.Assert.*;
import java.util.List;
import java.util.Map;
import org.junit.Test;
import com._1c.g5.v8.dt.form.model.FormFactory;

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
                "Строки[1].", "Строки[1]..Поле", "Строки[1.5].Поле", "Строки[2147483648].Поле")) {
            assertThrows(path, MetadataOperationException.class, () -> validateField(path));
        }
    }

    @Test public void indexedFieldsUseSeparateNativeSegmentsAndRequireADeclaredColumn() {
        var factory = FormFactory.eINSTANCE;
        var form = factory.createForm();
        var rows = factory.createFormAttribute();
        rows.setName("Rows");
        var amount = factory.createFormAttributeColumn();
        amount.setName("Amount");
        rows.getColumns().add(amount);
        form.getAttributes().add(rows);
        var scalar = factory.createFormAttribute();
        scalar.setName("Scalar");
        form.getAttributes().add(scalar);

        assertEquals(List.of("Rows[0]", "Amount"),
                service.indexedFieldPath(form, "Rows[0].Amount").getSegments());
        assertThrows(MetadataOperationException.class, () -> service.indexedFieldPath(form, "Rows[0].Unknown"));
        assertThrows(MetadataOperationException.class, () -> service.indexedFieldPath(form, "Scalar[0].Unknown"));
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
