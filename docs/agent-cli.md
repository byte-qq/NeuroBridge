# NeuroBridge Agent CLI

From the installed skill folder use `node nb start`, then `node nb status` or `node nb play ...`. The launcher reads `scripts/endpoint.json` and sets the matching local profile for this process. Wait for an active command to finish before starting another.

For direct CLI use outside the launcher, use Node.js 22+ from the repository root. In the packaged skill use scripts/mcp.cjs instead of scripts/agent/mcp.cjs. Set NEUROBRIDGE_HOST and NEUROBRIDGE_PORT for your instance.

```powershell
node scripts/agent/mcp.cjs health --fields version,inWorld,chat.newCount
node scripts/agent/mcp.cjs state
node scripts/agent/mcp.cjs state items=stone_pickaxe,torch
node scripts/agent/mcp.cjs state all
node scripts/agent/mcp.cjs craft stone_pickaxe
node scripts/agent/mcp.cjs craft torch 16
$survey = node scripts/agent/mcp.cjs inspect radius=24 limit=12 timeout=60 summary=true | ConvertFrom-Json
# Compact summary (omits chests[].items) vs full inspect (omit summary=true when you need per-chest item counts):
$fullSurvey = node scripts/agent/mcp.cjs inspect radius=24 limit=12 timeout=60 | ConvertFrom-Json
$runId = [guid]::NewGuid().ToString()
node scripts/agent/mcp.cjs take "scanId=$($fullSurvey.scanId)" "runId=$runId" bread=6 iron_ingot=3
# On interruption/disconnect, reuse the exact same scanId, runId and items (never invent a new runId):
node scripts/agent/mcp.cjs take "scanId=$($fullSurvey.scanId)" "runId=$runId" bread=6 iron_ingot=3
node scripts/agent/mcp.cjs list --pretty
node scripts/agent/mcp.cjs call storage action=find item=raw_iron
node scripts/agent/mcp.cjs find raw_iron coal
node scripts/agent/mcp.cjs call procedure/smeltIron --file advance.json
node scripts/agent/mcp.cjs run open_station.js x=10 y=64 z=20
```

Pass key=value arguments or JSON via --file. Use `state` for a single-tick snapshot of position, health, hunger, selected slot, both hands, free slots, and control state (`items=...` filters specific item slots; `all` shows full layout). Use `craft <item> [targetCount=1]` for target-total inventory crafting across 2x2/3x3 chains and a reachable crafting table. Use `inspect` and `take` for honest chest/barrel surveying and selective retrieval via `scanId`. Per-action `storage` parameters: `find` takes `item` or `items` (1–32 IDs), `limit` (1–5), `compact`; `inspect` (alias `scan`) takes `radius` (1–64), `limit` (1–64), `timeout`/`seconds` (1–280), `walk`, `summary` (compact counts/failures without item catalog), and `x`/`y`/`z` together; `take` requires `scanId` and `items` (`{id: 1..2304}`, 1–32 entries) with optional `runId` and `timeout`/`seconds` (1–280). Unknown or cross-action fields are rejected. Use shot with a local image path for screenshots. See [gameplay](gameplay.md) for play, wait and observe.

## Storage orders and connection loss

`inspect` (alias `scan`) defaults to 60 seconds and `take` to 90. Set `timeout` or the legacy `seconds` to 1–280. The CLI waits at least 125 seconds and allows the requested operation time plus 60 seconds for setup, cancellation and transport. The maximum wait is 340 seconds. This includes raw `call storage` and batch lines.

Before sending a take, the CLI preserves a supplied UUID or creates one, then flushes the endpoint, timestamp, UUID, scan and items to `takes.jsonl`. Directory precedence is `--cursors`, `NEUROBRIDGE_STATE`, the metrics directory, then `.neurobridge` in the working directory. Failure to record the order prevents dispatch. A lost reply reports `take_outcome_unknown` and the UUID. The server may still be working. The CLI never resends the order automatically.

Check the script status, menu and cursor first. Use the same UUID, scan and quantities on the same client profile. Reissuing a confirmed partial order can collect its outstanding quantities. With a pending transfer, the first call only rechecks the original source within reach. If it returns `needs_check`, inspect both sides manually. A fresh UUID authorizes another withdrawal. See [Flow recovery](flow.md#recovering-a-take) for the evidence rules.

Autocraft targets are inventory totals up to 2304. Each recipe application, including an intermediate, consumes one of 256 operations. Split a `plan_too_large` request into smaller increments. `search_budget_exhausted` means the planner hit a depth or search limit. Neither result establishes a material deficit.

## Compact output

CLI game IDs omit minecraft: by default, including quantity keys. Mod namespaces stay intact. --full keeps original server values. Use full IDs for exact JS comparisons and ambiguous searches. Standard screen classes omit their Java package. Chat, script results and direct MCP replies keep their identifiers.

Run start once for health, library versions and points. Read help TOPIC on demand. Compact JSON retains GUI slots as [slot,id,count,extra?] including empty indices and disabled states. Routine compact/brief output omits system `startedAtMs` (while keeping `running`, `reason` and `abortRequested` visible); use `call script/status --fields startedAtMs,running` or `--full` to read the live script ID without rerunning. Check _brief.omitted for shortened fields. Use --fields for specific values, --full for full output or --pretty to indent. Request fullResult=true for a full script result.

```powershell
node scripts/agent/mcp.cjs snap --brief
node scripts/agent/mcp.cjs --brief call script/status
node scripts/agent/mcp.cjs call script/status fullResult=true --fields lastResult
'{"tool":"world/snapshot"}' | node scripts/agent/mcp.cjs batch --brief
```

## Shared deadline

```powershell
node scripts/agent/mcp.cjs --until 90 call script/watch timeoutSeconds=15 --fields event,lastResult,telemetry.warningCursor
node scripts/agent/mcp.cjs --until 90 call player/fish action=watch runId=9b3514c1-8c43-42ce-a54c-3a93d6022f86
node scripts/agent/mcp.cjs --until 180 call procedure/smeltIron action=advance runId=9b3514c1-8c43-42ce-a54c-3a93d6022f86
```

Use --until with 1 to 1800 whole seconds. The CLI keeps one connection. Managed play and run-async can wait and return state. Script watches pin startedAtMs and advance warningCursor. Fishing watches pin runId. Smelting advances the same run only on confirmed progress. After a deadline or Ctrl+C check actual effects and ownership before retrying. Server work may still be running.

## Persistent cursors

Give each client a separate --cursors directory. Successful reads update saved cursors.

```powershell
node scripts/agent/mcp.cjs --cursors .neurobridge/cursors status
node scripts/agent/mcp.cjs --cursors .neurobridge/cursors call chat/read
node scripts/agent/mcp.cjs --cursors .neurobridge/cursors call script/status --fields startedAtMs,telemetry.warningCursor
node scripts/agent/mcp.cjs --cursors .neurobridge/cursors --script-started-at 1785620562000 --until 90 call script/watch
```

The first chat/read returns recent messages. Subsequent reads use the saved cursor. Script warning cursors are scoped to startedAtMs. Pin the expected start when resuming.

## Batch calls

```powershell
@"
{"id":"health","tool":"health"}
{"id":"chat","tool":"chat/read","args":{"limit":5}}
"@ | node scripts/agent/mcp.cjs --cursors .neurobridge/cursors batch
```

Pass one JSON object per line on stdin, or `--file requests.jsonl`. Calls run in order on one connection. The first recognized error or stop event halts the batch and reports `completed` step IDs/line numbers so confirmed actions are not repeated. If disconnected after sending a request, verify its effect before repeating it.

```powershell
node --test scripts/agent/mcp.test.cjs
```
