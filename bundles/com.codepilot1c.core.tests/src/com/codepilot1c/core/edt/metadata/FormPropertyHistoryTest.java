// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.metadata;

import java.util.*;
import org.junit.Test;
import static org.junit.Assert.*;
import com._1c.g5.v8.dt.form.model.FormFactory;
import com.codepilot1c.core.edt.forms.UpdateFormModelRequest;

public class FormPropertyHistoryTest {
    private final FormFactory factory = FormFactory.eINSTANCE;
    @Test public void typedLabelAppearanceAndReset() {
        var ext = factory.createLabelFieldExtInfo();
        LabelAppearance.set(ext,"font",Map.of("height",11.0,"bold",true),null,false);
        var rgb = Map.of("red",1,"green",77,"blue",255);
        LabelAppearance.set(ext,"textColor",rgb,null,false);
        assertEquals(rgb,LabelAppearance.read(ext.getTextColor()));
        assertEquals(11f,((Map<?,?>)LabelAppearance.read(ext.getFont())).get("height"));
        assertThrows(MetadataOperationException.class,()->LabelAppearance.set(ext,"textColor",
                Map.of("red",1,"green",-1,"blue",15),null,false));
        assertThrows(MetadataOperationException.class,()->LabelAppearance.set(ext,"font","StyleItem.Unknown",null,false));
        LabelAppearance.set(ext,"font",null,null,false);
        assertNull(ext.getFont());
        assertEquals(rgb,LabelAppearance.read(ext.getTextColor()));
    }
    @Test public void resolveTypedStyleReferences() {
        var md=com._1c.g5.v8.dt.metadata.mdclass.MdClassFactory.eINSTANCE;
        var mc=com._1c.g5.v8.dt.mcore.McoreFactory.eINSTANCE;
        var config=md.createConfiguration();
        var ext=factory.createLabelFieldExtInfo();
        var font=md.createStyleItem();
        font.setName("Header");
        font.setAppearanceItem(mc.createStyleFont());
        config.getStyleItems().add(font);
        var color=md.createStyleItem();
        color.setName("Highlight");
        color.setAppearanceItem(mc.createStyleColor());
        config.getStyleItems().add(color);
        LabelAppearance.set(ext,"font","StyleItem.Header",config,false);
        LabelAppearance.set(ext,"textColor","StyleItem.Highlight",config,false);
        assertEquals("StyleItem.Header",LabelAppearance.read(ext.getFont()));
        assertEquals("StyleItem.Highlight",LabelAppearance.read(ext.getTextColor()));
        assertThrows(MetadataOperationException.class,()->LabelAppearance.set(ext,"font","StyleItem.Highlight",config,false));
    }
    @Test public void selectiveRestorePreservesWhitespaceAndRejectsConcurrentChanges() {
        var form=factory.createForm();
        var item=factory.createDecoration();
        item.setId(40);item.setName("Caption");form.getItems().add(item);
        item.setExtInfo(factory.createLabelDecorationExtInfo());
        item.getTitle().put("ru","  <b>Текст</b>  ");
        item.getTitle().put("en"," Text ");
        var req=new UpdateFormModelRequest("P","F",List.of());
        var before=FormPropertyHistory.capture(req,item);
        item.getTitle().clear();item.getTitle().put("ru","новый");
        var after=FormPropertyHistory.capture(req,item);
        String id=FormPropertyHistory.remember(new FormPropertyHistory.Change(before,after));
        var restore=new UpdateFormModelRequest("P","F",List.of(Map.of("op","restore_item","snapshot_id",id,"restore_properties",List.of("title"))));
        assertTrue(FormPropertyHistory.restoring(restore));
        assertTrue(FormPropertyHistory.restore(restore,form,false).get(0).contains("Text"));
        assertEquals("новый",item.getTitle().get("ru"));
        item.getTitle().put("ru","user");
        assertThrows(MetadataOperationException.class,()->FormPropertyHistory.restore(restore,form,true));
        assertEquals("user",item.getTitle().get("ru"));
        item.getTitle().put("ru","новый");
        var sibling=factory.createDecoration(); sibling.setId(41);sibling.setName("Other");form.getItems().add(sibling);
        sibling.getTitle().put("ru","other");
        FormPropertyHistory.restore(restore,form,true);
        FormPropertyHistory.verify(restore,form);
        assertEquals("  <b>Текст</b>  ",item.getTitle().get("ru"));
        assertEquals(" Text ",item.getTitle().get("en"));
        assertEquals("other",sibling.getTitle().get("ru"));
        assertTrue(FormPropertyHistory.restore(restore,form,true).isEmpty());
        form.getItems().remove(item);
        assertThrows(MetadataOperationException.class,()->FormPropertyHistory.restore(restore,form,true));
    }
}
