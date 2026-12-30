// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.metadata;

import java.util.*;
import org.eclipse.emf.ecore.EObject;
import com._1c.g5.v8.dt.form.model.LabelFieldExtInfo;
import com._1c.g5.v8.dt.mcore.*;
import com._1c.g5.v8.dt.metadata.mdclass.Configuration;

final class LabelAppearance {
    private LabelAppearance() {}

    static String key(EObject owner, String name) {
        if (!(owner instanceof LabelFieldExtInfo)) return null;
        if ("font".equalsIgnoreCase(name)) return "font";
        return "textColor".equalsIgnoreCase(name) ? "textColor" : null;
    }

    static String type(String name) {
        return ("font".equals(name) ? "{height:11.0, faceName?, bold?, italic?, underline?, strikeout?, scale?}"
                : "{red:0..255, green:0..255, blue:0..255}") + " or StyleItem.<name> or null";
    }

    private static MetadataOperationException invalid(String key) {
        return new MetadataOperationException(MetadataOperationCode.INVALID_PROPERTY_VALUE,
                "Expected extInfo." + key + " as " + type(key), false);
    }

    static Object read(Object value) {
        if (value instanceof FontRef ref) value = ref.getFont();
        else if (value instanceof ColorRef ref) value = ref.getColor();
        if (value instanceof StyleAppearanceItem style && !style.eIsProxy())
            return "StyleItem." + (style.eContainer() instanceof com._1c.g5.v8.dt.metadata.mdclass.StyleItem item
                    ? item.getName() : style.getName());
        if (value instanceof ColorDef color) return Map.of("red",color.getRed(),"green",color.getGreen(),"blue",color.getBlue());
        if (value instanceof FontDef font) {
            var out = new LinkedHashMap<String,Object>();
            for (String name : List.of("height","faceName","bold","italic","underline","strikeout","scale")) {
                var attr = font.eClass().getEStructuralFeature(name);
                if (font.eIsSet(attr) || name.equals("height")) out.put(name,font.eGet(attr));
            }
            return out;
        }
        return value == null ? null : Map.of("model_type",((EObject)value).eClass().getName());
    }

    static void set(EObject owner, String name, Object value, Configuration config, boolean draft) {
        var feature = owner.eClass().getEStructuralFeature(name);
        if (value == null) { owner.eUnset(feature); return; }
        var factory = McoreFactory.eINSTANCE;
        boolean font = "font".equals(name);
        if (value instanceof String fqn && fqn.startsWith("StyleItem.") && fqn.length() > 10) {
            if (draft) return;
            if (config == null) throw invalid(name);
            var matches = config.getStyleItems().stream().filter(x -> fqn.substring(10).equalsIgnoreCase(x.getName())).toList();
            if (matches.size()!=1) throw invalid(name);
            var style = matches.get(0).getAppearanceItem();
            if (style == null || style.eIsProxy()) throw invalid(name);
            if (font && style instanceof StyleFont sf) {
                var ref = factory.createFontRef(); ref.setFont(sf); owner.eSet(feature,ref);
            } else if (!font && style instanceof StyleColor sc) {
                var ref = factory.createColorRef(); ref.setColor(sc); owner.eSet(feature,ref);
            } else throw invalid(name);
            return;
        }
        if (!(value instanceof Map<?,?> fields) || fields.isEmpty()) throw invalid(name);
        EObject def = font ? factory.createFontDef() : factory.createColorDef();
        if (!font && !fields.keySet().equals(Set.of("red","green","blue"))) throw invalid(name);
        for (var e : fields.entrySet()) {
            String k = String.valueOf(e.getKey());
            Object v = e.getValue();
            if (font && !Set.of("height","faceName","bold","italic","underline","strikeout","scale").contains(k)) throw invalid(name);
            switch (k) {
                case "faceName" -> { if (!(v instanceof String)) throw invalid(name); }
                case "bold","italic","underline","strikeout" -> { if (!(v instanceof Boolean)) throw invalid(name); }
                case "height" -> {
                    if (!(v instanceof Number n) || !Float.isFinite(n.floatValue()) || n.floatValue() <= 0) throw invalid(name);
                    v = n.floatValue();
                }
                default -> {
                    if (!(v instanceof Number n) || n.doubleValue()!=n.intValue() || n.intValue()<0
                            || (!font && n.intValue()>255)) throw invalid(name);
                    v = n.intValue();
                }
            }
            def.eSet(def.eClass().getEStructuralFeature(k),v);
        }
        owner.eSet(feature,def);
    }
}
