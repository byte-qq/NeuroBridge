# NeuroBridge

Client-side Minecraft automation for Forge 1.20.1, designed for AI agents to inspect and control the game through MCP. It also supports Rhino JavaScript and optional Baritone navigation.

Created by **byte-qq**, **Gemini** & **OpenAI Codex** · MIT License

## Install

Put the NeuroBridge JAR and Rhino in your instance’s `mods/` folder. Baritone is optional. The MCP server starts on `127.0.0.1:25566` and uses newline-delimited JSON-RPC over TCP. Only loopback addresses are accepted. Local processes can connect without credentials. MCP scripts can call the game APIs, with Java interop disabled.

## Commands

| Command | What it does |
| --- | --- |
| `/nb status` | Show MCP, Baritone, and script status |
| `/nb reload` | Reload the local config |
| `/nb eval <js>` | Run JavaScript |
| `/nb abort` | Cancel the script and script navigation |

## Scripting

- `mc.player` and `mc.world` cover player actions and world queries. Use `br.gotoNear()` and `br.waitUntil()` for navigation. MCP clients can discover tools with `tools/list`.
- In creative mode, `mc.inv.creativeGive(id, count?, slot?)` gives an item and `mc.inv.creativeClear(slot?)` clears one slot or the entire inventory. Player slot indices start at 0. `mc.gui.creativeSearch(query)` searches the open creative picker by name or registry ID.
- JS exposes `mc.gui.screenshotBase64(maxWidth?, grid?)` for local capture. MCP tool `gui/screenshot` returns a base64 PNG sized to `maxWidth` (default 960, range 1–1920). The response includes image dimensions, source dimensions, and horizontal `scale`. Pass `grid: false` to hide the output-pixel grid. For clicks, map image coordinates using `floor((x + 0.5) * inputWidth / width)` and `floor((y + 0.5) * inputHeight / height)`.

## Build

Use JDK 17 and run `./gradlew build`. On Windows, use `.\gradlew.bat build`. The JAR is written to `build/libs/`.
