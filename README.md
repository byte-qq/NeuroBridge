# NeuroBridge

Client-side Minecraft automation for Forge 1.20.1, designed for AI agents to inspect and control the game through MCP. It also supports Rhino JavaScript and optional Baritone navigation.

Created by **byte-qq**, **Gemini** & **OpenAI Codex** · MIT License

## Install

Put the NeuroBridge JAR and Rhino in your instance’s `mods/` folder. Rhino must be the 1.20.1 build; the exact version this mod is compiled against is pinned as `deps.rhino` in `gradle.properties`. Baritone is optional. The MCP server starts on `127.0.0.1:25566` and uses newline-delimited JSON-RPC over TCP.

> The listener carries MCP JSON-RPC messages over a raw TCP socket, which is not one of the two standard MCP transports (stdio and Streamable HTTP). A desktop MCP client cannot connect to it directly; it needs a small stdio↔TCP bridge. The supported interface for now is the MCP methods themselves: `initialize`, `ping`, `tools/list`, `tools/call`.

## Connect an API

AI is off by default. In your instance’s `config/neurobridge.json`, add these fields to the existing JSON object and replace the example values:

```json
{
  "aiEnabled": true,
  "aiEndpoint": "https://api.example.com/v1/chat/completions",
  "aiModel": "provider/model-id"
}
```

For a hosted API, set the `NEUROBRIDGE_AI_KEY` environment variable or the local `aiApiKey` config field. Restart the launcher and game after changing the environment. For local Ollama, use `http://localhost:11434/v1/chat/completions` and an installed model. A keyless LAN server also needs `"aiAllowNoApiKey": true`.

In a world, run `/nb eval mc.log(mc.ai.ask("Reply with OK"))` and check `logs/latest.log` for the reply.

## Commands

| Command | What it does |
| --- | --- |
| `/nb status` | Show MCP, Baritone, and script status |
| `/nb reload` | Reload `config/neurobridge.json` |
| `/nb eval <js>` | Run JavaScript |
| `/nb ai <task>` | Send the task and a game snapshot to the model, then run the generated script |
| `/nb aivision <task>` | Same as `/nb ai`, attaching a live downscaled game screenshot |
| `/nb abort` or `/nb ai stop` | Cancel the AI request, script, and script navigation |

`/nb ai` can ask for up to two repairs after an error or failed `br.waitUntil()`. The initial request and repairs share `aiMaxCallsPerScript` (default 3). Actions already taken in the world still apply.

## Scripting

- `mc.ai.isConfigured()` checks local settings. `mc.ai.ask(prompt, systemOrOptions?)` returns an answer (pass `{ screenshot: true }` to attach a live game screenshot). `mc.ai.planJs(task, opts?)` returns generated code for review.
- `mc.player` and `mc.world` cover player actions and world queries. `mc.gui.screenshotBase64(maxWidth?, grid?)` captures a scaled PNG screenshot. Use `br.gotoNear()` and `br.waitUntil()` for navigation. MCP clients can discover tools with `tools/list`.
- In creative mode, `mc.inv.creativeGive(id, count?, slot?)` gives an item and `mc.inv.creativeClear(slot?)` clears one slot or the entire inventory. Player slot indices start at 0. `mc.gui.creativeSearch(query)` searches the open creative picker by name or registry ID.

## Build

Use JDK 17 and run `./gradlew build`. On Windows, use `.\gradlew.bat build`. The JAR is written to `build/libs/`.
