# Direct TestClient: bounded table actions

For deep forms, capture `view: "table"` with one exact `element_paths` path
ending in the table name. Pass that snapshot and exact expected_form to
standalone table_read. The path, handles and active pages are rechecked.

Use `read_mode: "cursor"` on `table_read` to avoid GET_SELECTED_ROWS and select-all.
Requires 8.5.1+. If no row initially has focus, reading starts at the first row
and reports had_current_row=false and current_row_restored=false.
Navigation can change selection. The worker checks
the return to the original row but cannot verify selection. Without a filter
or expect_count it stops after offset + max_rows and reports complete=false
and row_count=null for a bounded slice. Omit read_mode for the original behavior.
After a silent current/selected-row timeout in a standalone read, follow
observe_original_client if offered. Earlier navigation may have changed the
cursor. No operation is replayed. Take a fresh snapshot before continuing.

The optional direct transport now adds `table_read`, `table_select`, `table_add`, and `table_set` to `edt_form_action`, including inside the existing batch of up to16 steps. Existing scalar actions and the default Vanessa route remain available. Use the [first-stage setup and recovery rules](direct-testclient-stage1.md).

## Observe and address a table

Start the Bridge-owned client on a permitted, native-EQUAL test base and capture `edt_form_state transport=testclient, client_id, view=elements`. A table is addressed by its exact element name, not its caption. `edt_form_state view=table` additionally requires `table` and `columns` (1..8 unique column element names). It returns the chosen column names/titles/types and the current row, without moving the cursor or changing selection. `current_row=null` does not prove that the whole table is empty.

All table actions require the current form `snapshot_id`, exact `expected_window`, stable `idempotency_key`, and `table`. A stale/foreign snapshot or replaced table handle refuses before dispatch. Capture a new snapshot after closing/reopening a form. In a batch, each table step has its own exact window precondition.

## Actions

| Action | Arguments | Verified result |
|---|---|---|
| `table_read` | `columns` required. Optional `row_match`, `offset` (0..1000), `max_rows` (1..50, default 10) | Returns only the requested columns and page. A complete scan reports the full matching `row_count`. A partial scan reports `complete=false` and `row_count=null`. |
| `table_select` | `row_match` required | Exactly one matching selectable row; the native search is followed by exact current-row readback |
| `table_add` | `cells` required | Requires a verified baseline. An empty baseline also requires verified MultiRow selection from the exact form in an EQUAL project. Proves one distinct new current row before sending requested cell input and reads the final rows and cells back. |
| `table_set` | `row_match` and `cells` required | Refuses zero or multiple matches; verifies the row around cell focusing/edit start and verifies all requested texts after editing |

`row_match` and `cells` map **column element names** to exact displayed strings, up to8 entries. Search is exact; native wildcard matches never bypass exact readback. `cells` accepts nonempty text up to4096 characters per value. Empty writes are rejected before claim/dispatch because the native null cell result cannot reliably prove a clear. Object/reference choosing, grouped columns, boolean editors and other special editor types are outside this stage.

For read assertions, add `expect_count` (0..1000) and/or `expect_rows`. `expect_count` checks the full matching count, not the slice length. An empty native selection alone cannot pass a zero-count assertion. A proven empty scan reports `complete=true` and `row_count=0`. `expect_rows` checks exactly the returned slice as an unordered multiset, preserving duplicate rows; every expected row must have exactly the requested column keys. Existing `expect.window` and ordinary `expect.fields` still work. Reads without assertions are observations and report `postcondition_verified=false`; select/add/set have mandatory native readback.

Example inside an existing direct batch:

```json
{
  "action": "table_add",
  "expected_window": "Table items (создание) *",
  "table": "Lines",
  "cells": {"LinesItemKey": "K1", "LinesValueText": "Alpha"}
}
```

Then `table_read` with `columns=["LinesItemKey","LinesValueText"]`, `expect_count=1` and `expect_rows=[{"LinesItemKey":"K1","LinesValueText":"Alpha"}]` verifies the row. After saving and reopening the object, repeat a fresh read/assertion to verify persistence.

## Selection, limits and failures

Table reading is a journaled action on the Bridge-owned client. A flat MultiRow table is read by temporarily selecting the accessible rows. This clears previous selection and can trigger form handlers.

For a flat SingleRow table, supply the exact `expected_form` and use an EQUAL project. The reader uses native cursor navigation and verifies the boundary before reporting an exact count. It restores a provable original cursor and selection. A form opened without a current row can retain a current cursor after reading even when the empty selection has been restored. Check `had_current_row`, `current_row_restored` and `selection_restored`. If identical adjacent descriptors, an unreadable boundary or the operation budget prevents complete reading, use the returned rows as partial observations and inspect the current form before another action.

Addition observes the filtered table before `ADD_ROW`, after insertion and after editing. It must prove a distinct new current row before sending cell input. If the initial editor cannot finish without an input value, the result identifies that stage and leaves the row for inspection. An acknowledgement with unchanged visible rows leaves the data outcome unverified. Missing post-dispatch evidence leaves the original outcome unknown and blocks another mutation. Use `edt_test_client action=result` with the original `operation_id`, and observe the same client when its transport is usable.

The row and value checks apply to the current view of the form. To verify persistence, reopen the saved object and recheck its values. The supported scope excludes collapsed descendants in hierarchical or grouped tables. Bulk selection transfers native rows before JSON projection.

Limits:1000 scanned rows,50 returned rows,8 requested columns,4096 characters per text,64 KiB projected row slice; existing128 KiB request,256 KiB reply and4 MiB native receive limits also apply. Unavailable cells remain explicit null, not invented empty strings, and cannot satisfy an empty-text assertion.

Zero/duplicate matches return a known failed result with `data_changed=false` (no requested cell input was sent; selection-triggered handlers are outside that assertion); later batch steps do not run. Guard/transport failure after possible effects remains unknown and closes the channel; no automatic replay. Per-cell or final readback failure can leave partial changes. A batch is not a transaction, and stop/cleanup does not roll back data. Read the durable original result before cleanup; do not substitute a new key/client for an unknown write.
