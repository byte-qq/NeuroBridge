# NeuroBridge Agent CLI

Use Node.js 22+ from the repository root. In the packaged skill use scripts/mcp.cjs instead of scripts/agent/mcp.cjs. Set NEUROBRIDGE_HOST and NEUROBRIDGE_PORT for your instance.

```powershell
node scripts/agent/mcp.cjs health --fields version,inWorld,chat.newCount
node scripts/agent/mcp.cjs list --pretty
node scripts/agent/mcp.cjs call storage action=find item=minecraft:raw_iron
node scripts/agent/mcp.cjs find minecraft:raw_iron minecraft:coal
node scripts/agent/mcp.cjs call procedure/smeltIron --file advance.json
node scripts/agent/mcp.cjs run open_station.js x=10 y=64 z=20
```

Pass key=value arguments or JSON via --file. Use shot with a local image path for screenshots. See [gameplay](gameplay.md) for play, wait and observe.

## Compact output

Run start once for health, library versions and points. Read help TOPIC on demand. Compact JSON retains GUI slots as [slot,id,count,extra?] including empty indices and disabled states. Check _brief.omitted for shortened fields. Use --fields for specific values, --full for full output or --pretty to indent. Request fullResult=true for a full script result.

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
node scripts/agent/mcp.cjs --cursors ./nb-cursors status
node scripts/agent/mcp.cjs --cursors ./nb-cursors call chat/read
node scripts/agent/mcp.cjs --cursors ./nb-cursors call script/status --fields startedAtMs,telemetry.warningCursor
node scripts/agent/mcp.cjs --cursors ./nb-cursors --script-started-at 1785620562000 --until 90 call script/watch
```

The first chat/read returns recent messages. Subsequent reads use the saved cursor. Script warning cursors are scoped to startedAtMs. Pin the expected start when resuming.

## Batch calls

```powershell
@"
{"id":"health","tool":"health"}
{"id":"chat","tool":"chat/read","args":{"limit":5}}
"@ | node scripts/agent/mcp.cjs --cursors ./nb-cursors batch
```

Pass one JSON object per line. Calls run in order on one connection. The first error stops the batch. If disconnected after sending a request, verify its effect before repeating it.

```powershell
node --test scripts/agent/mcp.test.cjs
```
