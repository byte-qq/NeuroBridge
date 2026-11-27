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

1. Drop `neurobridge-<version>-1.20.1-forge.jar` into your `.minecraft/mods/` (or CurseForge instance `mods/`) folder alongside Rhino.
2. Launch the game. The MCP server starts listening automatically on `127.0.0.1:25566`.
3. Configure anytime via `config/neurobridge.json` or in-game client commands.

### In-Game Commands (`/nb` or `/mcp`)

| Command | Description |
| :--- | :--- |
| `/nb` or `/nb status` | Show MCP server state, port, Baritone mode, and script state |
| `/nb start` / `stop` / `restart` | Control the local MCP TCP server |
| `/nb port <1024-65535>` | Change MCP port and save config |
| `/nb eval <js>` | Run inline JS script asynchronously |
| `/nb ai <task>` | Generate and run a Minecraft script, with up to two automatic repairs on failure |
| `/nb abort` or `/nb ai stop` | Cancel the active AI request or script and stop navigation started through `br.*` |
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
- **`mc.inv`**: `open`, `close`, `creativeGive`, `creativeClear`, `selectHotbar`, `getSelectedSlot`, `selectBestTool`, `refillSlot`, `equipOffhand`, `findSlot`, `findSlots`, `findBestFood`, `countItem`, `hasItem`, `getAllItems`, `clickSlot`, `quickMove`, `moveSlot`, `swapSlots`, `dropSlot`, `depositItem`, `withdrawItem`, `storeAllExcept`, `craftGrid`
- **`mc.gui`**: `openInventory`, `openChat`, `close`, `pauseGame`, `getScreenClass`, `getElements`, `creativeSearch`, `clickButton`, `selectListItem`, `pressKey`, `hotkey`, `typeText`
- **`mc.ai`**: `isConfigured()`, `ask(prompt, systemOrOptions?)`, `planJs(taskPrompt)`
- **`br` / `baritone`**: `mode`, `isLoaded`, `goto`, `gotoNear`, `waitUntil`, `goal`, `path`, `mine`, `follow`, `farm`, `explore`, `stop`, `pause`, `resume`, `isActive`, `eta`, `setting`, `command`

### Creative inventory

- `mc.inv.creativeGive(itemId, count?, slot?)` looks up an exact registry ID. Bare IDs such as `"lantern"` use the `minecraft` namespace. The count defaults to 1 and is clamped to the item's stack limit and the creative packet limit of 64. An explicit slot replaces its contents if it accepts the stack. With no slot, the API tries the first empty hotbar slot, then scans slots `0..35` for the first empty slot or matching stack that fits the full amount.
- `mc.inv.creativeClear(slot?)` empties one player slot or, with no argument, all 41 player slots, including armor and offhand.
- Both methods require creative mode and return a boolean after checking the client's player inventory two ticks later. Player slots are 0-based: hotbar `0..8`, main inventory `9..35`, armor `36..39`, offhand `40`. They also work with the creative picker open and preserve its current tab and search.
- `mc.gui.creativeSearch(query)` selects the Search tab, focuses its field and immediately refreshes the grid. It returns `false` outside the creative picker. Use a query such as `"minecraft:lantern"` to match registry IDs across client languages, a localized name for regular text search, or `""` to reset the search. Search uses the game's matching rules, so several entries may match an ID query.
- On the creative screen, `mc.gui.getElements()` and MCP `gui/enumerateWidgets` include `CreativeModeTab` entries for the current page with `id`, `text`, and `selected`. They include a visible `EditBox` with `id: "searchBox"` and the current `value`, plus visible `CreativeSlot` grid cells with GUI coordinates, picker slot indices, counts and item IDs for occupied cells. Picker indices belong to the grid. Use player indices for `creativeGive` and `creativeClear`.

```js
mc.gui.openInventory();
mc.gui.creativeSearch("minecraft:lantern");
var placed = mc.inv.creativeGive("minecraft:lantern", 16, 0);
var lantern = mc.inv.getItemInSlot(0);
```

### LLM client

The client is off by default.

#### Connect an API

1. In CurseForge, open the profile and choose **Open Folder**. For a regular Minecraft installation, use its game directory. In `config/neurobridge.json`, add or update these fields in the existing JSON object:

   ```json
   {
     "aiEnabled": true,
     "aiEndpoint": "https://api.example.com/v1/chat/completions",
     "aiModel": "provider/model-id"
   }
   ```

   Replace the example URL with your provider's full Chat Completions endpoint and use the model ID the provider lists.
2. For a hosted API, set `NEUROBRIDGE_AI_KEY` to the provider key. On Windows, add it as a **user variable** in **Edit environment variables for your account**. Restart the launcher and Minecraft so the game inherits it. For keyless Ollama on the same machine, use `http://localhost:11434/v1/chat/completions` and the name of an installed model. Leave the key blank.
3. In a world, run `/nb eval mc.log(mc.ai.isConfigured())`, then `/nb eval mc.log(mc.ai.ask("Reply with OK"))`. Look for `[Script] true` and the model's reply in `logs/latest.log`. To generate and run a script, try `/nb ai Log my current coordinates with mc.log`.

| Setting | Default | Description |
| :--- | :--- | :--- |
| `aiEnabled` | `false` | Enable LLM requests |
| `aiEndpoint` | `""` | Full OpenAI-compatible Chat Completions URL |
| `aiModel` | `""` | Model ID accepted by the configured endpoint |
| `aiApiKey` | `""` | Optional explicit bearer key. Prefer an environment variable for hosted providers |
| `aiAllowNoApiKey` | `false` | Allow an endpoint outside localhost to accept requests without a key |
| `aiTimeoutSec` | `30` | Deadline in seconds for the complete HTTP response, including the body |
| `aiMaxTokens` | `1024` | Default maximum completion tokens. An `ask` option can override it |
| `aiMaxCallsPerScript` | `3` | Maximum outbound requests per script run, including the initial `/nb ai` request. Zero disables script requests |

Set `NEUROBRIDGE_AI_KEY` in the environment that launches Minecraft to use it in place of an empty `aiApiKey`. Localhost and explicitly keyless LAN endpoints over HTTP skip environment keys. For a hosted provider, set the key for the endpoint you configured.

- **Ollama** uses `http://localhost:11434/v1/chat/completions` and the ID of a model installed in Ollama. For Ollama on another LAN machine, use its host and set `aiAllowNoApiKey: true` if it accepts unauthenticated requests. [Ollama compatibility](https://docs.ollama.com/api/openai-compatibility)
- **OpenRouter** uses `https://openrouter.ai/api/v1/chat/completions`, an OpenRouter model ID, and an OpenRouter key. [OpenRouter Chat Completions](https://openrouter.ai/docs/api/api-reference/chat/send-chat-completion-request)

`mc.ai.isConfigured()` checks the local settings without contacting the provider. `mc.ai.ask()` returns the final message text. Pass a system prompt as the second argument or use an options object with `system`, `model`, `temperature` (0–2) and `maxTokens`.

```js
var answer = mc.ai.ask("Give me two uses for a lantern.", {
  system: "Answer in one sentence.",
  maxTokens: 128
});
mc.log(answer);
```

`mc.ai.planJs(taskPrompt)` sends your task and a Minecraft snapshot to the configured endpoint. The snapshot includes position, dimension, health, hunger, inventory and nearby block types. Planning uses the current registered method lists and examples for navigation, placement and crafting. `planJs` returns syntax-checked JavaScript after removing Markdown fences.

`/nb ai <task>` runs the plan automatically in a fresh Rhino scope with Java interop disabled. If Rhino reports a syntax or runtime error or `br.waitUntil()` returns `ok: false`, the command stops the failed attempt's input and navigation, then sends the previous code, error text and a fresh Minecraft snapshot to the model. It can request up to two repairs after the initial generation, within the same `aiMaxCallsPerScript` budget. The script slot stays reserved throughout. Changes already made in the world still apply. Use `planJs` when you want to inspect the generated code first.

HTTP waits leave the Rhino execution budget available for the script. `/nb ai stop`, `/nb abort`, and MCP `script/abort` cancel the active HTTP wait as well as the script and its navigation.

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
