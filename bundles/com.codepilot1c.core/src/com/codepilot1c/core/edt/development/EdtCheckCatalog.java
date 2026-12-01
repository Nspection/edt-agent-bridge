// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.development;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.TreeMap;
import org.eclipse.core.resources.ResourcesPlugin;
import com.codepilot1c.core.internal.VibeCorePlugin;
import com.e1c.g5.v8.dt.check.settings.CheckUid;
import com.e1c.g5.v8.dt.check.settings.ICheckDescription;
import com.e1c.g5.v8.dt.check.settings.ICheckSettings;

public final class EdtCheckCatalog {
    private EdtCheckCatalog() {}

    public static Map<String,Object> read(String projectName,int offset,int limit) {
        if(offset<0 || limit<1 || limit>100) throw new IllegalArgumentException("Invalid catalog page");
        var project=ResourcesPlugin.getWorkspace().getRoot().getProject(projectName);
        if(!project.isAccessible()) throw new IllegalArgumentException("EDT project is not accessible");
        var plugin=VibeCorePlugin.getDefault();
        var nativeProject=plugin.getDtProjectManager().getDtProject(project);
        if(nativeProject==null) throw new IllegalArgumentException("EDT project model is not ready");
        var repository=plugin.getCheckRepository();
        var checks=new ArrayList<>(repository.getChecksWithDescriptions().entrySet());
        var applicable=repository.getCheckUids().getOrDefault(nativeProject,java.util.Set.of());
        checks.removeIf(check->!applicable.contains(check.getKey()));
        checks.sort(Map.Entry.comparingByKey(Comparator.comparing(CheckUid::getContributorId,
                Comparator.nullsFirst(Comparator.naturalOrder())).thenComparing(CheckUid::getCheckId)));
        int end=(int)Math.min(checks.size(),(long)offset+limit);
        var rows=new ArrayList<Map<String,Object>>();
        for(int i=offset;i<end;i++) {
            var check=checks.get(i);
            ICheckSettings settings;
            try {
                settings=repository.getSettings(check.getKey(),project);
            } catch(NoSuchElementException unavailable) {
                settings=null;
            }
            rows.add(row(check.getKey(),check.getValue(),settings));
        }
        var result=new LinkedHashMap<String,Object>();
        result.put("project",projectName);
        result.put("profile",repository.getActiveSettingsProfile(project));
        result.put("total",checks.size());
        result.put("offset",offset);
        result.put("checks",rows);
        if(end<checks.size()) result.put("next_offset",end);
        return result;
    }

    static Map<String,Object> row(CheckUid uid,ICheckDescription description,ICheckSettings settings) {
        var row=new LinkedHashMap<String,Object>();
        row.put("uid",uid.toString());
        row.put("id",uid.getCheckId());
        row.put("contributor_id",uid.getContributorId());
        row.put("title",description.getTitle());
        row.put("description",description.getDescription());
        row.put("default_enabled",description.isEnabled());
        if(description.getSeverity()!=null) row.put("default_severity",description.getSeverity().name());
        row.put("settings_available",settings!=null);
        if(settings!=null) {
            row.put("enabled",settings.isEnabled());
            if(settings.getSeverity()!=null) row.put("severity",settings.getSeverity().name());
        }
        var parameters=new TreeMap<String,Map<String,Object>>();
        description.getParameters().forEach((name,definition)->{
            var parameter=new LinkedHashMap<String,Object>();
            parameter.put("title",definition.getTitle());
            parameter.put("default_value",definition.getDefaultValue());
            if(definition.getType()!=null) parameter.put("type",definition.getType().getSimpleName());
            parameters.put(name,parameter);
        });
        if(settings!=null) settings.getParameters().forEach((name,value)->{
            var parameter=parameters.computeIfAbsent(name,key->new LinkedHashMap<>());
            parameter.put("title",value.getTitle());
            parameter.put("value",value.getValue());
            parameter.put("is_default",value.isDefault());
            if(value.getType()!=null) parameter.put("type",value.getType().getSimpleName());
        });
        row.put("parameters",parameters);
        return row;
    }
}
