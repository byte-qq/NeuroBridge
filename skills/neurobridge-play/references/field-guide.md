# NeuroBridge field guide

## CLI

Run Node.js 22+ inside the skill directory. Set `$mcp='scripts/mcp.cjs'` in PowerShell. Use namespaced IDs for modded items.

```powershell
node $mcp health
node $mcp call task action=get
node $mcp call world/checkpoints
node $mcp find --limit 2 gravel iron_ingot coal
node $mcp run '@open_station' x=120 y=64 z=-28 dimension=overworld
node $mcp call container/takeItem item=gravel count=32
node $mcp call gui action=close
```

## Scouting

Use one shot to survey a new spawn, compare base sites or inspect a finished build. At the first unexpected route, dive or unclear placement, stop your own step safely. Once idle, take and view an aimed shot before retrying. Use help vision. Skip routine shots.

Prefer `help scan` and `help terrain`. For a small read-only query return just the relevant cells from `mc.world.findBlocks("minecraft:cobblestone",24,8)` or `mc.world.raycast360({mode:"scene"})`. Use `node $mcp shot aimed.png maxWidth=480 grid=false 'lookAt=[120.5,65,-28.5]'` for one aimed frame. Check the returned lookAt.

## Navigation and survival

Prefer `play route` for verified dry footing. A low-level `baritone/goto` with `keepRunning:true` only starts the path. Check actual distance and reach before interacting. On a stall inspect position and block changes. Use `nearby.blocked`, `nearby.sight` and the last path to choose a safe intermediate point. Check support underfoot and room for both feet and head. A suggested alternative may differ from the actual endpoint. Change approach after two identical failures.

Save a safe exit before mining. Use `help exit` to return, `help travel` for crossings and `help boat` for docking. Keep CombatGuard enabled. Damage, low health or a guard warning alone does not end the run or justify pausing the world. Suspend the current action. Observe only while CombatGuard is in control. Once clear, check HP, hunger, threats, position, navigation and actual progress. Recover or retreat as needed, then continue the run. Never blindly resume a hazardous route. If no safe continuation exists, report the blocker. Yield to manual input and stop on unexpected world or client changes.

## Mining and exit

Near water use a dry exposed face. Set absolute minY to a suitable local floor, for example minY=63 on a level shore at Y=64. The floor does not forbid wet routes. After a dive or below_mining_limit, change the starting point.

Check food, health, tool durability, inventory space and a dry surface point away from buildings. Use `@field_ore` only for ores. Its direct Baritone call has no logging floor. For wood, check biome and visible trees first. Use `play gather` with the local species if interchangeable. If the requested species is absent, explore on the surface. Check actual gains. For an existing return path set `dig=false`. Otherwise `play exit` permits edits up to the exit, then walks home without edits. Inspect `suggestedLanding` before retrying. For interaction use `br.approachBlock(x,y,z,12)` and check visibility.

## Hunting

Use the bundled script away from pens and settlements. On a fresh profile run this from the skill folder with a sword you have.

```powershell
node nb run scripts/hunt_food.js animal=cow weapon=minecraft:iron_sword id=0 limit=3 seconds=30 aura=true follow=true
```

Choose `animal` from cow, chicken, sheep or pig. Specify the exact `weapon` item ID, `limit` (1–8) and `seconds` (1–60). For a specific animal use its numeric entity `id` and `aura=false`. With `follow=false` the script only hunts within reach. Compare older saved `@hunt_food` copies with the bundled file before relying on automatic settings. Choose a species, a small target limit and timeout. With `aura=true id=0` the script can change targets within the species. Follow tracks one eligible animal at a time. On target_stalled reassess terrain. gained is net inventory change. Avoid named animals and young. Verify `gained`, `idle` and `restored`. Do not overlap manual hunting with scripts.

## Baritone

`play route` and `hunt_food.js follow=true` temporarily set `allowBreak=false`, `allowPlace=false` and `allowBreakAnyway=[]`. The same settings protect approaches and exits during `play build`. While Builder works on a layer it can place blocks and break obstacles if NeuroBridge permits it. Pathfinding may alter nearby terrain. Check the site first. These actions leave the pathfinding timeout unchanged.

No manual `set` commands or personal preset are needed. The action restores the previous values on exit, including failure and cancellation. A concurrent manual change takes precedence. If `restored=false` or the run was interrupted, check the actual flags and navigation state before continuing.

Confirm `br.isIdle()` before starting. Read `br.setting(name)` as a string for each setting you intend to change, including `allowBreak`, `allowPlace` and `failureTimeoutMS`. Respect terrain restrictions near builds. A vein may require digging through stone. Do not relax permissions to recover a protected walk.

`play gather` uses Baritone's current pathfinding timeout (`failureTimeoutMS`). On startup and `/nb reload`, NeuroBridge sets it from `baritoneFailureTimeoutMs` in `config/neurobridge.json` (default 1000 ms). Set the config value to `0` to leave the current timeout unchanged on startup and reload.

Mine exit excavation, `field_ore` and `field_return` temporarily use 2000 ms even when the config value is `0`. In JS, use `br.enterScopedSettings("excavate" | "return_no_dig")` and always release with `br.exitScopedSettings(token)` in a `finally` block instead of hardcoding `2000`. Restore only changes still matching what the scope applied, verify `restored`, `conflicts`, `failed` and `idle`, and never retry an uncertain action automatically.

For protected walking with `mine.js` / `region.js` semantics (radius 2, wait 20/5, no terrain edits, owned-only cancellation), prefer `br.protectedApproach(x, y, z, 2, 20, 5)`. It refuses missing/unsafe settings, active foreign navigation and stale ownership without cancelling another owner's path.

Check acceptance, movement and actual inventory progress. In a finally block cancel only your active operation, restore your temporary settings unless manually changed and verify restoration even on timeout.

## Slots and inventory

Use slots for occupied player slots and durability, slots all for gaps, entities 12 for nearby drops, stock BUILD_ID for materials. Keep --full for exact IDs.

Read the current menu and slot indices. Compact slots are `[slot,id,count,extra?]`. Empty slots retain indices. Count available items and free output space. Preserve equipped gear, food and reserves. Refresh after each transfer. Confirm the selected hotbar item and actual changes. Close your menu before moving.

## Construction

Inspect terrain, support, overhead clearance and neighboring structures. Preview, budget and build bottom up. Keep fall limits and provide a safe descent. Verify details separately with `play fit`. For `cleanup_required` inspect remaining plan-owned supports. See [field projects](run-playbook.md).

`scripts/build_box.js` is a raw manual ES5 template (not managed `play` or a saved library script; it logs via `mc.log` instead of returning `{ok}` JSON). Params: `x1,y1,z1,x2,y2,z2`, `block` (default `minecraft:cobblestone`), `hollow`, `clearGrass`, `replace` (default `false`), `passes` (1–3, default 2). Limit: 125 cells. It calls `breakBlockAt(x,y,z,true)` (no `expectedId`), `placeBlockAt`, `swapSlots` and `br.gotoNear` directly without FlowGuard, checkpoints or cleanup.

## Procedures and compact reads

Use `help sequence` for multi-step work. For `procedure/collect` or `procedure/smeltIron` retain one UUID across start, advance, status and reconcile. After interruption verify effects before advancing. See [flows](flow.md).

Use `chat/read` with a cursor, `storage` with compact item filters, `gui` with one slot target and `script/watch` with compact telemetry. Pin fishing waits to the original run ID.

## Survival scripts

Check library versions and parameter contracts first. Compare saved sources with the kit before use. Compare hunt_food against the bundled script and update grass_seeds to v4+ and equip_gear to v2+ after merging local edits. Use play farm max=0 for planting from existing stock.

For wheat seeds use `@grass_seeds until=4 max=24 seconds=20`. The Baritone mine runs within eight blocks, at or above the starting feet level. Only ordinary grass in the initial patch can be broken. The script checks actual inventory and stops on the requested total, cut limit, patch boundary or deadline. Review seeds, gained, cut, reason and idle before deciding whether to move on. Do not retry automatically. A timeout can leave drops on the ground. Keep allowBreak disabled outside this operation.

- `field_scan` accepts `{"ids":["oak_log","water"],"radius":24,"limit":3}` for nearby search, or `{"box":[100,64,200,119,64,204],"ids":["dirt_path"],"limit":5}` for single-ID volume count/sample (up to 100,000 loaded cells; check `complete`). Use `field_ground` for sites.
- `field_hand` selects an item. Check expected slot contents before moving it.
- Use `collectOnly=true item=apple` for loose drops. Gather logs with Baritone.
- `field_water` takes `{"action":"fill","target":[1,63,2]}` for a source. Stow the bucket before walking.
- `shore_sow` takes `{"crop":"pumpkin_stem","tiles":[[3,64,2]]}` with soil coordinates.
- `open_station` opens the target menu. Use `store_items` only after verifying the destination.
