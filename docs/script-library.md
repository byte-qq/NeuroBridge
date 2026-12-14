# Saved gameplay scripts · 4.0

A script lives in the current client profile. A point or region lives in one world. Save a script once, then call it by name with only the parameters that changed. The CLI examples use PowerShell 7 from the repository root. Quote names beginning with `@` and references beginning with `$`.

## Inspect a station

The example [inspect-station.js](../scripts/agent/examples/inspect-station.js) reads one loaded block. Set coordinates for your own world. Saving and patching compile the code without running it.

```powershell
$cli = 'scripts/agent/mcp.cjs'
node $cli call world/checkpoint/save name=workshop x=120 y=64 z=-350
node $cli lib save inspect scripts/agent/examples/inspect-station.js '{"description":"Check the block at a station","params":{"target":"$point:workshop","expected":"minecraft:crafting_table"}}'
node $cli run '@inspect'
node $cli run '@inspect' '{"target":[121,64,-350],"expected":"minecraft:barrel"}'
node $cli call world/checkpoint/save name=workshop x=124 y=64 z=-350
node $cli run '@inspect'
```

Omit x, y and z together to save the player's current block. Use explicit coordinates for a container. A repeated save of a checkpoint or region replaces the binding. Existing Flow runs keep their original coordinates.

```powershell
node $cli lib region field 110 64 -350 119 64 -341
node $cli lib places
node $cli run '@region' action=count 'region=$region:field'
node $cli lib list query=station
node $cli lib info inspect
node $cli lib source inspect version=1
node $cli lib patch inspect '{"base":1,"find":"actual === a.expected","replace":"actual === a.expected || actual === \"minecraft:smithing_table\""}'
node $cli lib rollback inspect base=2 version=1
```

Rollback appends version 3 with version 1's code, description and parameters. All edits to existing scripts require the current `base`. A patch replaces exactly one literal match, including whitespace. It can also change the description or replace the entire parameter map. For large changes use `lib save` with a file and the current base. Read `info` first if the version is unknown.

## Background runs

For a saved script use `node scripts/agent/mcp.cjs run-async '@field_scan' --until 90 '{"points":[[1,64,2]]}'`. One start, one pinned run, up to 110 seconds per watch. Damage, warnings, changed identity or a deadline end observation. For play and saved run-async --until, a failed wait requests cancellation with the original startedAtMs when supported. Check abortRequested and confirm idle. A standalone watch remains read-only. Managed br.mine(block,count,seconds) has a separate time limit (120 seconds by default). Keep a usable pickaxe in the hotbar. Library changes to allowBreak, allowPlace, failureTimeoutMS and followRadius are temporary. Check its startedAtMs before resuming. Omit --until for an immediate receipt.

`start` and `health` report the configured MCP engine and API contract in `target`. The separate `runtime` object shows the bundled GraalJS version, restricted access mode and backend availability. dualValidation is false. Local trusted commands use a separate engine for Java.type. Check the actual run target in script status or the Flow journal.

Use `run-async '@NAME'` for long saved routines. This sends only the name and arguments through `script/library` with action `runAsync`. For an explicit revision use `lib runAsync inspect '{"version":1,"args":{"target":[120,64,-350]}}'`. The private single-player client binds code, version and coordinates before acknowledging the start.

```powershell
$start = node $cli run-async '@inspect' | ConvertFrom-Json
if ($start.started) {
  node $cli --script-started-at $start.startedAtMs --until 60 call script/watch timeoutSeconds=20 stallSeconds=0
}
```

Check the returned identity, `running`, `lastError` and the JSON in `lastResult`. If truncated, read `script/status fullResult=true` with the same pin. A watch timeout leaves the script running. Never start a duplicate after a lost reply. Use `call script/abort` only after confirming the currently running script belongs to this task. Pass startedAtMs to target only the confirmed run. Verify effects before any retry.

The Flow guard owns input for up to 300 seconds. A concurrent procedure may report `procedure_busy`. Runtime errors and invalid result contracts surface in status/watch. Check `lib info NAME` for per-version counts. Flow script steps remain synchronous and verified.

## Contract

- Script IDs match `[a-z][a-z0-9_-]{0,47}`. The bundled names mine, deposit and region are reserved. Update an existing library file where possible. Saved scripts use the selected restricted MCP engine and run under the Flow guard in private single-player worlds. Check `start` for the engine and API contract. `validated` lists syntax checks only. An interrupted Flow stays bound to its original target, with legacy journals pinned to Rhino. In 4.0 these return engine_unavailable. Use the previous matching build to resume them. Only run code you trust.
- Use ES5 and finish with `JSON.stringify({ok:true,...})` after verifying the intended effect or `JSON.stringify({ok:false,reason:"..."})` on failure. Avoid logs in the result. Validate your own argument types and gameplay preconditions.
- The keys of `params` declare the arguments. Values are defaults. A null value marks a required argument. Unknown keys fail. Overrides are shallow. A top-level argument equal to `$point:name` becomes [x,y,z] and `$region:name` becomes [x1,y1,z1,x2,y2,z2] in the current dimension. Region corners are inclusive, ordered from minimum to maximum. Nested values stay literal.
- One MCP tool `script/library` accepts `action`, optional `name` and optional object `data`. CLI `lib ACTION NAME JSON` passes that JSON as data. For list and places omit the name. For region use `{"box":[...]}`. For save pass code as a string in data or use the file shortcut above. For run use `{"args":{...},"version":1}` or omit version for latest. The short form `run '@inspect'` uses the latest version.
- List returns up to 20 summaries. Use `query` to search names and descriptions and `offset` to page. Info includes parameters and per-version runs, successes and total milliseconds. Success here means a script returned boolean ok=true. Separate Flow goals can still fail. Source also includes code.
- Profile files are `config/neurobridge-library.json` and `config/neurobridge-library-stats.json`. Back up the library with the world when migrating. Limits are 65,536 characters of code, 64 parameters and 8,388,608 characters for the catalog with history. Regions use `neurobridge-regions.json` in the world folder. Points use the existing checkpoint store.

## Chain with Flow

```powershell
$id = [guid]::NewGuid().ToString()
$plan = @{action='run';runId=$id;steps=@(
  @{op='goto';waypoint='workshop';radius=2},
  @{op='script';name='inspect';args=@{target='$point:workshop'};idle=$true}
)}
node $cli call procedure/flow ($plan | ConvertTo-Json -Compress -Depth 8)
```

Each script step pins its version, code hash and resolved arguments before the first step runs. Use optional `items`, `position` with `radius`, or `idle` to verify additional effects. Only the last step's details are returned. The UUID protects completed steps from replay. After an interrupted or unsuccessful script, inspect the world before deciding what to do. Resume and reconcile leave uncertain script steps at `needs_check`. Only explicitly request `action=retryScript` with the same runId if repeating the entire step is safe. It runs the pinned version and continues the chain. There is no automatic undo.
