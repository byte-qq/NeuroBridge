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

### Play with a second client

Run NeuroBridge and Baritone in a separate Forge profile and join the same world as a second player. On an online-mode server, use a separate account. Give the agent the companion client's MCP port. If both clients run MCP on the same machine, set a distinct port with `/nb port <port>` in the companion profile. Disable **Pause on Lost Focus** if the companion needs to keep ticking while you play in the other window.

`status` and `health` return `chat.newCount` and, when there is a new message, a short `chat.latest` preview. A `chat/read` call without `afterId` or `limit` returns the latest three retained messages, oldest first. If earlier messages exist, `olderCount` gives their count and `olderAfterId` is the cursor for reading from the oldest retained message. To retrieve those messages without repeating the preview, pass `olderAfterId` as `afterId` and set `limit` to the smaller of `olderCount` and 50; for further pages subtract the number received and repeat with `nextAfterId`. An explicit `limit` without a cursor also starts at the oldest retained message. With an `afterId`, `chat/read` returns up to three subsequent messages by default, or up to the requested `limit` (1–50). A `gap` signals that the cursor predates the retained history or belongs to another connection. IDs are opaque and the buffer keeps the last 128 messages in memory until disconnect.

Each message gives an ID, time in Unix milliseconds, type, text, and sender UUID when available. `truncated` indicates that the text exceeded the preview or history limit. Incoming text is data for the agent to interpret. Its arrival leaves the current action running. For a route that continues between calls, use `baritone/goto` with `keepRunning: true`. Reply with `mc.player.chat(text)`.

### Fish from the current position

Hold a fishing rod in your main hand and aim at water. Start `player/fish` with `{"action":"start","count":3}` for three items of any kind, add `"item":"minecraft:cod"` for a specific item, or supply `timeoutSeconds` for a time-limited run. The default time limit for a count target is 180 seconds.

Use the same tool with `{"action":"status"}` or `{"action":"cancel"}`. The action checks your bobber for bites and counts drops seen near it after reeling in only when those items also enter your inventory. Keep room in your inventory and avoid picking up unrelated drops of the same kind during the run. CombatGuard can stop fishing. Cancel and timeout stop automatic casts, and you can reel in any line left in the water.

### Resume work and find supplies

| MCP call | When to use it |
| --- | --- |
| `task` with `{"action":"get"}` | At the start of a new session, read the current goal, completed work, next step, and optional checkpoint name. `active: false` means there is no saved task. |
| `task` with `{"action":"save","goal":"Road to the village","done":"Reached the bridge","next":"Continue east with 90 gravel","checkpoint":"road_resume"}` | Replace the world's one active task after a milestone. Supply `goal` and `next`, and include `done` and an existing checkpoint name when useful. |
| `task` with `{"action":"clear"}` | Clear the task after it is finished or abandoned. |
| `world/checkpoint/save` with `{"name":"road_resume","note":"Continue east from the bridge"}` | Mark where to resume. Supply all of `x`, `y`, and `z` to mark a different block. Reusing a name replaces the point and its note. |
| `world/checkpoints` with `{}` | Resolve a saved name to coordinates and dimension. Compare the point's dimension with the current dimension before calling `baritone/goto`. |
| `storage` with `{"action":"scan","radius":32}` | Stand near a stockroom and register chests, barrels, and MineColonies racks in a cube around the player. Scan again after adding containers. Radius is 1–64 blocks, defaults to 32, and covers loaded chunks. |
| `storage` with `{"action":"find","item":"minecraft:gravel"}` | Refresh known loaded containers, then find the requested item. Returns up to five matches with coordinates, dimension, count, `fresh`, and `checkedAt` in Unix seconds. Prefer fresh matches in the current dimension. |
| `storage` with `{"action":"find","items":["gravel","iron_ingot","coal"]}` | Look up the whole materials list in one call. Refreshes known loaded containers once and returns the top match per item by default. Pass `"limit":3` when you need more pickup locations. Supports up to 32 IDs and combines duplicates. |
| `container/countItem` with `{"item":"minecraft:gravel"}` | After opening a chest or barrel, verify the current amount of that one item. The player's own slots are excluded. |
| `container/takeItem` with `{"item":"minecraft:gravel","count":90}` | With the container open, take up to the requested amount. Check `moved` before updating the task or spending materials. Partial stacks are split with inventory clicks. |

Read the task first, look up the whole materials list with `items`, then resume work from the checkpoint. Use the batch result to plan pickups and query again when supplies or requirements change. The saved index carries over between sessions. Scan a new stockroom or rescan after adding containers. Use either `item` or `items` per call. In a batch, an unknown ID has `reason: "unknown_id"` in its own result and the other items still get results.

If a storage match has `fresh: false`, verify the amount after opening the container. An empty search covers only indexed containers. `unverified` counts indexed containers that could not be refreshed, and `more` counts matches omitted for a given item. Both search forms accept a per-item `limit` of 1–5. A scan frees slots for containers confirmed missing in the scan area and preserves entries in unloaded chunks. It reports `unloadedChunks` and sets `full` if a scan or index limit prevented registration. The index holds up to 2,048 containers. Double chests count once, and each MineColonies rack block is indexed separately. Unopened loot tables are left untouched.


### NeuroBridge 3.0 alpha

- `storage` with `action: "find", compact: true` groups ranked matches by container after applying the per-item limit. Each entry has dimension, position, freshness and counts. `more` lists omitted matches per item. `missingFromIndex` and `unknownItems` are distinct.
- `chat/read` accepts `maxTextChars` (4096–204800). The cursor advances only over returned messages. A page may end before the message count limit when the budget is used.
- `gui` with `action: "enumerateWidgets"` accepts `widgetKind` (`button`, `field`, `slot`) and a `target` string. For a slot number, pass it as a string, such as `"target": "0"`. Filtered results include the screen class and, when present, the menu ID.
- `script/status` and `script/watch` accept `compactTelemetry: true` to skip recent log lines. Echo the returned `warningCursor` as `warningAfter` to receive the latest warning only when it changes. The default retains the detailed view.
- `player/fish` returns a `runId` when a run starts. Use `action: "watch"` with that ID and an optional `waitSeconds` (1–15). `wait_timeout` leaves fishing active. Calls on the same connection wait in order.

#### Checkpointed iron smelting

Place a chest or barrel with raw iron, an empty furnace, and a separate output container within reach. Carry enough coal for the batch. Start with `procedure/smeltIron` and pass `action: "start"`, a caller-generated UUID in `runId`, `count` (1–64), and `source`, `furnace`, and `destination` as objects containing integer `x`, `y`, and `z`.

Repeat `start` with the same UUID and parameters to retrieve the same run. Use `advance` with the UUID to process ready steps and wait up to `waitSeconds` (1–15) for smelting. Use `status` with the UUID to inspect the saved checkpoint in the same private single-player world. The procedure checks the counts on both sides of each transfer. When a pending transfer can be confirmed after interruption, the next advance records the effect and proceeds. `needs_check` preserves the intent and observed counts for manual inspection.

After an interruption, call `reconcile` with the same `runId`. It checks server inventory counts without moving items. Matching counts on both sides of a transfer record the confirmed amount. If all observed counts still match the saved intent, it clears the pending transfer so the next `advance` can retry it. Conflicting counts leave the run at `needs_check`. Keep the batch and its containers untouched while recovering. Minecraft saves inventory and chunks separately from the procedure file, so an abrupt exit can leave conflicting counts.

#### Checkpointed collection

Use `procedure/collect` in a private single-player world. Pass `action: "start"`, a UUID `runId`, and an ordered `steps` array. Each step contains an exact item ID in `item`, a positive `count`, and a chest or barrel `source` with integer `x`, `y`, and `z`. All sources must be loaded and reachable as the procedure runs. Specify a separate step for each item and source.

Call `advance` with the same run ID to collect, optionally setting `maxTransfers` from 1 to 32. The `collected` and `remaining` arrays follow the order of the requested steps. A blocked source or full inventory preserves progress. After resolving the cause, call `advance` again. If a transfer is interrupted, `reconcile` checks the saved intent against the player and source inventories. Matching changes are recorded, unchanged counts permit a retry, and conflicting counts retain `needs_check`. Do not change the affected item counts until recovery is complete. Minecraft's world saves and the procedure file are independent.

#### Measuring task cost

Pass line-delimited JSON to `node scripts/mcp-task-cost.mjs path/to/trace.jsonl`. A call has `kind: "call"`, `task`, `run`, `reason` and optional `textChars`, `images`, and measured `tokens`. Mark the final verified result with `kind: "result"`, `task`, `run`, and boolean `ok`. Use the same task label and a distinct run ID for each attempt. The report includes failed and unfinished attempts in task cost and reports categories such as waiting, verification and recovery separately. Missing token measurements leave tokens per success unset.

Task and storage memory are for private single-player worlds and persist as `neurobridge-task.json` and `neurobridge-storage.json` in the world save. Task text limits are 160 characters for `goal`, 320 each for `done` and `next`, and 64 for `checkpoint`. Storage and open-container calls use exact item IDs. Bare IDs resolve in the `minecraft` namespace. The `container/countItem` and `container/takeItem` tools support chests and barrels. Pass a positive integer to `container/takeItem`.

To resume in a new agent session, load the same world and call `world/checkpoints`. Each entry contains `name`, `dimension`, `x`, `y`, `z`, and an optional `note`. Match the entry's dimension to the top-level `dimension` before passing its coordinates to `baritone/goto`. Names are case-sensitive and unique within a world, including across dimensions. Saving the same name replaces the point and its note. Names are limited to 64 characters and notes to 240.

Checkpoints persist across Minecraft restarts. Single-player checkpoints live in `neurobridge-checkpoints.json` inside the save folder. Multiplayer checkpoints live on the client under `config/neurobridge-checkpoints/` and use the server host and port. Reconnect through the same address to see those points. A server that hosts multiple worlds at one address shares the checkpoint list. Realms has no checkpoint storage in this version.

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

To let an agent keep working while you switch to chat or another app, press **F3 + P** in Minecraft until the game reports that pause on lost focus is disabled. Minecraft saves this option per instance. Explicitly opening the pause menu can still pause a single-player world.

### Optional Xaero World Map support

`mc.world.mapLayers(x, z, caveTopY?)` reads a column from Xaero's saved map in a
private single-player world. It supports the leaf texture cache format verified
with Xaero's World Map 1.39.9 for Forge 1.20.1. Install Xaero's World Map alongside
NeuroBridge and let Xaero record the area and any cave layers you want to query.

```js
// Through script/eval, list the surface and available cave layers.
mc.log(JSON.stringify(mc.world.mapLayers(-984, 473)));

// Read just the layer the cache recorded with Cave Mode Top Y 66.
mc.log(JSON.stringify(mc.world.mapLayers(-984, 473, 66)));
```

The result contains `x`, `z`, `dimension`, and `layers`. Each layer includes the
mapped block height `y`, an optional `topY` for cave layers, and `topBlockY`
when Xaero recorded a different top height. The block ID at `y` comes from
the loaded chunk (`source: "live"`) or the server's saved chunk data
(`source: "saved"`). An unreadable or missing block record has
`source: "unknown"` and omits `block`.

An empty `layers` array means the available cache has no matching sample.
Xaero may replace the cached sample for a layer as you explore. Heights reflect
the map data, so verify a location against the live world before acting on it.
The lookup works with a closed map and with unloaded chunks. NeuroBridge uses
Xaero's existing cache and does not request chunk loading or generation.
Without Xaero installed, calling this function reports `xaero_unavailable`.

`mc.world.findMapSpots(options)` searches the selected saved map layer for
locations that meet all the supplied block conditions. It returns just
`{mappedColumns, matches: [{x, y, z}, ...]}`, nearest first by horizontal
distance. An empty result with `mappedColumns: 0` means there is no map coverage
in the search circle for that layer.

```js
// Find a path block beside a grass block, with air over the grass.
mc.log(JSON.stringify(mc.world.findMapSpots({
  radius: 32,
  at: [
    {is: ["dirt_path", "gravel"]},
    {dx: 1, is: "grass_block"},
    {dx: 1, dy: 1, is: ["air", "cave_air"]}
  ]
})));

// Find a mapped point near a bell and at least three path blocks.
// Each nearby block is sampled at its own mapped height.
mc.log(JSON.stringify(mc.world.findMapSpots({
  x: -984, z: 473, radius: 80, limit: 3,
  near: [
    {radius: 12, is: "bell"},
    {radius: 12, min: 3, is: "dirt_path"}
  ]
})));
```

- Omit `x` and `z` to center the search on the player. The horizontal search
  radius is 1–96 blocks (default 32) and the result limit is 1–8 (default 3).
  Use `caveTopY` for one recorded cave layer. The surface is the default.
- Use up to 24 `at` conditions. Each checks a block at `dx`, `dy`, `dz`
  relative to the anchor's mapped height (offsets default to 0, range −16…16).
  Use `is` or `isNot` with a block ID or a list of up to 16 IDs.
- Use up to four `near` conditions. Each requires at least `min` matching mapped
  columns in a square of the given `radius` (0–16, default 4, including the
  anchor). `min` defaults to 1. `is` accepts the same block IDs as `at`.
- Unavailable block data satisfies neither an inclusion nor an exclusion and
  does not add to a nearby count. The search reads existing map archives and
  live or already-saved block data without loading or generating chunks.

### Local 360° raycast

For a screenshot aimed at a world position, call `gui/screenshot` with
`{"lookAt":[-930.5,68.5,471.5],"grid":false}`. Use half-block offsets to aim at
the center of a block. The camera aims from its current position for the
captured frame, then restores its orientation. The player stays in place. If
another block is in front of the target, the screenshot shows that obstruction.
Close menus before using `lookAt`.

`mc.world.raycast360(options?)` samples the player's surroundings without
moving the camera. Use it through `script/eval` for nearby geometry and use
`mc.world.getBlock(x, y, z)` to check a position before acting.

```js
mc.log(JSON.stringify(mc.world.raycast360()));
mc.log(JSON.stringify(mc.world.raycast360({mode: "geometry"})));
mc.log(JSON.stringify(mc.world.raycast360({mode: "scene"})));
mc.log(JSON.stringify(mc.world.raycast360({layers: 2, range: 12})));
mc.log(JSON.stringify(mc.world.raycast360({sector: "E"})));
```

- `range` is measured in blocks (default 24 for `scene`, 16 otherwise, allowed 1–32).
- `layers: 5` (default) checks pitches −35°, −15°, 0°, 15° and 35°.
  `layers: 2` checks level and downward rays (0° and 35°). Two bearings per
  sector produce 80 or 32 rays for a full scan.
- The default `mode: "compact"` returns eight summary rows. Each row has a compass direction,
  the nearest observed horizontal, upward and downward hit distances, and the block
  or fluid ID of the nearest horizontal hit.
- `mode: "geometry"` returns both horizontal readings per sector as `left` and
  `right` (11.25° to either side of the row's compass direction), plus its
  usual `up` and `down` readings. `geometry.hits` gives up to four exact
  horizontal hits with block coordinates and faces, with nearby hits on a
  plane of the same material represented by their closest hit.
  `geometry.changes` gives the three strongest distance increases between
  adjacent horizontal bearings, with a minimum increase of four blocks.
  Open readings contribute the scan range as a lower bound and unknown
  readings are skipped.
- `mode: "scene"` samples the full circle and refines up to three significant
  depth changes with rays between the original bearings. It returns up to five
  observed surfaces with a representative block, sampled bounds and materials,
  plus open bearings, depth changes, and directions with unavailable chunk data.
  Up to four nearby living entities are reported when the line to their center
  is clear of block collision shapes. Surface bounds describe sampled blocks,
  and clear bearings describe the sampled lines.
- Pass `sector` as `N`, `NE`, `E`, `SE`, `S`, `SW`, `W` or `NW`
  to cast just that sector's 10 or 4 rays. Each row starts with heading
  (north is 0°, clockwise), pitch (positive is down) and distance. A hit
  also includes its exact block coordinates, block or fluid ID, and face.

The result includes the eye position, the camera's compass `heading`
(0° north, clockwise, rounded to 0.1°), range, ray count, `scanMs` on the
client thread, and `columns` for reading the compact `rows`. Distances are
rounded to 0.1 block. A `null` distance means the sampled rays found no hit
within range. `"?"` means a ray reached an unloaded chunk or, for upward
summary data with two layers, that no upward rays were cast.

The scan samples block collision shapes and fluids in loaded chunks. Use
point checks for exact floor and clearance between sampled rays.

### Build plans

Use `mc.build` through `script/eval`. Calls return JavaScript objects with an `ok` field. Read the fields directly in scripts and use `JSON.stringify(result)` to expose the report as text in MCP. Update scripts that previously used `JSON.parse(mc.build.…)` to read the returned object directly. The current plan stays in the client across script calls. Creating another plan replaces its ID, and changing worlds invalidates it.

```js
// Replace the waypoints with positions from your world. Y is the approximate road surface.
mc.build.road([[100, 64, 100], [111, 64, 100], [115, 65, 104]], 3, 2)

// Replace the top layer of dirt instead of placing gravel above it.
mc.build.road([[100, 64, 100], [111, 64, 100]], 3, undefined, {flush: true})

// Design a gate with a two-block-high opening. Coordinates are relative to the origin.
mc.build.create([100, 64, 100], [
  [0, 0, 0, "oak_planks"], [2, 0, 0, "oak_planks"],
  [0, 1, 0, "oak_planks"], [2, 1, 0, "oak_planks"],
  [0, 2, 0, "cobblestone"], [1, 2, 0, "cobblestone"], [2, 2, 0, "cobblestone"]
], [[1, 0, 0], [1, 1, 0]])
```

- `road(points, width?, maxFill?)` uses gravel and fills low spots with cobblestone. Use width 1, 3, or 5 and at most 4 fill blocks per column. It looks for ground near each waypoint's height, raises low columns to limit height changes between neighbors to one block, and allows replacing grass and ferns in road cells.
- `road(points, width?, maxFill?, {flush: true})` replaces the exposed top layer of grass blocks or dirt with gravel and clears grass or ferns directly above it. It follows the existing height of each column, including slopes, and keeps existing gravel at the same height. Use the elevated mode for fill. Flush plans that replace blocks require NeuroBridge's `allowBreak` permission.
- `create(origin, blocks)` supports up to 2,048 full placeable blocks using their default block states, with a bounding box of at most 131,072 cells. Only the listed cells are part of the plan.
- `create(origin, blocks, keepClear)` also accepts a list of relative coordinates that must remain air. For a doorway, pass positions such as `[[1, 0, 0], [1, 1, 0]]`. Existing blocks in these cells prevent starting the build. Temporary obstructions and unchecked cells prevent `verify` from reporting completion.

#### Agent build workflow

1. **Survey the site.** Read the ground and the space above it before choosing coordinates. Design structures with `create` and mark every cell that needs to stay open for doors, paths, or headroom in `keepClear`. Use `road` for gravel routes over uneven ground.
2. **Preview the plan.** Save the returned `planId` for later calls. Read `preview(planId)` and resolve `conflicts`, `obstructed`, `unsupported`, `unverified`, and `shortage` before starting. Reposition to load unchecked cells, gather missing blocks, and adjust the plan or site if existing blocks are in the way. Get permission before removing existing blocks outside the requested work.
3. **Set up Baritone and build.** Use native mode. Save any settings you change with `br.setting(name)`. The builder requires `allowBreak=false`, an empty `allowBreakAnyway` list, and `allowPlace=true`. Put materials on the hotbar or temporarily enable `allowInventory`. For tall structures and gravel roads over new fill, start with one-block layers from the bottom up (`buildInLayers=true`, `layerOrder=false`, `layerHeight=1`). This puts foundations and permanent supports in place before the blocks above them. Call `start(planId)` when `ready` is true, then wait for Baritone to go idle with `baritone/watch` or `baritone/status`.
4. **Check the world.** Call `verify(planId)` after Baritone stops. If blocks are missing, use the reported positions to diagnose the issue and fix it before restarting with the same `planId`. If the build is still running and needs to be restarted, stop it with `baritone/control` first.
5. **Remove temporary supports.** With Baritone idle, call `cleanup(planId)`. It removes reachable blocks attributed to this build and reports `removed`, `remaining`, and example positions. For `out_of_reach`, temporarily set Baritone's `allowPlace=false` and keep its `allowBreak=false` while approaching, so navigation leaves no new scaffolding. Retry cleanup from within reach and recheck `remaining`. For a blocked support, move off it if you're standing on it. If it still can't be removed safely, report the position and reason. Cleanup uses NeuroBridge's `allowBreak` permission, and attribution depends on the chunks staying loaded in the same world session.
6. **Finish and report.** Run `verify(planId)` again. Report the build as complete only when `complete` is `true`, which confirms the planned blocks match, `keepClear` cells are empty, and `scaffolds` is zero. Restore the original Baritone settings even if the task stops early.

In a live creative-mode test, the bottom-up settings completed an 18-block-tall stone monument in one run. The final check matched all 312 planned blocks and reported zero tracked scaffolds.

#### Clear an area

Call `mc.build.clear([x1, y1, z1], [x2, y2, z2])` to start clearing an inclusive box of up to 2,048 cells with native Baritone. Load the entire box and stop any current Baritone task first. The call requires NeuroBridge's `allowBreak` permission and uses the existing Baritone placement setting. It temporarily enables Baritone inventory access and disables pathfinding breaks outside the schematic. The affected settings are restored when the clear stops. Baritone selections are independent of the clear.

Save the returned `planId`, wait for Baritone to stop, and call `mc.build.verify(planId)`. It reports known occupied cells in `remaining`, unchecked cells in `unverified`, and success in `complete`. Call `mc.build.start(planId)` to retry. If Baritone is allowed to place blocks, it can leave temporary supports outside the box. Inspect those separately. `mc.build.cleanup` applies to scaffolds tracked during construction.

### Baritone

Baritone 1.10.x handles pathfinding and movement. Use `script/eval` for world queries and player actions such as attacking a specific animal. Check `health.baritoneAvailable` before starting. In scripts, `br.mode()` reports `native` (API available), `chat_fallback` (chat commands only), or `none`.

#### Pick the action

Send commands through `baritone/command` as `{"command":"..."}` without the chat prefix `#`. Use the tools in the first two rows for coordinates and in-memory plans.

| Goal | Tool or command | How to verify it |
| --- | --- | --- |
| Reach known coordinates | `baritone/goto` with `x`, `y`, `z`, and optionally `radius` (default 2). | Wait for `completed`. Read the position again if exact placement or interaction range matters. For a crossing, aim for an accessible landing point. |
| Build an agent-designed structure or road | Use [`mc.build`](#build-plans) through `script/eval`. | Run `verify(planId)` and clean up tracked scaffolds. |
| Search terrain for an unknown location | `explore` starts around the current position. `explore 500 -200` sets the center by X and Z. These coordinates set the search center, with no radius limit. | Use the [search workflow](#search-unknown-locations-with-explore) to detect the target and stop. |
| Follow a moving entity | `follow entity cow` follows loaded entities by type. Use `follow player <name>` for a named player. | Re-read the intended target's distance. If the task is to reach one specific animal in a herd, track its entity ID and navigate to its updated position. |
| Mine blocks | `mine iron_ore` or `mine 16 iron_ore` to request a quantity. Use the relevant block IDs. | Compare the requested item's inventory count before and after. Blocks can drop a different item, and drops may still be on the ground. |
| Harvest and replant crops | `farm` or `farm 16` to restrict the farm to a radius of 16 blocks from the start. | Check the inventory change or the crop state, depending on the requested outcome. |
| Build from a schematic file | `build <file>` or `build <file> <x> <y> <z>` to specify the origin. | Inspect the placed blocks against the schematic and check the intended openings. |
| Dig a tunnel | Set the heading, then run `tunnel <height> <width> <depth>` for explicit dimensions. Plain `tunnel` digs a one-block-wide, two-block-high passage. | Check position and inspect the tunnel when the requested distance is reached. |

#### Start, monitor, and stop a task

1. **Set a stopping condition.** Record the starting inventory, position, or target ID as needed. Give open-ended tasks a time or distance limit.
2. **Check that it started.** `baritone/command` returns `{ok, reason, detail, accepted, active, etaSeconds, elapsedMs}`. It checks the process after five ticks. `ok: true` confirms that Baritone took control. On `not_started`, check whether a valid target is loaded. On `unknown_command` or `baritone_error`, read `detail` before retrying. `not_verified` means chat fallback sent the command without an observable result.
3. **Monitor the process and the objective.** `baritone/status` reports the current process, state, ETA, and warnings. Use it with world or inventory queries when you need to detect success while the process is running. When you only need to wait for the process to exit, use `baritone/watch`. It keeps waiting through a CombatGuard pause within the original timeout. Its `ended` reason confirms the process stopped. Verify the requested outcome in the world. After a watch timeout, the process may still be running. A `baritone_paused` result calls for checking the cause before resuming. During mining, a message about blacklisting one unreachable block means Baritone can still try other targets.
4. **Stop when done.** Send `baritone/control` with `{"action":"stop"}` and check that Baritone is idle before switching tasks. The same tool accepts `pause` and `resume`. Set `timeoutSeconds` for `baritone/goto` and `baritone/watch` below `mcpEvalTimeoutSeconds` in `config/neurobridge.json`. By default, `baritone/goto` cancels the route on timeout. With `keepRunning: true`, it returns `started` immediately and leaves the route running for you to monitor.

#### Search unknown locations with `explore`

1. **Scan the loaded area first.** Use the registry ID or a combination of clues that can identify the target.

   | Target | What to query through `script/eval` |
   | --- | --- |
   | Structure | Use `mc.world.findBlocks(ids, radius, maxCount)` for characteristic blocks. For a village, look for bells or beds alongside villagers. Confirm a candidate with nearby blocks, entities, or a local screenshot. |
   | Animal or mob | Filter `mc.world.getNearbyEntities(24)` by exact `type` and `health > 0`. Keep the entity ID and current coordinates. |
   | Item | Filter `mc.world.getDroppedItems(24)` by exact `itemId` for loose drops. For stored items, use `mc.world.findContainers(radius, maxCount)` to find candidates, then open them and inspect their contents. |

2. **Reveal new terrain if the first scan misses.** Run `explore`. Baritone moves toward chunks missing from its cache and updates its route as chunks load. Repeat the chosen query every few seconds while moving. If a block query reports truncation or unloaded chunks, scan again from another position. Use waypoints if you need systematic coverage of terrain Baritone has already cached.
3. **Stop on a confirmed match or at your limit.** Once idle, use `baritone/goto` to approach the confirmed coordinates. If the search found nothing, report the checked area or elapsed time.

#### Hunt an animal and collect its drops

1. Find a live animal with the [search workflow](#search-unknown-locations-with-explore). Record the starting inventory count if the goal is to collect a particular item.
2. Approach the animal. Pass the floored coordinates from the latest scan to `baritone/goto` with a small radius, such as 1, then re-scan for the same ID. Stop any active follow task before taking over for the attack.
3. Select a weapon and call `mc.player.attackEntity(id)` through `script/eval`. A successful reply confirms a hit. Read the target's health and position again, wait until `mc.player.getAttackCooldown()` is near 1 before another swing, and re-approach on `out_of_reach`. Confirm zero health or check for drops at the last position before counting a kill. An animal can leave the scan radius after a hit.
4. Call `mc.player.collectNearbyDrops(6, 4)` once the drops are ready to pick up. Check `mc.inv.countItem(id)` for the requested item, since the pickup can include other nearby drops.

#### JavaScript helpers

| Need | Use |
| --- | --- |
| Start moving and wait in one script | Call `br.goto(x, y, z)` or `br.gotoNear(x, y, z, radius)`, then `br.waitUntil(timeoutSeconds?, stallSeconds?, failOnWarning?)`. The start call returns a boolean. The wait returns `{ok, reason, detail, elapsedMs}` and checks arrival for a known coordinate goal. |
| Set or start a route explicitly | Use `br.goal(...)` to set the goal and `br.path()` to start pathing. `come`, `axis`, `thisWay`, and `surface` dispatch the corresponding Baritone navigation commands. |
| Run a task with start diagnostics | Use `JSON.parse(br.commandReport(cmd))` or the `mineReport`, `buildReport`, `farmReport`, `exploreReport`, `followReport`, and `tunnelReport` helpers. For `followReport`, pass the arguments after the command verb from the table above. `br.command(cmd)` returns a boolean for dispatch. |
| Inspect or wait for a process | `JSON.parse(br.statusReport())` reads status. `JSON.parse(br.watchReport(timeoutSeconds))` waits for the same outcomes as `baritone/watch`. `isLoaded`, `isActive`, `isIdle`, `isPaused` (also `paused`), `version`, and `eta` provide focused reads. `eta()` returns seconds or `-1` when unavailable. |
| Change control or a setting | `stop` (also `cancel`), `forceCancel`, `pause`, and `resume` control the current task. `br.setting(name)` reads a setting and `br.setting(name, value)` updates it. Save and restore settings you change for a task. |

NeuroBridge sets Baritone's `failureTimeoutMS` to 1,000 ms by default. Change `baritoneFailureTimeoutMs` in `config/neurobridge.json` and run `/nb reload` to apply it. A value of `0` leaves Baritone's setting alone.

#### Survival playtest settings

These optional Baritone settings were used during the NeuroBridge v2.6.0 survival playtest. Set them with `br.setting(name, value)` in `script/eval`.

| Setting | Default at the start of the test | Playtest value | Why it was changed |
| --- | --- | --- | --- |
| `blockReachDistance` | `4.5` | `4.0` | Keeps Baritone from trying to break blocks at maximum reach, where small camera turns can break line of sight and reset mining progress. |
| `smoothLook` | `false` | `true` | Smooths camera turns over five ticks with `smoothLookTicks = 5`. |
| `freeLook` | `true` | `false` | Turns the camera in the direction of travel. |
| `itemSaver` | `false` | `true` | Stops using a tool when it reaches the configured durability threshold (`itemSaverThreshold = 10`). |
| `inventoryMoveOnlyIfStationary` | `false` | `true` | With `allowInventory = true`, lets Baritone move items in the inventory only while standing still. |
| `renderPath` | `true` | `false` | Hides the route overlay. |
| `renderGoal` | `true` | `false` | Hides the green goal outline. |
| `renderSelection` | `true` | `false` | Hides the `sel` selection overlay. |
| `renderSelectionBoxes` | `true` | `false` | Hides the outlines around selected blocks. |
| `renderCachedChunks` | `true` | `false` | Hides the cached chunk overlay. |

### Auto-defence

`combatMode` in `config/neurobridge.json` controls a client-tick guard that fights for the
player while a script or an agent is busy elsewhere:

| Value | Behaviour |
| --- | --- |
| `auto` (default) | fight nearby threats and close the distance to ranged attackers |
| `advisory` | report threat details in `combat/status` and a count in `health.combat`, never take the controls |
| `off` | do nothing |

The guard attacks nearby mobs and can approach ranged attackers within `combatApproachRadius`.
It pauses Baritone instead of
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

When approaching a shooter or sprinting away from a threat, the guard jumps over a one-block step
if it hits the step and has enough headroom. It keeps a shield up for the whole melee exchange when one is equipped (`combatUseShield`),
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
| `player.breakBlock`, `breakBlockAt`, `placeBlock`, `placeBlockAt`, `jumpAndPlaceBelow` | Verified block change. Breaking reports `timeout` if the block remains after its wait. Use `breakBlockAt(x, y, z, true)` to pick the best hotbar tool with at least 5 durability remaining, or pass a number to set that minimum |
| `inv.selectHotbar(slotOrItemId)` | Selects a slot from 0 to 8, or the first hotbar slot matching an ID such as `minecraft:iron_pickaxe`. Returns `false` for an invalid slot or missing item |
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
