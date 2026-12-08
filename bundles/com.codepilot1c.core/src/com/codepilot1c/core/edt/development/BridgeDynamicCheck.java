// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.development;

import java.util.Set;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.emf.ecore.EClass;
import org.eclipse.emf.ecore.EObject;
import com._1c.g5.v8.dt.bsl.model.BslPackage;
import com._1c.g5.v8.dt.bsl.model.Invocation;
import com._1c.g5.v8.dt.metadata.mdclass.MdClassPackage;
import com.codepilot1c.core.edt.development.dynamic.DynamicRule;
import com.e1c.g5.v8.dt.check.ICheckParameters;
import com.e1c.g5.v8.dt.check.components.BasicCheck;
import com.e1c.g5.v8.dt.check.settings.IssueSeverity;
import com.e1c.g5.v8.dt.check.settings.IssueType;

/**
 * Built-in dynamic check of the two original kinds: {@code metadata_name_prefix} and
 * {@code bsl_method_call}. Kept unchanged for backward compatibility; universal rules use
 * {@link com.codepilot1c.core.edt.development.dynamic.JavaSourceCheck}.
 */
final class BridgeDynamicCheck extends BasicCheck<Void> {
    private static final Set<String> TOP_LEVEL_TYPES = Set.of("Catalog", "Document", "DataProcessor", "Report",
            "CommonModule", "Enum", "InformationRegister", "AccumulationRegister", "AccountingRegister",
            "CalculationRegister", "BusinessProcess", "Task");
    private final DynamicRule rule;
    private final EClass metadataType;

    static void requireText(String value) {
        if (value == null || value.isBlank() || value.length() > 2000)
            throw new IllegalArgumentException("Rule text and comparison value must contain 1..2000 characters");
    }

    BridgeDynamicCheck(DynamicRule rule) {
        this.rule = rule;
        rule.validate();
        for (String text : new String[]{rule.description(), rule.message(), rule.value()})
            requireText(text);
        if (DynamicRule.KIND_METADATA_PREFIX.equals(rule.kind())) {
            if (rule.objectType() == null || !(MdClassPackage.eINSTANCE.getEClassifier(rule.objectType()) instanceof EClass type)
                    || !TOP_LEVEL_TYPES.contains(type.getName()))
                throw new IllegalArgumentException("Unsupported top-level metadata object_type");
            metadataType = type;
        } else if (DynamicRule.KIND_BSL_METHOD_CALL.equals(rule.kind()) && rule.objectType() == null) {
            metadataType = null;
        } else {
            throw new IllegalArgumentException("Expected metadata_name_prefix with object_type or bsl_method_call without object_type");
        }
    }

    DynamicRule rule() {
        return rule;
    }

    @Override public String getCheckId() { return rule.code(); }

    @Override protected void configureCheck(CheckConfigurer builder) {
        builder.title(rule.code()).description(rule.description())
                .severity(IssueSeverity.valueOf(rule.severityName())).issueType(IssueType.valueOf(rule.issueTypeName()));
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
