# Changelog

## 4.1.0

**Smelt 16 iron, put 15 ingots away, keep one in your pocket and leave the last coal untouched.**

An agent can now check that order before it takes a single step. Run `node scripts/mcp.cjs play plan --file iron.json` to see what’s missing, then give the same file to `play sequence` when you’re ready. [Try the furnace example](https://github.com/byte-qq/NeuroBridge/blob/v4.1.0/docs/gameplay.md#production-preview).

### From the chest to the furnace

- Preview gathering, collection, smelting and storage together. The preview checks the material budget without moving the player, spending items or starting a job. Chest access and free space still need a live check.
- When indexed supplies fall short, collection looks for nearby containers once and checks again. An empty index can still underestimate stock during preview.
- Opt into `supply` to fetch missing ingredients and fuel for a batch. Reserves are checked again before loading. An interrupted supply run can resume from its job ID.

### When the last two blocks are the hard part

- A failed route now shows eight lines of sight, obstacles at foot and head height, and the target column. The last active path is included when available. A clear view across a gap still means you need to check the ground.
- After a short overshoot on a dry descent, the agent can make one bounded correction within the original deadline. The original arrival check still decides success.
- The builder can descend, return within reach and remove its own temporary supports. Use `cleanup=false` for manual cleanup. Planting failures now identify unsuitable soil or a blocked placement face.

### Install

Use **Minecraft 1.20.1**, **Forge** and **Baritone 1.10.x**. Replace the previous NeuroBridge JAR in your mods folder. GraalJS is bundled. The optional **neurobridge-play-4.1.0.zip** includes the matching agent skill, CLI and examples. Extract it into your skills directory and run `node scripts/mcp.cjs start` from the extracted skill with Node.js 22 or newer.

## 4.0.0

**Ten raw iron. One new pickaxe. Seven ingots in the chest. One run ID.**

That’s the [iron workshop example](https://github.com/byte-qq/NeuroBridge/blob/v4.0.0/scripts/agent/examples/iron-cycle.json) in NeuroBridge 4.0. The agent gathers ore, returns to the workshop, smelts the batch, walks to the crafting table, makes a pickaxe and stores the rest. If a tree grows over the chest, the agent can inspect the blocked transfer and resume from the same run ID. The pickaxe is already made.

You can watch the whole trip with your mouse free. Press **F8** in the game world to switch between watching and taking control.

### What to download

- **Playing with an agent?** Put `neurobridge-4.0.0-1.20.1-forge.jar` and **Baritone 1.10.x** in your Forge 1.20.1 mods folder. Use Java 17.
- **Setting up the agent?** Extract `neurobridge-play-4.0.0.zip` and open `SKILL.md`. The kit includes a standalone Node.js CLI, example plans, reusable scripts, a local tool catalog and guides. No npm install is required. The default endpoint is `127.0.0.1:25566`.
- **Upgrading from 3.0?** Replace the old NeuroBridge JAR. GraalJS Community 23.1.13 is bundled. Keep Rhino only if another mod needs it. Test saved scripts on a copy first. Java interop is disabled. Check the original engine and run ID before resuming older work.

### The full journey from 3.0 to 4.0

All fifteen 3.1 development builds roll into this release. The entries below follow the order in which the features landed.

#### Beta 1 · Give the agent a plan

- Introduced the Node.js CLI, compact replies, single-connection batches and status cursors. Agents can ask what changed, compare saved regions and wait for combinations of game events.
- Added local Flow plans with checkpoints, pinned waypoints, station visits, walking collection, crafting and goal verification. Recovery checks the outstanding item deficit against the current inventory.
- Bundled bounded mining, deposit and region scripts. Added explicit aliases and checks for interrupted mining and region edits.

#### Beta 2 · Keep scripts with the profile

- Added a versioned script library with parameters, source inspection, patches and rollback. Bind a script to points or regions in the current world instead of hard-coding coordinates.
- Added guarded script steps to Flow and local validation of screenshot arguments.

#### Beta 3 · Let long jobs run in the background

- Added asynchronous execution for saved library scripts. Start a named job, watch its exact start time and retrieve its result while the private-world guard remains active.

#### Beta 4 · Turn common jobs into commands

- Added managed gameplay procedures for routes, layered builds, block-state checks, wheat planting and iron production. Builders can check supplies layer by layer and verify hotbar transfers.
- Added CLI event waits and observation cursors. Packaged the CLI, scripts and reference guides as a standalone agent skill.

#### Beta 5 · Make the next decision easier

- Added a single startup summary, local command help, API lookup and compact output by default. Request selected fields or `--full` when a decision needs more detail.
- Pinned long waits to the intended script. Station checks distinguish a stale point from an unloaded chunk. Irrigation checks the destination and verifies the water source after switching tools.

#### Beta 6 · Follow a moving target

- Added `/nb hunt` in single-player with a 4–32 block radius, hostile or all-mob selection and a one-minute limit. Baritone follows the chosen entity. Manual input stops the session.
- Added reusable hunting, ore gathering and field-return routines with an explicit surface checkpoint.

#### Beta 7 · Stop the right job and protect the hotbar

- Scoped travel settings to each library run. Owned mining stops on exit, timeout or exhausted tools. Cancellation can target a specific `startedAtMs`.
- Verified both stacks during hotbar swaps. Improved tool replacement, approaches to blocked grass and placement against containers.

#### Beta 8 · Build the way back down

- Added foundation and descent checks, selective vegetation clearing, checked refills and a return to ground after high builds.
- Wheat farming can harvest mature crops and approach missed planting spots from another side.

#### Beta 9 · Check the ground and the air

- Added per-tick air checks in private single-player. The agent can interrupt work to surface, yield to manual controls and verify breathing recovery.
- Separated horizontal and vertical arrival tolerances, checked dry footing before crafting and added bounded terrain surveys, ranked building sites and optional height maps.
- Added filtered tool schemas, compact watch summaries and targeted cancellation after failed waits.

#### Beta 10 · Cross the water

- Added `play boat` to launch, board, steer around obstacles and verify a dry landing. Intermediate destinations can remain on the water.
- Added vehicle state through `mc.player.getVehicle()` and steering checks against the boat’s actual heading.

#### Beta 11 · Change the engine

- Replaced Rhino with bundled GraalJS Community. Added runtime startup checks, warm-up, execution limits and runtime identity for saved work.
- Moved managed routes and core inventory operations into Java. Strengthened recovery for interrupted stack transfers, crafting, hotbar changes and world re-entry.

#### Beta 12 · Connect land, boats and furnaces

- `play travel` combines walking, a crossing and a verified landing. The boat pilot checks the initial route before boarding. Unknown shorelines can return partial progress.
- Baritone can choose among up to 16 dry arrival cells. `bstatus path=true` exposes the current path and nearby obstructions.
- Furnace loading estimates fuel for the recipe batch when the fuel item is supplied without a count. Explicit counts still take precedence.

#### Beta 13 · Run the production line

- Added `play sequence` for up to 32 ordered steps, plus `gather`, `smelt` and `store`. Split furnace loading and collection to do other work while the fuel burns.
- Record the run UUID before dispatch. Inspect completed steps, remaining work and inventory changes after a disconnect. Reconcile uncertain transfers before trying again.
- Added a hash-checked local tool catalog. Improved ore selection when a minimum mining height filters the scanner’s first candidates.

#### Beta 14 · Separate the exit from the destination

- Added a two-leg mine return with separate progress for reaching the surface and walking home. An unsafe landing can now suggest a nearby dry tile without changing the requested bounds.
- Added local `help quick`, `help exit` and `help scan` topics.

#### Beta 15 · Dig out and keep watching

- **Behavior change** — `play exit` now lets Baritone break and place blocks on the first leg. Choose a loaded, dry exit in open terrain away from buildings, farms and fluids. Use `dig=false` for an existing tunnel. The home leg restores protected travel. Existing `goto` plans keep their original behavior.
- Added free cursor mode. Launch with `-Dneurobridge.freeCursor=true` to keep Minecraft visible without capturing the pointer. Toggle with F8 outside menus. Health reports both the selected mode and actual mouse capture.

[Quick start](https://github.com/byte-qq/NeuroBridge/blob/v4.0.0/README.md) · [Gameplay recipes](https://github.com/byte-qq/NeuroBridge/blob/v4.0.0/docs/gameplay.md) · [Recovery guide](https://github.com/byte-qq/NeuroBridge/blob/v4.0.0/docs/flow.md) · [Script library](https://github.com/byte-qq/NeuroBridge/blob/v4.0.0/docs/script-library.md)

## 3.0.0

- Add resumable item collection and iron smelting with checkpoint reconciliation after interrupted transfers.
- Return the latest three retained chat messages by default, with pagination for older messages.
- Add grouped storage results, targeted screen reads, fishing watch, compact telemetry and task cost reporting.

## 3.0.0-alpha.4

- Show the latest three chat messages by default, with a cursor for earlier retained messages.

## 3.0.0-alpha.3
- Add checkpointed collection of requested items from multiple reachable chests and barrels.

## 3.0.0-alpha.2

- Recheck interrupted iron-smelting transfers with `reconcile` and resume with the same run ID.

## 3.0.0-alpha.1

- Add a checkpointed local iron-smelting procedure with repeatable run IDs and verified inventory deltas.
- Group storage matches by container on request. Add a chat page text budget and targeted screen reads.
- Watch a specific fishing run with a bounded wait. Offer compact script telemetry.
- Report task cost by the reason for each call.

## 2.9.1

- Confirm scripted mining when a broken waterlogged block leaves water behind.
- Verify wall torches placed by the scripted player API.
- Have CombatGuard reject escape routes with no confirmed landing in range.
- Keep waiting for Baritone while CombatGuard temporarily holds its route.

## 2.9.0

- **Read in-game chat from MCP.** `status` and `health` show a short preview and the number of messages after the agent's cursor. Use `chat/read` to read the retained messages in order. A second Forge client can act as a companion while you keep controlling your own player.
- **Fish from your current position.** `player/fish` watches your bobber for bites and checks that the drops reach your inventory. Start a run with a catch target or time limit, poll for results, or cancel it. CombatGuard can stop the run.
- **Confirm scripted mining.** `mc.player.breakBlockAt()` waits for server confirmation and releases the mining input when the action is interrupted.
- **Index MineColonies racks.** Storage scans record each rack block separately. Scans also free capacity when a previously indexed container is confirmed gone in a loaded chunk.
- **Reject malformed inventory arguments.** MCP crafting and furnace loading validate item IDs as strings, counts as positive integers, and `autoIntermediate` as a boolean before changing the inventory.

Minecraft 1.20.1 · Forge · Java 17. MineColonies support is optional.

## 2.8.0

**The world has coordinates. The camera has a target.**

NeuroBridge can read the terrain you've charted, make sense of the space around you, and turn a known coordinate into a single focused screenshot.

- **Read the map.** Optional Xaero World Map support adds `mc.world.mapLayers` and `mc.world.findMapSpots` for private single-player worlds. Query recorded surface or cave layers and search for combinations of block types and offsets. Block IDs come from live or already-saved world data, and the query never loads new chunks. Verified with Xaero World Map 1.39.9 on Forge 1.20.1.
- **Get your bearings.** `mc.world.raycast360` summarizes nearby geometry around the player. Use `mode: "scene"` for observed surfaces, open bearings, and depth changes, or query a single sector for exact hits.
- **Look right at it.** Pass `lookAt: [x, y, z]` to `gui/screenshot`. The camera aims at the target for one frame and restores its orientation. The player stays in place.

Minecraft 1.20.1 · Forge · Java 17. Xaero World Map is optional.

## 2.7.0

**The world remembers where you left off.**

Agents can resume work across chats and Minecraft restarts with saved checkpoints, one active task per world, and a searchable stockroom index.

- Use `world/checkpoint/save` and `world/checkpoints` to save and retrieve named positions, including their dimensions and optional notes.
- Use `task` in a private single-player world to save the goal, progress, next step, and an optional checkpoint.
- Use `storage` to register nearby chests and barrels, then look up a materials list in one call. Searches refresh known containers in loaded chunks and mark older counts when a container is unavailable. Batch searches return one location per item by default.
- Use `container/countItem` and `container/takeItem` to verify or take an exact item from an open chest or barrel. Partial stacks use a short sequence of inventory clicks.
- The README includes the agent workflow for resuming a task and collecting its materials.

## 2.6.1

- `mc.build` returns JavaScript objects on both success and failure. Remove `JSON.parse` around build calls in existing scripts.
- `mc.build.road` can replace the surface layer with gravel through `{flush: true}`.
- `mc.build.clear` starts a bounded demolition and lets agents verify the box after Baritone stops.
- `mc.inv.selectHotbar` accepts a slot index or item ID.

## 2.6.0

Agents can design and verify builds in JavaScript, including openings and temporary supports.

### Added

- `mc.build.create` turns a list of coordinates and block IDs into a Baritone build plan. `mc.build.road` generates gravel roads with cobblestone fill based on the terrain.
- Plans can mark doors and other openings with `keepClear`. Agents can preview material shortages and obstructions, verify the result in the world, and use `mc.build.cleanup` to remove reachable scaffolds tracked during the build.
- The README explains how agents can build, explore for unknown targets, approach and hunt animals, and verify each task.

### Fixed

- The combat guard can jump over a one-block step with enough headroom while approaching a ranged attacker or sprinting away from a threat.
- `baritone/watch` keeps waiting through a combat guard pause within its original timeout. The guard checks that its pause clears after combat and retries the resume command when needed.
- A mining message about skipping one unreachable block no longer ends the watch with an error. A failure that cancels mining is still reported.

## 2.5.0

Two things were still unbounded: the catalog a client reads before it does anything, and the images
it asks for while it works. The catalog loses its sixteen alias names and every definition that only
restated itself, so 12 115 characters across 42 tools became 6 598 across 30 - 45% less on every
request. Images now fit a 640x360 box instead of a 960-wide strip, about a quarter of the context for
the same whole screen. A script result is capped at a 400 character preview unless it is asked for
whole.

Nothing an agent could do disappeared, only the second name for it: a call to an old name answers
`unknown_tool` and suggests the grouped tool. The catalog also has a guard now - a unit test fails the
build if it grows past 7 000 characters, repeats a name or brings an alias back.

Measured in tokens, before client-side prompt caching:

| Cost | 2.3.0 | 2.5.0 | Saved |
|---|---:|---:|---:|
| Tool catalog, every request | 3 029 | 1 650 | -45% |
| Status poll: health + combat/status + world/snapshot | 772 | ~355 | -54% |
| The same poll as one `status` call | 772 | 74 | -90% |
| Screenshot | 727 | 307 | -58% |
| One turn: catalog plus one poll | 3 801 | 2 005 | -47% |
| 30-turn session, estimate | ~517k | ~243k | -53% |

The catalog and screenshot figures come from the build and from area arithmetic; the polling figures
come from a live client. The session estimate assumes one poll per turn and one screenshot every five.

### Removed

- The sixteen legacy tool names are gone: `combat/on`, `combat/off`, `baritone/stop`, `baritone/pause`,
  `baritone/resume`, `simulate/*` and `gui/*` now only exist as the grouped `combat`,
  `baritone/control`, `simulate` and `gui` calls. They made the catalog 1 762 characters heavier and
  taught two names for the same action.

### Changed

- The catalog is built by `ToolCatalog`, which keeps it static, free of Minecraft types and testable.
- `gui/screenshot` scales the whole frame into `maxWidth` x `maxHeight` (default 640 x 360, ranges
  1-1920 and 1-1080) instead of limiting width alone, and accepts `format: "jpeg"`. A model pays for
  pixels, not bytes, so JPEG changes the payload and not the context; a larger box is still available
  when detail matters.
- `script/status` returns `lastResult` as a 400 character preview, with `lastResultTruncated` and
  `lastResultLength` when it was cut; `fullResult: true` returns the whole result.
- `world/snapshot` no longer carries `skyLight`, `blockLight` and `skyDarkening`; `lightLevel` is
  computed from them and is what a caller acts on.
- The `simulate` schema lost the descriptions that only restated the parameter names.

## 2.4.0

This release is about what the agent pays before it does anything. A tool catalog arrives with every
request, so its size is a tax on every turn: it is now 8 422 characters instead of 12 115, and a
routine status read is 1 460 instead of 3 200. Nothing was taken away from the caller - the detail
moved to the tools that ask for it, and the old tool names still answer.

Measured on a live client with four hostiles and thirteen item types nearby.

### Changed

- MCP tool definitions are smaller, so clients spend less context discovering tools. Defaults moved
  into the schema instead of the prose, empty property lists are gone, and the placeholder "unused"
  parameter disappeared from seventeen tools.
- `health` reports a short guard summary (`mode`, `state`, `kills`, `threatCount`, `lastEvent`) and
  leaves threat details to `combat/status`, which keeps the latest three events. Omitted boolean and
  counter fields mean false or zero.
- World snapshots group passive mobs by type, combine inventory stacks, show the five nearest
  hostiles, and round display positions and distances. Empty arrays are omitted.
- `baritone/status` rounds its ETA to one decimal.

### Added

- `status` is the quick read an agent asks for most: position, health, hunger, light, time, the three
  nearest hostiles, inventory totals and the guard line, in about 300 characters.
- GUI widget lists have an optional compact form (`compact: true`) that returns text, type and index
  without coordinates; the full form still carries them.
- Combat, Baritone, mouse and keyboard, and GUI controls are grouped into `combat`, `baritone/control`,
  `simulate` and `gui` with an action or mode argument. The previous sixteen names still work as
  aliases and return the same results.
- A call to a tool that does not exist now answers `unknown_tool` with up to three suggested names
  instead of a bare error.

## 2.3.0

A release built from a live survival session rather than a test plan: the agent mined, smelted, crafted
armour, built a farm and slept through a night, and wrote down everything that got in its way. Most of
this was the mod answering confidently and being wrong - a day that was not day, a pause menu that was
not closed, a path that kept running after a timeout. Two of the fixes give the guard hands: it now
picks the strongest weapon in the hotbar and can pull food from the main inventory, so it stops
defending with a pickaxe and stops standing hungry next to a full bag.

Note for script authors: reads no longer throw. Expected failures come back as
`{ok: false, reason, detail}`, so a value has to be checked before it is used as a number or a position.

### Fixed

- The combat guard chooses a stronger hotbar weapon, can bring food up from the main inventory, and restores the selected slot after eating or combat.
- The guard leaves active scripts alone during recovery and restores borrowed movement after a normal stand-down.
- Day status and snapshot lighting now follow the world clock, including sky light, block light, and weather darkening.
- Closing the pause menu, or clicking in it, now answers `blocked` while the window is unfocused,
  because vanilla reopens that menu on the next tick. Other screens keep working without focus.
- Failed Baritone goto requests stop their path, and block breaking handles coordinate mistakes and blocks without collision.
- Bucket interactions can target fluid sources, and furnace status reports a missing furnace as a normal error result.
- Block searches accept several IDs and return nearby matches in distance order.

### Changed

- Expected read failures return `{ok:false, reason, detail}` instead of throwing; scripts should check the result before using it.
- `baritone/goto` accepts `keepRunning` for a deliberate background path and reports whether a failed path stopped.

## 2.2.2

A small release, mostly about saying things plainly. The documentation stops pretending Baritone is
optional, the guard can be switched from the chat line instead of a hand-edited JSON file, and the
build no longer runs on deprecated GitHub Actions.

### Added

- `/nb combat` reports the mode and what the guard is doing, and `/nb combat on|off|advisory`
  switches it and saves the config, so the guard no longer needs a hand-edited JSON file in the
  middle of a session. The words are normalised in one place, so `on`, `fight` and `enable` all mean
  `auto`.

### Changed

- Baritone is now stated as a requirement instead of an optional extra. It is the navigation engine
  (`mine`, `build`, `farm`, `explore`, `follow`), it keeps routes off lava and cliffs, and the guard
  hands routeing back to it between fights, so advertising the mod as working without it was wrong.
  `mods.toml` declares load ordering after `baritone`/`baritones`, and startup logs one clear line
  when it is missing. It is not a mandatory dependency because some Baritone distributions ship as a
  plain library jar that Forge does not see as a mod, and a mandatory entry would stop the game from
  loading for those users.
- GitHub Actions moved to `checkout@v7`, `setup-java@v6`, `upload-artifact@v7`,
  `wrapper-validation@v6` and `action-gh-release@v3`. The Node 20 deprecation warnings are gone from
  every build and release run.

## 2.2.1

A patch about the guard's own feet. Baritone keeps its routes off lava and cliffs, but the guard
pauses it during a fight and drives the player in straight lines - so it now looks one step ahead
before it moves, and refuses a step it cannot survive.

### Fixed

- The guard could run the player into lava or off a cliff. Baritone is paused during a fight, so its
  pathfinder was not watching, and `flee`, `retreat` and `approach` all moved in straight lines. It
  now reads the cell it is about to step into: an escape from a creeper tries the diagonals and then
  the sides when lava is straight behind, backpedalling stops at the edge, and closing on a shooter
  refuses a lethal step. `combatSafeFall` sets the drop it will still take, defaulting to vanilla's
  three-block threshold. Events name what happened (`escape: detoured`, `held position: lava ahead`).
- A desperate escape could pick a fall that kills. `combatMaxFall` (10 blocks) now bounds it, and the
  limit tightens with health - a fall may cost at most half of it - so a player on six health stops
  at six blocks. When nothing survives, the guard holds its ground instead of running off the edge.

### Added

- `docs/guard-movement.md` records why a general hazard layer is not being built: Baritone already
  keeps its own routes off lava and cliffs, and the guard is the only thing that leaves those routes.

## 2.2.0

This release lets the client act while the agent is busy. A guard now defends the player on its
own - it fights what attacks, runs from creepers, holds a shield, side-steps arrows and walks down
shooters instead of standing in the open - and it hands control back the moment the agent swings.
The toolset around it grew as well: the world can be read in one call, and crafting, furnaces and
block placement are one tool call each instead of a script.

### Added

- Automatic self-defence (`combatMode`: `auto`/`advisory`/`off`, default `auto`). It fights mobs
  that target the player within `combatEngageRadius`, backs away from creepers, retreats at low
  health or when outnumbered, closes an open screen, pauses Baritone instead of cancelling so the
  task resumes, and gives up after `combatMaxSeconds`. It never chases a mob it cannot reach.
- `combat/status`, `combat/on` and `combat/off` MCP tools, plus a `combat` block in `health`
  with the state, target, kill count, the current threats and the last five events.
- The guard eats between fights below `combatEatHealth`, runs instead of trading hits at or below
  `combatFleeHealth`, wakes the player when a mob reaches the bed, and stands down for three
  seconds when it detects a swing the agent made itself.
- Shooters inside `combatApproachRadius` are walked towards instead of traded with at range; the
  guard keeps a shield up for the whole melee exchange (`combatUseShield`) and side-steps arrows,
  tridents and fireballs (`combatDodgeProjectiles`).
- `world/snapshot` reads the surroundings in one call: position, health, light, time of day, the
  nearby mobs, points of interest and an inventory summary.
- `inv/craftRecipe` crafts by item id from the registered recipes, preferring the recipe book and
  falling back to grid placement, and fills in missing planks and sticks by itself. It works in the
  inventory grid and at a crafting table.
- `inv/furnaceLoad`, `inv/furnaceTake` and `inv/furnaceStatus` move input and fuel into a furnace,
  collect the output, and report input, fuel, output and cook progress.
- `player/placeNear` places a held or inventory item in a suitable nearby spot,
  `player/canInteract` reports whether a block can be reached and what obstructs it, and
  `player/lookForward` resets the pitch to the horizon.

### Fixed

- Closing on a shooter never triggered: the scan radius stopped at 7.5 blocks, so a skeleton at
  nine blocks was filtered out before the policy saw it. The scan now covers
  `combatApproachRadius`, and a shooter with line of sight is approached before it acquires a
  target.
- Projectile dodging never ran while closing on a shooter, because that branch returned early.
  Dodging now runs during the approach too, with a six-block scan - an arrow crosses almost three
  blocks per tick.
- The shield never blocked: it was re-raised every tick, which restarts the use timer, and the
  vanilla client drops an item use whose use key is not held. The guard now presses the use key
  once, leaves the shield alone for the whole exchange, and reports `shieldRaised` only when the
  player really is blocking.
- `health.combat` reported `dodges` and `shieldRaised` as constants. Both counters are now wired to
  the code they describe, so the shield and dodge paths can be verified directly.
- A hotbar refill or an `item replace` produced a false `manual combat`: vanilla resets the attack
  ticker whenever the main-hand item changes, which looked exactly like a swing. Manual combat is
  now detected from the attack key and from hits the guard did not make.
- `health.combat.lastDecision` held the action name (`engage skeleton`) instead of the reason, so a
  caller could not tell an approach from a fight. It now carries the decision reason
  (`approaching skeleton at 8.7`, `engaging zombie at 3.0`, `creeper at 4.0`).
- An attack made through `player/attack*` stood the guard down for three seconds but left no trace
  in the event log; it is now recorded as `manual combat (api)`.
- `health.combat` reports `projectiles`, the number of arrows, tridents and fireballs within six
  blocks, so a missing dodge can be told apart from a run where nothing was fired.
- The guard closed a container screen with `setScreen(null)`, which left the menu open server-side,
  so a `craftGrid` call could keep clicking slots during a fight. It now uses `closeContainer()`.
- A creeper was "retreated" from at walking speed, which is slower than a creeper: it exploded
  anyway. Creepers now trigger the sprint-away path, and a creeper that blows itself up is no
  longer counted as the guard's kill.
- The first tick after joining a world produced a false `manual combat` event; the new detection
  re-baselines on the first tick of every world.
- `baritone/status` reported `active` with `paused:false` while the guard had Baritone paused; the
  pause process is now recognised by its display name and reported as idle.
- Dying mid-fight left Baritone paused forever. A reset now cancels the task instead of resuming it
  at the respawn point.
- `player/attack*` tells the guard about the swing before it happens, so the agent does not trade
  blows with its own guard.
- `player/canInteract` reports the obstruction that stops a click instead of failing silently, and
  closing a screen is verified rather than assumed, so a container cannot stay open after a
  reported success.
- `collectNearbyDrops` succeeds when there is nothing to collect instead of reporting an error.
- `sleep` verifies that morning arrived instead of returning as soon as the bed was entered, and
  the pitch is reset to the horizon before a screenshot.

## 2.1.2

A plumbing release, mostly about being interrupted politely. The MCP status and control tools no
longer queue behind the script engine, so they answer while a `baritone/watch` is running; a tool
call with a missing argument answers `invalid_argument` instead of a stack trace; and screenshots
come back as MCP image blocks that clients render directly.

### Changed

- `baritone/status`, `baritone/stop`, `baritone/pause` and `baritone/resume` answer straight from
  the bridge instead of entering the script engine. They used to return `engine_busy` whenever a
  `baritone/watch` or a long script held the single engine slot.
- `gui/screenshot` returns a native MCP `image` block plus a text block with `width`, `height`
  and `scale`; pass `format: "base64"` for the old single JSON block.
- `health` also reports `screenPaused`, `windowFocused` and `clientTicks`, so a sample can be
  matched to the frame it describes.

### Fixed

- A tool call with a missing required argument - for example `script/eval` without `code` - now
  answers `{ok:false, reason:"invalid_argument", detail:"missing required parameter 'code'"}`
  instead of a raw NullPointerException.
- `script/eval` no longer appends `undefined` to its output when the last statement returns
  nothing.

## 2.1.1

A reporting release. `baritone/command` used to answer "accepted" for any command Baritone
recognised, which is also what it answered when nothing started. It now waits five ticks,
checks whether that command's process actually took control, and names the reason when it did
not.

### Added

- `baritone/watch` waits for whatever is running (`mine`, `farm`, `explore`, `build`, `tunnel`,
  `follow`) to stop, fail, pause itself or time out, and answers
  `{ok, reason, detail, elapsedMs}`. `ended` means the process stopped, not that it succeeded:
  these tasks have no success signal.
- Scripts get the same reports without leaving JavaScript: `br.commandReport(cmd)`,
  `br.statusReport()`, `br.watchReport(seconds)`, and `br.mineReport`, `br.buildReport`,
  `br.farmReport`, `br.exploreReport`, `br.followReport`, `br.tunnelReport`, which take the
  same arguments as the boolean task methods.

### Changed

- `baritone/command` returns `{ok, reason, detail, accepted, active, processPaused,
  etaSeconds, elapsedMs}`. `reason` is empty on success, otherwise `unknown_command`,
  `not_started`, `baritone_error`, `baritone_paused`, `baritone_unavailable`,
  `baritone_reflection_error` or `not_verified`. Cancellation verbs succeed when Baritone ends
  up idle; verbs with no process (`set`, `help`, `waypoints`) succeed once accepted.
- `baritone/status` reports `state`, `process`, `processPaused`, `lastWarning` and `lastError`
  next to mode, activity and ETA.
- A task that pauses itself is no longer reported as healthy. The builder says
  `Unable to do it. Pausing...` when it cannot place the next block, and that now returns
  `baritone_paused`; `baritone/command("resume")` restarts it.
- Baritone's give-up lines are recognised for every open-ended verb, not only pathing:
  `No locations ... known, cancelling` and `Unable to find any path ... canceling mine` for
  mine, `Farm failed` for farm, `Failed` for explore, and `Cannot find <file>`,
  `No schematic currently open`, `Missing materials for at least:`, `Skipping layer that I
  cannot construct` for build. Success lines such as "Done building" and "Explored all chunks"
  stay non-warnings.
- Baritone's `failureTimeoutMS` is lowered from 2000 ms to 1000 ms, so an impossible request is
  refused sooner instead of pathing on. `baritoneFailureTimeoutMs` in
  `config/neurobridge.json` changes it, and `0` leaves Baritone's value alone; it is applied on
  startup and on `/nb reload`.

## 2.1.0

Additive release: the scripting contract from 2.0.0 is unchanged, so existing scripts keep
working.

### Added

- MCP `baritone/goto`, `baritone/status`, and `baritone/stop`. `baritone/goto` blocks until
  the path ends and returns `{ok, reason, detail, elapsedMs}`, so an agent gets the outcome in
  one call instead of polling for it.
- A busy script engine now answers with
  `{ok:false, reason:"engine_busy", running:{source, script, startedAtMs, elapsedMs, progress}, hint}`
  instead of a bare error string, so a caller can choose between waiting and aborting. The
  run is still refused rather than queued: a plan that waited for another script is stale.

### Changed

- The two slot-argument exceptions in `mc.inv` were the only Russian strings in the mod and
  now read in English, matching the rest of the messages an agent sees.

### Docs

- README: add an "Examples for agents" section with five worked scripts (ore mining,
  defensive reads, container moves, Baritone navigation, widget clicks) and consolidate the
  reason-code vocabulary into one "Result objects" table instead of three separate lists.
- README: document every `br.*` binding and the three Baritone MCP tools.

## 2.0.0

The scripting API changed shape, so existing scripts need updating. Everything below was
verified against a live client, not only by compiling.

### Breaking changes

- **The built-in AI assistant is gone.** `mc.ai`, `/nb ai`, `/nb aivision` and the `ai*`
  config fields no longer exist. `AiClient`, `AiPlanner` and `AiApi` were deleted. The mod is
  now purely a local scripting and MCP surface for your own agent.
- **Mutating calls return `{ok, reason, ...}` instead of a boolean or a count.** `reason` is
  empty on success; otherwise it is one of `no_world`, `chunk_not_loaded`, `unknown_id`,
  `out_of_reach`, `blocked`, `config_disabled`, `timeout`, `not_verified`, `invalid_argument`.
- **Reads throw instead of inventing data.** `getBlock`, `getBlockInfo`, `getBiomeAt` and
  `getLightLevel` fail on an unloaded chunk instead of answering `minecraft:air` or `0`;
  `getX/getY/getZ/getPos/getHealth/getMaxHealth` fail outside a world instead of answering
  `0`, `(0,0,0)` or `20`.
- **Two slot index spaces, and numbers are rejected.** `mc.inv.findSlot()` returns
  `{inv, menu, container}`; menu actions (`clickMenuSlot`, `moveMenuSlot`, `swapSlots`,
  `quickMove`, `dropSlot`) refuse bare numbers, so pass that object or `{menu: index}`.
  `getContainerSize()` counts external container slots only; `getMenuSize()` returns every
  slot in the open menu. `depositItem()`, `withdrawItem()` and `storeAllExcept()` return
  `{ok, moved, reason}`; `craftGrid()` and `refillSlot()` return objects too.
  Slot `-999` is gone from `clickSlot` — use `dropCarried()`.
- **Click and screenshot coordinates are framebuffer pixels.** `simulate/click`,
  `simulate/mouseDrag`, `simulate/scroll` and `mc.gui.click` take framebuffer pixels. Widget
  bounds carry `pxX/pxY/pxWidth/pxHeight` next to the GUI-space `x/y`. Screenshot grid labels
  are framebuffer coordinates, and the response reports `scale = sourceWidth / width`.
- **`gui/screenshot` no longer writes files.** It returns base64 only; default `maxWidth` is
  960, allowed range 1–1920.
- **MCP `script/eval` runs sandboxed.** No `Packages`, no `Java.type`, no host class access.
  In-game `/nb eval` is trusted and keeps Java interop through `Java.type("...")`.
- **`serializeStack` reports `damage` and `maxDamage`** instead of a `durability` field that
  actually held the damage value.
- **`br.waitUntil()` no longer reports `completed` when it cannot see Baritone.** It fails
  with `baritone_unavailable`, `baritone_reflection_error` or `baritone_not_started`.

### Security

- The MCP listener binds loopback addresses only and refuses anything else with an error.
- `gui/screenshot` cannot be used to write an arbitrary file any more.
- MCP scripts cannot reach Java classes; the eval sandbox applies to every MCP call.
- JSON-RPC notifications no longer receive a response, `ping` is implemented, and a request
  without `method` returns `-32600` instead of `-32601`.

### Fixed

- `findBlocksInBox` could freeze the client: the box volume is now checked before any game
  thread work, and `findBlocks*` report `truncated`, `effectiveRadius`, `scanLimitHit` and
  `unloadedChunks`.
- `br.waitUntil` distinguishes `ACTIVE`, `IDLE`, `UNAVAILABLE` and `ERROR`; the start grace is
  tied to the timeout and no longer cancels navigation that is still initialising.
- An aborted script left injected keys pressed forever. Keys are now tracked, released on
  every exit path, and the player's own held keys are restored rather than cleared.
- Movement and breaking are gated on an open GUI, singleplayer pause, death and spectator
  mode; breaking stops after 30 s or beyond six blocks; respawn and dimension changes reset
  the state, so blocks are no longer broken at stale coordinates in a new world.
- Screenshot capture no longer blocks the render thread: pixels are read on the render
  thread, PNG encoding happens elsewhere, the native image is closed on every path and GL
  state is restored.
- A timed-out MCP script is aborted instead of continuing to drive the player, and the script
  slot is always released.
- `/nb reload` applies changes to the MCP host, port or enabled flag and verifies that the
  listener is actually up; `/nb port` reports the real outcome instead of claiming success.
- `creativeGive` without an explicit slot reuses the matching stack and sets the requested
  count instead of adding on top of what was already in the slot.

### Added

- `mc.gui.clickElement(index, button?)`, which clicks an entry from `mc.gui.getElements()`.
- `br.mode()` alongside `br.version()`, which now returns the real Baritone version.
- A shared `ActionResult` vocabulary so every API answers with the same reason codes.
- `scripts/mcp-stdio.mjs`, a Node.js stdio adapter, and a "Connect an MCP client" section in
  the README with a Cursor config and an MCP Inspector command.
- Continuous integration on pull requests, and 20 unit tests covering block ids, Baritone
  messages and the reason vocabulary.

### Internal

- Java sources are compiled as UTF-8 regardless of the machine locale, which previously made
  non-ASCII comments fail intermittently.
- The dead `lang/en_us.json` was removed and the mod author is listed consistently.

## 1.0.1

Previous release.
