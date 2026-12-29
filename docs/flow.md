# Local goals and recovery

See [saved scripts](script-library.md) for `op=script`, pinned parameters and interrupted scripts.

Run the repository CLI from the checkout root. Check `health` and set `NEUROBRIDGE_PORT` when multiple clients are open. PowerShell 7 examples below use JSON arguments. The CLI also accepts `--file path.json`.

## Observe only what changed

```powershell
node scripts/agent/mcp.cjs status fields=hp,pos,biome,chat since=0
node scripts/agent/mcp.cjs status fields=hp,pos,biome,chat since=$rev
node scripts/agent/mcp.cjs call procedure/flow '{"action":"wait","goal":{"idle":true,"chat":true},"timeout":30}'
```

Set `$rev` to the last response's opaque `rev`. Replace the selected snapshot on `reset:true`. Otherwise merge changed top-level fields, delete keys returned as null and retain omitted values. An unchanged result contains only the revision. The server keeps 64 snapshots and resets on unknown revisions, changed field sets or a new client world. Available fields are pos, biome, hp, hunger, timeOfDay, phase, lightLevel, hostile, more, inventory, combat and chat. Omitting both options preserves the full response. Server-side `fields=` reduces the MCP payload. CLI `--fields` filters locally.

Standalone `verify` samples once. `wait` checks about every 200 ms. All requested item minimums, distance and Baritone idle conditions must hold together. Optional `chat:true` interrupts on new chat since the call began. It requires another condition. A call has one timeout in seconds (1–300, default 60). Damage, death, manual key or mouse button input and world changes can interrupt work.

## Run a private single-player task

```powershell
$id = [guid]::NewGuid().ToString()
$plan = @{action='run'; runId=$id; steps=@(
  @{op='collect'; items=@{'oak_log'=1}}
  @{op='craft'; items=@{'oak_planks'=4}}
)} | ConvertTo-Json -Compress -Depth 6
node scripts/agent/mcp.cjs call procedure/flow $plan
```

If remembered supplies fall short, run `node nb inspect radius=16` in the intended storage area. This opens containers and may walk. Use `walk=false` for reachable containers only. Keep the UUID before sending the plan. A run accepts 1–32 ordered steps. Each verifies its result. The response includes completed step count and the last step's evidence when available.

- Use `{"op":"mine_exit","position":[70,66,383]}` only for an excavation target in open terrain. Baritone can break and place blocks until this step ends. Use a separate ordinary goto for the surface leg.
- Visit a known waypoint with `{"op":"goto","position":[12,64,-8],"radius":2}`. Managed goto and `play route` share a Java procedure that verifies dry footing. Horizontal radius is 0–64 for Flow (default 2), maxDy 0–8 (default 1, or 0 for exact travel). When a move is needed the route searches up to 8 blocks around the target. For swimming set allowWater=true explicitly. Simple observation goals still use 3D distance.
- A background `play route` reports `target.engine=java`. Cancel it using its own `startedAtMs`. The Flow journal still pins the JS engine for saved scripts. The separate low-level `baritone/goto` tool uses Baritone's arrival test and supports `keepRunning`. Use managed routes when dry footing matters.
- `collect` takes the deficit up to each minimum (1–32 IDs, 1–2304 each). It considers up to five indexed matches per item, using remembered, loaded and reachable chests or barrels in the current dimension. If reachable stock is insufficient in memory, planning stops before any transfer. Split plans exceeding 32 transfers. Use `walk:true` for local travel or explicit routes for distant containers.
- `take` takes requested additional quantities (`scanId`, `items`, optional `timeout`) strictly from `inspected` chests/barrels recorded in that `scanId`, regardless of current inventory stock, re-verifying contents and inventory space at each chest.
- `craft` takes one target total. With `autoIntermediate: true`, Flow uses the full 2x2/3x3 inventory chain planner up to the target total (`have >= target`), reusing an open or reachable crafting table. Without `autoIntermediate`, it crafts directly without intermediate chains.
- `wait` and `verify` steps take goal fields directly, e.g. `{"op":"verify","items":{"oak_planks":4},"idle":true}`. Use these for additional conditions.

Use [play plan](gameplay.md#production-preview) for a material preview. It calls procedure/flow with action=plan and steps, without a run ID. For execution add supply to an ordinary smelt step. The parent records the required inventory before collect and keeps its child UUID through reconciliation. After a load intent, resume checks that batch instead of supplying it again. [Split smelting](gameplay.md#split-smelting) allows verified work before take.

See [Sequence](gameplay.md#sequence) for gather, travel, smelt and store. With delta=brief or delta=full, completed steps retain compact evidence by index. Older journals may have null entries for steps without evidence.

## Recover with the original UUID

```powershell
node scripts/agent/mcp.cjs call procedure/flow action=status runId=$id
```

To interrupt active work, send `action=cancel` on a second connection. Check status after a disconnect or cancellation. A pending step can still be active. A repeated identical run reads its checkpoint. Changed steps conflict. Checkpoints belong to the world, dimension and player.

Cancellation can leave completed batches in inventory. Check the cursor, grid and actual counts before resuming the same UUID. A stopped raw `mc.inv.craftGrid` may leave ingredients in the crafting table. If the table still belongs to your script and inventory has space, close it and verify the returned ingredients. A native Flow craft step can continue from a smaller deficit when the crafting grid and cursor are empty. If a pending craft has no observable progress, craft_uncertain prevents automatic repetition.

### Recovering a take

Use the parent Flow UUID for `status`, `reconcile` and `resume`. The current take has a deterministic `takeRunId`. The client stores each order in `config/neurobridge-takes/<UUID>.json` under the game directory. Keep these files with the client profile. A saved order pins the scan, world, player, dimension, items and inspected sources even after scan eviction or restart. New orders still need a live scan. The journal stores counts and pending intent and uses a checksum and atomic replacement. It cannot restore a lost world or distinguish changes by other players that exactly reproduce the expected counts.

1. After an interruption check `action=status`. Wait for any active worker to finish. Inspect `script/status.cleanupRequired`, the cursor and the crafting grid before closing a leftover menu.
2. For an interrupted take use `action=reconcile` near the original chest or barrel with the screen closed. This never withdraws items or walks. An intent needs the exact expected increase in inventory, matching decrease at the source and an empty cursor. A zero, partial or conflicting change, missing source or occupied cursor leaves the transfer unresolved. `take_recovery_required` can also mean the order journal is missing or damaged, including a legacy interrupted take without a journal. Check the original counts manually. Do not start a fresh order as a workaround.
3. After `ready`, use `action=resume` with the same parent UUID. Only the confirmed remainder may be taken. If the last transfer was recorded before Flow advanced, the child reports completion without another click.

Managed cancellation releases owned controls and navigation on the client thread. Only the original synchronized screen and menu may close automatically with a live matching player, unchanged input, empty cursor and clear crafting grid. A late or replaced screen may require manual cleanup.

For production, use `action=status runId=$id delta=brief`. After correcting a blocked step, use `action=resume runId=$id timeout=280 delta=brief`. Close a leftover furnace menu only after checking the cursor. If a transfer reports needs_check, inspect both sides before `action=reconcile`. This releases the pause. The following resume visits the station and compares both sides against the original intent before any further debit. Unresolved differences stop again. Keep the original UUID. A foreign furnace output blocks a new batch.

For collection `needs_check`, use `action=reconcile` with that UUID. It checks pending transfers and compares the remaining quantities per item with the current inventory deficits, including after the last transfer. A mismatch persists as `needs_check` with `inventory_changed`. Check both the inventory and the source containers before another attempt. Inspect the actual inventory and world for other effects or unresolved conflicts. A ready result allows `action=resume`. For blocked steps address the reported cause first. A completed replay performs no further work. Only completed outcomes set `ok:true` on progress reports, so ready also gives CLI exit code 1. There is no rollback or guarantee against abrupt process failure.

## Bounded GraalJS helpers

Use the quoted names below to run the copy shipped in the mod. Both `run` and `run-async` send only a name and a JSON object. Direct MCP clients can send `@nb/deposit {"keep":{"coal":2}}` in the `code` field of `script/eval` or `script/evalAsync`. Only these three names resolve. For custom scripts or older compatible clients, pass a file such as `mine.js` to transmit its contents. There is no automatic retry.

```powershell
node scripts/agent/mcp.cjs run '@mine' block=iron_ore item=raw_iron until=8 max=4
node scripts/agent/mcp.cjs run '@deposit' '{"keep":{"oak_planks":1}}'
node scripts/agent/mcp.cjs run '@region' '{"action":"support","region":[10,64,10,12,64,10]}'
```

Mining checks reachable blocks at or above foot level, may walk to nearby drops and stops on unverified yield. Deposit moves only listed surplus into an already open generic chest or barrel menu. Regions use ordered inclusive corners and up to 512 loaded cells. Use count, support, diff (ticks 1–600), or replace. Replacement defaults to dirt paths → gravel. Supply exact `from` and `to` for ordinary vanilla materials listed in region.js, including stone, dirt, planks and concrete. Dirt path is source-only. Use one horizontal layer, solid support and enough stock for every target. The limit is 16 reachable targets or 64 with explicit walking. Placement is checked after six ticks and the final scan reports remaining mismatches and collateral changes inside the region. Failed placement can leave a hole. Inspect reported coordinates before continuing. These scripts run outside the flow journal.

```powershell
node scripts/agent/mcp.cjs run-async '@mine' block=iron_ore item=raw_iron until=8 max=8 walk=true radius=16 minDurability=10
node scripts/agent/mcp.cjs run '@region' '{"action":"replace","region":[10,64,10,12,64,10],"from":"dirt","to":"stone"}'
```

Mining samples up to 64 candidates once, breaks at most 4 by default (max 16), and reserves 5 tool uses by default. Search radius is 1–5 or 1–32 with walking. Both scripts check Baritone settings before navigation, including short drop collection. Require `allowBreak=false`, `allowPlace=false` and empty `allowBreakAnyway`. No settings are changed. Only `walk:true` approaches distant blocks. Each such leg allows 20 seconds and a five-second stall. Check health and menus between actions. The script deadline still applies. Use asynchronous execution for long runs and inspect actual progress before retrying.

## Event waits

```json
{"action":"wait","timeout":120,"goal":{"anyOf":[{"allOf":[{"items":{"iron_ingot":32}},{"idle":true}]},{"event":"stuck","seconds":8},{"event":"chat_received"}]}}
```

The same expression goes directly on a wait step alongside `op`. Use at most 16 leaves and four group levels. Groups evaluate all leaves in the same client-thread sample about every 200 ms. `matched` lists zero-based leaf indices in traversal order. `observed` contains counts where available. Conditions can miss changes that revert between samples. A resumed wait takes a new baseline. A standalone wait observes only and leaves other work running.

| Event | Meaning |
|---|---|
| inventory_changed | Slot, count or stack data differs from the first sample |
| container_changed | External slots of the same open menu differ |
| furnace_finished | The same open furnace has empty input and nonempty output |
| block_changed, region_changed | Block state differs at position XYZ or in region with six ordered coordinates, up to 512 loaded cells per leaf |
| chat_received | Chat cursor advanced since request start |
| entity_nearby | Live entity of exact type within radius 1–32 |
| stuck | Active navigation moved less than half a block for the requested seconds |
| durability_below | Main hand has fewer than remaining uses, including missing or non-damageable items |

Use stuck and durability_below as direct alternatives in anyOf. If the expression is satisfied with either matched, the flow blocks for a decision. A chat_received match completes an ordinary condition. Use the original chat flag on a simple wait to interrupt instead.

## Routes and task memory

```json
{"action":"run","runId":"28d84bb6-681d-45cd-8a40-557c8447f334","timeout":120,"steps":[
  {"op":"goto","waypoint":"warehouse"},
  {"op":"collect","items":{"coal":4,"oak_log":2},"walk":true},
  {"op":"visit","position":[12,64,5],"block":"crafting_table"},
  {"op":"craft","items":{"torch":16},"autoIntermediate":true},
  {"op":"verify","items":{"torch":16}}
]}
```

Generate your own UUID. Named world checkpoints resolve in the current dimension before execution and stay pinned across resume. Use `fromStep:0` on goto, simple wait or verify to target the player's actual block after the first completed step. Only earlier steps are valid. Visit approaches the expected block within two blocks, checks the block ID and opens the corresponding menu. Supported stations are vanilla chests, barrels, crafting tables, furnaces, smokers and blast furnaces. Craft can opt into the existing plank and stick helper.

Collection defaults to reachable stock. With walk enabled, planning includes remembered, loaded sources less than 65 blocks from the player at planning time. The flow may replan after confirmed unavailability, skipping up to four failed sources per execution. Unconfirmed transfers still require reconciliation. A single navigation leg also obeys the configured MCP script deadline.

Use `task` with `{"action":"save","goal":"Build","next":"Collect","checkpoint":"warehouse","saveHere":true}` to atomically save a task and the current player block under that name. First use imports existing checkpoints and writes the new task plus all points into `neurobridge-mission.json`. This becomes authoritative for later task and checkpoint operations. Legacy files remain unchanged, so older mod versions will see the older values. Clearing the task preserves the points.

## Observations

Pass `since=0` and reuse each tool's own revision for health, script/status, script/watch, baritone/status and combat/status. Follow the same merge rules as status. Script status keeps startedAtMs for pinned readers. Script watch always includes event, startedAtMs and running. Omit since for fullResult and CLI --until.

Use `find --best coal oak_log` for one compact indexed match per item. To compare block states across CLI calls in the same loaded world session, run `region-save file.json x1 y1 z1 x2 y2 z2` and later `region-diff file.json`. The file must be new. The CLI reports a change count and up to eight samples. The baseline covers up to 512 loaded cells and excludes block entity contents. Changing world sessions requires a new baseline.
