const fs = require("node:fs");
const path = require("node:path");
const os = require("node:os");
const { createInterface } = require("node:readline");
const { storageAction, storageTimeout, rememberTake, validateInspectArgs, validateTakeArgs } = require("./storage.cjs");
const { McpClient, connectionEndpoint } = require("./client.cjs");
const { parseHost, parsePort } = require("./endpoint.cjs");
const { CursorStore, isScriptObserver, isStartedAt } = require("./cursors.cjs");
const { waitUntil, evaluateFishReply, isFishWatch } = require("./wait.cjs");
const { display, projectIds } = require("./display.cjs");

const BATCH_STOP_EVENTS = new Set(["blocked", "needs_check", "run_not_found", "script_failed",
  "baritone_warning", "stalled", "damage_taken", "interrupted", "wait_timeout", "limit", "cancelled", "aborted"]);

const USAGE = "Usage: node scripts/agent/mcp.cjs [--host host] [--port port] [--pretty] [--brief|--full] [--fields a,b.c] [--quiet] " +
  "[--metrics file --stage name] [--cursors directory] [--until seconds] <start|help|api|catalog|play|wait|observe|stats|mark|lib|batch|region-save|region-diff|list|status|state|health|snap|slots|entities|stock|combat|call|find|inspect|take|eval|run|run-async|eval-str|shot|" +
  "goto|bcmd|bwatch|bstatus|bstop|bpause|bresume|craft|place|eat|sleep|fload|ftake|fstat|canInteract|look> ...";

function parseOptions(argv) {
  const options = {};
  const rest = [];
  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if (arg === "--") {
      rest.push(...argv.slice(i + 1));
      break;
    }
    if (arg === "--metrics" || arg === "--stage" || arg === "--host" || arg === "--port") {
      const value = argv[++i];
      if (!value || value.startsWith("--")) throw new Error(arg + " requires a value");
      if (arg === "--port") options.port = parsePort(value, "--port");
      else if (arg === "--host") options.host = parseHost(value, "--host");
      else options[arg.slice(2)] = value;
      continue;
    }
    if (arg === "--file") {
      if (i + 1 >= argv.length) throw new Error("--file requires a path");
      rest.push(arg, argv[++i]);
      continue;
    }
    if (arg === "--pretty" || arg === "--quiet" || arg === "--brief" || arg === "--full") {
      options[arg.slice(2)] = true;
      continue;
    }
    if (arg === "--fields" || arg === "--until" || arg === "--script-started-at" || arg === "--cursors") {
      const value = argv[++i];
      if (!value || value.startsWith("--")) throw new Error(arg + " requires a value");
      if (arg === "--fields") {
        options.fields = value.split(",").map((field) => field.trim());
        if (options.fields.some((field) => field.split(".").some((part) => !part))) {
          throw new Error("--fields requires comma-separated field paths");
        }
      } else if (arg === "--cursors") {
        options.cursors = value;
      } else {
        const number = Number(value);
        const until = arg === "--until";
        if (!Number.isSafeInteger(number) || number < 1 || (until && number > 1800)) {
          throw new Error(arg + (until ? " requires 1–1800 whole seconds" : " requires a positive integer"));
        }
        options[until ? "until" : "scriptStartedAt"] = number;
      }
      continue;
    }
    rest.push(arg);
  }
  if (options.full && options.brief) throw new Error("Choose --brief or --full");
  return { options, rest };
}

function selectFields(value, fields) {
  if (!fields || value === null || typeof value !== "object") return value;
  const selected = Object.create(null);
  for (const field of fields) {
    const found = field.split(".").reduce((parent, key) =>
      parent != null && typeof parent === "object" && Object.hasOwn(parent, key) ? parent[key] : undefined, value);
    if (found !== undefined) selected[field] = found;
  }
  return selected;
}

function opaqueTool(tool) {
  return /^(?:chat|task)(?:\/|$)|^script\/(?:eval|evalAsync|library)$/.test(tool);
}

function systemStripContext(tool, args) {
  if (tool === "script/status" || tool === "script/watch") return "scriptObserver";
  if (tool === "script/library" && (args?.action === "playAsync" || args?.action === "runAsync")) return "scriptAsync";
  return undefined;
}

function displayValue(value, options, failed, catalog = false) {
  if (!failed && options.fields) {
    if (options.full || options.raw || options.keepIds) return selectFields(value,options.fields);
    const selected = selectFields(projectIds(value),options.fields);
    // Existing selectors can name a full quantity key, e.g. delta.items.minecraft:coal.
    for (const field of options.fields) if (!Object.hasOwn(selected,field) && field.includes("minecraft:"))
      Object.assign(selected,selectFields(value,[field]));
    return selected;
  }
  return display(value,options,catalog);
}

function writer(options) {
  return (value, failed = false, catalog = false) => {
    if (failed) process.exitCode = 1;
    if (options.quiet && !failed) return;
    console.log(JSON.stringify(displayValue(value, options, failed, catalog), null, options.pretty ? 2 : 0));
  };
}

function payloads(res) {
  const content = res.result?.content;
  if (!Array.isArray(content)) throw new Error("Missing MCP tool content");
  return content.map((item) => {
    if (item.type !== "text") return item;
    try {
      return JSON.parse(item.text);
    } catch {
      return item.text;
    }
  });
}

function legacySlotsScript(includeAll) {
  return `JSON.stringify((function(){var rows=[],items=mc.inv.getAllItems(),index={};
        items.forEach(function(v){index[v.slot]=v;});
        for(var i=0;i<41;i++){var v=index[i];if(v)rows.push({slot:i,id:v.id,count:v.count,durabilityLeft:v.durabilityLeft});
          else if(${includeAll})rows.push({slot:i});}return {slots:rows};})())`;
}

function isUnknownPlayerStateReply(res) {
  if (!res || res.error || res.result?.isError) return false;
  let parts;
  try {
    parts = payloads(res);
  } catch {
    return false;
  }
  if (parts.length !== 1) return false;
  const body = parts[0];
  return Boolean(body && typeof body === "object" && !Array.isArray(body) &&
    body.ok === false && body.reason === "unknown_tool" &&
    body.detail === "Unknown tool: player/state");
}

function projectSlotsReply(res, includeAll, allowEmptyRows = false) {
  if (!res || res.error || res.result?.isError) return res;
  const parts = payloads(res);
  if (parts.length !== 1) throw new Error("Invalid slots reply: expected single JSON payload");
  const body = parts[0];
  if (!body || typeof body !== "object" || Array.isArray(body)) {
    throw new Error("Invalid slots reply: expected object payload");
  }
  if (body.ok === false || body.cancelRequested === false) return res;
  if (!Object.hasOwn(body, "slots") || !Array.isArray(body.slots)) {
    throw new Error("Invalid slots reply: missing slots array");
  }
  const seen = new Set();
  const index = new Map();
  for (const entry of body.slots) {
    if (!entry || typeof entry !== "object" || Array.isArray(entry)) {
      throw new Error("Invalid slots entry: expected object");
    }
    const slot = entry.slot;
    if (!Number.isInteger(slot) || slot < 0 || slot > 40) {
      throw new Error("Invalid slot index: " + String(slot));
    }
    if (seen.has(slot)) {
      throw new Error("Duplicate slot index: " + slot);
    }
    seen.add(slot);
    if (allowEmptyRows && !Object.hasOwn(entry, "id") && !Object.hasOwn(entry, "count") &&
        Object.keys(entry).length === 1) {
      continue;
    }
    if (typeof entry.id !== "string" || !entry.id.length || entry.id !== entry.id.trim()) {
      throw new Error("Invalid item id in slot " + slot);
    }
    if (!Number.isInteger(entry.count) || entry.count < 1) {
      throw new Error("Invalid item count in slot " + slot);
    }
    const row = { slot, id: entry.id, count: entry.count };
    if (Object.hasOwn(entry, "durabilityLeft") && entry.durabilityLeft !== undefined) {
      if (!Number.isInteger(entry.durabilityLeft)) {
        throw new Error("Invalid durabilityLeft in slot " + slot);
      }
      row.durabilityLeft = entry.durabilityLeft;
    }
    index.set(slot, row);
  }
  if (allowEmptyRows && seen.size !== 41) {
    throw new Error("Incomplete legacy slots reply: expected 41 entries (0..40), got " + seen.size);
  }
  const rows = [];
  for (let i = 0; i < 41; i++) {
    const row = index.get(i);
    if (row) rows.push(row);
    else if (includeAll) rows.push({ slot: i });
  }
  return { ...res, result: { ...res.result, content: [{ type: "text", text: JSON.stringify({ slots: rows }) }] } };
}

function printResult(res, print, fishWatch = false) {
  if (res.error || res.result?.isError) return print(res, true);
  for (const entry of payloads(res)) {
    if (fishWatch && entry && typeof entry === "object") {
      const outcome = evaluateFishReply(entry);
      print(outcome.output, outcome.waiting ? false : outcome.failed);
    } else {
      print(entry, entry?.ok === false || entry?.cancelRequested === false);
    }
  }
}

function parseScalar(raw) {
  if (raw === "true") return true;
  if (raw === "false") return false;
  if (raw === "null") return null;
  if (/^-?\d+$/.test(raw)) return parseInt(raw, 10);
  if (/^-?\d+\.\d+$/.test(raw)) return parseFloat(raw);
  return raw;
}

function parseExactInt(raw, name, min = -2147483648, max = 2147483647) {
  if (typeof raw !== "string" || !/^-?\d+$/.test(raw)) {
    throw new Error(`${name} must be an integer`);
  }
  const value = Number(raw);
  if (!Number.isSafeInteger(value) || value < min || value > max) {
    throw new Error(`${name} must be an integer from ${min} to ${max}`);
  }
  return value || 0;
}

function parseFiniteNumber(raw, name) {
  if (typeof raw !== "string" || !/^-?(?:\d+(?:\.\d*)?|\.\d+)$/.test(raw)) {
    throw new Error(`${name} must be a finite number`);
  }
  const value = Number(raw);
  if (!Number.isFinite(value)) {
    throw new Error(`${name} must be a finite number`);
  }
  return value || 0;
}

function parseKvArgs(items) {
  const out = Object.create(null);
  for (const item of items) {
    const idx = item.indexOf("=");
    if (idx <= 0) {
      throw new Error(`Expected key=value argument, got: ${item}`);
    }
    const key = item.slice(0, idx);
    const val = item.slice(idx + 1);
    out[key] = key === "since" ? val : parseScalar(val);
  }
  return out;
}

function parseToolArgs(items) {
  if (items.length === 0) return {};
  if (items.length === 1 && items[0].trim().startsWith("{")) {
    return JSON.parse(items[0]);
  }
  if (items[0] === "--file" && items.length === 2) {
    return JSON.parse(fs.readFileSync(items[1], "utf8").replace(/^\uFEFF/, ""));
  }
  return parseKvArgs(items);
}

const SHOT_USAGE = 'Usage: shot <out.png> [480 false image | maxWidth=480 grid=false lookAt=[1,2,3] | JSON | --file args.json]';

function screenshotArgs(parts) {
  let args;
  if (parts[0] === "--file" || parts[0]?.trim().startsWith("{")) {
    args = parseToolArgs(parts);
    if (!args || typeof args !== "object" || Array.isArray(args)) throw new Error(SHOT_USAGE);
  } else {
    const split = parts.findIndex(part => part.includes("="));
    const positional = split < 0 ? parts : parts.slice(0, split);
    if (positional.length > 3) throw new Error(SHOT_USAGE);
    const keys = ["maxWidth", "grid", "format"];
    args = Object.create(null);
    const pairs = positional.map((value, i) => keys[i] + "=" + value).concat(parts.slice(positional.length));
    for (const pair of pairs) {
      const index = pair.indexOf("=");
      if (index <= 0) throw new Error(SHOT_USAGE);
      const key = pair.slice(0, index);
      const value = parseScalar(pair.slice(index + 1));
      if (Object.hasOwn(args, key)) throw new Error("Duplicate shot option: " + key);
      args[key] = value;
    }
  }
  for (const [alias, key] of [["width", "maxWidth"], ["height", "maxHeight"]]) {
    if (!Object.hasOwn(args, alias)) continue;
    if (Object.hasOwn(args, key)) throw new Error("Duplicate shot option: " + key);
    args[key] = args[alias];
    delete args[alias];
  }
  for (const key of Object.keys(args)) {
    if (!["maxWidth", "maxHeight", "grid", "format", "lookAt"].includes(key)) {
      throw new Error("Unknown shot option: " + key + ". " + SHOT_USAGE);
    }
  }
  for (const [key, limit] of [["maxWidth", 1920], ["maxHeight", 1080]]) {
    if (Object.hasOwn(args, key) && (!Number.isInteger(args[key]) || args[key] < 1 || args[key] > limit)) {
      throw new Error("shot " + key + " must be an integer from 1 to " + limit + ". " + SHOT_USAGE);
    }
  }
  if (Object.hasOwn(args, "grid") && typeof args.grid !== "boolean") throw new Error("shot grid must be true or false");
  if (Object.hasOwn(args, "format") && !["image", "jpeg", "base64"].includes(args.format)) {
    throw new Error("shot format must be image, jpeg or base64");
  }
  if (Object.hasOwn(args, "lookAt")) {
    const error = "shot lookAt requires three finite coordinates, e.g. lookAt=[1,2,3]";
    if (typeof args.lookAt === "string") {
      try { args.lookAt = JSON.parse(args.lookAt); } catch { throw new Error(error); }
    }
    if (!Array.isArray(args.lookAt) || args.lookAt.length !== 3 || !args.lookAt.every(Number.isFinite)) {
      throw new Error(error);
    }
  }
  return { maxWidth: 640, grid: true, format: "image", ...args };
}

function resolveScriptPath(fileOrName) {
  if (!fileOrName) throw new Error("Expected a script path");
  if (fs.existsSync(fileOrName)) return fileOrName;
  const local = path.join(__dirname, fileOrName);
  if (fs.existsSync(local)) return local;
  const repoTemplates = path.resolve(__dirname, "../../skills/neurobridge-play/scripts", fileOrName);
  if (fs.existsSync(repoTemplates)) return repoTemplates;
  const templates = process.env.NEUROBRIDGE_SCRIPT_DIR ?? path.join(os.homedir(), ".codex", "skills", "neurobridge-play", "scripts");
  const shared = path.join(templates, fileOrName);
  if (fs.existsSync(shared)) return shared;
  throw new Error(`Script not found: ${fileOrName}`);
}

function checkScriptPin(tool, value) {
  if (value !== undefined && (!isStartedAt(value) || !isScriptObserver(tool))) {
    throw new Error("scriptStartedAt must be a positive startedAtMs for script/status or script/watch");
  }
}

function captureReply(cursors, tool, args, res, startedAt) {
  if (res.error || res.result?.isError || (!cursors && startedAt === undefined)) return res;
  const [reply] = payloads(res);
  if (!reply || typeof reply !== "object" || reply.ok === false) return res;
  if (startedAt !== undefined && reply.startedAtMs !== startedAt) {
    const stopped = { ok: false, reason: "script_changed", expectedStartedAtMs: startedAt, last: reply };
    return { ...res, result: { content: [{ type: "text", text: JSON.stringify(stopped) }] } };
  }
  cursors?.capture(tool, args, reply, startedAt);
  return res;
}

async function runBatch(callTool, options, rest = []) {
  if (options.pretty) throw new Error("batch uses one compact JSON reply per line");
  if (options.scriptStartedAt) throw new Error("Use scriptStartedAt in each batch input line");
  let lines;
  if (rest.length) {
    if (rest[0] !== "--file" || rest.length !== 2) throw new Error("Usage: batch [--file requests.jsonl]");
    lines = fs.readFileSync(rest[1], "utf8").replace(/^\uFEFF/, "").split(/\r?\n/);
  }
  const input = lines ? null : createInterface({ input: process.stdin, crlfDelay: Infinity });
  const source = lines ?? input;
  let lineNumber = 0;
  const completed = [];
  try {
    for await (const line of source) {
      lineNumber++;
      if (!line.trim()) continue;
      let id;
      try {
        const request = JSON.parse(line);
        if (typeof request?.tool !== "string" || !request.tool.trim()) throw new Error("Expected a tool name");
        id = request.id;
        if (id !== undefined && id !== null && typeof id !== "string" && typeof id !== "number") {
          throw new Error("id must be a string, number or null");
        }
        const args = request.args === undefined ? {} : request.args;
        if (!args || typeof args !== "object" || Array.isArray(args)) throw new Error("Expected an args object");
        checkScriptPin(request.tool, request.scriptStartedAt);
        const view = {...options, keepIds:opaqueTool(request.tool), stripSystem:systemStripContext(request.tool, args)};
        const res = await callTool(request.tool, args, undefined, request.scriptStartedAt);
        if (res.error || res.result?.isError) {
          console.log(JSON.stringify({ line: lineNumber, id, ok: false, completed,
            error: displayValue(res.error ?? payloads(res), view, true) }));
          process.exitCode = 1;
          return;
        }
        const fishWatch = isFishWatch(request.tool, args);
        const values = payloads(res);
        const evaluated = fishWatch
          ? values.map((value) => (value && typeof value === "object" ? evaluateFishReply(value) : null))
          : null;
        const normalized = evaluated
          ? values.map((value, idx) => evaluated[idx]?.output ?? value)
          : values;
        const result = normalized.length === 1 ? normalized[0] : normalized;
        const failed = evaluated
          ? evaluated.some((outcome, idx) => (outcome ? (outcome.waiting || outcome.failed) : values[idx]?.ok === false))
          : values.some((value) => value?.ok === false || value?.result?.ok === false || value?.cancelRequested === false ||
              BATCH_STOP_EVENTS.has(value?.event));
        if (!failed) completed.push(id !== undefined ? id : lineNumber);
        if (failed || !options.quiet) {
          console.log(JSON.stringify({ line: lineNumber, id, ok: !failed, ...(failed ? { completed } : {}),
            result: displayValue(result, view, failed) }));
        }
        if (failed) {
          process.exitCode = 1;
          return;
        }
      } catch (error) {
        console.log(JSON.stringify({ line: lineNumber, id, ok: false, completed, error: error.message, ...error.order }));
        process.exitCode = 1;
        return;
      }
    }
  } finally {
    if (input) {
      input.close();
      process.stdin.pause();
    }
  }
}

async function main(client) {
  const { options, rest: [cmd, ...rest] } = parseOptions(process.argv.slice(2));
  options.raw = ["eval","eval-str","stats","mark","region-save","region-diff"].includes(cmd) ||
    (cmd === "lib" && !["run","runAsync"].includes(rest[0])) ||
    (cmd === "call" && ["script/library","script/eval"].includes(rest[0]));
  options.keepIds = ["run","run-async","lib","catalog","list"].includes(cmd) ||
    (cmd === "call" && opaqueTool(rest[0]));
  const known = /^(?:equip_gear|hunt_food|field_hand|field_scan|mine_vein|grass_seeds|inspect_station|open_station|field_ground|mine|deposit|region)$/;
  const proc = cmd==="lib" && ["run","runAsync"].includes(rest[0]) ? rest[1] :
    ["run","run-async"].includes(cmd) && rest[0]?.startsWith("@") ? rest[0].slice(1) : null;
  if (proc && known.test(proc)) options.keepIds=false;
  const print = writer(options);
  if (cmd === "api" || (cmd === "help" && rest.length)) return require("./help.cjs").lookup(cmd,rest);
  if (!cmd || cmd === "help" || cmd === "--help" || cmd === "-h") {
    console.log(USAGE);
    if (!cmd) process.exitCode = 1;
    return;
  }
  const log = options.metrics || process.env.NEUROBRIDGE_METRICS;
  const stage = options.stage || process.env.NEUROBRIDGE_STAGE;
  if (!log && (options.stage || cmd === "stats" || cmd === "mark")) throw new Error("Expected --metrics file");
  const metrics = log && new (require("./metrics.cjs").Metrics)(log, stage);
  if (cmd === "stats") return print(metrics.summary());
  if (cmd === "mark") return print(metrics.mark(parseToolArgs(rest)));
  if (metrics) {
    const request = client.request.bind(client);
    client.request = (method, params, timeout) => {
      client.replyBytes = 0;
      return metrics.measure(params?.name || method, params?.arguments ?? params?.names,
        () => request(method, params, timeout), () => client.replyBytes);
    };
  }
  if (options.until && cmd !== "call" && cmd !== "play" && cmd !== "run-async") throw new Error("--until requires call with a supported watch or advance action");
  if (options.scriptStartedAt && cmd !== "batch" && cmd !== "call") {
    throw new Error("--script-started-at requires call script/status or call script/watch");
  }
  const endpointOverride = { host: options.host, port: options.port };
  const endpoint = connectionEndpoint(endpointOverride);
  client.setEndpoint?.(endpointOverride);
  const directory=options.cursors || process.env.NEUROBRIDGE_STATE || (log && path.dirname(log));
  const {catalog,search}=require("./catalog.cjs");
  const schemas=catalog(directory,endpoint);
  const cursors = options.cursors ? new CursorStore(options.cursors, endpoint) : undefined;
  const callTool = async (tool, args = {}, timeout, startedAt) => {
    let request = cursors?.prepare(tool, args, startedAt) ?? args;
    const take = storageAction(tool, request) === "take";
    const deadline = storageTimeout(tool, request);
    if (take) request = rememberTake(request, directory, endpoint);
    const flowTimeout = tool === "procedure/flow" && Number.isInteger(args.timeout) &&
      args.timeout > 0 && args.timeout <= 300 ? Math.max(125000, (args.timeout + 20) * 1000) : undefined;
    try {
      const reply = await client.callTool(tool, request, timeout ?? flowTimeout ?? deadline);
      if (take && (reply.error || !reply.result?.content?.length))
        throw Error(reply.error?.message ?? "Missing storage reply");
      return captureReply(cursors, tool, args, reply, startedAt);
    } catch (error) {
      if (take) {
        error.order = {reason:"take_outcome_unknown", runId:request.runId, scanId:request.scanId};
        error.message += " (take outcome unknown, check runId=" + request.runId + " before continuing)";
      }
      throw error;
    }
  };
  if (cmd === "batch") {
    return runBatch(callTool, options, rest);
  }
  const show = (res, fishWatch = false, customPrint = print) => {
    if (!options.full && res.result?.isError && Array.isArray(res.result.content)) {
      const parts = payloads(res);
      if (parts.length === 1 && parts[0]?.ok === false) return customPrint(parts[0],true);
    }
    return printResult(res, customPrint, fishWatch);
  };
  if (cmd === "start") {
    const read = async (tool,args) => {
      const res = await callTool(tool,args);
      if (res.error || res.result?.isError) throw Error(JSON.stringify(res.error ?? payloads(res)));
      return payloads(res)[0];
    };
    const h = await read("health",{});
    const local=schemas.sync(h);
    const {version,inWorld,baritoneAvailable,screen,screenPaused,scriptRunning,hp,breath,biome,combat} = h;
    const info = {version,inWorld,baritoneAvailable,screen,screenPaused,scriptRunning,hp,breath,biome,combat:combat?.mode};
    if (!inWorld || scriptRunning) return print({...info,target:h.target,runtime:h.runtime,ok:false,reason:inWorld?"busy":"no_world"},true);
    const start = await read("script/library",{action:"start",data:{}});
    if (start.ok === false || !Array.isArray(start.points) || !start.scripts) return print(start,true);
    return print({...info,...start,...(local?{catalog:"local"}:{})});
  }
  if (cmd === "catalog") {
    const tools=schemas.read();
    if (!tools) {
      if (rest.length===1 && /^[a-zA-Z0-9_./-]+$/.test(rest[0])) {
        const res=await client.request("tools/list",{names:rest});
        if (res.error) return print(res,true);
        const exact=res.result.tools.filter(t=>t.name===rest[0]);
        if (!exact.length) throw Error("No verified local catalog. Use an exact tool name or run start again");
        return print(search(exact,"",options.full));
      }
      throw Error("Run start with NEUROBRIDGE_STATE or use list TOOL");
    }
    return print(search(tools,rest.join(" "),options.full));
  }
  if (cmd === "list") {
    const names=[...new Set(rest.flatMap(s=>s.split(",")))];
    if (names.length>32 || names.some(n=>!/^[-a-zA-Z0-9_./]+$/.test(n))) throw Error("Expected up to 32 tool names");
    const tools=schemas.read();
    const res = tools?{result:{tools}}:await client.request("tools/list",names.length?{names}:{});
    if (res.error) return print(res,true);
    const entries = res.result.tools.filter(t=>!names.length || names.includes(t.name));
    if (names.length && entries.length!==names.length) throw Error("Unknown tool name");
    return print(entries,false,!names.length);
  }
  if (cmd === "observe") {
    if (!cursors || options.fields || options.brief || options.quiet || rest.length !== 1)
      throw new Error("Use --cursors directory observe hp,pos without output filters");
    const fields = [...new Set(rest[0].split(","))].sort().join(",");
    const since = cursors.observe(fields);
    // Keep chat in the same immutable status projection, independent of chat/read.
    const res = await client.callTool("status", {fields, since});
    if (res.error || res.result?.isError) return show(res);
    const [reply] = payloads(res);
    if (!reply || reply.ok === false || (since === "0" && !reply.reset)) throw new Error("Invalid status delta");
    cursors.observe(fields, reply);
    return print(reply);
  }
  if (cmd === "wait") {
    const {timeout = 60, ...goal} = parseToolArgs(rest);
    const condition = goal.anyOf || goal.allOf || goal.event || Object.hasOwn(goal,"chat") ? goal : {allOf:[goal]};
    return show(await callTool("procedure/flow", {action:"wait", goal:condition, timeout}));
  }
  if (cmd==="play" && ["plan","sequence","exit","gather","smelt","store","take"].includes(rest[0])) {
    if (options.until) throw Error("Use timeout in the plan for Flow operations");
    const sequence=require("./sequence.cjs");
    const request=sequence.plan(rest[0],parseToolArgs(rest.slice(1)),options.full);
    if (request.action==="plan") return show(await callTool("procedure/flow",request));
    sequence.remember(request,directory || (rest[1]==="--file" && path.dirname(rest[2])),endpoint);
    try {
      const response=await callTool("procedure/flow",request);
      if (rest[0]!=="gather" || options.full || options.fields || response.error || response.result?.isError)
        return show(response);
      const {briefGather}=require("./brief.cjs");
      return show(response,false,(value,failed)=>print(briefGather(value,request.steps[0]),failed));
    } catch (error) {
      throw Error(error.message+"; check procedure/flow action=status runId="+request.runId);
    }
  }
  if (cmd === "play" || (cmd === "run-async" && options.until)) {
    const saved = cmd === "run-async";
    const playPrint = writer({ ...options, stripSystem: "play" });
    const [name, ...parts] = rest;
    if (saved && (!/^@[a-z][a-z0-9_-]*$/.test(name) || ["@mine","@region","@deposit"].includes(name))) throw Error("Use --until with a saved @name");
    if (!saved && !["route","build","fit","farm","iron","boat","travel"].includes(name)) throw new Error("Expected route, build, fit, farm, boat, travel or iron");
    const args = parseToolArgs(parts);
    if (!saved) for (const key of ["home","via","furnace","table"]) {
      if (typeof args[key]==="string" && args[key].trim().startsWith("[")) {
        const xyz=JSON.parse(args[key]);
        if (!Array.isArray(xyz) || xyz.length!==3 || !xyz.every(Number.isSafeInteger))
          throw Error("Expected [x,y,z] for "+key);
        args[key]=xyz;
      }
    }
    const res = await callTool("script/library", {action:saved?"runAsync":"playAsync", name:saved?name.slice(1):name, data:{args,...(process.env.NEUROBRIDGE_DELTA && !schemas.legacy()?{delta:options.full?"full":process.env.NEUROBRIDGE_DELTA}:{})}});
    if (res.error || res.result?.isError) return show(res, false, playPrint);
    const [ack] = payloads(res);
    const pin = ack?.startedAtMs;
    if (ack?.ok === false) return playPrint(ack,true);
    if (!ack?.started || !isStartedAt(pin)) return playPrint({ok:false, reason:"unconfirmed_start", ack},true);
    let result, failed;
    await waitUntil({callTool}, "script/watch", {timeoutSeconds:110,stallSeconds:0,watchWarnings:saved,summary:true},
      {managedScript:true, scriptStartedAt:pin, until:options.until || 305}, (r,f) => { result=r; failed=f; }, payloads);
    if (failed) {
      // Admission failed for the poll alone. The last sample cannot establish current script state.
      if (result.event === "stopped" && result.reason === "transport_busy") {
        if (metrics) try { metrics.append({stop:result.reason}); } catch (e) { console.error(e.message); }
        return playPrint({...result, ok:false, startedAtMs:pin, abortRequested:false}, true);
      }
      const error = result.lastError || result.last?.lastError || result.error;
      const reason = /^Script aborted: (\w+)$/.exec(error)?.[1] ||
        /^RuntimeException: (tool_exhausted|mine_timeout)$/.exec(error)?.[1] ||
        result.reason || result.event || "watch_failed";
      if (metrics) try { metrics.append({stop:reason}); } catch (e) { console.error(e.message); }
      let abortRequested;
      const running = result.running ?? result.last?.running;
      if (ack.pinnedAbort && running !== false && reason !== "script_changed") {
        try {
          const reply = await callTool("script/abort", {startedAtMs:pin}, 5000);
          abortRequested = payloads(reply)[0]?.aborted === true;
        } catch { abortRequested = false; }
      }
      return playPrint({ok:false, startedAtMs:pin, reason, running, abortRequested, error, delta:result.delta ?? result.last?.delta ?? (process.env.NEUROBRIDGE_DELTA?{unknown:true}:undefined), state:result.state ?? result.last?.state}, true);
    }
    if (result.lastResultTruncated) {
      const full = await callTool("script/status", {fullResult:true}, undefined, pin);
      if (full.error || full.result?.isError) return show(full, false, playPrint);
      [result] = payloads(full);
    }
    let report;
    try { report=JSON.parse(result.lastResult); } catch { /* Unverified response. */ }
    if (result.startedAtMs!==pin || result.running!==false || result.lastError || result.lastResultTruncated ||
        typeof report?.ok!=="boolean") return playPrint({ok:false,startedAtMs:pin,reason:result.reason||"unverified_result"},true);
    if (metrics) try { metrics.append({stop:report.reason}); } catch (e) { console.error(e.message); }
    return playPrint({...report,delta:result.delta ?? report.delta,state:result.state,startedAtMs:pin}, !report.ok);
  }
  if (cmd === "status") return show(await callTool("status", parseToolArgs(rest)));
  if (cmd === "state") {
    const args = {};
    const items = [];
    for (const part of rest) {
      if (part === "all") {
        args.allSlots = true;
      } else if (part.includes("=")) {
        const kv = parseKvArgs([part]);
        if (Object.hasOwn(kv, "all") || Object.hasOwn(kv, "allSlots")) {
          args.allSlots = Boolean(kv.all ?? kv.allSlots);
        }
        if (Object.hasOwn(kv, "items")) {
          const val = kv.items;
          if (typeof val === "string") {
            const trimmed = val.trim();
            items.push(...(trimmed.startsWith("[") ? JSON.parse(trimmed) : trimmed.split(",").map(s => s.trim()).filter(Boolean)));
          }
        }
      } else {
        items.push(part);
      }
    }
    if (items.length) args.items = items;
    return show(await callTool("player/state", args));
  }
  if (cmd === "health") return show(await callTool("health", parseToolArgs(rest)));
  if (cmd === "region-save" || cmd === "region-diff") {
    const {regionCommand} = require("./region.cjs");
    return print(await regionCommand(cmd === "region-save",rest,async (code) => {
      const result = await callTool("script/eval",{code});
      if (result.error || result.result?.isError) throw new Error(JSON.stringify(result.error ?? payloads(result)));
      return payloads(result)[0];
    }));
  }
  if (cmd === "slots") {
    if (rest.length > 1 || (rest.length === 1 && rest[0] !== "all")) throw Error("Use slots or slots all");
    const includeAll = rest[0] === "all";
    if (schemas.legacy()) {
      const legacyRes = await callTool("script/eval", { code: legacySlotsScript(includeAll) });
      return show(projectSlotsReply(legacyRes, includeAll, includeAll));
    }
    const stateRes = await callTool("player/state", { allSlots: true });
    if (isUnknownPlayerStateReply(stateRes)) {
      const legacyRes = await callTool("script/eval", { code: legacySlotsScript(includeAll) });
      return show(projectSlotsReply(legacyRes, includeAll, includeAll));
    }
    return show(projectSlotsReply(stateRes, includeAll, false));
  }
  if (cmd === "entities" || cmd === "stock") {
    const n=Number(rest[0] ?? 12);
    if (!Number.isSafeInteger(n) || n<1 || n>(cmd==="entities"?64:2147483647))
      throw Error("Invalid radius or build id");
    if (cmd==="stock" && !rest.length) throw Error("Expected build id");
    const code = cmd==="entities" ? `JSON.stringify({entities:mc.world.getNearbyEntities(${n})})` :
      `JSON.stringify(mc.build.progress(${n}))`;
    return show(await callTool("script/eval",{code}));
  }
  if (cmd === "snap") return show(await callTool("world/snapshot"));
  if (cmd === "combat") {
    const sub = rest[0];
    if (sub === "on" || sub === "off" || sub === "advisory") {
      return show(await callTool("combat", { mode: sub }));
    }
    return show(await callTool("combat/status",sub==="trace"?{trace:true}:{}));
  }
  if (cmd === "bstatus") return show(await callTool("baritone/status",parseToolArgs(rest)));
  if (cmd === "bstop") return show(await callTool("baritone/control", { action: "stop" }));
  if (cmd === "bpause") return show(await callTool("baritone/control", { action: "pause" }));
  if (cmd === "bresume") return show(await callTool("baritone/control", { action: "resume" }));
  if (cmd === "bwatch") {
    if (rest.length > 1) throw new Error("Usage: bwatch [timeoutSeconds]");
    const timeoutSeconds = rest.length ? parseFiniteNumber(rest[0], "timeoutSeconds") : 60;
    return show(await callTool("baritone/watch", { timeoutSeconds }));
  }
  if (cmd === "bcmd") {
    return show(await callTool("baritone/command", { command: rest.join(" ") }));
  }
  if (cmd === "goto") {
    if (rest.length < 3 || rest.length > 6) {
      throw new Error("Usage: goto <x> <y> <z> [radius] [timeoutSeconds] [stallSeconds]");
    }
    const [xRaw, yRaw, zRaw, rRaw, tRaw, sRaw] = rest;
    const args = {
      x: parseExactInt(xRaw, "x"),
      y: parseExactInt(yRaw, "y"),
      z: parseExactInt(zRaw, "z"),
    };
    if (rRaw !== undefined) args.radius = parseExactInt(rRaw, "radius", 0, 2147483647);
    if (tRaw !== undefined) {
      const timeoutSeconds = parseFiniteNumber(tRaw, "timeoutSeconds");
      if (timeoutSeconds < 1 || timeoutSeconds > 600) {
        throw new Error("timeoutSeconds must be between 1 and 600");
      }
      args.timeoutSeconds = timeoutSeconds;
    }
    if (sRaw !== undefined) {
      const stallSeconds = parseFiniteNumber(sRaw, "stallSeconds");
      if (stallSeconds < 0) {
        throw new Error("stallSeconds must be 0 or greater");
      }
      args.stallSeconds = stallSeconds;
    }
    return show(await callTool("baritone/goto", args));
  }
  if (cmd === "craft") {
    let item, count = 1, details = false;
    const positional = [];
    for (const part of rest) {
      if (part === "--details") {
        details = true;
      } else if (part.includes("=")) {
        const kv = parseKvArgs([part]);
        if (Object.hasOwn(kv, "item")) item = String(kv.item);
        if (Object.hasOwn(kv, "count")) count = Number(kv.count);
        if (Object.hasOwn(kv, "details")) details = Boolean(kv.details);
      } else {
        positional.push(part);
      }
    }
    if (!item && positional.length > 0) item = positional[0];
    if (positional.length > 1) count = Number(positional[1]);
    if (!item || !Number.isInteger(count) || count < 1 || count > 2304) {
      throw new Error("Usage: craft <item> [targetCount=1] [--details]");
    }
    const args = { item, count };
    if (details) args.details = true;
    return show(await callTool("inv/craft", args));
  }
  if (cmd === "place") {
    const [item, radius = "3"] = rest;
    const args = { radius: parseInt(radius, 10) };
    if (item && item !== "-") args.item = item;
    return show(await callTool("player/placeNear", args));
  }
  if (cmd === "eat") {
    const args = {};
    if (rest[0]) args.item = rest[0];
    return show(await callTool("player/eat", args));
  }
  if (cmd === "sleep") {
    const [radius = "32", walk = "true"] = rest;
    return show(await callTool("player/sleep", { radius: parseInt(radius, 10), walk: walk !== "false" }));
  }
  if (cmd === "fload") {
    const [input, count = "1", fuel, fuelCount] = rest;
    const args = { input, count: parseInt(count, 10) };
    if (fuel) args.fuel = fuel;
    if (fuelCount !== undefined) args.fuelCount = Number(fuelCount);
    return show(await callTool("inv/furnaceLoad", args));
  }
  if (cmd === "ftake") return show(await callTool("inv/furnaceTake"));
  if (cmd === "fstat") return show(await callTool("inv/furnaceStatus"));
  if (cmd === "canInteract") {
    const [x, y, z] = rest;
    return show(await callTool("player/canInteract", { x: parseInt(x, 10), y: parseInt(y, 10), z: parseInt(z, 10) }));
  }
  if (cmd === "look") return show(await callTool("player/lookForward"));

  if (cmd === "inspect") {
    let args;
    if (rest.length === 1 && rest[0].trim().startsWith("{") || (rest[0] === "--file" && rest.length === 2)) {
      args = parseToolArgs(rest);
    } else {
      const normalized = rest.map((part) => (part === "--summary" ? "summary=true" : part));
      args = parseToolArgs(normalized);
    }
    validateInspectArgs(args);
    return show(await callTool("storage", { ...args, action: "inspect" }));
  }
  if (cmd === "take") {
    let args;
    if (rest.length === 1 && rest[0].trim().startsWith("{") || (rest[0] === "--file" && rest.length === 2)) {
      args = parseToolArgs(rest);
    } else {
      const items = Object.create(null);
      args = Object.create(null);
      for (const part of rest) {
        const idx = part.indexOf("=");
        if (idx <= 0) throw new Error(`Expected key=value argument, got: ${part}`);
        const k = part.slice(0, idx);
        const raw = part.slice(idx + 1);
        if (k === "scanId" || k === "runId") {
          args[k] = raw.trim();
        } else if (k === "timeout" || k === "seconds") {
          args[k] = parseScalar(raw);
        } else {
          const v = parseScalar(raw);
          if (!Number.isInteger(v) || v < 1 || v > 2304) {
            throw new Error(`Expected integer count 1..2304 for ${k}`);
          }
          items[k] = v;
        }
      }
      args.items = items;
    }
    validateTakeArgs(args);
    return show(await callTool("storage", { ...args, action: "take" }));
  }
  if (cmd === "find" && rest[0] === "--best") {
    if (rest.length < 2 || rest.length > 33) throw new Error("Expected 1–32 item IDs");
    return show(await callTool("storage",{action:"find",items:rest.slice(1),limit:1,compact:true}));
  }
  if (cmd === "find") {
    const hasLimit = rest[0] === "--limit";
    const items = hasLimit ? rest.slice(2) : rest;
    const limit = hasLimit ? Number(rest[1]) : undefined;
    if (!items.length || items.length > 32 || (hasLimit && (!Number.isInteger(limit) || limit < 1 || limit > 5))) {
      throw new Error("Usage: find [--limit 1-5] <item> [item ...] (up to 32 IDs)");
    }
    return show(await callTool("storage", { action: "find", items, limit }));
  }

  if (cmd === "call") {
    const [tool, ...argParts] = rest;
    if (!tool) throw new Error("Expected an MCP tool name");
    const args = parseToolArgs(argParts);
    if (args === null || typeof args !== "object" || Array.isArray(args)) throw new Error("Expected an argument object");
    checkScriptPin(tool, options.scriptStartedAt);
    const callPrint = writer({ ...options, stripSystem: systemStripContext(tool, args) });
    if (options.until) {
      const request = cursors?.prepare(tool, args, options.scriptStartedAt) ?? args;
      return waitUntil({ callTool }, tool, request, options, callPrint, payloads);
    }
    return show(await callTool(tool, args, undefined, options.scriptStartedAt), isFishWatch(tool, args), callPrint);
  }

  if (cmd === "lib") {
    const [action, ...parts] = rest;
    if (!action) throw new Error("Expected list, info, source, save, patch, rollback, run, runAsync, places or region");
    const name = ["list", "places"].includes(action) ? undefined : parts.shift();
    let data;
    if (action === "save" && parts[0]?.endsWith(".js")) {
      const file = parts.shift();
      data = parseToolArgs(parts);
      data.code = fs.readFileSync(file, "utf8").replace(/^\uFEFF/, "");
    } else if (action === "region" && parts.length === 6) {
      data = { box: parts.map(parseScalar) };
    } else data = parseToolArgs(parts);
    return show(await callTool("script/library", { action, name, data }));
  }

  if (cmd === "eval") {
    const file = resolveScriptPath(rest[0]);
    const code = fs.readFileSync(file, "utf8");
    return show(await callTool("script/eval", { code }));
  }

  if (cmd === "run" || cmd === "run-async") {
    const [fileOrName, ...argParts] = rest;
    const params = parseToolArgs(argParts);
    const bundled = /^@(?:mine|deposit|region)$/.test(fileOrName);
    if (!bundled && /^@[a-z][a-z0-9_-]*$/.test(fileOrName)) {
      const data = { args: params };
      if (cmd === "run" && process.env.NEUROBRIDGE_DELTA && !schemas.legacy()) {
        data.delta = options.full ? "full" : process.env.NEUROBRIDGE_DELTA;
      }
      const runPrint = cmd === "run-async" ? writer({ ...options, stripSystem: "scriptAsync" }) : print;
      return show(await callTool("script/library", {
        action: cmd === "run-async" ? "runAsync" : "run", name: fileOrName.slice(1), data
      }), false, runPrint);
    }
    const args = JSON.stringify(params);
    const code = bundled
      ? `@nb/${fileOrName.slice(1)} ${args}`
      : `var ARGS = ${args};\n` + fs.readFileSync(resolveScriptPath(fileOrName), "utf8");
    const tool = cmd === "run-async" ? "script/evalAsync" : "script/eval";
    return show(await callTool(tool, { code }));
  }

  if (cmd === "eval-str") {
    return show(await callTool("script/eval", { code: rest.join(" ") }));
  }

  if (cmd === "shot") {
    const [outPath, ...parts] = rest;
    if (!outPath) throw new Error(SHOT_USAGE);
    const args = screenshotArgs(parts);
    const res = await callTool("gui/screenshot", args);
    if (res.error || res.result?.isError) {
      return print(res, true);
    }
    let saved;
    for (const item of payloads(res)) {
      if ((item?.type === "image" && item.data) || item?.base64) {
        fs.mkdirSync(path.dirname(outPath), { recursive: true });
        fs.writeFileSync(outPath, Buffer.from(item.base64 || item.data, "base64"));
        saved = { saved: outPath, width: item.width, height: item.height, sourceWidth: item.sourceWidth, sourceHeight: item.sourceHeight, scale: item.scale };
      } else {
        print(item);
      }
    }
    if (!saved) return print(res, true);
    print(saved);
    return;
  }

  throw new Error(`Unknown command: ${cmd}`);
}

const client = new McpClient();
main(client).catch((error) => {
  console.error(JSON.stringify({ error: error.message, ...error.order }));
  process.exitCode = 1;
}).finally(() => client.close());
