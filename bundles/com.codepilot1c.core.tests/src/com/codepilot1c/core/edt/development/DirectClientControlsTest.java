// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.development;
import org.junit.Test;import static org.junit.Assert.*;import java.util.*;
public class DirectClientControlsTest {
 @Test public void choiceFormSuggestionPassesTheDirectActionValidator() {
  var source = action("open_choices");
  source.put("expected_form", "Catalog.Items.Form.Source");
  source.put("expect", Map.of("window", "Card"));
  source.put("wait_timeout_ms", 1000);
  DirectTestClientService.validateAction(source);
  source.put("operation", "action");
  var call = DirectTestClientService.choiceFormNextCall(source, "Catalog.Items.Form.Choice", "client", "original");
  var arguments = TaskSessionService.object(call.get("arguments"));
  var action = new LinkedHashMap<>(TaskSessionService.object(arguments.get("args")));
  assertEquals("edt_form_action", arguments.get("op"));
  assertEquals("testclient", action.remove("transport"));
  assertEquals("client", action.remove("client_id"));
  assertEquals("choice-form:original", action.remove("idempotency_key"));
  assertEquals("Catalog.Items.Form.Choice", action.get("target_form"));
  assertEquals(1000, action.get("wait_timeout_ms"));
  assertFalse(action.containsKey("expect"));
  DirectTestClientService.validateAction(action);
 }

 private Map<String,Object> action(String name){return new LinkedHashMap<>(Map.of("action",name,"expected_window","Card","snapshot_id","owned","element","Field"));}
 @Test public void typedCommandsPassWithoutWeakeningInput(){for(String n:List.of("check","uncheck","tab","activate","expand","collapse","increase","decrease","open_choices"))DirectTestClientService.validateAction(action(n));var a=action("input");a.put("value",true);assertThrows(IllegalArgumentException.class,()->DirectTestClientService.validateAction(a));}
 @Test public void boundedChoiceAndSlider(){var a=action("choose_value");assertThrows(IllegalArgumentException.class,()->DirectTestClientService.validateAction(a));a.put("value","Choice");DirectTestClientService.validateAction(a);var b=action("set_position");for(Object v:List.of(-1,101,5.5,true,"50")){b.put("position",v);assertThrows(IllegalArgumentException.class,()->DirectTestClientService.validateAction(b));}b.put("position",50.0);DirectTestClientService.validateAction(b);b.put("value",true);assertThrows(IllegalArgumentException.class,()->DirectTestClientService.validateAction(b));}
 @Test public void realCalendarDateAndIrrelevantFields(){var a=action("set_date");for(String d:List.of("2026-02-30","2026-2-03","bad")){a.put("date",d);assertThrows(IllegalArgumentException.class,()->DirectTestClientService.validateAction(a));}a.put("date","2026-02-28");DirectTestClientService.validateAction(a);a.put("position",50);assertThrows(IllegalArgumentException.class,()->DirectTestClientService.validateAction(a));}
 @Test public void checkboxTableCellsAreTypedButRowMatchRemainsText(){var a=new LinkedHashMap<String,Object>(Map.of("action","table_set","table","Lines","expected_window","Card","snapshot_id","owned","row_match",Map.of("Key","A"),"cells",Map.of("Flag",true,"Text","x")));DirectTestClientService.validateAction(a);a.put("row_match",Map.of("Flag",true));assertThrows(IllegalArgumentException.class,()->DirectTestClientService.validateAction(a));a.put("row_match",Map.of("Key","A"));a.put("position",10);assertThrows(IllegalArgumentException.class,()->DirectTestClientService.validateAction(a));}
 @Test public void batchValidatesEveryTypedStepBeforeDispatch(){var one=action("check");one.remove("snapshot_id");var two=action("set_date");two.remove("snapshot_id");two.put("date","2026-02-30");var a=Map.<String,Object>of("action","batch","expected_window","Card","snapshot_id","owned","steps",List.of(one,two));assertThrows(IllegalArgumentException.class,()->DirectTestClientService.validateAction(a));}
 @Test public void calendarUiRunNeedsScalarProofBeforeLaunch(){var step=action("set_date");step.remove("snapshot_id");step.put("date","2026-02-28");step.put("expect",Map.of("window","Card"));var run=Map.<String,Object>of("project","P","base_uuid","00000000-0000-0000-0000-000000000001","idempotency_key","calendar","steps",List.of(step));assertThrows(IllegalArgumentException.class,()->UiRunService.validate(run));step.put("expect",Map.of("fields",Map.of("CalendarEcho","28.02.2026")));UiRunService.validate(run);step.put("expect",Map.of("fields",Map.of("Field","28.02.2026")));assertThrows(IllegalArgumentException.class,()->UiRunService.validate(run));}
 @Test public void fieldHelpRequiresExactFormAndDisallowsCoordinates(){
  var action=action("field_help_open");
  assertThrows(IllegalArgumentException.class,()->DirectTestClientService.validateAction(action));
  action.put("expected_form","Fixture.Form");
  DirectTestClientService.validateAction(action);
  action.put("x",40);
  assertThrows(IllegalArgumentException.class,()->DirectTestClientService.validateAction(action));
 }

 @Test public void exactObservationPathsRequireDistinctTerminalsAndLiveOrdinaryView(){
  var paths=List.of(List.of("Root","Code"),List.of("Contacts"));
  var request=new LinkedHashMap<String,Object>(Map.of("view","values","element_paths",paths,"fields",List.of("Code")));
  DirectTestClientService.validateObservationPaths(request);
  request.put("fields",List.of("Unknown"));
  assertThrows(IllegalArgumentException.class,()->DirectTestClientService.validateObservationPaths(request));
  request.put("fields",List.of("Code"));
  request.put("element_paths",List.of(List.of("Root","Code"),List.of("AnotherGroup","Code")));
  assertThrows(IllegalArgumentException.class,()->DirectTestClientService.validateObservationPaths(request));
  request.put("element_paths",paths);
  request.put("snapshot_id","saved");
  assertThrows(IllegalArgumentException.class,()->DirectTestClientService.validateObservationPaths(request));
  request.remove("snapshot_id");
  request.put("view","windows");
  assertThrows(IllegalArgumentException.class,()->DirectTestClientService.validateObservationPaths(request));
 }

 @Test public void resultingFormIsValidatedBeforeDispatch(){
  var command=action("command");
  command.put("expect",Map.of("form","Fixture.Contacts"));
  DirectTestClientService.validateAction(command);
  for(Object bad:List.of("",42,"a".repeat(1025))){
   command.put("expect",Map.of("form",bad));
   assertThrows(IllegalArgumentException.class,()->DirectTestClientService.validateAction(command));
  }
  var wait=action("wait");
  wait.remove("element");
  wait.put("expected_form","Fixture.Card");
  wait.put("expect",Map.of("form","Fixture.Contacts"));
  assertThrows(IllegalArgumentException.class,()->DirectTestClientService.validateAction(wait));
  var choice=action("open_choice_form");
  choice.put("expected_form","Fixture.Card");
  choice.put("target_form","Fixture.Choice");
  choice.put("expect",Map.of("form","Fixture.Contacts"));
  assertThrows(IllegalArgumentException.class,()->DirectTestClientService.validateAction(choice));
  var viewport=new LinkedHashMap<String,Object>(Map.of("action","table_reveal_column",
          "snapshot_id","owned","expected_window","Card","expected_form","Fixture.Card","table","Lines","column","Code"));
  DirectTestClientService.validateAction(viewport);
  viewport.put("expect",Map.of("form","Fixture.Contacts"));
  assertThrows(IllegalArgumentException.class,()->DirectTestClientService.validateAction(viewport));
 }

 @Test public void windowOnlyResultOffersAnExecutableControlReadIncludingInSummary(){
  var observed=new LinkedHashMap<String,Object>(Map.of("success",true,"scope","active_window","transport_state","usable"));
  DirectTestClientService.describeElementObservation(observed,"owned-client",Map.of());
  var next=Map.of("tool","edt.status","arguments",Map.of("op","edt_form_state","args",
          Map.of("transport","testclient","client_id","owned-client","view","elements")));
  assertEquals(next,observed.get("next_call"));
  String group=com.codepilot1c.core.mcp.host.McpCompactSurface.group(Map.of("name","edt_form_state",
          "annotations",Map.of("readOnlyHint",true)));
  assertEquals("edt."+group,next.get("tool"));
  var summary=DirectTestClientService.present(observed,Map.of("response_mode","summary","action","open"),"original");
  assertEquals(next,summary.get("next_call"));
  assertEquals("active_window",summary.get("scope"));
  var rejected=new LinkedHashMap<String,Object>(Map.of("success",false,"action_dispatched",false,
          "reason","element_snapshot_required","transport_state","usable"));
  DirectTestClientService.describeElementObservation(rejected,"owned-client",Map.of("table","Lines"));
  assertEquals(Map.of("tool","edt.status","arguments",Map.of("op","edt_form_state","args",
          Map.of("transport","testclient","client_id","owned-client","view","table","table","Lines"))),rejected.get("next_call"));
 }
}
