# Local goals and recovery in 4.1

See [saved scripts](script-library.md) for `op=script`, pinned parameters and interrupted scripts.

Run the repository CLI from the checkout root. Check `health` and set `NEUROBRIDGE_PORT` when multiple clients are open. PowerShell 7 examples below use JSON arguments. The CLI also accepts `--file path.json`.

## Observe only what changed

```powershell
node scripts/agent/mcp.cjs status fields=hp,pos,chat since=0
node scripts/agent/mcp.cjs status fields=hp,pos,chat since=$rev
node scripts/agent/mcp.cjs call procedure/flow '{"action":"wait","goal":{"idle":true,"chat":true},"timeout":30}'
```

Set `$rev` to the last response's opaque `rev`. Replace the selected snapshot on `reset:true`. Otherwise merge changed top-level fields, delete keys returned as null and retain omitted values. An unchanged result contains only the revision. The server keeps 64 snapshots and resets on unknown revisions, changed field sets or a new client world. Available fields are pos, hp, hunger, timeOfDay, phase, lightLevel, hostile, more, inventory, combat and chat. Omitting both options preserves the full response. Server-side `fields=` reduces the MCP payload. CLI `--fields` filters locally.

Standalone `verify` samples once. `wait` checks about every 200 ms. All requested item minimums, distance and Baritone idle conditions must hold together. Optional `chat:true` interrupts on new chat since the call began. It requires another condition. A call has one timeout in seconds (1–300, default 60). Damage, death, manual key or mouse button input and world changes can interrupt work.

## Run a private single-player task

```powershell
$id = [guid]::NewGuid().ToString()
$plan = @{action='run'; runId=$id; steps=@(
  @{op='collect'; items=@{'minecraft:oak_log'=1}}
  @{op='craft'; items=@{'minecraft:oak_planks'=4}}
)} | ConvertTo-Json -Compress -Depth 6
node scripts/agent/mcp.cjs call procedure/flow $plan
```

If indexed supplies fall short, `collect` scans loaded storage once per attempt and retries planning. The radius is 6 blocks by default or 32 with `walk:true`. Reach checks still apply. Use `node scripts/agent/mcp.cjs call storage action=scan radius=64` for a wider search. Keep the UUID before sending the plan. A run accepts 1–32 ordered steps. Each verifies its result. The response includes completed step count and the last step's evidence when available.

- In 4.0 use `{"op":"mine_exit","position":[70,66,383]}` only for an excavation target in open terrain. Baritone can break and place blocks until this step ends. Use a separate ordinary goto for the surface leg.
- Visit a known waypoint with `{"op":"goto","position":[12,64,-8],"radius":2}`. Managed goto and `play route` share a Java procedure that verifies dry footing. Horizontal radius is 0–64 for Flow (default 2), maxDy 0–8 (default 1, or 0 for exact travel). When a move is needed the route searches up to 8 blocks around the target. For swimming set allowWater=true explicitly. Simple observation goals still use 3D distance.
- A background `play route` reports `target.engine=java`. Cancel it using its own `startedAtMs`. The Flow journal still pins the JS engine for saved scripts. The separate low-level `baritone/goto` tool uses Baritone's arrival test and supports `keepRunning`. Use managed routes when dry footing matters.
- `collect` takes the deficit up to each minimum (1–32 IDs, 1–2304 each). It considers up to five indexed matches per item, using fresh, loaded and reachable chests or barrels in the current dimension. If reachable stock is still insufficient after discovery, planning stops before any transfer. Split plans exceeding 32 transfers. Use `walk:true` for local travel or explicit routes for distant containers.
- `craft` takes one target total. Recipes may yield extra items in a batch. Plan intermediates explicitly unless opting into `autoIntermediate` for planks and sticks.
- `wait` and `verify` steps take goal fields directly, e.g. `{"op":"verify","items":{"minecraft:oak_planks":4},"idle":true}`. Use these for additional conditions.

Use [play plan](gameplay.md#production-preview) for a material preview. It calls procedure/flow with action=plan and steps, without a run ID. For execution add supply to an ordinary smelt step. The parent records the required inventory before collect and keeps its child UUID through reconciliation. After a load intent, resume checks that batch instead of supplying it again. [Split smelting](gameplay.md#split-smelting) allows verified work before take.

See [Sequence](gameplay.md#sequence) for gather, travel, smelt and store. With delta=brief or delta=full, completed steps retain compact evidence by index. Older journals may have null entries for steps without evidence.

## Recover with the original UUID

```powershell
node scripts/agent/mcp.cjs call procedure/flow action=status runId=$id
```

To interrupt active work, send `action=cancel` on a second connection. Check status after a disconnect or cancellation. A pending step can still be active. A repeated identical run reads its checkpoint. Changed steps conflict. Checkpoints belong to the world, dimension and player.

Cancellation can leave completed batches in inventory. Check the cursor, grid and actual counts before resuming the same UUID. A stopped raw `mc.inv.craftGrid` may leave ingredients in the crafting table. If the table still belongs to your script and inventory has space, close it and verify the returned ingredients. A native Flow craft step can continue from a smaller deficit when the crafting grid and cursor are empty. If a pending craft has no observable progress, craft_uncertain prevents automatic repetition.

For production, use `action=status runId=$id delta=brief`. After correcting a blocked step, use `action=resume runId=$id timeout=280 delta=brief`. Close a leftover furnace menu only after checking the cursor. If a transfer reports needs_check, inspect both sides before `action=reconcile`. This releases the pause. The following resume visits the station and compares both sides against the original intent before any further debit. Unresolved differences stop again. Keep the original UUID. A foreign furnace output blocks a new batch.

For collection `needs_check`, use `action=reconcile` with that UUID. It checks pending transfers and compares the remaining quantities per item with the current inventory deficits, including after the last transfer. A mismatch persists as `needs_check` with `inventory_changed`. Check both the inventory and the source containers before another attempt. Inspect the actual inventory and world for other effects or unresolved conflicts. A ready result allows `action=resume`. For blocked steps address the reported cause first. A completed replay performs no further work. Only completed outcomes set `ok:true` on progress reports, so ready also gives CLI exit code 1. There is no rollback or guarantee against abrupt process failure.

## Bounded GraalJS helpers

Use the quoted names below to run the copy shipped in the mod. Both `run` and `run-async` send only a name and a JSON object. Direct MCP clients can send `@nb/deposit {"keep":{"minecraft:coal":2}}` in the `code` field of `script/eval` or `script/evalAsync`. Only these three names resolve. For custom scripts or older compatible clients, pass a file such as `mine.js` to transmit its contents. There is no automatic retry.

```powershell
node scripts/agent/mcp.cjs run '@mine' block=minecraft:iron_ore item=minecraft:raw_iron until=8 max=4
node scripts/agent/mcp.cjs run '@deposit' '{"keep":{"minecraft:oak_planks":1}}'
node scripts/agent/mcp.cjs run '@region' '{"action":"support","region":[10,64,10,12,64,10]}'
```

Mining checks reachable blocks at or above foot level, may walk to nearby drops and stops on unverified yield. Deposit moves only listed surplus into an already open generic chest or barrel menu. Regions use ordered inclusive corners and up to 512 loaded cells. Use count, support, diff (ticks 1–600), or replace. Replacement defaults to dirt paths → gravel. Supply exact namespaced `from` and `to` for ordinary vanilla materials listed in region.js, including stone, dirt, planks and concrete. Dirt path is source-only. Use one horizontal layer, solid support and enough stock for every target. The limit is 16 reachable targets or 64 with explicit walking. Placement is checked after six ticks and the final scan reports remaining mismatches and collateral changes inside the region. Failed placement can leave a hole. Inspect reported coordinates before continuing. These scripts run outside the flow journal.

```powershell
node scripts/agent/mcp.cjs run-async '@mine' block=minecraft:iron_ore item=minecraft:raw_iron until=8 max=8 walk=true radius=16 minDurability=10
node scripts/agent/mcp.cjs run '@region' '{"action":"replace","region":[10,64,10,12,64,10],"from":"minecraft:dirt","to":"minecraft:stone"}'
```

Mining samples up to 64 candidates once, breaks at most 4 by default (max 16), and reserves 5 tool uses by default. Search radius is 1–5 or 1–32 with walking. Both scripts check Baritone settings before navigation, including short drop collection. Require `allowBreak=false`, `allowPlace=false` and empty `allowBreakAnyway`. No settings are changed. Only `walk:true` approaches distant blocks. Each such leg allows 20 seconds and a five-second stall. Check health and menus between actions. The script deadline still applies. Use asynchronous execution for long runs and inspect actual progress before retrying.

## Measured collection example

A Forge QA world held nether bricks (10 items) and prismarine crystals (9) in one barrel and amethyst shards (8) in another. Starting with none, collect four of each, then independently read the inventory and both barrels. Both traces ended with 4/4/4 carried and 6/5/4 left in storage.

| Trace | Scan | Lookup | Execute | Independent check | Calls | Tokens |
|---|---:|---:|---:|---:|---:|---:|
| Archived 3.0 alpha 4 procedure | 38 | 217 | 171 + 77 | 212 | 5 | 715 |
| 3.1 alpha 1 flow | 38 | internal | 138 | 212 | 3 | 388 |

Counts use o200k_base on MCP arguments and text responses. UUIDs change tokenization. This example excludes model reasoning, prompts, protocol overhead and setup. It measures one task and does not predict total session billing. In a separate recovery test, cancellation after one of 24 bricks followed by normal client restart, reconcile and resume transferred the remaining 23. Replaying left counts unchanged.

## Event waits (alpha 2)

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

## Routes and task memory (alpha 3)

```json
{"action":"run","runId":"28d84bb6-681d-45cd-8a40-557c8447f334","timeout":120,"steps":[
  {"op":"goto","waypoint":"warehouse"},
  {"op":"collect","items":{"coal":4,"oak_log":2},"walk":true},
  {"op":"visit","position":[12,64,5],"block":"minecraft:crafting_table"},
  {"op":"craft","items":{"torch":16},"autoIntermediate":true},
  {"op":"verify","items":{"torch":16}}
]}
```

Generate your own UUID. Named world checkpoints resolve in the current dimension before execution and stay pinned across resume. Use `fromStep:0` on goto, simple wait or verify to target the player's actual block after the first completed step. Only earlier steps are valid. Visit approaches the expected block within two blocks, checks the block ID and opens the corresponding menu. Supported stations are vanilla chests, barrels, crafting tables, furnaces, smokers and blast furnaces. Craft can opt into the existing plank and stick helper.

Collection defaults to reachable stock. With walk enabled, planning includes fresh, loaded sources less than 65 blocks from the player at planning time. The flow may replan after confirmed unavailability, skipping up to four failed sources per execution. Unconfirmed transfers still require reconciliation. A single navigation leg also obeys the configured MCP script deadline.

Use `task` with `{"action":"save","goal":"Build","next":"Collect","checkpoint":"warehouse","saveHere":true}` to atomically save a task and the current player block under that name. First use imports existing checkpoints and writes the new task plus all points into `neurobridge-mission.json`. This becomes authoritative for later task and checkpoint operations. Legacy files remain unchanged, so older mod versions will see the older values. Clearing the task preserves the points.

## Observations (alpha 4)

Pass `since=0` and reuse each tool's own revision for health, script/status, script/watch, baritone/status and combat/status. Follow the same merge rules as status. Script status keeps startedAtMs for pinned readers. Script watch always includes event, startedAtMs and running. Omit since for fullResult and CLI --until.

Use `find --best coal oak_log` for one compact indexed match per item. To compare block states across CLI calls in the same loaded world session, run `region-save file.json x1 y1 z1 x2 y2 z2` and later `region-diff file.json`. The file must be new. The CLI reports a change count and up to eight samples. The baseline covers up to 512 loaded cells and excludes block entity contents. Changing world sessions requires a new baseline.
