package com.codepilot1c.core.edt.forms;

import java.util.List;

/**
 * Result of managed form model mutation.
 */
public record UpdateFormModelResult(
        String projectName,
        String formFqn,
        int operationsApplied,
        List<String> operationSummaries,
        HandlerStubReport handlerStubs,
        java.util.Map<Integer,String> snapshots
) {
    public UpdateFormModelResult(String projectName, String formFqn, int operationsApplied,
            List<String> operationSummaries, HandlerStubReport handlerStubs) {
        this(projectName,formFqn,operationsApplied,operationSummaries,handlerStubs,java.util.Map.of());
    }

    public UpdateFormModelResult {
        snapshots = java.util.Map.copyOf(snapshots);
        operationSummaries = operationSummaries == null ? List.of() : List.copyOf(operationSummaries);
        handlerStubs = handlerStubs == null ? HandlerStubReport.empty() : handlerStubs;
    }

    public List<String> handlerStubsWritten() {
        return handlerStubs.written();
    }

    public List<String> handlerStubsSkippedExisting() {
        return handlerStubs.skippedExisting();
    }

    public String formatForLlm() {
        StringBuilder details = new StringBuilder();
        for (String operationSummary : operationSummaries) {
            if (operationSummary == null || operationSummary.isBlank()) {
                continue;
            }
            details.append("- ").append(operationSummary).append('\n'); //$NON-NLS-1$
        }
        snapshots.forEach((item,id) -> details.append("item_id=").append(item)
                .append(" snapshot_id=").append(id).append('\n'));
        String header = handlerStubs.header(
                "✅ Модель формы обновлена.", //$NON-NLS-1$
                "⚠️ Модель формы обновлена ЧАСТИЧНО: часть заглушек не записана (процедуры уже существуют)."); //$NON-NLS-1$
        return """
                %s
                Проект: %s
                Форма: %s
                Применено операций: %d
                %s
                %sРекомендуется проверить get_diagnostics (scope=file и scope=project).
                """.formatted(
                header,
                safe(projectName),
                safe(formFqn),
                Integer.valueOf(operationsApplied),
                details.toString(),
                handlerStubs.formatForLlm());
    }

    private String safe(String value) {
        return value == null ? "" : value; //$NON-NLS-1$
    }
}
