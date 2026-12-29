// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.tools.development;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import com.codepilot1c.core.edt.development.AgentResponses;
import com.codepilot1c.core.edt.development.FormVisualComparison;
import com.codepilot1c.core.edt.development.RuntimeConsentPolicy;
import com.codepilot1c.core.tools.AbstractTool;
import com.codepilot1c.core.tools.ToolMeta;
import com.codepilot1c.core.tools.ToolParameters;
import com.codepilot1c.core.tools.ToolResult;
import com.codepilot1c.core.tools.workspace.BackgroundJobRegistry;

@ToolMeta(name = "edt_form_visual_compare", category = "qa", mutating = true, tags = {"workspace", "edt", "sensitive"})
public final class EdtFormVisualCompareTool extends AbstractTool {
    @Override
    public String getDescription() {
        return "Batch-compare existing managed forms. baseline fixes one mode (testclient or preview), 1..24 scenarios, "
                + "exact sources, raster-relative regions, and expectations. compare takes only baseline_id and current "
                + "TestClient context when applicable. Submit before and after your changes separately, poll "
                + "edt_operation_status, and use report for the durable summary. retry_skipped takes phase=baseline or "
                + "comparison and only visits missing or safely skipped cases. Unknown navigation retains the original "
                + "TestClient operation_id for inspection. TestClient uses current verified form or opens an exact "
                + "existing object/list link, reads exact form/record and claimed state fields, and captures the uniquely "
                + "named owned native window. Provide the actual application theme and scaling each time; DPI and window "
                + "dimensions are observed. Preview uses the EDT native form body and observed EDT theme/scale/size. "
                + "Foreground color matching is confined to the region; its bounds and origin are in full raster "
                + "coordinates. Files are local; artifacts lists owned PNG paths per scenario and cleanup explicitly "
                + "deletes one baseline and its files. Baseline and compare never update the infobase, invoke save, "
                + "create records, launch clients, or automatically repeat unknown action outcomes.";
    }

    @Override
    public String getParameterSchema() {
        return """
                {
                  "type":"object","additionalProperties":false,"required":["action"],
                  "properties":{
                    "action":{"enum":["baseline","compare","retry_skipped","report","artifacts","cleanup"]},
                    "mode":{"enum":["testclient","preview"]},
                    "baseline_id":{"type":"string","format":"uuid"},
                    "phase":{"enum":["baseline","comparison"]},
                    "client_id":{"type":"string"},
                    "theme":{"type":"string","description":"Current application theme for TestClient"},
                    "scale_percent":{"type":"integer","minimum":25,"maximum":500,"description":"Current application zoom for TestClient"},
                    "scenario_id":{"type":"string"},
                    "scenarios":{"type":"array","minItems":1,"maxItems":24,"items":{
                      "type":"object","additionalProperties":false,"required":["id","source","region","expect"],
                      "properties":{
                        "id":{"type":"string","pattern":"^[A-Za-z0-9_-]{1,64}$"},
                        "source":{"oneOf":[
                          {"type":"object","additionalProperties":false,"required":["project","file_path"],
                           "properties":{"project":{"type":"string"},"file_path":{"type":"string"},"expected_project_path":{"type":"string"}}},
                          {"type":"object","additionalProperties":false,"required":["form","window_url","native_title"],
                           "properties":{"form":{"type":"string"},"window_url":{"type":"string"},"native_title":{"type":"string"},
                             "open":{"enum":["current","navigation_link"],"default":"current"},
                             "state_fields":{"type":"object","maxProperties":8,"additionalProperties":{"type":"string"}},
                             "element_path":{"type":"array","minItems":1,"maxItems":10,"items":{"type":"string"}}}}
                        ]},
                        "element":{"type":"string","description":"Optional exact element name to confirm independently of its raster region"},
                        "region":{"type":"object","additionalProperties":false,"required":["x","y","width","height"],
                           "properties":{"x":{"type":"integer","minimum":0},"y":{"type":"integer","minimum":0},
                              "width":{"type":"integer","minimum":1},"height":{"type":"integer","minimum":1}}},
                        "foreground_rgb":{"type":"string","pattern":"^#[a-fA-F0-9]{6}$"},
                        "foreground_tolerance":{"type":"integer","minimum":0,"maximum":255,"default":16},
                        "pixel_tolerance":{"type":"integer","minimum":0,"maximum":255,"default":0},
                        "expect":{"type":"object","minProperties":1,"additionalProperties":false,
                           "properties":{"max_different_pixels":{"type":"integer","minimum":0},
                             "max_abs_dx":{"type":"integer","minimum":0},"max_abs_dy":{"type":"integer","minimum":0},
                             "min_dw":{"type":"integer"},"max_dw":{"type":"integer"},
                             "min_dh":{"type":"integer"},"max_dh":{"type":"integer"},
                             "max_abs_dw":{"type":"integer","minimum":0},"max_abs_dh":{"type":"integer","minimum":0},
                             "max_color_distance":{"type":"integer","minimum":0,"maximum":255}}}
                      }
                    }}
                  },
                  "allOf":[
                    {"if":{"properties":{"action":{"const":"baseline"}}},"then":{"required":["mode","scenarios"]},"else":{"required":["baseline_id"]}},
                    {"if":{"properties":{"action":{"const":"retry_skipped"}}},"then":{"required":["phase"]}},
                    {"if":{"properties":{"action":{"const":"artifacts"}}},"then":{"required":["scenario_id"]}}
                  ]
                }
                """;
    }

    @Override
    protected CompletableFuture<ToolResult> doExecute(ToolParameters parameters) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                var args = parameters.getRaw();
                var service = FormVisualComparison.workspace();
                String action = text(args, "action");
                String json = switch (action) {
                    case "baseline", "compare", "retry_skipped" -> queue(service, args);
                    case "report" -> {
                        FormVisualComparison.fields(args, "action", "baseline_id");
                        yield AgentResponses.JSON.toJson(service.report(text(args, "baseline_id")));
                    }
                    case "artifacts" -> {
                        FormVisualComparison.fields(args, "action", "baseline_id", "scenario_id");
                        yield AgentResponses.JSON.toJson(service.artifacts(text(args, "baseline_id"), text(args, "scenario_id")));
                    }
                    case "cleanup" -> {
                        FormVisualComparison.fields(args, "action", "baseline_id");
                        yield AgentResponses.JSON.toJson(service.cleanup(text(args, "baseline_id")));
                    }
                    default -> throw new IllegalArgumentException("Unsupported visual comparison action");
                };
                return ToolResult.success(json);
            } catch (Exception error) {
                return ToolResult.failure("EDT_FORM_VISUAL_COMPARE: " + error.getMessage());
            }
        });
    }

    private static String queue(FormVisualComparison service, Map<String, Object> args) throws Exception {
        var work = service.prepare(args);
        try {
            String job = BackgroundJobRegistry.getInstance().startJob("ui-run-visual-compare", progress -> {
                try {
                    RuntimeConsentPolicy.assertToolAllowed("edt_form_visual_compare");
                    return AgentResponses.JSON.toJson(service.run(work, progress));
                } finally {
                    service.release(work);
                }
            });
            return AgentResponses.JSON.toJson(Map.of("job_id", job, "baseline_id", work.baselineId(),
                    "phase", work.phase(), "next_tool", "edt_operation_status"));
        } catch (RuntimeException unavailable) {
            service.release(work);
            throw unavailable;
        }
    }

    private static String text(Map<String, Object> args, String field) {
        if (!(args.get(field) instanceof String value) || value.isBlank()) throw new IllegalArgumentException("Missing " + field);
        return value;
    }
}
