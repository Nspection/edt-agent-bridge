package com.codepilot1c.core.tools.forms;
import com.codepilot1c.core.tools.ToolResult;
import com.codepilot1c.core.tools.ToolParameters;
import com.codepilot1c.core.tools.ToolMeta;
import com.codepilot1c.core.tools.AbstractTool;

import java.util.Map;
import java.util.concurrent.CompletableFuture;

import com.codepilot1c.core.edt.forms.EdtFormService;
import com.codepilot1c.core.edt.forms.InspectFormLayoutRequest;
import com.codepilot1c.core.edt.forms.InspectFormLayoutResult;
import com.codepilot1c.core.edt.metadata.MetadataOperationException;
import com.codepilot1c.core.logging.LogSanitizer;
import com.codepilot1c.core.logging.VibeLogger;
import com.google.gson.Gson;

/**
 * Tool for headless managed form layout inspection via EDT BM API.
 */
@ToolMeta(name = "inspect_form_layout", category = "forms", tags = {"read-only", "workspace", "edt"})
public class InspectFormLayoutTool extends AbstractTool {

    private static final VibeLogger.CategoryLogger LOG = VibeLogger.forClass(InspectFormLayoutTool.class);
    private static final Gson GSON = new Gson();

    private static final String SCHEMA = """
            {
              "type": "object",
              "properties": {
                "project": {
                  "type": "string",
                  "description": "Имя EDT проекта, содержащего уже существующую форму"
                },
                "form_fqn": {
                  "type": "string",
                  "description": "FQN существующей формы, например Document.РасходнаяНакладная.Form.ФормаДокумента"
                },
                "include_properties": {
                  "type": "boolean",
                  "description": "Включить scalar-свойства узлов; группы также возвращают properties.extInfo и extInfoType для проверки безопасного patch"
                },
                "include_titles": {
                  "type": "boolean",
                  "description": "Включить мультиязычные заголовки элементов и групп"
                },
                "include_invisible": {
                  "type": "boolean",
                  "description": "Включить невидимые элементы, если нужно полное дерево формы"
                },
                "item_names": {
                  "type": "array", "items": {"type":"string"}, "minItems": 1,
                  "description": "Точные имена без учёта регистра. Возвращает плоский список items без children и commands."
                },
                "parent_name": {
                  "type":"string", "description":"Только непосредственные дети указанной группы. Совмещается с item_names."
                },
                "properties": {
                  "type":"array", "items":{"type":"string"}, "minItems":1,
                  "description":"Оставить указанные свойства узла и модели, например visible, dataPath, width, extInfo.textSize. id, parentId, name и kind сохраняются."
                },
                "bindings_only": {
                  "type":"boolean",
                  "description":"Плоский список только с привязками dataPath, titleDataPath и commandRef. Несовместимо с properties. Фильтры применяются до max_items, обход до 10000, глубина по умолчанию 64 для выборки."
                },
                "max_depth": {
                  "type": "integer",
                  "description": "Максимальная глубина обхода дерева элементов формы (1..64)"
                },
                "max_items": {
                  "type": "integer",
                  "description": "Максимальное количество узлов формы в ответе (1..10000)"
                }
              },
              "required": ["project", "form_fqn"]
            }
            """; //$NON-NLS-1$

    private final EdtFormService formService;

    public InspectFormLayoutTool() {
        this(new EdtFormService());
    }

    InspectFormLayoutTool(EdtFormService formService) {
        this.formService = formService;
    }

    @Override
    public String getDescription() {
        return "Читает структуру уже существующей управляемой формы через EDT BM API: дерево элементов, dataPath, команды и свойства. Используй перед mutate_form_model или apply_form_recipe, когда нужно понять текущий layout. Не создает новую форму; для этого есть create_form."; //$NON-NLS-1$
    }

    @Override
    public String getParameterSchema() {
        return SCHEMA;
    }

    @Override
    protected CompletableFuture<ToolResult> doExecute(ToolParameters params) {
        return CompletableFuture.supplyAsync(() -> {
            Map<String, Object> parameters = params.getRaw();
            String opId = LogSanitizer.newId("inspect-form-layout"); //$NON-NLS-1$
            long startedAt = System.currentTimeMillis();
            LOG.info("[%s] START inspect_form_layout", opId); //$NON-NLS-1$
            try {
                String project = asString(parameters.get("project")); //$NON-NLS-1$
                String formFqn = asString(parameters.get("form_fqn")); //$NON-NLS-1$
                boolean includeProperties = asBoolean(parameters.get("include_properties"), true); //$NON-NLS-1$
                boolean includeTitles = asBoolean(parameters.get("include_titles"), true); //$NON-NLS-1$
                boolean includeInvisible = asBoolean(parameters.get("include_invisible"), true); //$NON-NLS-1$
                int maxDepth = asInt(parameters.get("max_depth"), 12); //$NON-NLS-1$
                int maxItems = asInt(parameters.get("max_items"), 2000); //$NON-NLS-1$

                FormLayoutProjection projection = new FormLayoutProjection(parameters);
                InspectFormLayoutRequest request = new InspectFormLayoutRequest(
                        project,
                        formFqn,
                        includeProperties || Boolean.TRUE.equals(parameters.get("bindings_only")),
                        includeTitles,
                        includeInvisible,
                        projection.active() && !parameters.containsKey("max_depth") ? 64 : maxDepth,
                        projection.scanLimit(maxItems));
                InspectFormLayoutResult result = formService.inspectFormLayout(request);
                LOG.info("[%s] SUCCESS in %s form=%s items=%d truncated=%s", //$NON-NLS-1$
                        opId,
                        LogSanitizer.formatDuration(System.currentTimeMillis() - startedAt),
                        result.formFqn(),
                        Integer.valueOf(result.totalItems()),
                        Boolean.valueOf(result.truncated()));
                return ToolResult.success(GSON.toJson(projection.apply(result, request, maxItems)), ToolResult.ToolResultType.SEARCH_RESULTS);
            } catch (MetadataOperationException e) {
                LOG.warn("[%s] FAILED in %s: %s (%s)", opId, //$NON-NLS-1$
                        LogSanitizer.formatDuration(System.currentTimeMillis() - startedAt),
                        e.getMessage(),
                        e.getCode());
                return ToolResult.failure("[" + e.getCode() + "] " + e.getMessage()); //$NON-NLS-1$ //$NON-NLS-2$
            } catch (Exception e) {
                LOG.error("[" + opId + "] inspect_form_layout failed", e); //$NON-NLS-1$ //$NON-NLS-2$
                return ToolResult.failure("Ошибка inspect_form_layout: " + e.getMessage()); //$NON-NLS-1$
            }
        });
    }

    private String asString(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private boolean asBoolean(Object value, boolean defaultValue) {
        if (value == null) {
            return defaultValue;
        }
        if (value instanceof Boolean bool) {
            return bool.booleanValue();
        }
        String text = String.valueOf(value).trim();
        if (text.isEmpty()) {
            return defaultValue;
        }
        return Boolean.parseBoolean(text);
    }

    private int asInt(Object value, int defaultValue) {
        if (value == null) {
            return defaultValue;
        }
        if (value instanceof Number number) {
            return number.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(value).trim());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }
}
