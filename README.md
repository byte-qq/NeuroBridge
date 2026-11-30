# NeuroBridge

Client-side Minecraft automation for Forge 1.20.1, designed for AI agents to inspect and control the game through MCP. It also supports Rhino JavaScript, and its navigation runs on Baritone.

Created by **byte-qq**, **Gemini** & **OpenAI Codex** · MIT License

## Install

Put the NeuroBridge JAR, Rhino and Baritone in your instance’s `mods/` folder. Rhino must be the 1.20.1 build; the exact version this mod is compiled against is pinned as `deps.rhino` in `gradle.properties`. Baritone 1.10.x is required, not optional: it is the navigation engine behind `mine`, `build`, `farm`, `explore` and `follow`, and the safe routeing the rest of the mod leans on. A missing install is logged at startup, and `health` already reports `baritoneAvailable: false` instead of failing every navigation call one by one. The MCP server starts on `127.0.0.1:25566` and uses newline-delimited JSON-RPC over TCP.

> The listener carries MCP JSON-RPC messages over a raw TCP socket, which is not one of the two standard MCP transports (stdio and Streamable HTTP). A desktop MCP client cannot connect to it directly; it needs a small stdio↔TCP bridge. The supported interface for now is the MCP methods themselves: `initialize`, `ping`, `tools/list`, `tools/call`.

## Connect an MCP client

Launch Minecraft with NeuroBridge. The mod serves MCP protocol `2024-11-05` (reported by `initialize` and in `tools/list` metadata) over newline-delimited JSON-RPC on loopback TCP. This connection uses neither TLS nor authentication. The Node.js adapter exposes it as standard MCP stdio on the same machine.

The server accepts only loopback addresses. MCP scripts can call the game APIs with Java interop disabled.

For [Cursor](https://cursor.com/docs/mcp), add this to `.cursor/mcp.json` and replace the adapter path with the absolute path to your checkout. The port must match `mcpPort`.

```json
{
  "mcpServers": {
    "neurobridge": {
      "type": "stdio",
      "command": "node",
      "args": ["C:/path/to/NeuroBridge/scripts/mcp-stdio.mjs", "25566"]
    }
  }
}
```

From the checkout, list the tools with [MCP Inspector](https://github.com/modelcontextprotocol/inspector).

```sh
npx --yes @modelcontextprotocol/inspector --cli node scripts/mcp-stdio.mjs --method tools/list
```

## Commands

| Command | What it does |
| --- | --- |
| `/nb status` | Show MCP, Baritone, and script status |
| `/nb reload` | Reload the config and apply changes to the MCP host, port, or enabled state |
| `/nb port <port>` | Start MCP on the requested port and save it after the listener binds |
| `/nb eval <js>` | Run trusted local JavaScript. Load a Java class with `Java.type("java.util.UUID")` |
| `/nb abort` | Cancel the script and script navigation |
| `/nb combat` | Report the combat mode and what the guard is doing |
| `/nb combat on\|off\|advisory` | Switch the guard and save it to `config/neurobridge.json` |

## Scripting

### Result objects

Every mutating call returns `{ok, reason, ...}`. `ok` is `true` on success and `reason` is then the empty string. On failure `reason` says why, and the remaining fields carry whatever evidence the call gathered.

| `reason` | Meaning |
| --- | --- |
| `no_world` | No world is loaded, so there is nothing to act on |
| `chunk_not_loaded` | The target chunk is not loaded |
| `unknown_id` | The block, item, or tag ID is not registered |
| `out_of_reach` | The target is outside interaction range |
| `blocked` | Refused: obstructed, no screen open, or an invalid game state |
| `config_disabled` | Disabled in `config/neurobridge.json` |
| `timeout` | Started, but no effect was observed before the deadline |
| `not_verified` | The effect could not be confirmed and may still have happened |
| `invalid_argument` | Wrong argument type or value when an action returns a result |

Reads return their usual value on success. Expected failures return `{ok:false, reason, detail}`; check `result.ok === false` before treating an object as a successful read. Malformed calls and programming errors can still throw.

- `mc.player` and `mc.world` cover player actions and world queries. Use `br.gotoNear()` and `br.waitUntil()` for navigation, `br.version()` for the installed Baritone mod version, and `br.mode()` for `"native"`, `"chat_fallback"`, or `"none"`. MCP clients can discover tools with `tools/list`. The catalog is the same throughout a session. A call to an unknown tool returns `{ok:false, reason:"unknown_tool", detail, closest}` with up to three suggested names.

| MCP tool | Returns |
| --- | --- |
| `status` | Rounded player position and health, hunger, light, time, three nearest hostiles, inventory totals and guard mode/state/target. |
| `world/snapshot` | Rounded player position and health, hunger, armor, light and time, nearby mobs, stations and combined inventory counts. `lightLevel` already folds in sky and block light; the raw layers are not sent. |

Use `status` for routine polling. `inventory.types` counts distinct item IDs and `inventory.count` counts individual items. `more` counts hostiles beyond the three shown.

`script/status` returns `lastResult` cut to 400 characters: `lastResultTruncated` and `lastResultLength` say so, and `fullResult: true` returns it whole. Polling a script that logs a large object is otherwise the most expensive read in the toolset.

| MCP tool | Arguments | Example arguments |
| --- | --- | --- |
| `combat` | `mode`: `on` (auto), `off`, `advisory`. | `{"mode":"advisory"}` |
| `baritone/control` | `action`: `stop`, `pause`, `resume`. | `{"action":"pause"}` |
| `simulate` | `action`: `click`, `mouseDrag`, `scroll`, `pressKey`, `hotkey`, `typeText`, `pasteText`. See below for action arguments. | `{"action":"click","x":320,"y":240}` |
| `gui` | `action`: `openInventory`, `close`, `enumerateWidgets`, `clickButton`, `selectListItem`. `enumerateWidgets` accepts `compact` (default false), `clickButton` takes `target` (text/class substring), and `selectListItem` takes `text` (entry substring). | `{"action":"enumerateWidgets","compact":true}` |

For `simulate`, `click` takes `x`, `y`, and optional `button`. `mouseDrag` takes `xStart`, `yStart`, `xEnd`, `yEnd`, and optional `button` (`left`, `right`, `middle`, default `left`). Mouse coordinates are framebuffer pixels. `scroll` takes `clicks` and optional `x`, `y` (default 500 each). `pressKey` takes `key` and optional `holdSeconds`. `hotkey` takes comma-separated `keys`. `typeText` and `pasteText` take `text` and optional `pressEnter`.

In MCP snapshots, `hostile` lists up to five nearest mobs within 16 blocks. `more` counts the other hostiles when present. `passive` groups mobs by ID with `count` and `nearest` distance in blocks. Empty arrays are omitted. Mob and inventory IDs omit the `minecraft:` namespace. Modded IDs retain their namespaces. Station positions are exact block coordinates. The JS method `mc.world.getSnapshot()` keeps its original shape and precision.

  - **Read-fail policy (`mc.world` / `mc.inv`):** missing worlds or chunks and unknown block/tag IDs return `{ok:false, reason, detail}` rather than an invented value; see [Result objects](#result-objects).
  - `mc.world.findBlocks()`, `findBlocksByTag()`, `findBeds()`, and `findContainers()` return `{blocks, truncated, effectiveRadius, radiusTruncated, scanLimitHit, unloadedChunks}`.
- `mc.inv` separates **player Inventory indices (`0..40`: `0..8` hotbar, `9..35` main, `36..39` armor, `40` offhand)** from **open AbstractContainerMenu indices (`0..N`)**:
  - `mc.inv.findSlot(query)` and `mc.inv.findSlots(query)` return `{inv, menu, container: "player"}` (or `null` / `[]`). Legacy numeric lookups remain available via `mc.inv.findSlotIndex(query)` and `mc.inv.findSlotsIndices(query)`.
  - Item stack objects from `mc.inv` expose `damage`, `maxDamage`, and `durabilityLeft` (replacing the misnamed `durability` / `maxDurability` fields).
  - Convert between spaces with `mc.inv.toMenuSlot(invSlot)` and `mc.inv.toInventorySlot(menuSlot)`. `mc.inv.getContainerSize()` counts only external container slots; `mc.inv.getMenuSize()` returns all slots in the active menu.
  - Menu actions (`clickMenuSlot`, `moveMenuSlot`, `swapSlots`, `quickMove`, `dropSlot`, and aliases `clickSlot`, `moveSlot`, `moveItem`) reject bare numeric arguments with a programming error so a player inventory index can never silently click a chest or crafting slot — pass a slot object from `findSlot()` / `getContainerItem()` or `{menu: index}` (e.g. `{menu: mc.inv.toMenuSlot(12)}`).
  - Mutating contract actions return `{ok, reason, ...}` using the codes listed in [Result objects](#result-objects):
    - `mc.inv.refillSlot(slot, item?)` returns `{ok, reason, slot, id?, count?, detail?}` after verifying the slot updated.
    - `mc.inv.craftGrid(recipe, repeat?)` (and `craft`) returns `{ok, reason, crafted, detail?}`.
    - `mc.inv.depositItem()`, `mc.inv.withdrawItem()`, and `mc.inv.storeAllExcept()` return `{ok, moved, reason, detail?}`. Use `mc.inv.dropCarried()` instead of slot `-999`.
- In creative mode, `mc.inv.creativeGive(id, count?, slot?)` sets up to `count` items in a slot. With no slot, it uses the first matching stack in the hotbar or main inventory, or the first empty slot if there is no match. `mc.inv.creativeClear(slot?)` clears one slot or the entire inventory. Player slot indices start at 0. `mc.gui.creativeSearch(query)` searches the open creative picker by name or registry ID.
- JS exposes `mc.gui.screenshotBase64(maxWidth?, grid?)` for local capture. MCP tool `gui/screenshot` returns the image as a standard MCP `image` content block, plus a text block with image dimensions, source dimensions and horizontal `scale = sourceWidth / width`; pass `format: "base64"` for the pre-2.1.2 single JSON block, or `format: "jpeg"` for a smaller payload. The image is the whole screen scaled to fit `maxWidth` × `maxHeight` (defaults 640 × 360, ranges 1–1920 and 1–1080) with the aspect ratio kept. A model pays for pixels, not bytes: 640×360 costs about a quarter of 960×540, and JPEG changes nothing in context. Pass `grid: false` to hide the grid. Grid labels are framebuffer coordinates. For clicks, map image coordinates using `floor((x + 0.5) * inputWidth / width)` and `floor((y + 0.5) * inputHeight / height)`.
- Click, drag, and scroll use framebuffer pixels. Widget bounds include GUI coordinates (`guiX`, `guiY`, `width`, `height`) and framebuffer coordinates (`pxX`, `pxY`, `pxWidth`, `pxHeight`). Legacy `x` and `y` are GUI coordinates. In JS, `mc.gui.clickElement(index, button?)` clicks an entry from the current `mc.gui.getElements()` list.
- Each script starts in a fresh Rhino scope. MCP `script/eval` uses `mcpEvalTimeoutSeconds` (default 120) from `config/neurobridge.json` and automatically aborts the run on timeout.
- Only one script runs at a time, and a second call does not queue. It returns `{ok: false, reason: "engine_busy", running: {source, script, startedAtMs, elapsedMs, progress}, hint}`. Retry only after re-reading the world: a plan made before the previous script finished is usually stale, which is why the engine refuses instead of deferring it.

### Build plans

Use `mc.build` through `script/eval`. Each call returns a JSON string. The current plan stays in the client across script calls. Creating another plan replaces its ID, and changing worlds invalidates it.

```js
// Replace the waypoints with positions from your world. Y is the approximate road surface.
mc.build.road([[100, 64, 100], [111, 64, 100], [115, 65, 104]], 3, 2)

// Or design a structure at an origin. Each entry is [dx, dy, dz, blockId].
mc.build.create([100, 64, 100], [[0, 0, 0, "cobblestone"], [1, 0, 0, "oak_planks"]])
```

- `road(points, width?, maxFill?)` uses gravel and fills low spots with cobblestone. Use width 1, 3, or 5 and at most 4 fill blocks per column. It looks for ground near each waypoint's height, raises low columns to limit height changes between neighbors to one block, and allows replacing grass and ferns in road cells.
- `create(origin, blocks)` supports up to 2,048 full placeable blocks using their default block states, with a bounding box of at most 131,072 cells. Only the listed cells are part of the plan.
- `create(origin, blocks, keepClear)` also accepts a list of relative coordinates that must remain air. For a doorway, pass positions such as `[[1, 0, 0], [1, 1, 0]]`. Existing blocks in these cells prevent starting the build. Temporary obstructions and unchecked cells prevent `verify` from reporting completion.
- `preview(planId)` lists matching and missing blocks, occupied targets, unsupported falling blocks, unverified cells, and inventory shortages. `start(planId)` rechecks those conditions before launching. Use native Baritone with `allowBreak` set to false and keep `allowBreakAnyway` empty. Put the required materials on the hotbar or enable Baritone's `allowInventory` for access to the main inventory.
- `verify(planId)` repeats the world comparison. Use its `complete` field to confirm completion. If the task stopped partway through, fix the reported issues and call `start` again with the same ID. Use `baritone/control` to stop a running build before restarting it.
- After the builder stops, call `cleanup(planId)` to break reachable scaffolding attributed to this Baritone build and confirmed by the server. `verify` reports these blocks as `scaffolds`, and `cleanup` reports how many were removed and how many remain. Move within reach of the reported cells and call it again if needed. Attribution lasts while the relevant chunks stay loaded in the same world session.

### Baritone

Baritone is a requirement of this mod, not an optional extra. It is the navigation engine: `mine`, `build`, `farm`, `explore`, `follow` and every `goto` are its processes, it keeps routes off lava and cliffs, and the combat guard hands routeing back to it as soon as a fight ends. Without it the mod still loads, because a Baritone distribution can be a plain library jar that Forge does not see as a mod, but navigation answers `baritone_unavailable`, startup logs the reason, and `health` reports `baritoneAvailable: false`.

`br.mode()` reports how NeuroBridge reached it: `"native"` (API present), `"chat_fallback"` (chat commands only), or `"none"`. Most calls report whether the request was accepted, not whether it succeeded, so navigation is verified with `br.waitUntil()`.

| Group | Methods |
| --- | --- |
| State | `isLoaded`, `mode`, `isActive`, `isPaused`, `paused`, `version`, `eta`, `setting` |
| Navigation | `goto`, `gotoNear`, `goal`, `path`, `come`, `axis`, `thisWay`, `surface` |
| Tasks | `mine`, `follow`, `farm`, `explore`, `build`, `tunnel` |
| Control | `stop`, `cancel`, `forceCancel`, `pause`, `resume` |
| Waiting | `waitUntil(timeoutSeconds?, stallSeconds?, failOnWarning?)`, `watchReport(timeoutSeconds?)` |
| Reports | `commandReport(cmd)`, `statusReport()`, `mineReport`, `buildReport`, `farmReport`, `exploreReport`, `followReport`, `tunnelReport` |
| Escape hatch | `command("goto 100 64 -20")` |

`goto(x, y, z)` and `gotoNear(x, y, z, radius)` return `true` when pathing started. `stop()` and `cancel()` are the same call. `eta()` returns seconds, or `-1` when no path is active. `setting(name)` reads a Baritone setting and `setting(name, value)` writes it.

The plain task methods (`mine`, `build`, `farm`, `explore`, `follow`, `tunnel`) still answer the old question, "was the command accepted". Their `*Report` twins take the same arguments and return the JSON report described below, so a script never has to check `true` and guess why nothing happened:

```js
var r = JSON.parse(br.mineReport("diamond_ore"));
if (!r.ok) log(r.reason + ": " + r.detail);
```

`waitUntil()` returns `{ok, reason, detail, elapsedMs}` and reports success only when the path really ended. `reason` is `completed`, `timeout`, `stalled`, `aborted`, `baritone_warning`, `baritone_unavailable`, `baritone_reflection_error`, `baritone_not_started`, or `goal_not_reached`. Baritone warnings such as "Unable to path" fail as `baritone_warning` instead of a false `completed`.

Over MCP the same navigation is seven tools. `baritone/goto` blocks until the path ends and returns that same object, `baritone/status` reports mode, state, current process, ETA, whether the process paused itself, and the last warning or error, `baritone/control` with `action: "stop"`, `"pause"` or `"resume"` changes the path and, like `baritone/status`, answer without entering the script engine, so they keep working while a watch is running, `baritone/command` runs any other verb (`mine`, `farm`, `explore`, `build`, `tunnel`, `follow`, ...), and `baritone/watch` waits for whatever is running to stop.

`baritone/command` returns `{ok, reason, detail, accepted, active, etaSeconds, elapsedMs}`. It waits five ticks after the call, then asks Baritone whether a process actually took control. `ok` means "the task is running", never "the task finished", because "mine until done", "farm" and "explore" have no terminal condition the mod could verify. `reason` is empty on success, otherwise one of:

| `reason` | Meaning |
| --- | --- |
| `unknown_command` | Baritone did not accept the verb |
| `not_started` | accepted, but no process took control within five ticks |
| `baritone_error` | a Baritone warning arrived instead of a task (for example "No blocks found") |
| `baritone_paused` | the task started and then paused itself, e.g. the builder ran out of materials |
| `baritone_unavailable` | Baritone is not installed, or its API is gone |
| `baritone_reflection_error` | the API is present but a reflective call failed |
| `not_verified` | chat fallback: the line was sent, nothing can be observed |

`baritone_error` covers what each task says when it gives up, not just pathing: `No locations for <filter> known, cancelling` and `Unable to find any path ... canceling mine` for `mine`, `Farm failed` for `farm`, `Failed` for `explore`, `Cannot find <file>`, `No schematic currently open`, `Missing materials for at least:` and `Unable to do it. Pausing...` for `build`. `follow` has no message of its own: it simply never becomes active when there is nothing to follow, which shows up as `not_started`. The builder is also the only process that pauses itself, which is what `baritone_paused` reports; resume it with `baritone/command("resume")`.

A cancellation (`stop`, `cancel`, `forcecancel`) succeeds when Baritone ends up idle, since that is the point of the command.

`baritone/watch` is the answer to "the task started, now what". It blocks until the running process stops, fails, pauses itself, or the timeout expires, and returns `{ok, reason, detail, elapsedMs}`:

| `reason` | Meaning |
| --- | --- |
| `ended` | the process is no longer running - not a claim that it succeeded |
| `baritone_error` | Baritone reported a failure while watching |
| `baritone_paused` | the process paused itself; resume or cancel it |
| `timeout` | still running when the deadline passed |
| `aborted` | the script running the watch was aborted |
| `not_started` | nothing was running to watch |
| `baritone_unavailable`, `baritone_reflection_error` | Baritone is missing or its API failed |

Its `timeoutSeconds` must stay below `mcpEvalTimeoutSeconds`, same as `baritone/goto`. Scripts get the same call as `JSON.parse(br.watchReport(60))`.

`baritone/goto` additionally needs its `timeoutSeconds` to stay below `mcpEvalTimeoutSeconds`, otherwise the MCP eval aborts the path first.

NeuroBridge also lowers Baritone's `failureTimeoutMS` from its two-second default to **1000 ms**, so an impossible request is refused instead of pathing on. Set `baritoneFailureTimeoutMs` in `config/neurobridge.json` to change it (`0` leaves Baritone alone); the value is applied on startup and on `/nb reload`. Scripts get the same reports as JSON strings: `JSON.parse(br.commandReport("mine diamond_ore"))` and `JSON.parse(br.statusReport())`.

### Auto-defence

`combatMode` in `config/neurobridge.json` controls a client-tick guard that fights for the
player while a script or an agent is busy elsewhere:

| Value | Behaviour |
| --- | --- |
| `auto` (default) | fight mobs that target the player and are within reach |
| `advisory` | report threat details in `combat/status` and a count in `health.combat`, never take the controls |
| `off` | do nothing |

The guard never chases: a mob further than `combatEngageRadius` is recorded, never pursued, so
it cannot walk into a wall after something it cannot hit. It pauses Baritone instead of
cancelling, so `mine`, `build` and `farm` resume where they stopped; runs from creepers
inside `combatCreeperRadius`; retreats at `combatFleeHealth`, or when a crowd outnumbers the
player below `combatOutnumberedHealth`; closes an open screen, because rotation and attacks are
impossible otherwise; and gives up after `combatMaxSeconds` so one fight cannot loop forever.

Between fights it eats while health is below `combatEatHealth` and nothing is within reach, and
at or below `combatFleeHealth` it turns and runs instead of trading hits that would kill it. Being
attacked in bed wakes the player up. A swing the guard did not make - the attack key held, or a hit
it did not land - means the agent is fighting on its own, so the guard pauses for three seconds
instead of adding a second attacker to the same mob. `combat/status` lists the current threats with their distances.

Baritone is paused during a fight, so its pathfinder cannot keep the player off a cliff while the
guard runs the show. The guard therefore checks the cell it is about to walk into: a sprint away from
a creeper tries the two diagonals and then the two sides when lava is straight behind, keeps backing
off only while the block behind is safe, and refuses to close on a shooter across a ledge. It never
looks further than one step and never path-finds; the limit for a drop it will still take is
`combatSafeFall`, which defaults to vanilla's three-block fall-damage threshold.

Against shooters the guard closes the distance up to `combatApproachRadius` instead of standing in
the open, keeps a shield up for the whole melee exchange when one is equipped (`combatUseShield`),
and side-steps arrows, tridents and fireballs (`combatDodgeProjectiles`). It still never chases a
melee mob it cannot reach. An arrow fired from point-blank range crosses the gap in one tick and
cannot be side-stepped; the dodging path needs a few blocks of flight time, and a raised shield is
what covers the rest. `combat/status` shows `projectiles` for that reason. If it is absent,
nothing was fired at the player, so no dodge was due.
While it is fighting, `PlayerController` refuses to start breaking or item use, so a script call
that lands mid-fight reports `blocked`/`timeout` instead of fighting the guard for the same
controls. `health.combat` reports `mode`, `state`, optional `targetType`, `kills`, `threatCount`,
and the latest `lastEvent` when present. `combat/status` gives threat details and the latest three
events in chronological order. Omitted `baritonePaused`, `shieldRaised`, `usingItem`, `targeting`,
`ranged` and `lineOfSight` mean false. Omitted `dodges` and `projectiles` mean zero.
`combat` switches the mode and saves the config.
### Player and GUI action results

`mc.player` and `mc.gui` actions return `{ok, reason}` with optional fields listed below. The reason is empty on success. Failure codes are listed in [Result objects](#result-objects). Check `result.ok` in scripts. `not_verified` means the requested effect could not be confirmed and may still have happened.

| Methods | What the result reports |
| --- | --- |
| `player.forward`, `back`, `left`, `right`, `strafe`, `jump`, `jumpHold`, `stop` | Observed movement, upward displacement, or stopped input |
| `player.sneak`, `sprint`, `stopSprint`, `lookAt`, `lookAtBlock`, `setYaw`, `setPitch` | Observed sneak, sprint or rotation state. `sprint` also reports whether sprint input is `armed` for the next forward movement |
| `player.chat`, `sendChat`, `command` | `sent` indicates dispatch. Server-side execution or delivery may be unobservable |
| `player.attack`, `attackEntity`, `attackNearestHostile` | Observed hit, with `target` and `entityId` when a hit was attempted |
| `player.interactBlock` | Observed block, held item, or GUI change. `face` and `hit: {x,y,z}` describe the actual raycast hit |
| `player.interactEntity`, `use`, `useItem`, `startUse`, `stopUse` | Observed interaction or item-use state |
| `player.eat`, `eatSmart` | Verified consumption, with `item`, `slot`, `hungerBefore`, `hungerAfter`, `hpBefore`, `hpAfter` on success |
| `player.wakeUp`, `sleepAt`, `sleepNearestBed`, `skipNight` | Observed wake or daytime state. Sleep outcomes can include `slept`, `isDayAfter`, and `bedPos` |
| `player.collectNearbyDrops` | `collected` counts drops verified against inventory changes |
| `player.breakBlock`, `breakBlockAt`, `placeBlock`, `placeBlockAt`, `jumpAndPlaceBelow` | Verified block change. Breaking reports `timeout` if the block remains after its wait |
| `player.swapHands`, `pickBlock` | Observed held-item change or requested picked item in hand |
| `player.drop`, `dropSelectedStack` | Verified stack reduction with `dropped`. Use `dropSelectedStack()` in place of the old `dropAll()` |
| `gui.openInventory`, `openChat`, `close`, `pauseGame`, `creativeSearch` | Observed screen or search state |
| `gui.clickElement`, `clickButton`, `selectListItem` | Observed GUI change or row selection. Button matches include `widget`, list matches include `text` and `index` |
| `gui.click`, `pressKey`, `hotkey`, `typeText`, `pasteText`, `scroll`, `mouseDrag` | Observed GUI, selection, or inventory change after injecting input |

Player and world reads return their usual values when available, and an error result when the world or target chunk is unavailable. `mc.gui.getTitle()`, `getScreenClass()`, and `getElements()` return a `blocked` result without a screen; `mc.gui.isOpen()` can be used to check first.

The MCP tools `gui` with `action: "openInventory"`, `"close"`, `"clickButton"` and `"selectListItem"` return the same action objects. `gui` with `action: "enumerateWidgets"` requires an open screen. Pass `compact: true` for reading text, type and index. The index is the zero-based position in a depth-first traversal of the full widget tree. Use the default `compact: false` for bounds, framebuffer click coordinates and widget state.

If a requested MCP endpoint is already in use, the commands report the actual listener state. A failed `/nb port` preserves the previous listener and saved port.

### Examples for agents

These are templates for an agent driving the mod, not a tutorial. Each script ends by logging a JSON report with `mc.log`, because `/nb eval` and `script/eval` print only the final expression as a string, so a bare object literal would show up as `[object Object]`. Read the report instead of assuming that a write succeeded.

**Break a reachable ore.** Skip candidates the player cannot reach, and fail loudly on anything else.

```js
var found = mc.world.findBlocks("minecraft:iron_ore", 16, 8);
var broken = null;
for (var i = 0; i < found.blocks.length; i++) {
  var pos = found.blocks[i];
  var res = mc.player.breakBlockAt(pos.x, pos.y, pos.z);
  if (res.ok) { broken = { x: pos.x, y: pos.y, z: pos.z }; break; }
  if (res.reason !== "out_of_reach" && res.reason !== "blocked") {
    throw new Error("breakBlockAt: " + res.reason);
  }
}
mc.log(JSON.stringify({
  broken: broken,
  candidates: found.blocks.length,
  truncated: found.truncated,
  unloadedChunks: found.unloadedChunks
}));
```

**Read state without inventing it.** Check for an error result before using a read value.

```js
var report = { world: false, position: null, error: null };
var p = mc.player.getPos();
if (p && p.ok === false) {
  report.error = p.detail;
} else {
  report.world = true;
  report.position = { x: Math.floor(p.x), y: Math.floor(p.y), z: Math.floor(p.z) };
}
mc.log(JSON.stringify(report));
```

**Move a stack in an open chest.** `findSlot()` returns `{inv, menu, container}`; menu actions refuse bare numbers, so pass that object. Verify the move by counting before and after.

```js
var slot = mc.inv.findSlot("minecraft:gold_ingot");
if (!slot) throw new Error("no gold_ingot in the player inventory");
var before = mc.inv.countItem("minecraft:gold_ingot");
var moved = mc.inv.quickMove(slot); // shift-click, one click per tick
var after = mc.inv.countItem("minecraft:gold_ingot");
mc.log(JSON.stringify({ menuSlot: slot.menu, accepted: moved, before: before, after: after }));
```

**Navigate, or explain why not.** Baritone presence is not implied, and `waitUntil` distinguishes "arrived" from "could not see Baritone".

```js
if (br.mode() === "none") throw new Error("Baritone is not installed");
if (!br.gotoNear(120, 64, -40, 2)) throw new Error("pathing did not start");
var done = br.waitUntil(120, 5); // timeout seconds, stall seconds
if (!done.ok) mc.warn("navigation stopped: " + done.reason + " " + done.detail);
mc.log(JSON.stringify({ ok: done.ok, reason: done.reason, elapsedMs: done.elapsedMs }));
```

**Click a widget, not a pixel.** `clickElement()` indexes the same list that `getElements()` returns.

```js
if (!mc.gui.isOpen()) throw new Error("no screen is open");
var elements = mc.gui.getElements();
var index = -1;
for (var i = 0; i < elements.length; i++) {
  if (elements[i].text === "Join Server") { index = i; break; }
}
if (index < 0) throw new Error("no widget with that text");
var res = mc.gui.clickElement(index);
mc.log(JSON.stringify({ index: index, ok: res.ok, reason: res.reason }));
```

Over MCP, `script/eval` runs the same code with `Java.type`, `Packages`, and host class access removed, and `mcpEvalTimeoutSeconds` aborts a run that overruns. Fall back to framebuffer pixel clicks (`mc.gui.click` plus `gui/screenshot` coordinates) only for custom screens that expose no widgets.

## Build

Use JDK 17 and run `./gradlew build`. On Windows, use `.\gradlew.bat build`. The JAR is written to `build/libs/`.
