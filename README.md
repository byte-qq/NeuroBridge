# NeuroBridge

NeuroBridge connects a local AI agent to Minecraft Java Edition. An agent can inspect the world, plan a route, gather materials, craft items and check what changed. You can run the same commands from a terminal.

[![Minecraft 1.20.1](https://img.shields.io/badge/Minecraft-1.20.1-477a35)](https://github.com/byte-qq/NeuroBridge/releases/latest) [![Forge 47.4.12](https://img.shields.io/badge/Forge-47.4.12-334963)](https://files.minecraftforge.net/net/minecraftforge/forge/index_1.20.1.html) [![License MIT](https://img.shields.io/badge/License-MIT-3e6882)](LICENSE)

## Quick start

Use a fresh Minecraft Java 1.20.1 instance with Forge 47.4.12 and Java 17. Install Node.js 22 or later for the agent tools.

1. Download the [NeuroBridge mod](https://github.com/byte-qq/NeuroBridge/releases/download/v1.0.0/neurobridge_mc-1.0.0-1.20.1-forge.jar) and [Baritone-NB](https://github.com/byte-qq/Baritone-NB/releases/download/v1.10.5-nb.1/baritone-nb-forge-1.10.5-nb.1.jar). Put both JARs in the instance's `mods/` directory. Use only one copy of Baritone.
2. Extract [neurobridge-play.zip](https://github.com/byte-qq/NeuroBridge/releases/download/v1.0.0/neurobridge-play.zip) into your agent's skill directory. Keep the whole `neurobridge-play/` folder together.
3. Open a single-player world. In a terminal inside `neurobridge-play/`, run the following commands to check the connection and inspect your inventory.

```sh
node nb start
node nb slots
```

Open [SKILL.md](skills/neurobridge-play/SKILL.md) for the agent workflow. The [gameplay guide](docs/gameplay.md) covers movement, mining, crafting and building.

The client listens on `127.0.0.1:25566` by default. Keep the interface local. Only use trusted agents and scripts. Commands can move the player and change the world.

## Build from source

Use Minecraft 1.20.1 with Forge 47.4.12 and Java 17. The command-line tools use Node.js 22 or later.

1. Build the project with `./gradlew build` on Linux or macOS, or `gradlew.bat build` on Windows.
2. Place the mod JAR from `build/libs/` and a compatible Baritone build in the instance's `mods/` directory. For `play gather`, use Baritone-NB with the `mineItems` and `mineBlocks` extensions. Stock Baritone does not provide these operations.
3. Start Minecraft and open a private single-player world. Use a fresh instance for the first run. Older NeuroBridge builds may share configuration and world files.
4. From the project root, check the connection and inspect your inventory.

```sh
node scripts/agent/mcp.cjs start
node scripts/agent/mcp.cjs slots
```

## Use the agent skill

Copy the entire `build/skills/neurobridge-play/` directory to your agent's skill directory. Run `node nb start` from that copy and confirm the world and client version. Keep local settings and saved state outside Gradle's disposable build output.

For an MCP client using standard input and output, configure `node` as the command and the absolute path to `scripts/mcp-stdio.mjs` as its argument.

## Guides

- [CLI and connection settings](docs/agent-cli.md)
- [Gameplay commands](docs/gameplay.md)
- [Gathering items and blocks](docs/local-gathering.md)
- [Resuming interrupted tasks](docs/flow.md)
- [Saved scripts](docs/script-library.md)

## Tests

Run `./gradlew test` for Java and `node --test scripts/agent/*.test.cjs` for the CLI.

[MIT license](LICENSE)
