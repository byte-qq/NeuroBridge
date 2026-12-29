# Gameplay procedures

In a raw script, use `mc.player.forward(120, "portal:minecraft:the_nether")` to allow a single portal crossing to the named dimension within 120 ticks. Check the returned result. This permission does not survive death or respawn. Flow stops on world change.

Use these commands from the project root or the assembled skill root. Check the client, world and permissions first. Replace example coordinates with observed integer block positions. PowerShell examples assume PowerShell 7.3+ for inline JSON. Use `--file args.json` for larger arguments or older shells.

```powershell
$env:NEUROBRIDGE_HOST='127.0.0.1'
$env:NEUROBRIDGE_PORT='25566'
$cli='scripts/agent/mcp.cjs'
node $cli start
```

Outside [Sequence](#sequence) and [Mine exit](#mine-exit), `play` runs one bundled procedure under the private single-player Flow guard. It requires an idle Baritone and no other input owner. The CLI starts `script/library` with `action=playAsync`, the procedure name and `data.args`. It watches that exact `startedAtMs`, retrieves a full result if necessary and exits nonzero on failure. Direct MCP callers can also use synchronous `action=play` for short tasks. These procedures have no replay journal. Saved library scripts have a [separate contract](script-library.md).

Bundled gameplay procedures accept `seconds` (1–280, default 90). This is a soft budget checked between actions. The guard stops the script at 300 seconds, on manual input, damage, death, combat or world changes. Where supported, `attempts` is 1 or 2, default 2. A top-level coordinate may be a quoted `$point:name` in the current dimension. Nested coordinate lists use literal numbers. An open GUI blocks ordinary actions.

## Start

Use combat trace after unexpected movement. It includes up to 120 active ticks and the previous death snapshot. Normal status stays compact.

Keep CombatGuard enabled. Damage, low health or a guard warning alone does not end the run or justify pausing the world. Suspend the current action. Observe only while CombatGuard is in control. Once clear, check HP, hunger, threats, position, navigation and actual progress. Recover or retreat as needed, then continue the run. Never blindly resume a hazardous route. If no safe continuation exists, report the blocker. Yield to manual input and stop on unexpected world or client changes.

Use `start` or `status fields=pos,biome` for local conditions. Local terrain and visible trees can help you choose what to gather. Missing biome means unavailable.

`target.engine` identifies the restricted JS runtime (graaljs). `target.contract` is the API version. Check `runtime.version` for the engine package version and `runtime.mode` for access restrictions. If `runtime.available` is false, stop before running scripts. If a saved flow reports `engine_unavailable`, restore the matching runtime before resuming the same UUID. Compact entity distances may be rounded. Use `--full` for exact values.

Run `node scripts/agent/mcp.cjs start` once. It reads health, world name, dimension, point names, station checks and script versions on one connection. It neither moves nor changes settings. If the world is absent or a script is running, stop. Check the expected world by name and known points. Use `lib info NAME` for one signature and `lib places` only for coordinates. Use `api METHOD` or `help TOPIC` locally. Use `list script/watch` or `list script/watch,inv/craftRecipe` for server-filtered schemas. Reuse earlier results.

## Local catalog

Set `NEUROBRIDGE_STATE` to a writable state directory (or use `node nb`, which pins a profile-local `.neurobridge/state/<profile>` directory or local `.neurobridge/profile.local.json` override) and run `start` after connecting or changing the mod. With `catalog=local`, try `catalog fuel`, `catalog procedure/flow`, or `--full catalog furnace`. Search matches every word across the name, purpose and parameters. `list script/watch` returns the exact schema. A missing, damaged or incompatible catalog falls back to the server for exact names. Keyword discovery requires a verified local copy.

## Points

`start` and `lib places` report checks for named stations in the current dimension. Names ending in furnace, blast_furnace, smoker, chest, barrel or crafting_table (whole name or underscore suffix) imply that block. Set `note=block=minecraft:furnace` on checkpoint save for an explicit type, or `note=waypoint` for a standing position. No chunks are loaded. Unloaded targets require a new check on arrival. Stale stations reject new $point bindings and new Flow waypoints. Existing bound flows and raw XYZ still require verification. Never overwrite a stale point without verifying a replacement.

## Water

Stand beside a contained cell. Stop owned navigation, check idle, and keep an empty hand or tool available for later travel. Run `node scripts/agent/mcp.cjs run '@field_water' '{"action":"pour","target":[4,64,2],"dig":true}'` only after checking the actual coordinates. The target is the future source, not its floor. v4 checks the top face, switches off the bucket and checks the source again. On a partial result inspect the cell and inventory before another action. For pickup use action=fill on the source.

Managed play and library scripts temporarily disables Baritone bucket falls, placement in still/flowing liquids and opening a container on arrival. Protected walks check both hands. This does not prevent swimming. Keep routes away from the irrigation cell. Check the source after leaving.

## Sequence

A visit to a crafting table followed by one or more craft steps closes its own empty table after the last verified craft. A standalone visit leaves it open. On `unsafe_mine` check `mineBlocker` for `screen_open`, `navigation_busy` or `allowBreakAnyway`. Inspect the current screen or path before retrying. Keep mining protections enabled.

Use `play sequence --file plan.json` for one ordered job on a private single-player world. Flow validates 1–32 steps and pins named points and scripts. The CLI writes a UUID to `flows.jsonl` in NEUROBRIDGE_STATE (or the cursor, metrics or plan directory) before dispatch. Include a stable runId in the file to make identical resubmissions return status. After transport loss check `call procedure/flow action=status runId=UUID`. Only resume with that same UUID after checking the cause. Never reissue a fresh plan for an ambiguous transfer. Use `help recovery`.

```json
{"timeout":280,"steps":[
  {"op":"gather","item":"raw_iron","gain":10,"seconds":80},
  {"op":"travel","home":"$point:home"},
  {"op":"smelt","station":"$point:furnace","input":"raw_iron","fuel":"coal","count":10},
  {"op":"visit","position":"$point:bench","block":"crafting_table"},
  {"op":"craft","items":{"iron_pickaxe":1}},
  {"op":"store","station":"$point:chest","items":{"iron_ingot":7}}
]}
```

- Copy `scripts/agent/examples/iron-cycle.json` into a fresh trial directory. Supply fuel and sticks first. Craft checks final stock. If a pick already exists, adjust its target. The total deadline is 1–300 seconds. Managed Java travel and mining share the Flow deadline. JS evaluation keeps its configured limit. Use timeout in the plan instead of --until.
- Use `play gather item=raw_iron gain=2 maxRadius=32 minY=40` for two more raw iron, or `until=12` for a total of twelve. Without `block` both iron ores qualify. An explicit block selects one ID. Cobblestone defaults to stone. Logs use the requested species. Namespaces are preserved. Specify gain or until (1–2304). Optional limits are seconds (1–280, default 120), maxRadius (1–32, default 16) and absolute minY (default start Y minus 8).
- Use `play gather block=crafting_table count=4` or `play gather block=example:custom_rock count=1 maxRadius=32 minY=40` for 1-2304 confirmed breaks. Omit item, gain and until. Matching breaks along the route inside the target area count even with full inventory or no drops. Plan credits no materials. For inventory use `play gather item=raw_copper block=copper_ore until=12`.
- Use a private integrated world and a Baritone peer with mineBlocks for count or mineItems for inventory. `play gather` searches loaded blocks itself. A separate preview is optional. To inspect candidates before choosing parameters, you can call `mc.world.findGatherBlocks({item:'raw_iron',maxRadius:32,minY:40,maxCount:5,includeId:true})`. Set `maxCount` per resource to keep previews small (default 2000). Check `truncated` and `complete` before treating the returned blocks as an exhaustive list. Radius and floor constrain targets only. Baritone may tunnel, place blocks or mine structures according to current settings. Check tools, drops and terrain first. Save a dry exit. With dropped-item scanning enabled, Baritone handles loose items during mining. Only after reaching quota does gather approach visible leftovers. It does not wait for future drops. Delayed inventory updates can lead to extra mining or a reported shortfall. Count considers any stack within three blocks of a confirmed site. A disappearing entity proves no receipt. Only inventory satisfies gain or until. Unreachable surplus can remain after success. Check broken or gained, remaining and runId. Use --full or flow status for discovered, pages, delivered, acceptedPaths, pickupStage, pickupReason, leftoverDrops (last observed stacks), mineReason, released and idle when measured. Older peers may lack pickup and its measurements. A break_unconfirmed result can mean a block broke without enough evidence. Check status before issuing a new order after interruption. Never repeat an uncertain order automatically.
- `play smelt 'station=$point:furnace' input=raw_iron fuel=coal count=10` accepts a single batch of 1–64 with one output per input. Input and output must initially be empty. Reserve space for the whole result before loading and again at pickup. A normal furnace needs about 10 seconds per iron ingot. Split long jobs to fit the deadline. Use matching smelt steps with the same parameters and batch name, first phase=load then phase=take, to do other work in between. The take step checks actual contents, including after chunk unload.
- `play store '{"station":"$point:chest","items":{"coal":5},"keep":{"coal":2}}'` transfers exact counts into a chest or barrel while preserving the reserve.
- `craft` (`node $cli craft <item> [targetCount=1]`) checks current stock (`have >= target` returns `crafted:0` without opening a table), plans 2x2/3x3 chains on an inventory copy without double-reserving materials or overflowing slots, uses an open or in-reach crafting table without walking or placing blocks, and stops on interruption with verified `crafted`, `have`, `remaining` and `missing`.
- `inspect` (`node $cli inspect radius=24 limit=24 timeout=60 [summary=true]`) walks to accessible loaded chests and barrels without breaking or placing blocks, deduplicates double chests, opens each once to sum item counts, closes only its own menu, and returns a world/dimension-bound `scanId` distinguishing `inspected`, `empty`, `unreachable` and `uninspected`. Accepted fields for `storage` `action=inspect` (legacy alias `scan`): `radius` (1–64), `limit` (1–64), `timeout` or legacy `seconds` (1–280 s), `walk` (boolean, default `true`), `summary` (boolean, default `false`), and `x`/`y`/`z` (must all 3 be provided together as integers). With `summary=true`, `inspect` omits the per-chest `chests` item catalog while retaining `scanId`, `complete`, chest counts, `distinctItems`, `totalItems`, `truncated`, `unloadedChunks`, `failureReasons`/`failures`, `reason`, `elapsedMs` and `state`; the full scan stays in `ChestRegistry` for `take`.
- `take` (`node $cli take scanId=<returned-id> bread=6 iron_ingot=3`) collects additional requested counts strictly from `inspected` chests in that `scanId`, verifies live chest contents and free space before taking, replans shortfalls across remaining chests in the same `scanId`, and supports `runId` resumption without repeating confirmed transfers. Accepted fields for `storage` `action=take`: required `scanId` (string `<= 32`) and `items` (non-empty `{id: count}` map of 1–32 items with integer counts 1–2304), plus optional `runId` (UUID) and `timeout` or `seconds` (1–280 s). Parameters from other actions are rejected.
- `state` (`node $cli state [items=a,b] [all]`) samples position, HP, hunger, selected slot, both hands, free slots, open screen and control state (navigation, script, procedure, combat) in a single game tick.
- Flow returns completed steps and a compact delta for this invocation. Omitted changes are counted. Use --full for a complete item delta on the original request. A delta summarizes net inventory changes, not intermediate production. A blocked or uncertain operation needs inspection. On interruption, Flow preserves `results` for confirmed steps and marks `uncertain` on `needs_check`. For multi-step runs, results holds previously verified steps. A status request with delta=brief returns this history without resampling the world. The delta on resume covers only the new invocation. Unknown means the snapshots cannot be compared.

## Materials

For a quick stock check use `find --best coal oak_log`. This returns one match per item. Check dimension, freshness and `more`. For alternatives use `call storage '{"action":"find","items":["coal","oak_log"],"limit":5}'`. Accepted fields for `storage` `action=find`: either `item` (string) or `items` (array of 1–32 strings), optional `limit` (1–5) and optional `compact` (boolean). Use inspect on the intended stockroom if remembered supplies fall short. Flow collect only uses remembered sources. Prefer `help plan` when calculating fuel for a batch.

## Production preview

Save as iron.json, bind furnace to your ordinary furnace, then run `play plan --file iron.json`. To authorize execution separately use `play sequence --file iron.json`.

```json
{"timeout":240,"steps":[
  {"op":"smelt","station":"$point:furnace","input":"raw_iron","count":16,"fuel":"coal","supply":{"reserve":{"coal":1},"walk":false}}
]}
```

Preview supports gather, collect, unsplit smelt with supply and store. Append `{"op":"store","station":"$point:chest","items":{"iron_ingot":15},"keep":{"iron_ingot":1}}` after the batch to put away 15 and retain one. Store spends projected inventory without collecting more. A shortage appears in `missing`. Coverage checks materials only. Destination access, capacity and reuse of deposited items are not simulated. Up to 32 steps and 32 distinct IDs. No movement, transfers, mining, furnace changes or Flow journal. It reads last observed contents. Open containers or run inspect to refresh the index. Execution checks the actual menu before each withdrawal. Keep the UUID for recovery.

- `inventory` is starting stock. `near` lists reachable sources within `available`. Only walk=true admits further loaded candidates within 65 blocks. Paths are unproven. Ignore unconfirmed sources. Positive `more` means truncated results (five per ID).
- `collect` lists projected withdrawals. `missing` is additional stock needed after those picks. Later steps assume shortages supplied and explicit mining successful. `covered` concerns materials only. `mine` comes only from explicit gather steps. gain always requests additional units. until stops at the inventory target.
- `supply:{}` opts into collecting input and the specified fuel before smelting. Reserve is a minimum left in inventory for that batch. Use coal or charcoal explicitly. A cold regular furnace needs two coal for 16 raw iron. With one coal reserved in hand and one in each of two chests, collect both. Matching fuel already in the slot counts. Residual flame is ignored. Recheck a changed, occupied or unloaded station before resuming.
- No ore or fuel is mined automatically. To use stock first, remove unnecessary gather steps. A blocked run can resume with the original UUID after restocking. Follow `help recovery` for needs_check.

## Split smelting

For a single uninterrupted batch use `play smelt 'station=$point:furnace' input=raw_iron fuel=coal count=10 timeout=150`. See `help plan` for supply. To check a tool while the furnace runs, save this as split.json and run `play sequence --file split.json` near the furnace with a diamond pickaxe.

```json
{"timeout":240,"steps":[
  {"op":"smelt","station":"$point:furnace","input":"raw_iron","count":16,"fuel":"coal","supply":{"reserve":{"coal":1}},"phase":"load","batch":"iron"},
  {"op":"verify","items":{"diamond_pickaxe":1},"idle":true},
  {"op":"smelt","station":"$point:furnace","input":"raw_iron","count":16,"fuel":"coal","supply":{"reserve":{"coal":1}},"phase":"take","batch":"iron"}
]}
```

Keep all fields except phase identical. Keep the chunk loaded. Only take verifies the output. After interruption check `call procedure/flow action=status runId=UUID delta=brief` and the furnace. Never repeat load with a new UUID. Follow `help recovery`.

## Routine actions

- For food use `call player/eat item=minecraft:bread`. For a nearby bed use `call player/sleep radius=6 walk=false`. Check the result and actual hunger or time change.
- With a rod and safe aim at water use `call player/fish action=start count=1 timeoutSeconds=90`. Save runId. Run `--until 95 call player/fish action=watch runId=UUID waitSeconds=15`. A wait_timeout leaves fishing active. On `event: "finished"`, `result.ok` stays `true` for clean `timeout` and `cancelled` stops, while `goalMet` distinguishes achieving the target (`targetCount >= count`, or completing the full duration on `timeout` when `count` is omitted) from partial catches, timeouts short of `count`, or cancellation; `watch` exits nonzero when `goalMet` is `false`, whereas `call player/fish action=cancel` exits `0` when cancellation succeeds. Check `result.running`, `goalMet`, and `result.caught` before another cast. On disconnect use `call player/fish action=status` and compare the returned UUID.
- In a versioned script use `mc.player.collectNearbyDrops(4,2)` for up to two nearby item entities of any type within four blocks. It can move the player. Check the target item count. Pass a nonempty third argument such as `["minecraft:wheat_seeds","minecraft:wheat"]` to choose which drops to walk toward. Other drops can still enter the inventory on the way. Farm targets seeds after cutting grass and seeds or wheat after harvesting. Pickup runs inside the calling step.
- Guarded `mc.player.breakBlockAt(x,y,z,reserve,expectedId)` checks the target on the mining tick. Inspect `screen_open`, `chunk_not_loaded`, `target_changed`, `crop_not_mature`, `unsafe_target`, `wrong_tool` and `low_durability` before deciding how to continue. Only `out_of_reach` indicates a distance problem.
- For an active script use `help wait`. Watch observes a specific run. A wait timeout alone does not confirm completion. The CLI may request cancellation on interrupted script waits. Check abortRequested and actual state. Flow uses status by UUID. Delta is net change during this invocation. Use results for intermediate steps. See `help sequence`.

## Travel

```powershell
node $cli play travel 'home=$point:home' seconds=180
node $cli play travel 'home=[52,65,378]' radius=1 item=birch_boat
```

Private Overworld surface only. One guarded job combines Baritone approaches, a boat crossing and a dry walk. Use a dry target, radius 0–8 and 1–280 seconds. The planner samples up to 96 blocks toward the target per leg. It prefers walking over short streams and checks for a parallel dry strip at offsets of 2, 4 and 6 blocks before launching. Crossing needs two live shores across at least eight water samples. Walking can still enter water along the way. A cached Xaero surface or Baritone block at an unloaded destination is advisory. Only the actual dry landing can pass verification.

With allowInventory enabled, travel equips a backpack boat into an empty hotbar slot or swaps out a non-damageable block stack. Tools and non-block items stay put. If no nearby boat can be used, check boat.equipBlocker for missing_item, inventory_disabled, no_safe_slot or a failed transfer. To forbid backpack transfers pass inventory=false. An existing nearby boat takes priority. The pilot leaves it behind after dismount. A second crossing may need another boat. On partial progress, check pos and mounted before choosing a new waypoint. For winding shores, a roof, an unseen far shore or an offshore goal use explicit play boat waypoints. No automatic digging.

## Boat

```powershell
node $cli play boat '{"home":[120,63,40],"item":"birch_boat","radius":3,"seconds":100}'
node $cli play boat 'home=$point:dock' radius=3
node $cli play boat '{"home":[90,63,40],"land":false}'
```

Start on dry ground at the water's edge or already driving. The pilot boards the nearest visible empty floating boat in reach. With an explicit `item`, have that item available for selection before boarding. The pilot launches it only if no boat is in reach. Omit `item` for a return trip. A boat stays in the water after landing.

Use the destination shore's **feet** coordinates at water level or one block above. Default `land=true` requires a verified dry exit within the horizontal radius (1–12, default 3) and one vertical block. `land=false` stops on the water near the cell center and keeps the driver aboard. Use water surface Y. Default timeout is 90 s, maximum 280 s.

The pilot checks the route before placing or boarding. Beyond 64 blocks it can confirm only a partial course. It plans bounded legs through loaded, level source water with two blocks of clearance. Avoid rapids, ice, narrow channels and crowded docks. Long detours around peninsulas may need an intermediate water goal. For `no_safe_dock`, `stuck` or timeout, check `mounted` and the reported position, then choose another approach. Never force a dismount over water. Use `play route` on foot after landing.

## Visual checks

Take a shot on a fresh spawn, before committing to a base site, and after construction. Inspect the first unexplained detour, dive, blocked target or failed placement **before** another attempt. Wait for manual control, active navigation or CombatGuard to finish. Use a fresh file in the run directory.

```powershell
node $mcp shot survey.png maxWidth=640 grid=false
node $mcp shot target.png maxWidth=640 grid=false 'lookAt=[-82.5,64.5,62.5]'
```

Replace the example coordinates with the actual obstruction or target. Open the saved file with the image viewer. A path alone tells you nothing about the scene. Compare visible water, cliffs, obstructions and approach angles with status, footing, support and reach. Adjust the current step or report the blocker. Do not retry blindly or repeat frames during normal progress.

## Quick commands

Closing the CLI can leave a script running. Check `node nb call script/status`. To abort your own stuck script, replace 123 with its confirmed start timestamp in `node nb call script/abort startedAtMs=123`. Verify idle before retrying.

Take and view a shot at a fresh spawn. On the first unclear spatial failure use help vision before retrying. Use slots, entities 12 and stock BUILD_ID for compact inspections.

After start, reuse the returned world, points and versions. Use help scan for a local survey, help exit for a mine return, help sequence for multi-step work. Use play route for one destination. Use help fit for placement, help water for irrigation and help recovery after an interrupted Flow. Check delta before requesting another snapshot. Read help audit once for measurement. Local help requires no connection.

## Watching a run

Launch with `-Dneurobridge.freeCursor=true` to keep the game visible without grabbing the pointer. With the game focused and no screen open, F8 toggles mouse capture for the current session. Free mode ignores in-world mouse button presses. Container screens still accept clicks. Keyboard input other than the toggle can interrupt automation. Keep pauseOnLostFocus disabled for background play. Health reports freeCursor and mouseGrabbed.

## Mine exit

```powershell
node $cli play exit 'exit=$point:mine_exit' 'home=$point:workshop' radius=2 maxDy=1 timeout=150
```

By default Baritone can break and place blocks on the first leg. Choose a loaded, dry surface point in open terrain where excavation is allowed. Check the corridor for buildings, farms and fluids. Never target a doorway or workshop for excavation. Use dig=false for a finished tunnel or a protected site.

Use saved point names or integer [x,y,z] coordinates. For a sequence after gather, use {"op":"mine_exit","position":[70,66,383]} with your verified coordinates, then a regular goto home. The exit allows 90 seconds, radius 1 and maxDy 1. Home defaults to radius 2 and maxDy 1 (each 0–8). Both require dry footing. Terrain edits are disabled on the home leg. On failure check completed (0 means exit pending, 1 means home pending) and the original UUID. Check suggestedLanding on no_safe_landing and nearby.blocked on goal_not_reached. Use help scan before changing the target.

## Field scan

Use the bundled file on a fresh profile. Only use `@field_scan` if installed in this world's library. Pick one small query, using local coordinates.

```powershell
node $cli run scripts/field_scan.js '{"ids":["chest","furnace"],"radius":12,"limit":3}'
node $cli run scripts/field_scan.js '{"box":[100,64,200,119,64,204],"ids":["dirt_path"],"limit":5}'
node $cli run scripts/field_scan.js '{"box":[100,64,200,119,64,204],"ids":["dirt_path"],"limit":1}'
node $cli run scripts/field_scan.js '{"points":[[52,65,378],[52,66,378]]}'
node $cli run scripts/field_scan.js '{"origin":[50,64,376],"size":[5,3,5]}'
```

Search (`ids` + `radius`) supports 1–12 IDs, radius 1–64 and limit 1–24 per ID, nearest first around the player. Box mode (`box` + single `ids` entry) scans six inclusive integer coordinates (normalized if reversed) up to 100,000 cells in one loaded-chunk pass via `mc.world.scanBox`, returning `{ok,id,count,sample,truncated,complete,unloadedChunks}`. Use `box` to check leftover `dirt_path` in a road or get an exact count with a small sample (`limit:1`). `count` covers every match in loaded chunks (even above 5,000); `sample` is deterministic and bounded by `limit` (default 3, 1–24, not nearest-first); `truncated` means `count > sample.length` and is independent of `complete`. `complete:false` means `unloadedChunks > 0` — a partial zero never proves absence. Sample up to 48 points for properties or 256 cells in a slice with each dimension 1–32. Treat unknown cells as unverified. Use `radius` for nearby discovery, `box` for exact volume counting/auditing after builds, and `terrain` (`help terrain`) for surface site selection.

## Route

Use help vision on the first unexpected detour or dive. Near a shore select a dry face and choose minY for the local floor. A height limit still permits water.

On no_safe_landing check suggestedLanding (help exit). On loaded dry goals with positive radius Baritone compares up to 16 safe cells using GoalComposite. The final position is checked independently. Use `bstatus path=true` to inspect native processes, goal type, calculation state, path index, next five cells and nearby collisions. On a failed route use the final `nearby` snapshot first. After moving or if it is missing, request `bstatus path=true` once and read `path`. In either object, `blocked` reports adjacent collisions at feet (@0) or head (@1). When available, `sight` samples eight compass directions horizontally from the eyes. N is -Z, E is +X. `stone@1.2` means a hit 1.2 blocks away, `clear@8` means no hit within eight blocks, and `?` means unknown. A single ray can miss steps, drops, narrow obstacles and fluids below the eyes.

If E is clear but east is blocked at @0, check another direction. Verify support, feet, headroom and fluids at a short waypoint before retrying. Keep travel protections. For more detail or older clients use `mc.world.raycast360({mode:"scene",range:8})` once. Skip repeated scans from the same position.

```powershell
node $cli play route 'home=$point:home' 'via=$point:exit' radius=1 seconds=80
```

Use a horizontal `radius` of 0–8 and independent `maxDy` of 0–8 (default 1, or 0 for exact routes). The runner selects the closest supported cell near the destination and checks actual footing, fluids and clearance on arrival. After a dry descent ending within one block outside the requested radius at an allowed height, play route can retry once for up to six seconds within the original timeout. `landingRetry` records the stop position. Set `attempts=1` to skip this and detours. On failure check `targetColumn` (feet and head blocks at home), `lastPath` (last active segment when observed), `pos`, `footing` and `reason`. `alternative` is a candidate. Baritone can choose a different endpoint. `allowWater=true` explicitly permits swimming for this route. Crafting always requires dry footing.

In private single-player, submerged eyes with at most 180 air ticks (60% of normal) trigger `low_air` even while the model waits. The client interrupts agent work, closes a container and jumps to surface. Under a ceiling it probes nearby passages within five blocks. A sealed enclosure may still trap the player. A manual press releases rescue input for 40 ticks. Guarded operations remain interrupted after recovery. Check `health --fields 'breath,hp'` and reach dry land before resuming.

 On a stall, missed goal or route timeout, try one explicitly supplied safe `via` and approach home again if time and attempts remain. Warnings and guard stops require inspection. Check `routeStop`, `routeDetail`, position and settings. These are observations. They cannot prove which obstacle made a path impossible. `play route` temporarily sets `allowBreak=false`, `allowPlace=false` and an empty `allowBreakAnyway`. Check `restored` afterward. Iron and farm still require those settings. Never broaden these settings to recover a route.

## Terrain

```powershell
node $cli run scripts/field_ground.js '{"step":1,"map":false,"origin":[10,80,369],"radius":12,"depth":32,"width":5,"length":7,"maxRise":0,"limit":3}'
```

`origin` is the top centre, inclusive. Radius 0–32 denotes a square, depth 1–64 scans downward. Candidate X/Z is the lowest corner, Y the building layer above the highest support. Width runs along +X, length along +Z. Check rise, support coverage, vegetation, distance, water, shores, slopes and cliffs. Unknown columns never qualify. Recheck unloaded chunks after approach. Set `map=true` only for per-column rows of [surfaceY,paletteIndex] or null, `step` subsamples these rows. For existing `@field_scan` use `{"terrain":{...}}`. The same nested options in `@plan_build` select a site for a relative plan and compute its width and length, including negative offsets. Verify preview before building.

## Build

```powershell
node $cli eval-str 'JSON.stringify(mc.build.create([10,64,10],[[0,0,0,"minecraft:oak_planks"]],[[1,0,0]]))'
node $cli play build id=1 inventory=true seconds=120 stall=12 attempts=2
```

Use the **returned planId** in place of 1. Only one plan lives in the current client world. A new plan replaces it. Use full blocks for the structure. Keep openings in `keepClear`. Non-flush roads also work. Clear and flush replacement plans require a separate workflow.

- For structures check preview before building. With `canPrepare`, proceed even if `ready=false`. Site preparation removes only grass, ferns and ordinary small flowers at targets and openings, rechecking after each break. Use `prepare=false` to forbid this. For `uneven_foundation` inspect `gapAt` and adjust ground supports. Use `allowGaps=true` only for intentional spans. For `descent_required`, design intermediate landings with drops of at most three blocks. A geometric check cannot prove reachability. Only specify `exit=[x,y,z]` to use an independently checked route. After completion the builder attempts protected travel to the exit without raising fall limits. On `descent_failed` inspect `routeReason` before moving.
- `mc.build.progress(id)` extends verification with the lowest missing layer, one target and stock by item (`need`, hotbar `bar`, inventory including hotbar `total`). It checks loaded cells, pending updates, conflicts, falling-block support, clearances and shortages. It cannot guarantee that Baritone can reach every placement.
- `mc.build.startLayers(id)` temporarily enables bottom-up placement in single layers. During each layer Builder enables placement, clears break exceptions and uses the NeuroBridge `allowBreak` permission for breaking. Paths may change nearby terrain. Plan conflicts still require review. Between layers and during approach and descent, `play build` disables terrain edits by pathfinding. On exit it restores the caller's settings unless changed externally. Baritone's native `allowInventory` normally controls automatic transfers. This mode temporarily disables native transfers to protect tools. The **play script** handles transfers when `inventory=true` or when omitted and the original setting was true. Explicit false forbids them. The same choice governs equipping items in fit and farm.
- `mc.inv.refillSlot(slot,id,expected)` checks the current destination again before swapping from slots 9–35. Empty string expects an empty slot. Otherwise only matching non-damageable block items can be displaced. The runner keeps all current layer materials, prefers empty slots, stops its own builder before transferring, then verifies each transfer. After an uncertain swap it resamples stock before one bounded retry. Stop on `inventory_disabled`, `no_safe_slot` or an unverified swap. The tool does not undo successful inventory moves.
- `stall` is 3–90 seconds without matched, layer, stock or movement progress. An early idle builder gets a short grace period. On a stall or incomplete stop the runner records reachability of a sample target, cancels its own task, and can restart once. Reusing the live plan checks what remains. Inspect `firstGainMs` from procedure entry and the most recent `afterRefillMs` and `afterRestartMs` to the next observed gain. Absent values mean no such sample. Overlapping windows cannot isolate causality.
- Check `ok`, `idle`, `restored`, `matched`, `missing`, `conflicts`, `obstructed`, `unverified` and `scaffolds`. Once only scaffolds remain, the builder attempts the planned descent when needed, cleans up reachable owned blocks and verifies again. A blocked scaffold can trigger one protected approach and another guarded cleanup. Use attempts=1 to disable repositioning. Use `cleanup=false` for manual handling. Check `cleanup.removedAt` and remaining `scaffoldAt`. On `cleanup_required`, approach safely and rerun the same id. After hard interruption recheck settings and the world. The client restores temporary settings on builder stop and preserves settings changed externally. Use `br.settings("allowInventory","allowBreak","allowBreakAnyway","allowPlace","buildInLayers","layerOrder","layerHeight")` for a single-tick snapshot.

## Fit

Check help vision before repeating an unexplained placement failure. Inspect the target face and the approach angle.

For slabs pass `{"type":"bottom"}` or `{"type":"top"}`. Placement checks the predicted half before clicking. On `no_top_slab_support` expose the upper part of a side face or an underside. For `no_bottom_slab_support` expose the lower part or a floor. Change viewpoint before retrying. Double slabs can be inspected but cannot be placed in one click.

```powershell
node $cli play fit '{"cells":[[10,65,10,"minecraft:oak_stairs",{"facing":"west","half":"bottom"}],[11,65,10,"minecraft:oak_slab",{"type":"top"}],[12,65,10,"minecraft:oak_door"],[13,65,10,"minecraft:torch"],[14,65,10,"minecraft:air"]]}'
```

Audit 1–64 absolute cells. Add `"place":true` only for intentional placement within reach. Target a single snow layer directly at its own coordinates. Normal placement can replace it or dry replaceable grass without digging. Thicker snow, liquids, block entities and solid blocks remain conflicts. Recheck all states after neighbor updates. A torch can be wall-mounted. Specify the lower door cell to check both halves, stair facing and half, and slab type. Include additional properties such as shape when important. Placement uses ordinary aim and cannot force a particular orientation. Inspect `remaining`, `occupied` and up to four zero-based mismatches. Sapling mismatches show `at` and `soil`. On blocked placement check `detail`, `soilAccess` and optional `blockedBy` before repositioning. The soil ray does not prove which support face was attempted. No automatic clearing. With placement enabled, a cell rejected before the click for lack of support can be tried once more after a later adjacent placement is confirmed in the same batch. Check `supportRetries`. Set `attempts:1` for one ordered pass.

## Farm

```powershell
node $cli play farm '{"home":[10,64,10],"tiles":[[11,63,10],[12,63,10]],"until":2,"max":16,"inventory":true,"seconds":100}'
```

For harvest and replant use `play farm` with `harvest=true` and the same home and tiles, instead of an open-ended Baritone farm command. Only age-7 wheat is cut. Grass search defaults to zero in harvest mode. All listed soil cells must end up planted. Check `harvested`, `ripeLeft` and `matched`. A second pass tries a different standing position for missed sowing. To resume after a safe stop, repeat with the same coordinates. Never automatically resume after manual input or damage.

Use 1–16 distinct soil coordinates near a safe standing point within reach. Select an irrigated site. `until` counts wheat plants including existing ones. Search nearby short grass for wheat seeds with at most `max` candidate attempts (0–48, default 24). Set `max=0` for sowing only. Return home, till reachable dirt or grass blocks with `hoe` (default stone hoe) and sow. `broken`, inventory gain `gained`, `existing`, `tilled`, `planted` and final `matched` are separate. A successful break may yield no seeds. Do not retry forever or count supplied seeds as gathered.

## Iron

With an open furnace, `fload minecraft:raw_iron 10 minecraft:coal` calculates whole fuel items from recipe time and Forge burn time. It credits items already in the fuel slot. A partially burning item may leave extra fuel because remaining flame ticks are not credited. Use a fourth argument for an exact additional count. Check `fstat` for progress, then `ftake` for available output.

```powershell
node $cli play iron '{"home":[10,64,10],"furnace":[11,64,10],"table":[9,64,10],"ore":[[20,64,10],[21,64,10],[22,64,10]],"until":3,"seconds":160}'
```

Supply up to 32 known safe ore positions, a usable stone or better pickaxe on the hotbar and coal or charcoal (`fuel`). The script mines explicit iron ore at feet height or higher until carrying 1–16 raw iron (default 3, including existing stock). It checks each gain. It returns to a position within reach of both stations, loads an empty furnace, verifies the ingot delta and crafts one `product` (default `minecraft:bucket`). Budget at least ten seconds per ingot plus travel and menu time. Farm and iron accept the same optional `via` for the return. After an interruption inspect the current stage, menu, inventory and furnace before taking another action.

## Observation and recovery

```powershell
node $cli --cursors .neurobridge/cursors observe hp,pos,hunger
node $cli wait '{"timeout":60,"anyOf":[{"items":{"minecraft:iron_ingot":3}},{"event":"stuck","seconds":8},{"event":"durability_below","remaining":6}]}'
node $cli --script-started-at $pin --until 60 call script/watch timeoutSeconds=20 stallSeconds=0
node $cli --script-started-at $pin call script/status fullResult=true
```

Use one cursor directory per observer. `observe` stores only the revision per endpoint and sorted field set. Start with a new directory when prior observations are unavailable. Replace the projection on `reset:true`, merge changed keys and delete nulls. A revision alone means no change. Partial replies cannot advance the cursor. Use [Flow events](flow.md) to compose waits. Check `event`, `reason`, `events`, `matched` and `observed` where present. Read-only waits do not cancel the underlying work.

`play` waits up to 305 seconds by default. `play` and `run-async --until` return `state` with position, health and air on a completed watch. Routine compact/brief output hides system `startedAtMs` while keeping `running`, `reason` and `abortRequested` visible. If observation fails, the CLI requests pinned cancellation where supported. `abortRequested` alone does not confirm cleanup. To retrieve the live `startedAtMs` without rerunning the action, use `call script/status --fields startedAtMs,running` (or `--full`); never blindly abort or retry. On deadline or disconnect use that **same** run ID as `$pin`. If no start was acknowledged, inspect status first. Stop on a changed identity. Verify `running=false`, no error, and the complete JSON result. Confirm identity before aborting a current script. Check actual inventory, world and Baritone state before continuing.

## Measurements

```powershell
$env:NEUROBRIDGE_METRICS='.neurobridge/session.jsonl'
$env:NEUROBRIDGE_STAGE='build'
node $cli mark tokens=1200 modelCalls=3
# Perform the stage here, using the same environment.
node $cli mark tokens=1800 modelCalls=5
node $cli stats
```

Use a new file per trial and unique stage names. Alternatively pass `--metrics FILE --stage NAME` to each command. Supply real cumulative counter readings only when available. `stats` reports the last minus the first mark for each counter. The example would give 600 tokens and 2 model calls. Missing counters stay absent. Calls count MCP requests excluding initialization. Bytes count UTF-8 reply lines including JSON-RPC framing and newline, before local filters. Time sums request latency including connection setup on the first request. Repeats count matching tool and argument hashes within the stage, including intentional repeated watches. Stops include observed events and final procedure reasons. The log stores hashes and counters, not full requests or responses. Bytes and elapsed time do not measure model tokens.

## Trial audit

To compare sessions locally, run `node scripts/agent/audit.cjs calls.jsonl usage.jsonl intervals.json`. Pass a metrics file, a session log with token usage and an array of time windows. Each window uses Unix milliseconds, includes its start and excludes its end. For example, `[{"stage":"build","start":1000,"end":6000,"completed":1,"complete":true}]` covers five seconds. Keep session logs outside the repository.
