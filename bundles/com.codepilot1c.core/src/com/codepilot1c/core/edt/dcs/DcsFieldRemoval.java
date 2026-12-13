// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.dcs;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiFunction;

import javax.xml.XMLConstants;
import org.w3c.dom.Element;

import com.codepilot1c.core.edt.metadata.MetadataOperationCode;
import com.codepilot1c.core.edt.metadata.MetadataOperationException;

/** Native EDT Template.dcs uses singular child elements rather than model attributes. */
final class DcsFieldRemoval {
    private static final String SCHEMA = "http://v8.1c.ru/8.1/data-composition-system/schema";
    private static final String SETTINGS = "http://v8.1c.ru/8.1/data-composition-system/settings";

    private DcsFieldRemoval() {}

    static boolean nativeSchema(Element node) {
        return SCHEMA.equals(node.getNamespaceURI());
    }

    static boolean matches(Element node, String kind) {
        if (!nativeSchema(node)) return kind.equals(node.getLocalName());
        return (switch (kind) {
            case "dataSets" -> "dataSet";
            case "calculatedFields" -> "calculatedField";
            case "parameters" -> "parameter";
            case "settingsVariants" -> "settingsVariant";
            default -> kind;
        }).equals(node.getLocalName());
    }

    private static List<Element> children(Element parent, String name) {
        var result = new ArrayList<Element>();
        for (var node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node instanceof Element child && name.equals(child.getLocalName())
                    && parent.getNamespaceURI().equals(child.getNamespaceURI())) result.add(child);
        }
        return result;
    }

    static String text(Element parent, String name) {
        var values = children(parent, name);
        return values.isEmpty() ? "" : values.get(0).getTextContent().trim();
    }

    private static MetadataOperationException invalid(String reason) {
        return new MetadataOperationException(MetadataOperationCode.INVALID_METADATA_CHANGE, reason, false);
    }

    static String apply(Element root, Element dataset, String path, BiFunction<String, String, String> remove) {
        var matches = new ArrayList<Element>();
        for (var source : children(root, "dataSet")) {
            for (var field : children(source, "field")) {
                if (path.equalsIgnoreCase(text(field, "dataPath"))) matches.add(field);
            }
        }
        if (matches.size() != 1 || matches.get(0).getParentNode() != dataset) {
            throw invalid("Missing or ambiguous dataset field " + path);
        }
        Element field = matches.get(0);
        String column = text(field, "field");
        var queries = children(dataset, "query");
        if (queries.size() != 1 || column.isEmpty()) throw invalid("Expected one query and a mapped field");
        String result;
        try {
            result = remove.apply(queries.get(0).getTextContent(), column);
        } catch (IllegalArgumentException e) {
            throw invalid(e.getMessage());
        }
        for (var variant : children(root, "settingsVariant")) {
            var selections = variant.getElementsByTagNameNS(SETTINGS, "selection");
            for (int i = 0; i < selections.getLength(); i++) {
                var selection = (Element) selections.item(i);
                for (var item : children(selection, "item")) {
                    String type = item.getAttributeNS(XMLConstants.W3C_XML_SCHEMA_INSTANCE_NS_URI, "type");
                    if ("SelectedItemField".equals(type.substring(type.indexOf(':') + 1))
                            && path.equalsIgnoreCase(text(item, "field"))) selection.removeChild(item);
                }
            }
        }
        dataset.removeChild(field);
        queries.get(0).setTextContent(result);
        return result;
    }
}
