# NeuroBridge

**Lightweight Forge 1.20.1 client automation mod & embedded MCP (JSON-RPC 2.0) server** that lets AI agents control Minecraft directly through JavaScript (`mc.*`, `br.*`), GUI interaction, and Baritone pathfinding.

Created by **byte-qq**, **Gemini** & **OpenAI Codex** · MIT License

---

## Why NeuroBridge?

- **Clean Forge 1.20.1 (`47.4.12`) codebase** — no Stonecutter, no Mixin bloat, no stripped third-party jars. Uses the standard Rhino JS engine (`dev.latvian.mods.rhino`) directly.
- **Instant MCP Server (`127.0.0.1:25566`)** — starts automatically on client launch and exposes **24 JSON-RPC 2.0 tools** over TCP newline-delimited JSON.
- **Native Baritone + `#cmd` Fallback** — scans classloaders for `baritone.api.BaritoneAPI` (`GoalNear`, `waitUntil` fail-fast watcher, `clearAllKeys()` on stop) and transparently falls back to client `#cmd` chat execution if needed.
- **Reactive Telemetry (`script/watch` & live `script/status`)** — hooks Baritone's internal logger, detects pathing stalls without false positives during stationary mining/building, and wakes up the agent early on warnings, stalls, or unexpected damage.
- **Zero Background Conflicts** — no intrusive auto-daemons fighting player/agent input; every survival and automation action is explicit, atomic, and agent-driven.
- **Packet-Level Inventory & Crafting** — unified 0-based slots (`0..8` hotbar, `9..35` main, `36..39` armor, `40` offhand), namespace-flexible item matching, GUI-less packet `refillSlot`/`equipOffhand`, container deposit/withdraw, and `2x2` / `3x3` `craftGrid`.
- **Accurate World & Visibility** — `canSeeBlock()` uses 5-point `OUTLINE` raycasting (properly handles `dirt_path`, slabs, stairs, and partial blocks), and `findBlocks` / `findBlocksByTag` sort results nearest-first so bots never ping-pong across chunks.

---

## Requirements

- **Minecraft:** `1.20.1`
- **Mod Loader:** Forge `47.4.12` (or compatible `1.20.1` Forge)
- **Dependencies:**
  - `rhino` (`dev.latvian.mods.rhino`, e.g. `rhino-forge-2001.2.3`)
  - *(Optional)* `baritone-unoptimized-forge-1.10.5` for native pathfinding (`br.*`)

---

## Installation

1. Drop `neurobridge-1.0.0-1.20.1-forge.jar` into your `.minecraft/mods/` (or CurseForge instance `mods/`) folder alongside Rhino.
2. Launch the game. The MCP server starts listening automatically on `127.0.0.1:25566`.
3. Configure anytime via `config/neurobridge.json` or in-game client commands.

### In-Game Commands (`/nb` or `/mcp`)

| Command | Description |
| :--- | :--- |
| `/nb` or `/nb status` | Show MCP server state, port, Baritone mode, and script state |
| `/nb start` / `stop` / `restart` | Control the local MCP TCP server |
| `/nb port <1024-65535>` | Change MCP port and save config |
| `/nb eval <js>` | Run inline JS script asynchronously |
| `/nb abort` | Cancel the active script and stop navigation started through `br.*` |
| `/nb eat` / `/nb sleep` | Trigger smart eating or walk-and-sleep in nearest bed |

---

## MCP Tools (24)

Default endpoint: `127.0.0.1:25566` (TCP, newline-delimited JSON-RPC 2.0).

- **Scripting & Telemetry:** `script/eval`, `script/evalAsync`, `script/status`, `script/watch`, `script/abort`, `health`, `wait`
- **Agent Survival & Inventory:** `player/eat`, `player/sleep`, `player/attackHostile`, `inv/refill`
- **GUI & Screenshots:** `gui/screenshot` *(with optional 100px coordinate grid)*, `gui/openInventory`, `gui/close`, `gui/enumerateWidgets`, `gui/clickButton`, `gui/selectListItem`
- **Input Simulation:** `simulate/click`, `simulate/mouseDrag`, `simulate/scroll`, `simulate/pressKey`, `simulate/hotkey`, `simulate/typeText`, `simulate/pasteText`

---

## JS Scripting API Quick Reference

Scripts run on a dedicated Rhino worker thread (`mc.waitTick`, `mc.sleep`, `mc.setProgress`). `mc.waitTick(n)` waits for completed client ticks, and `mc.sleep(ms)` waits for elapsed time. Rhino interrupts JavaScript that runs for 10 seconds without yielding.

Baritone navigation can continue after a successful script. Use `/nb abort` or `script/abort` to stop navigation started through the script API.

- **`mc.player`**: `forward/back/left/right/jump/sneak/sprint`, `lookAt`, `lookAtBlock`, `distanceTo`, `eyeDistanceTo`, `chat`, `command`, `attack`, `attackNearestHostile`, `interactBlock`, `useItem(slot, sneak)`, `eat`, `eatSmart`, `sleepAt`, `sleepNearestBed`, `skipNight`, `wakeUp`, `collectNearbyDrops`, `breakBlockAt(x, y, z, autoTool?)`, `placeBlockAt(x, y, z, slot?)`, `canSeeBlock`, `getHealth`, `getHunger`, `getPos`
- **`mc.world`**: `getBlock`, `getBlockInfo`, `findBlocks`, `findBlocksByTag`, `findBlocksInBox`, `findBeds`, `findContainers`, `isSafeStand`, `rayTrace`, `getNearbyEntities`, `getHostileMobs`, `getDroppedItems`, `getDayTime`, `isDay`, `isNight`, `getBiome`, `getDimension`
- **`mc.inv`**: `open`, `close`, `selectHotbar`, `getSelectedSlot`, `selectBestTool`, `refillSlot`, `equipOffhand`, `findSlot`, `findSlots`, `findBestFood`, `countItem`, `hasItem`, `getAllItems`, `clickSlot`, `quickMove`, `moveSlot`, `swapSlots`, `dropSlot`, `depositItem`, `withdrawItem`, `storeAllExcept`, `craftGrid`
- **`mc.gui`**: `openInventory`, `openChat`, `close`, `pauseGame`, `getScreenClass`, `getElements`, `clickButton`, `selectListItem`, `pressKey`, `hotkey`, `typeText`
- **`br` / `baritone`**: `mode`, `isLoaded`, `goto`, `gotoNear`, `waitUntil`, `goal`, `path`, `mine`, `follow`, `farm`, `explore`, `stop`, `pause`, `resume`, `isActive`, `eta`, `setting`, `command`

### Example: Chop Nearest Trees & Collect Drops
```js
var logs = mc.world.findBlocksByTag("minecraft:logs", 32, 64);
if (logs.length > 0) {
  var t = logs[0];
  br.gotoNear(t.x, t.y, t.z, 2);
  var nav = br.waitUntil(15, 4, true);
  if (nav.ok) {
    mc.player.breakBlockAt(t.x, t.y, t.z, true); // auto-selects best axe
    mc.player.collectNearbyDrops(8, 5);
  }
}
```

---

## Building from Source

Requires **JDK 17**.

```bash
./gradlew build
```

Output jar: `build/libs/neurobridge-<version>-1.20.1-forge.jar`
