// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.metadata;

import java.util.*;
import com._1c.g5.v8.dt.form.model.Form;
import com._1c.g5.v8.dt.form.model.FormItem;
import com._1c.g5.v8.dt.form.model.Titled;
import com.codepilot1c.core.edt.forms.UpdateFormModelRequest;
import org.eclipse.emf.ecore.*;

/** Session-local, bounded scalar snapshots. No live model objects cross a transaction. */
final class FormPropertyHistory {
    private static final Map<String,Change> HISTORY = new LinkedHashMap<>();
    record State(boolean set, Object value) {}
    record Identity(String project, String form, int id, String name, String type, long bmId) {}
    record Snapshot(Identity identity, Map<String,State> values) {}
    record Change(Snapshot before, Snapshot after) {}

    private static MetadataOperationException conflict(String text) {
        return new MetadataOperationException(MetadataOperationCode.INVALID_METADATA_CHANGE,
                "restore_item conflict: " + text,false);
    }

    private static EObject extension(EObject item) {
        var feature = item.eClass().getEStructuralFeature("extInfo");
        return feature == null ? null : (EObject)item.eGet(feature);
    }

    static Snapshot capture(UpdateFormModelRequest req, FormItem item) {
        var values = new LinkedHashMap<String,State>();
        if (item instanceof Titled t) {
            var title = item.eClass().getEStructuralFeature("title");
            if (title != null) values.put("title",new State(item.eIsSet(title),new LinkedHashMap<>(t.getTitle().map())));
        }
        for (String prefix : List.of("", "extInfo.")) {
            EObject target = prefix.isEmpty() ? item : extension(item);
            if (target == null) continue;
            var f = target.eClass().getEStructuralFeature("formatted");
            if (f instanceof EAttribute && !f.isMany() && f.isChangeable() && !f.isDerived())
                values.put(prefix+"formatted",new State(target.eIsSet(f),target.eGet(f)));
        }
        long bm = item.bmGetId();
        return new Snapshot(new Identity(req.projectName(),req.formFqn(),item.getId(),item.getName(),
                item.eClass().getName(),bm),Map.copyOf(values));
    }

    static synchronized String remember(Change change) {
        if (!change.before.identity.equals(change.after.identity) || change.before.equals(change.after)) return null;
        var id = UUID.randomUUID().toString();
        if (HISTORY.size() >= 128) HISTORY.remove(HISTORY.keySet().iterator().next());
        HISTORY.put(id,change);
        return id;
    }

    static boolean restoring(UpdateFormModelRequest req) {
        boolean found = req.operations().stream().anyMatch(op -> "restoreitem".equals(
                String.valueOf(op.get("op")).replace("_","").replace("-","").toLowerCase(Locale.ROOT)));
        if (found && req.operations().size()!=1) throw conflict("restore must be a separate operation");
        return found;
    }

    static void verify(UpdateFormModelRequest req, Form form) {
        restore(req,form,false);
        var op = req.operations().get(0);
        Change change;
        synchronized (FormPropertyHistory.class) { change=HISTORY.get(op.get("snapshot_id")); }
        if (change == null) throw conflict("expired snapshot");
        var state = capture(req,FormItemTree.find(form,change.before.identity.id,null));
        for (Object key : (List<?>)op.get("restore_properties"))
            if (!change.before.values.get(key).equals(state.values.get(key))) throw conflict("readback mismatch");
    }

    static List<String> restore(UpdateFormModelRequest req, Form form, boolean apply) {
        var op = req.operations().get(0);
        if (!op.keySet().equals(Set.of("op","snapshot_id","restore_properties"))
                || !(op.get("restore_properties") instanceof List<?> keys) || keys.isEmpty()
                || new HashSet<>(keys).size()!=keys.size()) throw conflict("expected snapshot_id and unique restore_properties only");
        Change change;
        synchronized (FormPropertyHistory.class) { change=HISTORY.get(op.get("snapshot_id")); }
        if (change==null) throw conflict("unknown or expired snapshot");
        var id = change.before.identity;
        var item = FormItemTree.find(form,id.id,null);
        if (item==null) throw conflict("item missing");
        var live = capture(req,item);
        if (!live.identity.equals(id)) throw conflict("item identity changed");
        var edits = new LinkedHashMap<String,State>();
        var preview = new ArrayList<String>();
        for (Object key : keys) {
            if (!(key instanceof String name)) throw conflict("invalid property");
            State before = change.before.values.get(name), after = change.after.values.get(name);
            State current = live.values.get(name);
            if (before==null || after==null || before.equals(after)) throw conflict("not a changed property: "+name);
            if (!before.equals(current)) {
                if (!after.equals(current)) throw conflict("value changed: "+name);
                edits.put(name,before);
            }
            preview.add(id.name+" ["+id.id+"] "+name+" "+new com.google.gson.GsonBuilder()
                    .serializeNulls().create().toJson(Map.of("current",current,"restore",before)));
        }
        if (!apply) return preview;
        for (var edit : edits.entrySet()) {
            State original = edit.getValue();
            String name = edit.getKey();
            EObject target = name.startsWith("extInfo.") ? extension(item) : item;
            var feature = target.eClass().getEStructuralFeature(name.substring(name.lastIndexOf('.')+1));
            if (!original.set) target.eUnset(feature);
            else if ("title".equals(name)) {
                var titles = ((Titled)item).getTitle();
                titles.clear();
                ((Map<?,?>)original.value).forEach((k,v) -> titles.put((String)k,(String)v));
            } else target.eSet(feature,original.value);
        }
        if (!capture(req,item).values.entrySet().containsAll(edits.entrySet())) throw conflict("verification failed");
        return edits.isEmpty() ? List.of() : List.of("restore_item id="+id.id+" restored="+edits.keySet());
    }
}
