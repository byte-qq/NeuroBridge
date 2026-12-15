# NeuroBridge field guide

## CLI

Run Node.js 22+ inside the skill directory. Set `$mcp='scripts/mcp.cjs'` in PowerShell. Use namespaced IDs for modded items.

```powershell
node $mcp health
node $mcp call task action=get
node $mcp call world/checkpoints
node $mcp find --limit 2 gravel iron_ingot coal
node $mcp run '@open_station' x=120 y=64 z=-28 dimension=minecraft:overworld
node $mcp call container/takeItem item=gravel count=32
node $mcp call gui action=close
```

## Scouting

Prefer `help scan` and `help terrain`. For a small read-only query return just the relevant cells from `mc.world.findBlocks("minecraft:cobblestone",24,8)` or `mc.world.raycast360({mode:"scene"})`. Use `node $mcp shot aimed.png maxWidth=480 grid=false 'lookAt=[120.5,65,-28.5]'` for one aimed frame. Check the returned lookAt.

## Navigation and survival

Prefer `play route` for verified dry footing. A low-level `baritone/goto` with `keepRunning:true` only starts the path. Check actual distance and reach before interacting. On a stall inspect position and block changes. Use `nearby.blocked`, `nearby.sight` and the last path to choose a safe intermediate point. Check support underfoot and room for both feet and head. A suggested alternative may differ from the actual endpoint. Change approach after two identical failures.

Save a safe exit before mining. Use `help exit` to return, `help travel` for crossings and `help boat` for docking. Stop on manual intervention, damage, world changes or guard warnings.

## Mining and exit

Check food, health, tool durability, inventory space and a dry surface point away from buildings. Use Baritone for resources including wood. Check actual gains. For an existing return path set `dig=false`. Otherwise `play exit` permits edits up to the exit, then walks home without edits. Inspect `suggestedLanding` before retrying. For interaction use `br.approachBlock(x,y,z,12)` and check visibility.

## Hunting

Use `@hunt_food` v5+ only away from pens and settlements. Choose a species, a small target limit and timeout. With `aura=true id=0` the script can change targets within the species. Follow tracks the species too. Avoid named animals and young. Verify `gained`, `idle` and `restored`. Do not overlap manual hunting with scripts.

## Baritone

Confirm `br.isIdle()` before starting. Read `br.setting(name)` as a string for each setting you intend to change, including `allowBreak`, `allowPlace` and `failureTimeoutMS`. Respect terrain restrictions near builds. A vein may require digging through stone. Do not relax permissions to recover a protected walk.

Check acceptance, movement and actual inventory progress. In a finally block cancel only your active operation, restore your temporary settings unless manually changed and verify restoration even on timeout.

## Slots and inventory

Read the current menu and slot indices. Compact slots are `[slot,id,count,extra?]`. Empty slots retain indices. Count available items and free output space. Preserve equipped gear, food and reserves. Refresh after each transfer. Confirm the selected hotbar item and actual changes. Close your menu before moving.

## Construction

Inspect terrain, support, overhead clearance and neighboring structures. Preview, budget and build bottom up. Keep fall limits and provide a safe descent. Verify details separately with `play fit`. For `cleanup_required` inspect remaining plan-owned supports. See [field projects](run-playbook.md).

## Procedures and compact reads

Use `help sequence` for multi-step work. For `procedure/collect` or `procedure/smeltIron` retain one UUID across start, advance, status and reconcile. After interruption verify effects before advancing. See [flows](flow.md).

Use `chat/read` with a cursor, `storage` with compact item filters, `gui` with one slot target and `script/watch` with compact telemetry. Pin fishing waits to the original run ID.

## Survival scripts

Check library versions and parameter contracts first.

- `field_scan` accepts `{"ids":["oak_log","water"],"radius":24,"limit":3}`. Use `field_ground` for sites.
- `field_hand` selects an item. Check expected slot contents before moving it.
- Use `collectOnly=true item=apple` for loose drops. Gather logs with Baritone.
- `field_water` takes `{"action":"fill","target":[1,63,2]}` for a source. Stow the bucket before walking.
- `shore_sow` takes `{"crop":"pumpkin_stem","tiles":[[3,64,2]]}` with soil coordinates.
- `open_station` opens the target menu. Use `store_items` only after verifying the destination.
