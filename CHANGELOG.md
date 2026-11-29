# Changelog

## Unreleased

### Added

- MCP `baritone/command` for every Baritone verb that has no verifiable end state (`mine`,
  `farm`, `explore`, `build`, `tunnel`, `follow`, ...), plus `baritone/pause` and
  `baritone/resume`.
- MCP `baritone/watch`, which blocks until the running task stops, fails, pauses itself or the
  timeout expires. `ended` is the honest answer to "it stopped": none of the open-ended verbs
  can report success.
- `br.commandReport(cmd)` and `br.statusReport()` expose the same reports to scripts as JSON
  strings, and `br.watchReport(seconds)` is the blocking counterpart.
- `br.mineReport`, `br.buildReport`, `br.farmReport`, `br.exploreReport`, `br.followReport` and
  `br.tunnelReport` take the same arguments as the boolean task methods and return the report,
  so a script no longer has to treat `true` as "maybe it worked".

### Changed

- `baritone/command` no longer stops at "accepted". It waits five ticks and reports whether a
  process actually took control: `{ok, reason, detail, accepted, active, etaSeconds,
  elapsedMs}`, with `unknown_command`, `not_started`, `baritone_error`,
  `baritone_unavailable`, `baritone_reflection_error` or `not_verified` as failure codes.
  `ok` still means "running", never "finished". Cancellation verbs succeed when Baritone ends
  up idle.
- `baritone/status` reports `state`, `process`, `processPaused`, `lastWarning` and `lastError`
  next to mode, activity and ETA, so an open-ended task can be watched instead of guessed at.
- A task that pauses itself (the builder, when it runs out of materials) answers
  `baritone_paused` instead of a false success; `baritone/command("resume")` restarts it.
- Baritone warning detection now covers the give-up line of every open-ended verb, not only
  pathing: `mine` ("No locations for ... known, cancelling", "Unable to find any path ..."),
  `farm` ("Farm failed"), `explore` ("Failed"), and `build` ("Cannot find <file>",
  "No schematic currently open", "Missing materials for at least:", "Unable to do it.
  Pausing...", "Skipping layer that I cannot construct"). Success lines such as
  "Done building" and "Explored all chunks" stay non-warnings.
- `baritoneFailureTimeoutMs` (default 1000, `0` disables) writes NeuroBridge's value into
  Baritone's `failureTimeoutMS` on startup and `/nb reload`. Baritone's two-second default
  made a refusal take longer than a caller wants to wait; it remains configurable.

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
