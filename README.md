# NeuroBridge

Client-side Minecraft automation for Forge 1.20.1, designed for AI agents to inspect and control the game through MCP. It also supports Rhino JavaScript and optional Baritone navigation.

Created by **byte-qq**, **Gemini** & **OpenAI Codex** · MIT License

## Install

Put the NeuroBridge JAR and Rhino in your instance’s `mods/` folder. Rhino must be the 1.20.1 build; the exact version this mod is compiled against is pinned as `deps.rhino` in `gradle.properties`. Baritone is optional. The MCP server starts on `127.0.0.1:25566` and uses newline-delimited JSON-RPC over TCP.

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

## Scripting

- `mc.player` and `mc.world` cover player actions and world queries. Use `br.gotoNear()` and `br.waitUntil()` for navigation, `br.version()` for the installed Baritone mod version, and `br.mode()` for `"native"`, `"chat_fallback"`, or `"none"`. MCP clients can discover tools with `tools/list`.
  - **Read-fail policy (`mc.world` / `mc.inv`):** reading methods throw an `Error` instead of returning `"minecraft:air"`, `0`, `false`, or `[]` when no world is loaded (`no_world`), when a queried chunk is not loaded (`chunk_not_loaded`), or when a block/tag ID is unknown (`unknown_id`, e.g. `mc.world.findBlocks("diamn_ore")`).
  - `mc.world.findBlocks()`, `findBlocksByTag()`, `findBeds()`, and `findContainers()` return `{blocks, truncated, effectiveRadius, radiusTruncated, scanLimitHit, unloadedChunks}`.
- `mc.inv` separates **player Inventory indices (`0..40`: `0..8` hotbar, `9..35` main, `36..39` armor, `40` offhand)** from **open AbstractContainerMenu indices (`0..N`)**:
  - `mc.inv.findSlot(query)` and `mc.inv.findSlots(query)` return `{inv, menu, container: "player"}` (or `null` / `[]`). Legacy numeric lookups remain available via `mc.inv.findSlotIndex(query)` and `mc.inv.findSlotsIndices(query)`.
  - Item stack objects from `mc.inv` expose `damage`, `maxDamage`, and `durabilityLeft` (replacing the misnamed `durability` / `maxDurability` fields).
  - Convert between spaces with `mc.inv.toMenuSlot(invSlot)` and `mc.inv.toInventorySlot(menuSlot)`. `mc.inv.getContainerSize()` counts only external container slots; `mc.inv.getMenuSize()` returns all slots in the active menu.
  - Menu actions (`clickMenuSlot`, `moveMenuSlot`, `swapSlots`, `quickMove`, `dropSlot`, and aliases `clickSlot`, `moveSlot`, `moveItem`) reject bare numeric arguments so a player inventory index can never silently click a chest or crafting slot — pass a slot object from `findSlot()` / `getContainerItem()` or `{menu: index}` (e.g. `{menu: mc.inv.toMenuSlot(12)}`).
  - Mutating contract actions return `{ok, reason, ...}` using shared reason codes (`no_world`, `chunk_not_loaded`, `unknown_id`, `out_of_reach`, `blocked`, `config_disabled`, `timeout`, `not_verified`, `invalid_argument`, or `""` on success):
    - `mc.inv.refillSlot(slot, item?)` returns `{ok, reason, slot, id?, count?, detail?}` after verifying the slot updated.
    - `mc.inv.craftGrid(recipe, repeat?)` (and `craft`) returns `{ok, reason, crafted, detail?}`.
    - `mc.inv.depositItem()`, `mc.inv.withdrawItem()`, and `mc.inv.storeAllExcept()` return `{ok, moved, reason, detail?}`. Use `mc.inv.dropCarried()` instead of slot `-999`.
- In creative mode, `mc.inv.creativeGive(id, count?, slot?)` sets up to `count` items in a slot. With no slot, it uses the first matching stack in the hotbar or main inventory, or the first empty slot if there is no match. `mc.inv.creativeClear(slot?)` clears one slot or the entire inventory. Player slot indices start at 0. `mc.gui.creativeSearch(query)` searches the open creative picker by name or registry ID.
- JS exposes `mc.gui.screenshotBase64(maxWidth?, grid?)` for local capture. MCP tool `gui/screenshot` returns a base64 PNG sized to `maxWidth` (default 960, range 1–1920). The response includes image dimensions, source dimensions, and horizontal `scale = sourceWidth / width`. Pass `grid: false` to hide the grid. Grid labels are framebuffer coordinates. For clicks, map image coordinates using `floor((x + 0.5) * inputWidth / width)` and `floor((y + 0.5) * inputHeight / height)`.
- Click, drag, and scroll use framebuffer pixels. Widget bounds include GUI coordinates (`guiX`, `guiY`, `width`, `height`) and framebuffer coordinates (`pxX`, `pxY`, `pxWidth`, `pxHeight`). Legacy `x` and `y` are GUI coordinates. In JS, `mc.gui.clickElement(index, button?)` clicks an entry from the current `mc.gui.getElements()` list.
- Each script starts in a fresh Rhino scope. MCP `script/eval` uses `mcpEvalTimeoutSeconds` (default 120) from `config/neurobridge.json` and automatically aborts the run on timeout.

### Player and GUI action results

`mc.player` and `mc.gui` actions return `{ok, reason}` with optional fields listed below. The reason is empty on success. Failure codes are `no_world`, `chunk_not_loaded`, `unknown_id`, `out_of_reach`, `blocked`, `config_disabled`, `timeout`, `not_verified`, and `invalid_argument`. Check `result.ok` in scripts. `not_verified` means the requested effect could not be confirmed and may still have happened.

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

Player position, look, status, and reach/visibility reads return their usual values in a loaded world. They throw `Error("No world loaded")` outside a world. Block reach and visibility reads also throw if the target chunk is unloaded. `mc.gui.getTitle()`, `getScreenClass()`, and `getElements()` throw when there is no screen. `mc.gui.isOpen()` can be used to check first.

The MCP tools `gui/openInventory`, `gui/close`, `gui/clickButton`, and `gui/selectListItem` return the same action objects. `gui/enumerateWidgets` requires an open screen.

If a requested MCP endpoint is already in use, the commands report the actual listener state. A failed `/nb port` preserves the previous listener and saved port.

## Build

Use JDK 17 and run `./gradlew build`. On Windows, use `.\gradlew.bat build`. The JAR is written to `build/libs/`.
