// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.tools.forms;

import java.util.*;
import com.codepilot1c.core.edt.forms.InspectFormLayoutRequest;
import com.codepilot1c.core.edt.forms.InspectFormLayoutResult;
import com.codepilot1c.core.edt.forms.InspectFormLayoutResult.FormItemNode;

final class FormLayoutProjection {
    private final Set<String> names;

    private final boolean bindings;
    private final String parent;
    private final Set<String> properties;

    FormLayoutProjection(Map<String, Object> args) {
        Object group = args.get("parent_name");
        if (group != null && (!(group instanceof String) || group.toString().isBlank())) {
            throw new IllegalArgumentException("parent_name: expected group name");
        }
        parent = group == null ? null : group.toString().trim();
        properties = strings(args, "properties");
        bindings = Boolean.TRUE.equals(args.get("bindings_only"));
        if (bindings && !properties.isEmpty()) {
            throw new IllegalArgumentException("bindings_only conflicts with properties");
        }
        names = strings(args, "item_names");
    }

    private static Set<String> strings(Map<String, Object> args, String key) {
        Set<String> values = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        if (!args.containsKey(key)) return values;
        if (!(args.get(key) instanceof List<?> list) || list.isEmpty()) {
            throw new IllegalArgumentException(key + ": expected non-empty array");
        }
        for (Object item : list) {
            if (!(item instanceof String value) || value.isBlank()) {
                throw new IllegalArgumentException(key + ": expected non-empty strings");
            }
            values.add(value.trim());
        }
        return values;
    }

    boolean active() {
        return bindings || !names.isEmpty() || parent != null || !properties.isEmpty();
    }

    int scanLimit(int limit) {
        return active() && limit > 0 && limit <= 10000 ? 10000 : limit;
    }

    Object apply(InspectFormLayoutResult source, InspectFormLayoutRequest request, int limit) {
        if (!active()) return source;
        var rows = new ArrayList<Map<String, Object>>();
        collect(source.items(), null, rows);
        int count = Math.min(rows.size(), limit > 0 ? limit : request.effectiveMaxItems());
        return Map.of("projectName", source.projectName(), "formFqn", source.formFqn(),
                "totalItems", count, "truncated", source.truncated() || count < rows.size(),
                "items", rows.subList(0, count));
    }

    private void collect(List<FormItemNode> nodes, String group, List<Map<String, Object>> rows) {
        for (var node : nodes) {
            if ((parent == null || parent.equalsIgnoreCase(group))
                    && (names.isEmpty() || node.name() != null && names.contains(node.name()))) {
                var result = row(node);
                if (result != null) rows.add(result);
            }
            collect(node.children(), node.name(), rows);
        }
    }

    private Map<String, Object> row(FormItemNode node) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", node.id());
        out.put("parentId", node.parentId());
        out.put("name", node.name());
        out.put("kind", node.kind());
        if (bindings) {
            Object ext = node.properties().get("extInfo");
            Object title = ext instanceof Map<?, ?> map ? map.get("titleDataPath") : null;
            if (node.dataPath() != null && !node.dataPath().isBlank()) out.put("dataPath", node.dataPath());
            if (node.commandRef() != null && !node.commandRef().isBlank()) out.put("commandRef", node.commandRef());
            if (title instanceof String path && !path.isBlank()) out.put("titleDataPath", path);
            return out.containsKey("dataPath") || out.containsKey("commandRef") || out.containsKey("titleDataPath")
                    ? out : null;
        }
        if (properties.isEmpty() || properties.contains("dataPath")) out.put("dataPath", node.dataPath());
        if (properties.isEmpty() || properties.contains("commandRef")) out.put("commandRef", node.commandRef());
        if (properties.contains("title")) out.put("title", node.title());
        if (properties.contains("visible")) out.put("visible", node.visible());
        if (properties.contains("enabled")) out.put("enabled", node.enabled());
        if (properties.contains("readOnly")) out.put("readOnly", node.readOnly());
        if (properties.contains("fieldType")) out.put("fieldType", node.fieldType());
        if (properties.contains("eventHandlers")) out.put("eventHandlers", node.eventHandlers());
        if (properties.contains("path")) out.put("path", node.path());
        if (properties.contains("indexInParent")) out.put("indexInParent", node.indexInParent());
        var selected = select(node.properties(), "");
        if (!selected.isEmpty()) out.put("properties", selected);
        return out;
    }

    private Map<String, Object> select(Map<?, ?> source, String prefix) {
        Map<String, Object> selected = new LinkedHashMap<>();
        source.forEach((key, value) -> {
            String path = prefix + key;
            if (properties.isEmpty() || properties.contains(path)) {
                selected.put(key.toString(), value);
            } else if (value instanceof Map<?, ?> nested) {
                var children = select(nested, path + ".");
                if (!children.isEmpty()) selected.put(key.toString(), children);
            }
        });
        return selected;
    }
}
