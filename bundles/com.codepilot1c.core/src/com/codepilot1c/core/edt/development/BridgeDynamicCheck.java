// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.development;

import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.emf.ecore.EClass;
import org.eclipse.emf.ecore.EObject;
import com._1c.g5.v8.dt.bsl.model.BslPackage;
import com._1c.g5.v8.dt.bsl.model.Invocation;
import com._1c.g5.v8.dt.metadata.mdclass.MdClassPackage;
import com.e1c.g5.v8.dt.check.ICheckParameters;
import com.e1c.g5.v8.dt.check.components.BasicCheck;
import com.e1c.g5.v8.dt.check.settings.IssueSeverity;
import com.e1c.g5.v8.dt.check.settings.IssueType;

/** A persisted definition is compiled against the EDT model before registration. */
final class BridgeDynamicCheck extends BasicCheck<Void> {
    record Definition(String code, String description, String message, String kind, String objectType, String value) {}
    private final Definition rule;
    private final EClass metadataType;

    static void requireText(String value) {
        if (value == null || value.isBlank() || value.length() > 2000)
            throw new IllegalArgumentException("Rule text and comparison value must contain 1..2000 characters");
    }

    BridgeDynamicCheck(Definition rule) {
        this.rule = rule;
        if (rule.code() == null || !rule.code().matches("[A-Za-z][A-Za-z0-9_.-]{0,79}"))
            throw new IllegalArgumentException("Invalid rule code");
        for (String text : new String[]{rule.description(), rule.message(), rule.value()})
            requireText(text);
        if ("metadata_name_prefix".equals(rule.kind())) {
            if (rule.objectType() == null || !(MdClassPackage.eINSTANCE.getEClassifier(rule.objectType()) instanceof EClass type)
                    || !java.util.Set.of("Catalog","Document","DataProcessor","Report","CommonModule","Enum","InformationRegister",
                            "AccumulationRegister","AccountingRegister","CalculationRegister","BusinessProcess","Task").contains(type.getName()))
                throw new IllegalArgumentException("Unsupported top-level metadata object_type");
            metadataType = type;
        } else if ("bsl_method_call".equals(rule.kind()) && rule.objectType() == null) {
            metadataType = null;
        } else {
            throw new IllegalArgumentException("Expected metadata_name_prefix with object_type or bsl_method_call without object_type");
        }
    }

    @Override public String getCheckId() { return rule.code(); }

    @Override protected void configureCheck(CheckConfigurer builder) {
        builder.title(rule.code()).description(rule.description()).severity(IssueSeverity.MINOR).issueType(IssueType.CODE_STYLE);
        builder.parameter("value", String.class, rule.value(), "Comparison value");
        if (metadataType == null) builder.module().checkedObjectType(BslPackage.Literals.INVOCATION);
        else builder.topObject(metadataType).checkTop();
    }

    @Override protected void check(Object object, ResultAcceptor acceptor, ICheckParameters parameters, IProgressMonitor monitor) {
        if (monitor.isCanceled()) return;
        String value = parameters.getString("value");
        if (value == null || value.isEmpty()) return;
        if (metadataType == null && object instanceof Invocation call && call.getMethodAccess() != null) {
            if (value.equalsIgnoreCase(call.getMethodAccess().getName())) acceptor.addIssue(rule.message(), call.getMethodAccess());
        } else if (metadataType != null && object instanceof EObject md && metadataType.isInstance(md)) {
            var name = metadataType.getEStructuralFeature("name");
            if (md.eGet(name) instanceof String text && text.startsWith(value)) acceptor.addIssue(rule.message(), name);
        }
    }
}
