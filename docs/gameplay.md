# Gameplay procedures · 4.0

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

`target.engine` identifies the restricted JS runtime (graaljs). `target.contract` is the API version. Check `runtime.version` for the engine package version and `runtime.mode` for access restrictions. If `runtime.available` is false, stop before running scripts. If a saved flow reports `engine_unavailable`, restore the matching runtime before resuming the same UUID. Compact entity distances may be rounded. Use `--full` for exact values.

Run `node scripts/agent/mcp.cjs start` once. It reads health, world name, dimension, point names, station checks and script versions on one connection. It neither moves nor changes settings. If the world is absent or a script is running, stop. Check the expected world by name and known points. Use `lib info NAME` for one signature and `lib places` only for coordinates. Use `api METHOD` or `help TOPIC` locally. Use `list script/watch` or `list script/watch,inv/craftRecipe` for server-filtered schemas. Reuse earlier results.

## Local catalog

Set `NEUROBRIDGE_STATE` to a writable directory and run `start` after connecting or changing the mod. With `catalog=local`, try `catalog fuel`, `catalog procedure/flow`, or `--full catalog furnace`. Search matches every word across the name, purpose and parameters. `list script/watch` returns the exact schema. A missing, damaged or incompatible catalog falls back to the server for exact names. Keyword discovery requires a verified local copy. With a pre-beta.13 server, run `start` before using legacy play commands and use the matching skill for actual gameplay.

## Points

`start` and `lib places` report checks for named stations in the current dimension. Names ending in furnace, blast_furnace, smoker, chest, barrel or crafting_table (whole name or underscore suffix) imply that block. Set `note=block=minecraft:furnace` on checkpoint save for an explicit type, or `note=waypoint` for a standing position. No chunks are loaded. Unloaded targets require a new check on arrival. Stale stations reject new $point bindings and new Flow waypoints. Existing bound flows and raw XYZ still require verification. Never overwrite a stale point without verifying a replacement.

## Water

Stand beside a contained cell. Stop owned navigation, check idle, and keep an empty hand or tool available for later travel. Run `node scripts/agent/mcp.cjs run '@field_water' '{"action":"pour","target":[4,64,2],"dig":true}'` only after checking the actual coordinates. The target is the future source, not its floor. v4 checks the top face, switches off the bucket and checks the source again. On a partial result inspect the cell and inventory before another action. For pickup use action=fill on the source.

Managed play and library scripts temporarily disables Baritone bucket falls, placement in still/flowing liquids and opening a container on arrival. Protected walks check both hands. This does not prevent swimming. Keep routes away from the irrigation cell. Check the source after leaving.

## Sequence

Use `play sequence --file plan.json` for one ordered job on a private single-player world. Flow validates 1–32 steps and pins named points and scripts. The CLI writes a UUID to `flows.jsonl` in NEUROBRIDGE_STATE (or the cursor or plan directory) before dispatch. Include a stable runId in the file to make identical resubmissions return status. After transport loss check `call procedure/flow action=status runId=UUID`. Only resume with that same UUID after checking the cause. Never reissue a fresh plan for an ambiguous transfer. Use `help recovery`.

```json
{"timeout":280,"steps":[
  {"op":"gather","item":"minecraft:raw_iron","gain":10,"seconds":80},
  {"op":"travel","home":"$point:home"},
  {"op":"smelt","station":"$point:furnace","input":"minecraft:raw_iron","fuel":"minecraft:coal","count":10},
  {"op":"visit","position":"$point:bench","block":"minecraft:crafting_table"},
  {"op":"craft","items":{"minecraft:iron_pickaxe":1}},
  {"op":"store","station":"$point:chest","items":{"minecraft:iron_ingot":7}}
]}
```

- Copy `scripts/agent/examples/iron-cycle.json` into a fresh trial directory. Supply fuel and sticks first. Craft checks final stock. If a pick already exists, adjust its target. The total deadline is 1–300 seconds. Managed Java travel and mining share the Flow deadline. JS evaluation keeps its configured limit. Use timeout in the plan instead of --until.
- `play gather item=coal gain=8` delegates mining to Baritone. Choose either additional gain or total until. Default targets include regular iron, gold, copper, diamond and coal ore. Specify block for variants. Optional minY is an absolute lower target limit, not a guarantee about the entire path. Save a mine exit first. On thin platforms only exposed supported ore at foot level is eligible. A regular mine with an explicit lower bound may temporarily raise the raw candidate limit to 256. Gather temporarily permits breaking and placement. Keep an appropriate tool on the hotbar and leave room for drops.
- `play smelt 'station=$point:furnace' input=raw_iron fuel=coal count=10` accepts a single batch of 1–64 with one output per input. Input and output must initially be empty. Reserve space for the whole result before loading and again at pickup. A normal furnace needs about 10 seconds per iron ingot. Split long jobs to fit the deadline. Use matching smelt steps with the same parameters and batch name, first phase=load then phase=take, to do other work in between. The take step checks actual contents, including after chunk unload.
- `play store '{"station":"$point:chest","items":{"coal":5},"keep":{"coal":2}}'` transfers exact counts into a chest or barrel while preserving the reserve.
- Flow returns completed steps and a compact delta for this invocation. Omitted changes are counted. Use --full for a complete item delta on the original request. A delta summarizes net inventory changes, not intermediate production. A blocked or uncertain operation needs inspection. For multi-step runs, results holds previously verified steps. A status request with delta=brief returns this history without resampling the world. The delta on resume covers only the new invocation. Unknown means the snapshots cannot be compared.

## Travel

```powershell
node $cli play travel 'home=$point:home' seconds=180
node $cli play travel 'home=[52,65,378]' radius=1 item=minecraft:birch_boat
```

Private Overworld surface only. One guarded job combines Baritone approaches, a boat crossing and a dry walk. Use a dry target, radius 0–8 and 1–280 seconds. The planner samples up to 96 blocks toward the target per leg. It prefers walking over short streams and checks for a parallel dry strip at offsets of 2, 4 and 6 blocks before launching. Crossing needs two live shores across at least eight water samples. Walking can still enter water along the way. A cached Xaero surface or Baritone block at an unloaded destination is advisory. Only the actual dry landing can pass verification.

Use a hotbar boat or leave a slot free with allowInventory enabled. To forbid backpack transfers pass inventory=false. An existing nearby boat takes priority. The pilot leaves it behind after dismount. A second crossing may need another boat. On partial progress, check pos and mounted before choosing a new waypoint. For winding shores, a roof, an unseen far shore or an offshore goal use explicit play boat waypoints. No automatic digging.

## Boat

```powershell
node $cli play boat '{"home":[120,63,40],"item":"minecraft:birch_boat","radius":3,"seconds":100}'
node $cli play boat 'home=$point:dock' radius=3
node $cli play boat '{"home":[90,63,40],"land":false}'
```

Start on dry ground at the water's edge or already driving. The pilot boards the nearest visible empty floating boat in reach. With an explicit `item`, have that item available for selection before boarding. The pilot launches it only if no boat is in reach. Omit `item` for a return trip. A boat stays in the water after landing.

Use the destination shore's **feet** coordinates at water level or one block above. Default `land=true` requires a verified dry exit within the horizontal radius (1–12, default 3) and one vertical block. `land=false` stops on the water near the cell center and keeps the driver aboard. Use water surface Y. Default timeout is 90 s, maximum 280 s.

The pilot checks the route before placing or boarding. Beyond 64 blocks it can confirm only a partial course. It plans bounded legs through loaded, level source water with two blocks of clearance. Avoid rapids, ice, narrow channels and crowded docks. Long detours around peninsulas may need an intermediate water goal. For `no_safe_dock`, `stuck` or timeout, check `mounted` and the reported position, then choose another approach. Never force a dismount over water. Use `play route` on foot after landing.

## Quick commands

After start, reuse the returned world, points and versions. Use help scan for a local survey, help exit for a mine return, help sequence for multi-step work. Use play route for one destination. Use help fit for placement, help water for irrigation and help recovery after an interrupted Flow. Check delta before requesting another snapshot. Local help requires no connection.

## Watching a run

Launch with `-Dneurobridge.freeCursor=true` to keep the game visible without grabbing the pointer. With the game focused and no screen open, F8 toggles mouse capture for the current session. Free mode ignores in-world mouse button presses. Container screens still accept clicks. Keyboard input other than the toggle can interrupt automation. Keep pauseOnLostFocus disabled for background play. Health reports freeCursor and mouseGrabbed.

## Mine exit

```powershell
node $cli play exit 'exit=$point:mine_exit' 'home=$point:workshop' radius=2 maxDy=1 timeout=150
```

By default Baritone can break and place blocks on the first leg. Choose a loaded, dry surface point in open terrain where excavation is allowed. Check the corridor for buildings, farms and fluids. Never target a doorway or workshop for excavation. Use dig=false for a finished tunnel or a protected site.

Use saved point names or integer [x,y,z] coordinates. For a sequence after gather, use {"op":"mine_exit","position":[70,66,383]} with your verified coordinates, then a regular goto home. The exit allows 90 seconds, radius 1 and maxDy 1. Home defaults to radius 2 and maxDy 1 (each 0–8). Both require dry footing. Terrain edits are disabled on the home leg. On failure check completed (0 means exit pending, 1 means home pending) and the original UUID. Check suggestedLanding on no_safe_landing and nearby.blocked on goal_not_reached. Use help scan before changing the target.

## Field scan

Use the installed @field_scan via run. Pick one small query, using local coordinates.

```powershell
node $cli run '@field_scan' '{"ids":["chest","furnace"],"radius":12,"limit":3}'
node $cli run '@field_scan' '{"points":[[52,65,378],[52,66,378]]}'
node $cli run '@field_scan' '{"origin":[50,64,376],"size":[5,3,5]}'
```

Search supports 1–12 IDs, radius 1–64 and limit 1–24 per ID. Sample up to 48 points for properties or 256 cells in a slice with each dimension 1–32. Treat unknown cells as unverified. For surface planning see help terrain.

## Route

On no_safe_landing check suggestedLanding (help exit). On loaded dry goals with positive radius Baritone compares up to 16 safe cells using GoalComposite. The final position is checked independently. Use `bstatus path=true` to inspect native processes, goal type, calculation state, path index, next five cells and nearby collisions. On failure check `nearby.blocked` for obstacles at feet (@0) or head (@1), then change the approach.

```powershell
node $cli play route 'home=$point:home' 'via=$point:exit' radius=1 seconds=80
```

Use a horizontal `radius` of 0–8 and independent `maxDy` of 0–8 (default 1, or 0 for exact routes). The runner selects the closest supported cell near the destination and checks actual footing, fluids and clearance on arrival. Inspect `alternative`, `pos`, `footing` and `reason` on failure. `allowWater=true` explicitly permits swimming for this route. Crafting always requires dry footing.

In private single-player, submerged eyes with at most 180 air ticks (60% of normal) trigger `low_air` even while the model waits. The client interrupts agent work, closes a container and jumps to surface. Under a ceiling it probes nearby passages within five blocks. A sealed enclosure may still trap the player. A manual press releases rescue input for 40 ticks. Guarded operations remain interrupted after recovery. Check `health --fields 'breath,hp'` and reach dry land before resuming.

 On a stall, missed goal or route timeout, try one explicitly supplied safe `via` and approach home again if time and attempts remain. Warnings and guard stops require inspection. Check `routeStop`, `routeDetail`, position and settings. These are observations. They cannot prove which obstacle made a path impossible. Route, iron and farm require `allowBreak=false`, `allowPlace=false` and an empty `allowBreakAnyway`. Never broaden these settings to recover a route.

## Terrain

```powershell
node $cli run '@field_ground' '{"origin":[10,80,369],"radius":12,"depth":32,"width":5,"length":7,"maxRise":0,"limit":3}'
```

`origin` is the top centre, inclusive. Radius 0–32 denotes a square, depth 1–64 scans downward. Candidate X/Z is the lowest corner, Y the building layer above the highest support. Width runs along +X, length along +Z. Check rise, support coverage, vegetation, distance, water, shores, slopes and cliffs. Unknown columns never qualify. Recheck unloaded chunks after approach. Set `map=true` only for per-column rows of [surfaceY,paletteIndex] or null, `step` subsamples these rows. For existing `@field_scan` use `{"terrain":{...}}`. The same nested options in `@plan_build` select a site for a relative plan and compute its width and length, including negative offsets. Verify preview before building.

## Build

```powershell
node $cli eval-str 'JSON.stringify(mc.build.create([10,64,10],[[0,0,0,"minecraft:oak_planks"]],[[1,0,0]]))'
node $cli play build id=1 inventory=true seconds=120 stall=12 attempts=2
```

Use the **returned planId** in place of 1. Only one plan lives in the current client world. A new plan replaces it. Use full blocks for the structure. Keep openings in `keepClear`. Non-flush roads also work. Clear and flush replacement plans require a separate workflow.

- For structures check preview before building. With `canPrepare`, proceed even if `ready=false`. The builder removes only grass, ferns and ordinary small flowers at targets and openings, rechecking after each break. Use `prepare=false` to forbid this. For `uneven_foundation` inspect `gapAt` and adjust ground supports. Use `allowGaps=true` only for intentional spans. For `descent_required`, design intermediate landings with drops of at most three blocks. A geometric check cannot prove reachability. Only specify `exit=[x,y,z]` to use an independently checked route. After completion the builder attempts protected travel to the exit without raising fall limits. On `descent_failed` inspect `routeReason` before moving.
- `mc.build.progress(id)` extends verification with the lowest missing layer, one target and stock by item (`need`, hotbar `bar`, inventory including hotbar `total`). It checks loaded cells, pending updates, conflicts, falling-block support, clearances and shortages. It cannot guarantee that Baritone can reach every placement.
- `mc.build.startLayers(id)` temporarily enables bottom-up placement in single layers. It requires disabled breaking and no exceptions. Baritone's native `allowInventory` normally controls automatic transfers. This mode temporarily disables native transfers to protect tools. The **play script** handles transfers when `inventory=true` or when omitted and the original setting was true. Explicit false forbids them. The same choice governs equipping items in fit and farm.
- `mc.inv.refillSlot(slot,id,expected)` checks the current destination again before swapping from slots 9–35. Empty string expects an empty slot. Otherwise only matching non-damageable block items can be displaced. The runner keeps all current layer materials, prefers empty slots, stops its own builder before transferring, then verifies each transfer. After an uncertain swap it resamples stock before one bounded retry. Stop on `inventory_disabled`, `no_safe_slot` or an unverified swap. The tool does not undo successful inventory moves.
- `stall` is 3–90 seconds without matched, layer, stock or movement progress. An early idle builder gets a short grace period. On a stall or incomplete stop the runner records reachability of a sample target, cancels its own task, and can restart once. Reusing the live plan checks what remains. Inspect `firstGainMs` from procedure entry and the most recent `afterRefillMs` and `afterRestartMs` to the next observed gain. Absent values mean no such sample. Overlapping windows cannot isolate causality.
- Check `ok`, `idle`, `restored`, `matched`, `missing`, `conflicts`, `obstructed`, `unverified` and `scaffolds`. With remaining scaffolds, inspect `mc.build.cleanup(id)` results and verify again. After hard interruption recheck settings and the world. The client restores temporary settings on builder stop and preserves settings changed externally. Use `br.settings("allowInventory","allowBreak","allowBreakAnyway","allowPlace","buildInLayers","layerOrder","layerHeight")` for a single-tick snapshot.

## Fit

```powershell
node $cli play fit '{"cells":[[10,65,10,"minecraft:oak_stairs",{"facing":"west","half":"bottom"}],[11,65,10,"minecraft:oak_slab",{"type":"top"}],[12,65,10,"minecraft:oak_door"],[13,65,10,"minecraft:torch"],[14,65,10,"minecraft:air"]]}'
```

Audit 1–64 absolute cells. Add `"place":true` only for intentional placement within reach. Occupied cells are never replaced. Recheck all states after neighbor updates. A torch can be wall-mounted. Specify the lower door cell to check both halves, stair facing and half, and slab type. Include additional properties such as shape when important. Placement uses ordinary aim and cannot force a particular orientation. Inspect `remaining`, `occupied` and up to four zero-based mismatches. Reposition or correct manually if needed.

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
node $cli --cursors ./bench-cursors observe hp,pos,hunger
node $cli wait '{"timeout":60,"anyOf":[{"items":{"minecraft:iron_ingot":3}},{"event":"stuck","seconds":8},{"event":"durability_below","remaining":6}]}'
node $cli --script-started-at $pin --until 60 call script/watch timeoutSeconds=20 stallSeconds=0
node $cli --script-started-at $pin call script/status fullResult=true
```

Use one cursor directory per observer. `observe` stores only the revision per endpoint and sorted field set. Start with a new directory when prior observations are unavailable. Replace the projection on `reset:true`, merge changed keys and delete nulls. A revision alone means no change. Partial replies cannot advance the cursor. Use [Flow events](flow.md) to compose waits. Check `event`, `reason`, `events`, `matched` and `observed` where present. Read-only waits do not cancel the underlying work.

`play` waits up to 305 seconds by default. `play` and `run-async --until` return `state` with position, health and air on a completed watch. If observation fails, the CLI requests pinned cancellation where supported. `abortRequested` alone does not confirm cleanup. On deadline or disconnect use the **same** returned start time as `$pin`. If no start was acknowledged, inspect status first. Stop on a changed identity. Verify `running=false`, no error, and the complete JSON result. Confirm identity before aborting a current script. Check actual inventory, world and Baritone state before continuing.
