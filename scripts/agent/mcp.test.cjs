const assert = require("node:assert/strict");
const { execFile } = require("node:child_process");
const { once } = require("node:events");
const net = require("node:net");
const fs = require("node:fs");
const path = require("node:path");
const test = require("node:test");

const CLI = path.join(__dirname, "mcp.cjs");
const RUN_ID = "9b3514c1-8c43-42ce-a54c-3a93d6022f86";
const WARNING_CURSOR = "123f4567-e89b-12d3-a456-426614174000:0";
const WATCH_BUSY = { ok: false, reason: "transport_busy", detail: "Too many active MCP operations" };

async function withMock(respond, use) {
  const calls = [];
  let connections = 0;
  let initialized = 0;
  const server = net.createServer((socket) => {
    connections++;
    socket.setEncoding("utf8");
    socket.on("error", () => {});
    let buffer = "";
    socket.on("data", (chunk) => {
      buffer += chunk;
      const lines = buffer.split("\n");
      buffer = lines.pop();
      for (const line of lines) {
        const { id, method, params } = JSON.parse(line);
        const send = (payload) => socket.write(JSON.stringify({ jsonrpc: "2.0", id, ...payload }) + "\n");
        if (method === "initialize") {
          initialized++;
          send({ result: { protocolVersion: "2024-11-05" } });
        } else if (method === "tools/list") {
          send({ result: { tools: [{ name: "script/watch",inputSchema:{type:"object"} }] } });
        } else {
          calls.push(params);
          const reply = respond(params, calls.length);
          if (reply === "disconnect") {
            socket.destroy();
          } else if (reply === "delayed_take") {
            socket.write(JSON.stringify({jsonrpc:"2.0", id:id - 1, result:{content:[]}}) + "\n");
            const result = {ok:true, runId:params.arguments.runId, taken:{bread:2}};
            setTimeout(() => send({result:{content:[{type:"text", text:JSON.stringify(result)}]}}), 60);
          } else if (reply === "stall") {
            continue;
          } else if (reply === "rpc_error") {
            send({ error: { code: -32603, message: "mock failure" } });
          } else if (reply === "transport_busy") {
            send({ result: { isError: true, content: [{ type: "text", text: JSON.stringify(WATCH_BUSY) }] } });
          } else {
            send({ result: { content: [{ type: "text", text: JSON.stringify(reply) }] } });
          }
        }
      }
    });
  });
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  try {
    const env = { ...process.env, NEUROBRIDGE_HOST: "127.0.0.1", NEUROBRIDGE_PORT: server.address().port };
    const execute = async (args, stdin = "") => {
      const callStart = calls.length;
      const priorConnections = connections;
      const priorInitialized = initialized;
      const result = await new Promise((resolve) => {
        const child = execFile(process.execPath, [CLI, ...args], { env, timeout: 8000 }, (error, stdout, stderr) => {
          resolve({ code: error ? error.code : 0, stdout, stderr });
        });
        child.stdin.on("error", () => {});
        child.stdin.end(stdin);
      });
      return { ...result, connections: connections - priorConnections, initialized: initialized - priorInitialized,
        calls: calls.slice(callStart) };
    };
    return await use(execute);
  } finally {
    server.close();
    await once(server, "close");
  }
}

function invoke(args, respond, stdin) {
  return withMock(respond, (execute) => execute(args, stdin));
}

function script(event, startedAtMs = 42, telemetry = { warningCursor: WARNING_CURSOR }) {
  return { event, startedAtMs, running: event === "timeout", telemetry };
}

function smelt(event, stage = "COLLECT", counts = [2, 2, 0, 0]) {
  const [withdrawn, loaded, collected, deposited] = counts;
  return { event, runId: RUN_ID, stage, target: 2, withdrawn, loaded, collected, deposited };
}

function fish(event, runId = RUN_ID) {
  return { event, result: { ok: true, runId, running: event === "wait_timeout" } };
}

test("compact JSON, nested fields and explicit chat cursor", async () => {
  const cursor = "123f4567-e89b-12d3-a456-426614174000:8";
  const result = await invoke(["status", "chatAfterId=" + cursor, "--fields", "chat.newCount,missing,foo"], () => ({
    chat: { newCount: 1 }, foo: false, extra: [1, 2, 3],
  }));
  assert.equal(result.code, 0, result.stderr);
  assert.equal(result.stdout, '{"chat.newCount":1,"foo":false}\n');
  assert.deepEqual(result.calls, [{ name: "status", arguments: { chatAfterId: cursor } }]);
});

test("pretty list and suppression of successful output", async () => {
  const pretty = await invoke(["--pretty", "list"]);
  assert.equal(pretty.code, 0, pretty.stderr);
  assert.deepEqual(JSON.parse(pretty.stdout), [{ name: "script/watch" }]);
  assert.match(pretty.stdout, /\n    "name"/);
  const quiet = await invoke(["health", "--quiet"], () => ({ version: "3.1" }));
  assert.equal(quiet.code, 0, quiet.stderr);
  assert.equal(quiet.stdout, "");
});

test("quiet and fields preserve actionable errors", async () => {
  const result = await invoke(["call", "health", "--quiet", "--fields", "version"], () => ({
    ok: false, reason: "no_world", detail: "No world loaded",
  }));
  assert.equal(result.code, 1, result.stderr);
  assert.equal(JSON.parse(result.stdout).detail, "No world loaded");
});

test("script watch forwards cursors using a single connection and prints only the final reply", async () => {
  const result = await invoke(["--until", "5", "call", "script/watch", "timeoutSeconds=0.2"], (_, index) =>
    script(index === 1 ? "timeout" : "script_finished"));
  assert.equal(result.code, 0, result.stderr);
  assert.equal(result.connections, 1);
  assert.equal(result.initialized, 1);
  assert.equal(result.calls.length, 2);
  assert.equal(result.calls[0].arguments.compactTelemetry, true);
  assert.equal(result.calls[0].arguments.watchDamage, true);
  assert.equal(result.calls[1].arguments.warningAfter, WARNING_CURSOR);
  assert.equal(JSON.parse(result.stdout).event, "script_finished");
});

test("script watch stops on a replaced run and preserves final diagnostics", async () => {
  const result = await invoke(["--until", "5", "call", "script/watch", "timeoutSeconds=0.2"], (_, index) =>
    script("timeout", index));
  assert.equal(result.code, 1, result.stderr);
  assert.equal(result.calls.length, 2);
  assert.equal(JSON.parse(result.stdout).reason, "script_changed");
});

test("script watch detects warnings between requests and stops on reactive events", async () => {
  const result = await invoke(["--until", "5", "call", "script/watch"], (_, index) => script("timeout", 42, index === 1
    ? { warningCursor: WARNING_CURSOR }
    : { warningCursor: WARNING_CURSOR.slice(0, -1) + "1", latestWarning: "movement blocked" }));
  assert.equal(result.code, 1, result.stderr);
  assert.equal(result.calls.length, 2);
  assert.equal(JSON.parse(result.stdout).reason, "baritone_warning");
  const damage = await invoke(["--until", "2", "call", "script/watch"], () => script("damage_taken"));
  assert.equal(damage.code, 1, damage.stderr);
  assert.equal(damage.calls.length, 1);
  assert.equal(JSON.parse(damage.stdout).event, "damage_taken");
});

test("fish watch follows exactly one run", async () => {
  const result = await invoke(["--until", "4", "call", "player/fish", "action=watch", "runId=" + RUN_ID], (_, index) =>
    fish(index === 1 ? "wait_timeout" : "finished"));
  assert.equal(result.code, 0, result.stderr);
  assert.deepEqual(result.calls.map((call) => call.arguments.runId), [RUN_ID, RUN_ID]);
  assert.equal(JSON.parse(result.stdout).event, "finished");
  const changed = await invoke(["--until", "4", "call", "player/fish/watch", "runId=" + RUN_ID], () =>
    fish("wait_timeout", "abc"));
  assert.equal(changed.code, 1, changed.stderr);
  assert.equal(changed.calls.length, 1);
  assert.equal(JSON.parse(changed.stdout).reason, "run_changed");
});

test("smelt advances verified checkpoints through waiting to completed", async () => {
  const replies = [smelt("ready", "LOAD", [2, 0, 0, 0]), smelt("waiting"), smelt("completed", "DONE", [2, 2, 2, 2])];
  const result = await invoke(["--until", "4", "call", "procedure/smeltIron", "action=advance", "runId=" + RUN_ID],
    (_, index) => replies[index - 1]);
  assert.equal(result.code, 0, result.stderr);
  assert.equal(result.calls.length, 3);
  assert.equal(result.initialized, 1);
  assert.equal(JSON.parse(result.stdout).deposited, 2);
});

test("smelt stops on possible manual changes, unresolved operations and transport errors", async () => {
  const args = ["--until", "4", "call", "procedure/smeltIron/advance", "runId=" + RUN_ID];
  for (const [response, key, value] of [
    [smelt("blocked"), "event", "blocked"],
    [smelt("needs_check"), "event", "needs_check"],
    [{ ...smelt("ready"), pending: {} }, "reason", "needs_check"],
    ["disconnect", "reason", "unconfirmed_advance"],
    ["rpc_error", "error", { code: -32603, message: "mock failure" }],
  ]) {
    const result = await invoke(args, () => response);
    assert.equal(result.code, 1, result.stderr);
    assert.equal(result.calls.length, 1);
    assert.deepEqual(JSON.parse(result.stdout)[key], value);
  }

  const regressed = await invoke(args, (_, index) =>
    index === 1 ? smelt("waiting") : smelt("ready", "LOAD", [2, 1, 0, 0]));
  assert.equal(regressed.code, 1, regressed.stderr);
  assert.equal(regressed.calls.length, 2);
  assert.equal(JSON.parse(regressed.stdout).reason, "checkpoint_changed");
});

test("deadline bounds polling and a stalled TCP request", async () => {
  const result = await invoke(["--until", "1", "call", "script/watch", "timeoutSeconds=0.2"], () => script("timeout"));
  assert.equal(result.code, 1, result.stderr);
  assert.ok(result.calls.length >= 1 && result.calls.length <= 3);
  assert.equal(JSON.parse(result.stdout).reason, "deadline");
  const stalled = await invoke(["--until", "2", "call", "procedure/smeltIron/advance", "runId=" + RUN_ID], () => "stall");
  assert.equal(stalled.code, 1, stalled.stderr);
  assert.equal(stalled.calls.length, 1);
  assert.equal(JSON.parse(stalled.stdout).reason, "unconfirmed_advance");
});

test("direct and repeated watches reject invalid numbers before connecting", async () => {
  for (const command of [
    ["bwatch", "10abc"], ["bwatch", "601"], ["call", "script/watch", "timeoutSeconds=0.1"],
    ["--until", "5", "call", "script/watch", "timeoutSeconds=121"],
    ["call", "script/watch", "stallSeconds=null"], ["call", "player/fish", "action=watch", "waitSeconds=1.5"]
  ]) {
    const result = await invoke(command);
    assert.equal(result.code, 1, command.join(" "));
    assert.equal(result.connections, 0, command.join(" "));
    assert.match(JSON.parse(result.stderr).error, /Seconds/);
  }
});

test("unsupported repeat operations and malformed run IDs are rejected before connecting", async () => {
  for (const [tool, ...args] of [["script/eval", "code=1"], ["player/fish/watch", "runId=bad"]]) {
    const result = await invoke(["--until", "3", "call", tool, ...args]);
    assert.equal(result.code, 1);
    assert.equal(result.connections, 0);
    assert.ok(JSON.parse(result.stderr).error);
  }
});
test("an explicitly pinned script must match the first reply", async () => {
  const result = await invoke(["--script-started-at", "41", "--until", "5", "call", "script/watch"], () =>
    script("script_finished"));
  assert.equal(result.code, 1, result.stderr);
  assert.equal(result.calls.length, 1);
  assert.equal(JSON.parse(result.stdout).reason, "script_changed");
});

test("smelt cannot repeat ready without newly verified progress", async () => {
  const result = await invoke(["--until", "4", "call", "procedure/smeltIron/advance", "runId=" + RUN_ID], () =>
    smelt("ready", "LOAD", [2, 0, 0, 0]));
  assert.equal(result.code, 1, result.stderr);
  assert.equal(result.calls.length, 2);
  assert.equal(JSON.parse(result.stdout).reason, "no_verified_progress");
});

test("status preserves the initial string cursor and requests server projection", async () => {
  const result = await invoke(["status", "fields=hp,pos", "since=0"], () => ({ hp: 20, reset: true, rev: "a-1" }));
  assert.deepEqual(result.calls, [{ name: "status", arguments: { fields: "hp,pos", since: "0" } }]);
  assert.equal(JSON.parse(result.stdout).reset, true);
});

test("quiet preserves failed flow cancellation", async () => {
  const result = await invoke(["--quiet", "call", "procedure/flow", "action=cancel", "runId=" + RUN_ID],
    () => ({ cancelRequested: false }));
  assert.equal(result.code, 1);
  assert.deepEqual(JSON.parse(result.stdout), { cancelRequested: false });
});

function ndjson(...values) {
  return values.map((value) => JSON.stringify(value)).join("\n") + "\n";
}

function readNdjson(stdout) {
  return stdout.trim().split("\n").map((line) => JSON.parse(line));
}

test("shot accepts positional, named, JSON and file options and saves the returned bytes", async t => {
  const dir = tempCursorDirectory(t);
  const out = path.join(dir, "shot.png");
  const file = path.join(dir, "args.json");
  const lookAt = [-69.5, 63, 191];
  const base = {maxWidth:480, grid:false, format:"image"};
  const aimed = {...base, lookAt};
  fs.writeFileSync(file, "\uFEFF" + JSON.stringify(aimed));
  for (const [parts, expected] of [
    [[], {maxWidth:640, grid:true, format:"image"}],
    [["480", "false", "image"], base],
    [["width=480", "grid=false"], base],
    [["maxWidth=480", "grid=false", "lookAt=" + JSON.stringify(lookAt)], aimed],
    [["480", "false", "lookAt=" + JSON.stringify(lookAt)], aimed],
    [[JSON.stringify(aimed)], aimed],
    [["--file", file], aimed],
  ]) {
    const result = await invoke(["shot", out, ...parts], () => ({base64:"YWJj"}));
    assert.equal(result.code, 0, result.stderr);
    assert.deepEqual(result.calls, [{name:"gui/screenshot", arguments:expected}]);
    assert.equal(fs.readFileSync(out, "utf8"), "abc");
    fs.unlinkSync(out);
  }
});

test("shot rejects invalid options before connecting or serializing null", async () => {
  for (const parts of [["480px"], ["--width","480"], ["maxWidth=null"], ['{"grid":null}'],
      ["height=1081"], ["lookAt=[1,2,null]"], ["480","true","image","ignored"], ["480","width=400"],
      ["format=png"], ["foo=42"]]) {
    const result = await invoke(["shot", "unused.png", ...parts], () => ({}));
    assert.equal(result.code, 1);
    assert.equal(result.connections, 0);
    assert.match(result.stderr, /shot/);
  }
});

function tempCursorDirectory(t) {
  const directory = fs.mkdtempSync(path.join(__dirname, ".cursors-test-"));
  t.after(() => {
    for (const file of fs.readdirSync(directory)) fs.unlinkSync(path.join(directory, file));
    fs.rmdirSync(directory);
  });
  return directory;
}

test("NDJSON batch processes tools in input order over one initialized TCP connection", async () => {
  const result = await invoke(["batch", "--fields", "called"], ({ name }) => ({ called: name, extra: [1, 2, 3] }),
    ndjson({ id: "health", tool: "health" }, { id: 2, tool: "chat/read", args: { limit: 3 } }));
  assert.equal(result.code, 0, result.stderr);
  assert.equal(result.connections, 1);
  assert.equal(result.initialized, 1);
  assert.deepEqual(result.calls, [{ name: "health", arguments: {} }, { name: "chat/read", arguments: { limit: 3 } }]);
  assert.deepEqual(readNdjson(result.stdout), [
    { line: 1, id: "health", ok: true, result: { called: "health" } },
    { line: 2, id: 2, ok: true, result: { called: "chat/read" } },
  ]);
});

test("NDJSON batch stops after a malformed request, unconfirmed transport or domain error", async () => {
  const health = { tool: "health" };
  const mutation = { tool: "procedure/smeltIron/advance", args: { runId: RUN_ID } };
  const bad = await invoke(["batch"], () => ({}), ndjson(health) + "{break\n" + ndjson(mutation));
  assert.equal(bad.code, 1);
  assert.equal(bad.calls.length, 1);
  assert.equal(readNdjson(bad.stdout)[1].line, 2);
  for (const response of ["disconnect", "rpc_error", { event: "needs_check" }, { ok: false, reason: "busy" }]) {
    const result = await invoke(["batch", "--quiet"], (_, i) => i === 1 ? {} : response,
      ndjson(health, mutation, mutation));
    assert.equal(result.code, 1);
    assert.deepEqual(result.calls.map((call) => call.name), ["health", mutation.tool]);
    assert.deepEqual(readNdjson(result.stdout).map(({ line, ok }) => ({ line, ok })), [{ line: 2, ok: false }]);
  }
});

test("saved chat cursors follow separate preview and history streams and stay on their endpoint", async (t) => {
  const options = ["--cursors", tempCursorDirectory(t)];
  const preview = "123f4567-e89b-12d3-a456-426614174000:12";
  const page = "123f4567-e89b-12d3-a456-426614174000:8";
  const history = "123f4567-e89b-12d3-a456-426614174000:9";
  const ignored = "123f4567-e89b-12d3-a456-426614174000:15";
  const respond = ({ name, arguments: args }) => {
    if (name === "chat/read") return { nextAfterId: args.afterId === ignored ? ignored : args.afterId === page ? history : page };
    return { chat: { latest: { id: preview } } };
  };
  await withMock(respond, async (first) => {
    const a = await first([...options, "status"]);
    assert.equal(a.code, 0, a.stderr);
    assert.equal(a.calls[0].arguments.chatAfterId, undefined);
    const b = await first([...options, "health"]);
    assert.equal(b.calls[0].arguments.chatAfterId, preview);
    const c = await first([...options, "call", "chat/read"]);
    assert.equal(c.calls[0].arguments.afterId, undefined);
    const d = await first([...options, "call", "chat/read", "afterId=" + ignored]);
    assert.equal(d.calls[0].arguments.afterId, ignored);
    const e = await first([...options, "call", "chat/read"]);
    assert.equal(e.calls[0].arguments.afterId, page);
    const f = await first([...options, "call", "chat/read"]);
    assert.equal(f.calls[0].arguments.afterId, history);
    // Keep the first TCP listener active so the OS must allocate a different port.
    await withMock(respond, async (second) => {
      const g = await second([...options, "status"]);
      assert.equal(g.calls[0].arguments.chatAfterId, undefined);
      const h = await second([...options, "call", "chat/read"]);
      assert.equal(h.calls[0].arguments.afterId, undefined);
    });
  });
});

test("warning cursors follow the pinned script and are available across both CLI and batch calls", async (t) => {
  const opts = ["--cursors", tempCursorDirectory(t)];
  const changedWarning = WARNING_CURSOR.slice(0, -1) + "1";
  await withMock((_, index) => {
    if (index === 2) return script("timeout", 43);
    if (index === 4) return script("timeout", 42, { warningCursor: changedWarning, latestWarning: "movement blocked" });
    return script("timeout");
  }, async (execute) => {
    const first = await execute([...opts, "call", "script/status"]);
    assert.equal(first.code, 0, first.stderr);
    assert.equal(first.calls[0].arguments.compactTelemetry, true);
    assert.equal(first.calls[0].arguments.warningAfter, undefined);
    const anotherRun = await execute([...opts, "--script-started-at", "43", "call", "script/status"]);
    assert.equal(anotherRun.code, 0, anotherRun.stderr);
    assert.equal(anotherRun.calls[0].arguments.warningAfter, undefined);
    const batch = await execute([...opts, "batch"], ndjson({ tool: "script/status", scriptStartedAt: 42 }));
    assert.equal(batch.code, 0, batch.stderr);
    assert.equal(batch.calls[0].arguments.warningAfter, WARNING_CURSOR);
    const failed = await execute([...opts, "--script-started-at", "42", "--until", "5", "call", "script/watch"]);
    assert.equal(failed.code, 1, failed.stderr);
    assert.equal(failed.calls.length, 1);
    assert.equal(failed.calls[0].arguments.warningAfter, WARNING_CURSOR);
    assert.equal(JSON.parse(failed.stdout).reason, "baritone_warning");
  });
});

test("region baseline survives separate CLI calls and refuses other sessions or overwrite", async (t) => {
  const file = path.join(tempCursorDirectory(t),"baseline.json");
  const region = [1,2,3,1,2,4];
  const snapshot = {region,session:"test",dimension:"overworld",states:["stone","grass"]};
  const save = ["region-save",file,...region.map(String)];
  const saved = await invoke(save,()=>snapshot);
  assert.equal(saved.code,0,saved.stderr);
  assert.equal(saved.calls[0].arguments.code,"mc.world.regionSnapshot(1,2,3,1,2,4)");
  assert.equal((await invoke(save,()=>({...snapshot,states:["air","air"]}))).code,1);
  const diff = await invoke(["region-diff",file],()=>({...snapshot,states:["stone","dirt"]}));
  assert.deepEqual(JSON.parse(diff.stdout),{ok:true,changed:1,samples:[[[1,2,4],"grass","dirt"]]});
  assert.equal((await invoke(["region-diff",file],()=>({...snapshot,session:"other"}))).code,1);
});

test("best match asks for one compact source per item", async () => {
  const r = await invoke(["find","--best","coal"],()=>({ok:true}));
  assert.deepEqual(r.calls,[{name:"storage",arguments:{action:"find",items:["coal"],limit:1,compact:true}}]);
});

test("brief previews bulky snapshot lists and retains counts, diagnostic entries and server limits", async () => {
  const snapshot = {
    hp: 17,
    blocks: Array.from({ length: 10 }, (_, i) => ({ id: "structure_" + i, pos: { x: i, y: 64, z: 0 } })),
    inventory: Array.from({ length: 12 }, (_, i) => ({ id: "item_" + i, count: i + 1 })),
    truncated: false,
    unloadedChunks: 2,
  };
  snapshot.blocks[8].pending = { previousCount: 3 };
  snapshot.blocks[9].reason = "still_unverified";

  const full = await invoke(["snap","--full"], () => snapshot);
  const brief = await invoke(["snap", "--brief"], () => snapshot);
  assert.equal(brief.code, 0, brief.stderr);
  assert.deepEqual(brief.calls, full.calls);
  assert.deepEqual(JSON.parse(full.stdout), snapshot);
  const out = JSON.parse(brief.stdout);
  assert.deepEqual(out.blocks, [...snapshot.blocks.slice(0, 5), ...snapshot.blocks.slice(-2)]);
  assert.deepEqual(out.inventory, snapshot.inventory.map(x=>[x.id,x.count]));
  assert.equal(out.hp, snapshot.hp);
  assert.equal(out.truncated, false);
  assert.equal(out.unloadedChunks, 2);
  assert.deepEqual(out._brief.omitted, { "/blocks": { entries: 10, shown: 7 } });
  assert.ok(brief.stdout.length < full.stdout.length);
});

test("brief retains original server flags and script diagnostics, and fields can request the complete value", async () => {
  const sample = {
    ...script("script_finished"),
    lastResult: "Preview ".repeat(110),
    lastResultLength: 2200,
    lastResultTruncated: true,
    telemetry: {
      warningCursor: WARNING_CURSOR,
      latestWarning: "Keep exact warning",
      baritoneWarnings: ["obstacle"],
      baritoneRecent: Array.from({ length: 8 }, (_, index) => "old log " + index),
      liveLogs: "...\n" + "Older log. ".repeat(95) + "latest log",
    },
  };
  const brief = await invoke(["--brief", "--pretty", "call", "script/status"], () => sample);
  const out = JSON.parse(brief.stdout);
  assert.equal(out.lastResult, sample.lastResult.slice(0, 512));
  assert.equal(out.lastResultLength, 2200);
  assert.equal(out.lastResultTruncated, true);
  assert.equal(out.telemetry.latestWarning, sample.telemetry.latestWarning);
  assert.equal(out.telemetry.warningCursor, WARNING_CURSOR);
  assert.deepEqual(out.telemetry.baritoneWarnings, ["obstacle"]);
  assert.deepEqual(out.telemetry.baritoneRecent, sample.telemetry.baritoneRecent.slice(-3));
  assert.ok(out.telemetry.liveLogs.startsWith("...\n"));
  assert.ok(out.telemetry.liveLogs.endsWith("latest log"));
  assert.deepEqual(out._brief.omitted["/lastResult"], { chars: sample.lastResult.length, shown: 512 });

  const whole = await invoke(["--brief", "--fields", "lastResult", "call", "script/status"], () => sample);
  assert.deepEqual(JSON.parse(whole.stdout), { lastResult: sample.lastResult });
});

test("brief batch keeps its envelope and failure diagnostics, while reducing large payload fields", async () => {
  const steps = Array.from({ length: 12 }, (_, i) => ({ position: [0, 2, i] }));
  const detail = "Item transfer outcome requires reconciliation. ".repeat(30);
  const result = await invoke(["batch", "--brief"], (_, i) => i === 1 ? { samples: steps, hasMore: true } : {
    ok: false, event: "needs_check", reason: "transfer_conflict", detail,
    pending: { before: 12, after: 13 }, completed: 3, sampled: 12, samples: steps,
  }, ndjson({ id: 1, tool: "world/snapshot" }, { id: 2, tool: "procedure/flow" }, { id: 3, tool: "health" }));
  assert.equal(result.code, 1, result.stderr);
  assert.equal(result.calls.length, 2);
  const [first, second] = readNdjson(result.stdout);
  assert.equal(first.id, 1);
  assert.equal(first.ok, true);
  assert.equal(first.result.samples.length, 5);
  assert.equal(first.result.hasMore, true);
  assert.deepEqual(first.result._brief.omitted["/samples"], { entries: 12, shown: 5 });
  assert.equal(second.id, 2);
  assert.equal(second.ok, false);
  assert.equal(second.result.reason, "transfer_conflict");
  assert.equal(second.result.detail, detail);
  assert.equal(second.result.completed, 3);
  assert.equal(second.result.sampled, 12);
  assert.deepEqual(second.result.pending, { before: 12, after: 13 });
  assert.deepEqual(second.result._brief.omitted["/samples"], { entries: 12, shown: 5 });
});

test("brief protects structured script output and reports omitted catalog schemas", async () => {
  const serialized = JSON.stringify({ moved: 2, pending: true, reason: "uncertain", details: "x".repeat(900) });
  const result = await invoke(["--brief", "call", "script/status"], () => ({ lastResult: serialized }));
  assert.deepEqual(JSON.parse(result.stdout), { lastResult: JSON.parse(serialized) });
  const full = await invoke(["--full","call","script/status"],()=>({lastResult:serialized}));
  assert.deepEqual(JSON.parse(full.stdout),{lastResult:serialized});

  const { briefOutput } = require("./brief.cjs");
  const catalog = [{ name: "test", description: "Test", inputSchema: { type: "object" } }];
  assert.deepEqual(JSON.parse(JSON.stringify(briefOutput(catalog, { catalog: true }))), {
    value: [{ name: "test", description: "Test" }],
    _brief: { omitted: { "/0/inputSchema": true } },
  });
});

test("bundled runs send one short request and never retry with local code", async () => {
  for (const [command, name] of [["run","script/eval"],["run-async","script/evalAsync"]]) {
    const result = await invoke([command, "@mine", "until=2"], () => ({ok:true}));
    assert.equal(result.code, 0, result.stderr);
    assert.deepEqual(result.calls, [{name, arguments:{code:'@nb/mine {"until":2}'}}]);
  }
  const failed = await invoke(["run", "@region"], () => "rpc_error");
  assert.notEqual(failed.code, 0);
  assert.equal(failed.calls.length, 1);
  const local = await invoke(["run", "mine.js"], () => ({ok:true}));
  assert.match(local.calls[0].arguments.code, /^var ARGS = \{\};/);
});

test("saved scripts send parameters, metadata and local files only on explicit save", async () => {
  for (const [argv, request] of [
    [["run","@harvest","n=4","p=$point:base"], {action:"run",name:"harvest",data:{args:{n:4,p:"$point:base"}}}],
    [["run-async","@harvest","n=4","p=$point:base"], {action:"runAsync",name:"harvest",data:{args:{n:4,p:"$point:base"}}}],
    [["lib","runAsync","harvest",'{"version":2,"args":{"n":3}}'],{action:"runAsync",name:"harvest",data:{version:2,args:{n:3}}}],
    [["lib","region","field","-1","2","3","4","5","6"], {action:"region",name:"field",data:{box:[-1,2,3,4,5,6]}}],
    [["lib","list","query=farm"], {action:"list",data:{query:"farm"}}],
    [["lib","patch","farm","base=2","find=abc","replace=def"], {action:"patch",name:"farm",data:{base:2,find:"abc",replace:"def"}}]
  ]) {
    const r = await invoke(argv, () => ({ok:true}));
    assert.equal(r.code,0,r.stderr);
    assert.deepEqual(r.calls,[{name:"script/library",arguments:request}]);
  }
  const file = path.join(__dirname,"mine.js");
  const save = await invoke(["lib","save","farm",file,'{"description":"test","params":{"n":null}}'],()=>({version:1}));
  assert.equal(save.calls[0].arguments.data.code,fs.readFileSync(file,"utf8"));
  assert.equal(save.calls[0].arguments.data.params.n,null);
});

const playAck = {started:true,startedAtMs:42,name:"build"};
test("travel submits one managed job, path details and explicit furnace fuel are opt-in",async()=>{
  const trip=await invoke(["play","travel","home=[24,63,410]","seconds=90"],(_,n)=>n===1?playAck:finished);
  assert.equal(trip.code,0,trip.stderr);
  assert.deepEqual(trip.calls.map(c=>c.name),["script/library","script/watch"]);
  assert.equal(trip.calls[0].arguments.name,"travel");
  assert.deepEqual(trip.calls[0].arguments.data.args.home,[24,63,410]);
  const status=await invoke(["bstatus","path=true"],()=>({active:false}));
  assert.deepEqual(status.calls[0].arguments,{path:true});
  for (const extra of [[],["2"]]) {
    const r=await invoke(["fload","minecraft:raw_iron","10","minecraft:coal",...extra],()=>({ok:true}));
    assert.equal(r.calls[0].arguments.fuelCount,extra.length?2:undefined);
  }
});
const finished = {...script("script_finished"),lastResult:JSON.stringify({ok:true,reason:"verified",matched:145})};

test("route help, managed play and saved @route stay distinct without fallback", async () => {
  const help = await invoke(["help","route"], () => assert.fail());
  assert.equal(help.code, 0, help.stderr);
  assert.equal(help.connections, 0);
  assert.match(help.stdout, /play route .*home=/);
  for (const [command, action] of [
    [["play","route"], "playAsync"],
    [["run-async","@route","--until","5"], "runAsync"],
    [["run","@route"], "run"]
  ]) {
    const result = await invoke([...command,"home=$point:base"], (_, n) =>
      action === "run" ? {ok:true} : n === 1 ? {...playAck,name:"route"} : finished);
    assert.equal(result.code, 0, result.stderr);
    assert.deepEqual(result.calls[0], {name:"script/library",
      arguments:{action,name:"route",data:{args:{home:"$point:base"}}}});
    assert.deepEqual(result.calls.slice(1).map(c => c.name), action === "run" ? [] : ["script/watch"]);
  }
  const failed = await invoke(["play","route","home=[1,64,3]"], () => "rpc_error");
  assert.notEqual(failed.code, 0);
  assert.deepEqual(failed.calls.map(c => c.name), ["script/library"]);
});

test("run discovers the standalone build_box template and forwards its raw source", async () => {
  const result = await invoke(["run","build_box.js","hollow=true","replace=true"], () => ({ok:true}));
  assert.equal(result.code, 0, result.stderr);
  const source = fs.readFileSync(path.join(__dirname,"../../skills/neurobridge-play/scripts/build_box.js"),"utf8");
  assert.deepEqual(result.calls, [{name:"script/eval",
    arguments:{code:'var ARGS = {"hollow":true,"replace":true};\n' + source}}]);
});

test("play starts once and reads a truncated report from the same run",async()=>{
  for (const truncated of [true,false]) {
    const result=await invoke(["play","build","id=5","inventory=true"],(_,n)=>n===1?playAck:
      n===2 && truncated ? {...finished,lastResult:"{",lastResultTruncated:true}:finished);
    assert.equal(result.code,0,result.stderr);
    assert.deepEqual(result.calls[0],{name:"script/library",arguments:{action:"playAsync",name:"build",
      data:{args:{id:5,inventory:true}}}});
    assert.deepEqual(result.calls.slice(1).map(x=>x.name),truncated?["script/watch","script/status"]:["script/watch"]);
    if (truncated) assert.equal(result.calls[2].arguments.fullResult,true);
    assert.equal(JSON.parse(result.stdout).matched,145);
    assert.equal(result.connections,1);
  }
});

test("play rejects changed identity, incomplete reports, interruption and unknown starts without replay",async()=>{
  for(const [reason,steps] of [
    ["script_changed",[playAck,{...finished,startedAtMs:43}]],
    ["script_changed",[playAck,{...finished,lastResultTruncated:true},{...finished,startedAtMs:43}]],
    ["unverified_result",[playAck,{...finished,lastResult:"bad"}]],
    ["manual_input",[playAck,{...script("script_failed"),lastError:"Script aborted: manual_input"}]],
    ["inventory_disabled",[playAck,{...finished,lastResult:'{"ok":false,"reason":"inventory_disabled"}'}]],
    ["unconfirmed_start",[{}]],
    ["transport_error",[playAck,"disconnect"]]
  ]) {
    const r=await invoke(["play","build","id=1","--quiet"],(_,n)=>steps[n-1]);
    assert.equal(r.code,1,r.stderr);
    assert.equal(JSON.parse(r.stdout).reason,reason);
    assert.equal(r.calls.length,steps.length);
  }
});

test("legacy deadline preserves identity without unsupported cancellation",async()=>{
  const r=await invoke(["play","route","home=$point:home","--until","1"],(_,n)=>n===1?playAck:script("timeout"));
  assert.equal(r.code,1);
  const out=JSON.parse(r.stdout);
  assert.equal(out.reason,"deadline");
  assert.equal(Object.hasOwn(out,"startedAtMs"),false);
  assert.equal(out.running,true);
  assert.ok(r.calls.slice(1).every(c=>c.name==="script/watch"));

  const full=await invoke(["--full","play","route","home=$point:home","--until","1"],(_,n)=>n===1?playAck:script("timeout"));
  assert.equal(full.code,1);
  const outFull=JSON.parse(full.stdout);
  assert.equal(outFull.reason,"deadline");
  assert.equal(outFull.startedAtMs,42);
  assert.equal(outFull.running,true);
  assert.ok(full.calls.slice(1).every(c=>c.name==="script/watch"));
});

test("compact/brief CLI hides system startedAtMs while preserving --full, --raw, --fields, batch contracts, and user payloads", async () => {
  const { projectSystemEnvelope } = require("./display.cjs");

  // 1. Success & timeout envelopes for play / run-async / status / watch hide system startedAtMs in compact, keep in --full.
  const userReport = { ok: true, reason: "verified", meta: { startedAtMs: 777, running: true } };
  const okPlay = await invoke(["play", "build", "id=5"], (_, n) =>
    n === 1 ? playAck : { ...script("script_finished"), lastResult: JSON.stringify(userReport) });
  assert.equal(okPlay.code, 0, okPlay.stderr);
  const okOut = JSON.parse(okPlay.stdout);
  assert.equal(Object.hasOwn(okOut, "startedAtMs"), false);
  assert.deepEqual(okOut.meta, { startedAtMs: 777, running: true });

  const okFull = await invoke(["--full", "play", "build", "id=5"], (_, n) =>
    n === 1 ? playAck : { ...script("script_finished"), lastResult: JSON.stringify(userReport) });
  assert.equal(JSON.parse(okFull.stdout).startedAtMs, 42);

  // Timeout with pinnedAbort keeps running, reason, abortRequested visible while hiding startedAtMs.
  const timedOut = await invoke(["play", "route", "home=[1,64,3]", "--until", "1"], (p, n) =>
    n === 1 ? { ...playAck, pinnedAbort: true } : p.name === "script/abort" ? { aborted: true } : script("timeout"));
  assert.equal(timedOut.code, 1);
  const timedOutJson = JSON.parse(timedOut.stdout);
  assert.equal(Object.hasOwn(timedOutJson, "startedAtMs"), false);
  assert.equal(timedOutJson.reason, "deadline");
  assert.equal(timedOutJson.running, true);
  assert.equal(timedOutJson.abortRequested, true);
  assert.deepEqual(timedOut.calls.at(-1), { name: "script/abort", arguments: { startedAtMs: 42 } });

  // run-async without --until hides ack.startedAtMs in compact, exposes in --full.
  const asyncCompact = await invoke(["run-async", "@field_scan"], () => ({ ...playAck, name: "field_scan", version: 1 }));
  assert.equal(asyncCompact.code, 0, asyncCompact.stderr);
  const asyncOut = JSON.parse(asyncCompact.stdout);
  assert.equal(asyncOut.started, true);
  assert.equal(Object.hasOwn(asyncOut, "startedAtMs"), false);
  const asyncFull = await invoke(["--full", "run-async", "@field_scan"], () => ({ ...playAck, name: "field_scan", version: 1 }));
  assert.equal(JSON.parse(asyncFull.stdout).startedAtMs, 42);

  // call script/status hides system startedAtMs in compact, keeps user startedAtMs in lastResult, and allows --fields / --full.
  const statusPayload = {
    running: true,
    startedAtMs: 42,
    lastResult: JSON.stringify({ ok: true, startedAtMs: 999, running: false }),
    lastError: "",
  };
  const statusCompact = await invoke(["call", "script/status"], () => statusPayload);
  const statusOut = JSON.parse(statusCompact.stdout);
  assert.equal(Object.hasOwn(statusOut, "startedAtMs"), false);
  assert.equal(statusOut.running, true);
  assert.deepEqual(statusOut.lastResult, { ok: true, startedAtMs: 999, running: false });

  const statusField = await invoke(["call", "script/status", "--fields", "startedAtMs,running"], () => statusPayload);
  assert.deepEqual(JSON.parse(statusField.stdout), { startedAtMs: 42, running: true });

  const statusFull = await invoke(["call", "script/status", "--full"], () => statusPayload);
  assert.equal(JSON.parse(statusFull.stdout).startedAtMs, 42);

  // wait stopped and script_changed envelopes hide last.startedAtMs in compact, keep in --full.
  const waitStopped = await invoke(["--until", "1", "call", "script/watch"], () => script("timeout"));
  assert.equal(waitStopped.code, 1);
  const waitOut = JSON.parse(waitStopped.stdout);
  assert.equal(waitOut.event, "stopped");
  assert.equal(waitOut.reason, "deadline");
  assert.equal(Object.hasOwn(waitOut.last, "startedAtMs"), false);

  const changed = await invoke(["--script-started-at", "42", "call", "script/status"], () => ({ ...statusPayload, startedAtMs: 43 }));
  assert.equal(changed.code, 1);
  const changedOut = JSON.parse(changed.stdout);
  assert.equal(changedOut.reason, "script_changed");
  assert.equal(Object.hasOwn(changedOut.last, "startedAtMs"), false);

  // engine_busy envelope hides running.startedAtMs in compact, preserves in --full.
  const busyReply = {
    ok: false,
    reason: "engine_busy",
    running: { source: "library", script: "mine", startedAtMs: 42, elapsedMs: 500 },
    hint: "Wait for it to finish, or call script/abort and retry with a fresh look at the world.",
  };
  const busyRes = await invoke(["status"], () => busyReply);
  assert.equal(busyRes.code, 1);
  const busyOut = JSON.parse(busyRes.stdout);
  assert.equal(busyOut.reason, "engine_busy");
  assert.equal(Object.hasOwn(busyOut.running, "startedAtMs"), false);
  assert.equal(busyOut.running.source, "library");
  const busyFull = await invoke(["--full", "status"], () => busyReply);
  assert.equal(JSON.parse(busyFull.stdout).running.startedAtMs, 42);

  // User-owned payloads (eval, run @custom, script/eval) with startedAtMs + running are never stripped.
  const userObj = { ok: true, running: true, startedAtMs: 555 };
  const userEval = await invoke(["eval-str", "1"], () => userObj);
  assert.deepEqual(JSON.parse(userEval.stdout), userObj);
  const userRun = await invoke(["run", "@custom_script"], () => userObj);
  assert.deepEqual(JSON.parse(userRun.stdout), userObj);

  // Shared objects passed into projectSystemEnvelope are not mutated.
  const shared = { running: true, startedAtMs: 42, nested: { startedAtMs: 99 } };
  const projected = projectSystemEnvelope(shared, { stripSystem: "scriptObserver" });
  assert.equal(shared.startedAtMs, 42);
  assert.equal(Object.hasOwn(projected, "startedAtMs"), false);
  assert.equal(projected.nested.startedAtMs, 99);

  // batch preserves line/id/ok/completed machine envelope and hides system startedAtMs only on system tools.
  const batchRes = await invoke(["batch"], (params) => {
    if (params.name === "script/status") return statusPayload;
    if (params.name === "script/eval") return userObj;
    return { ok: true };
  }, ndjson(
    { id: "st", tool: "script/status" },
    { id: "ev", tool: "script/eval", args: { code: "1" } },
  ));
  assert.equal(batchRes.code, 0, batchRes.stderr);
  const batchLines = readNdjson(batchRes.stdout);
  assert.equal(batchLines.length, 2);
  assert.equal(batchLines[0].id, "st");
  assert.equal(batchLines[0].ok, true);
  assert.equal(Object.hasOwn(batchLines[0].result, "startedAtMs"), false);
  assert.deepEqual(batchLines[0].result.lastResult, { ok: true, startedAtMs: 999, running: false });
  assert.equal(batchLines[1].id, "ev");
  assert.deepEqual(batchLines[1].result, userObj);
});

test("wait sends one compound condition to flow and keeps stop evidence",async()=>{
  const goal={anyOf:[{items:{iron_ingot:3}},{event:"stuck",seconds:8}]};
  const r=await invoke(["wait",JSON.stringify({...goal,timeout:80})],()=>({ok:false,reason:"stuck",events:["stuck"]}));
  assert.deepEqual(r.calls,[{name:"procedure/flow",arguments:{action:"wait",goal,timeout:80}}]);
  assert.equal(r.code,1);
  assert.deepEqual(JSON.parse(r.stdout).events,["stuck"]);
});

test("observe partitions projections, handles resets and never advances on partial data",async t=>{
  const dir=tempCursorDirectory(t);
  const replies=[{reset:true,rev:"deadbeef-1",hp:20},{rev:"deadbeef-2",truncated:true},
    {reset:true,rev:"abcdef01-1",hp:18},{rev:"abcdef01-1"},{reset:true,rev:"abcdef01-2",hp:18}];
  await withMock((_,n)=>replies[n-1],async execute=>{
    const expected=["0","deadbeef-1","deadbeef-1","abcdef01-1","0"];
    for(let i=0;i<expected.length;i++){
      const r=await execute(["--cursors",dir,"observe",i===4?"hp":i%2?"hp,pos":"pos,hp"]);
      assert.equal(r.code,i===1?1:0,r.stderr);
      assert.deepEqual(r.calls[0].arguments,{fields:i===4?"hp":"hp,pos",since:expected[i]});
      if (i!==1) assert.deepEqual(JSON.parse(r.stdout),replies[i]);
    }
  });
});

test("sequence sends one Flow request and preserves UUID after a lost reply",async()=>{
  const args=["play","sequence",JSON.stringify({runId:RUN_ID,steps:[{op:"gather",item:"coal",gain:2}]})];
  const result=await invoke(args,()=> "disconnect");
  assert.equal(result.calls.length,1);
  assert.equal(result.calls[0].name,"procedure/flow");
  assert.equal(result.calls[0].arguments.runId,RUN_ID);
  assert.match(result.stderr,new RegExp(RUN_ID));
  assert.equal(result.code,1);
});

test("metrics separate UTF-8 reply bytes, repeats, stages and manually marked counter deltas",async t=>{
  const log=path.join(tempCursorDirectory(t),"run.jsonl");
  const reply={ok:false,reason:"stuck",detail:"\u0414\u043e\u043c"};
  const bytes=Buffer.byteLength(JSON.stringify({jsonrpc:"2.0",id:2,result:{content:[
    {type:"text",text:JSON.stringify(reply)}]}})+"\n");
  await withMock(()=>reply,async execute=>{
    const run=(...args)=>execute(["--metrics",log,"--stage","build",...args]);
    assert.equal((await run("mark","tokens=50","modelCalls=2")).connections,0);
    for(let i=0;i<2;i++) assert.equal((await run("health")).code,1);
    await run("mark","tokens=73","modelCalls=3");
    await execute(["--metrics",log,"--stage","farm","health"]);
    const r=await run("stats");
    assert.equal(r.connections,0);
    const [build,farm]=JSON.parse(r.stdout);
    assert.equal(build.calls,2); assert.equal(build.repeats,1); assert.equal(build.bytes,2*bytes);
    assert.equal(build.tokens,23); assert.equal(build.modelCalls,1); assert.ok(build.ms>=0);
    assert.equal(build.stops.stuck,2); assert.equal(farm.bytes,bytes);
    assert.equal(farm.repeats,0); assert.equal(farm.tokens,undefined);
    assert.ok(!fs.readFileSync(log,"utf8").includes(reply.detail));
  });
});

test("compact entity distances leave script values, boundaries and full output intact",()=>{
  const {display}=require("./display.cjs");
  const input={distance:0.123456,entities:[{id:7,type:"minecraft:boat",distance:Math.fround(0.45)},
    {id:"minecraft:zombie",distance:3.9999},{id:"minecraft:bee",distance:0.0001}]};
  const out=display(input,{});
  assert.deepEqual(out.entities.map(e=>e.distance),[0.45,3.9999,0.0001]);
  assert.equal(out.distance,input.distance);
  for (const flags of [{raw:true},{full:true}]) assert.equal(display(input,flags).entities[0].distance,Math.fround(0.45));
});

test("compact slots retain all indices, empty slots, counts, disabled state and extra details",async()=>{
  const widgets=Array.from({length:63},(_,slot)=>({slot,id:slot<22?"minecraft:andesite":"minecraft:air",
    count:slot<22?6:0,active:slot!==62,x:91,y:62,width:16,height:16,guiX:91,guiY:62,pxX:273,pxY:186,pxWidth:48,pxHeight:48}));
  widgets[20].customName="keep me";
  const data={menuId:4,widgets,pos:{x:-0.001,y:66.23456,z:9.9999}};
  for (const flags of [[],["--brief"]]) {
    const reply=await invoke(["call","gui",...flags],()=>data);
    const out=JSON.parse(reply.stdout);
    assert.deepEqual(out.pos,{x:-0.001,y:66.23,z:9.9999});
    assert.equal(out.widgets.length,63);
    assert.deepEqual(out.widgets[20],[20,"andesite",6,{customName:"keep me"}]);
    assert.deepEqual(out.widgets[62],[62,"air",0,{active:false}]);
    assert.ok(reply.stdout.length < JSON.stringify(data).length*0.25);
  }
  for(const flags of [["--full"],["--full","--fields","widgets"]]){
    const reply=await invoke(["call","gui",...flags],()=>data);
    assert.deepEqual(JSON.parse(reply.stdout).widgets,widgets);
  }
});

test("saved async run waits on a single pinned long watch and rejects substitution",async()=>{
  for (const pin of [42,43]) {
    const r=await invoke(["run-async","@field_scan","--until","140"],(_,n)=>n===1?
      {...playAck,name:"field_scan",version:1}:{...finished,startedAtMs:pin});
    assert.deepEqual(r.calls.map(c=>c.name),["script/library","script/watch"]);
    assert.equal(r.calls[0].arguments.action,"runAsync");
    assert.equal(r.calls[1].arguments.timeoutSeconds,110);
    assert.equal(r.calls[1].arguments.watchDamage,true);
    assert.equal(r.code,pin===42?0:1);
    assert.equal(JSON.parse(r.stdout).reason,pin===42?"verified":"script_changed");
  }
});

test("start reads one catalog on one connection and stops on a busy client",async()=>{
  for(const busy of [false,true]){
    const target={engine:"graaljs",contract:1};
    const runtime={version:"23.1.13",mode:"restricted",available:true,dualValidation:true};
    const r=await invoke(["start"],(p,n)=>n===1?{version:"beta",inWorld:true,scriptRunning:busy,target,runtime}:
      {dimension:"overworld",points:["home"],checks:{shore_furnace:"stale"},scripts:{inspect:4},target,runtime});
    assert.equal(r.connections,1);
    assert.equal(r.calls.length,busy?1:2);
    const info=JSON.parse(r.stdout);
    assert.deepEqual(info.target,target);
    assert.deepEqual(info.runtime,runtime);
    if(busy) assert.equal(info.reason,"busy");
    else {assert.deepEqual(info.scripts,{inspect:4});assert.equal(info.checks.shore_furnace,"stale");}
  }
});

test("every help section and focused API entry is available offline",()=>{
  const {lookup,topics}=require("./help.cjs");
  const log=console.log;
  try {
    let output;
    console.log=s=>{output=s;};
    for (const [topic,[,heading]] of Object.entries(topics)) {
      lookup("help",[topic]);
      assert.ok(output.startsWith("## "+heading));
    }
    lookup("api",["pourWaterAt"]);
    assert.match(output,/mc.player.pourWaterAt/);
    for (const [q, re] of [
      ["findBlocksInBox", /mc\.world\.findBlocksInBox.*unloaded/i],
      ["scanBox", /mc\.world\.scanBox.*complete/i],
      ["mapLayers", /mc\.world\.mapLayers.*cache_missing/i],
      ["findMapSpots", /mc\.world\.findMapSpots.*unsupported_format/i],
    ]) {
      lookup("api", [q]);
      assert.match(output, re);
    }
    lookup("help", ["scan"]);
    assert.match(output, /dirt_path/);
  } finally {console.log=log;}
});

test("pinned play cancels only its own run and includes sampled state",async()=>{
  const state={hp:18,pos:[1,62,3],air:120,rescuing:true};
  const result=await invoke(["play","route","home=[1,64,3]","--until","1"],(p,n)=>n===1?
    {...playAck,pinnedAbort:true}:p.name==="script/abort"?{aborted:true}:{...script("timeout"),state});
  const out=JSON.parse(result.stdout);
  assert.equal(out.abortRequested,true);
  assert.deepEqual(result.calls.at(-1),{name:"script/abort",arguments:{startedAtMs:42}});
  assert.equal(result.calls[1].arguments.summary,true);
  assert.deepEqual(out.state,state);
  const done=await invoke(["play","build","id=5"],(_,n)=>n===1?playAck:{...finished,state});
  assert.deepEqual(JSON.parse(done.stdout).state,state);
});
test("list selects only requested schemas",async()=>{
  const r=await invoke(["list","script/watch"]);
  assert.deepEqual(JSON.parse(r.stdout),[{name:"script/watch",inputSchema:{type:"object"}}]);
  assert.equal((await invoke(["list","absent"])).code,1);
});

test("managed play stops on first busy watch without cancelling or replaying the start", async () => {
  for (const flags of [[], ["--full"]]) {
    const r = await invoke([...flags, "play", "build", "id=5"], (_, n) =>
      n === 1 ? { ...playAck, pinnedAbort: true } : "transport_busy");
    assert.equal(r.code, 1, r.stderr);
    assert.deepEqual(r.calls.map(c => c.name), ["script/library", "script/watch"]);
    assert.equal(r.calls[0].arguments.action, "playAsync");
    assert.deepEqual(JSON.parse(r.stdout), {
      ...WATCH_BUSY, event: "stopped", abortRequested: false, ...(flags.length ? { startedAtMs: 42 } : {}),
    });
  }
});

test("managed run-async keeps the last sample separate from current state on a busy watch", async () => {
  const last = { ...script("timeout", 73), state: { hp: 18 }, delta: { hp: -2 } };
  for (const flags of [[], ["--full"]]) {
    const r = await invoke([...flags, "run-async", "@field_ore", "--until", "20"], (_, n) =>
      n === 1 ? { started: true, startedAtMs: 73, pinnedAbort: true, name: "field_ore" } :
        n === 2 ? last : "transport_busy");
    assert.equal(r.code, 1, r.stderr);
    assert.deepEqual(r.calls.map(c => c.name), ["script/library", "script/watch", "script/watch"]);
    assert.equal(r.calls[0].arguments.action, "runAsync");
    assert.equal(r.calls[2].arguments.warningAfter, WARNING_CURSOR);
    const { startedAtMs, ...compactLast } = last;
    assert.deepEqual(JSON.parse(r.stdout), {
      ...WATCH_BUSY, event: "stopped", abortRequested: false,
      ...(flags.length ? { startedAtMs, last } : { last: compactLast }),
    });
  }
});

test("direct pinned watch --until still returns the raw busy tool error", async () => {
  const r = await invoke(["--script-started-at", "42", "--until", "5", "call", "script/watch"],
    () => "transport_busy");
  assert.equal(r.code, 1, r.stderr);
  assert.deepEqual(r.calls.map(c => c.name), ["script/watch"]);
  assert.deepEqual(JSON.parse(r.stdout).result, {
    isError: true, content: [{ type: "text", text: JSON.stringify(WATCH_BUSY) }],
  });
});

test("mine watch requests cancellation only for a matching, supported run",async()=>{
  for (const [pin,supported,abort] of [[42,true,true],[43,true,false],[42,false,false]]) {
    const r=await invoke(["run-async","@field_ore","--until","20"],(_,n)=>n===1?
      {...playAck,name:"field_ore",pinnedAbort:supported}:n===2?
      {...script("baritone_warning",pin),running:true}:{aborted:true});
    assert.equal(r.code,1,r.stderr);
    assert.equal(JSON.parse(r.stdout).reason,pin===42?"baritone_warning":"script_changed");
    assert.equal(r.calls.length,abort?3:2);
    if(abort){
      assert.equal(r.calls[2].name,"script/abort");
      assert.deepEqual(r.calls[2].arguments,{startedAtMs:42});
      assert.equal(JSON.parse(r.stdout).abortRequested,true);
    }
  }
});

test("catalog falls back to one exact schema on a legacy server",async()=>{
  const r=await invoke(["catalog","script/watch"],()=>{throw Error("unexpected call")});
  assert.equal(r.code,0,r.stderr);
  assert.equal(r.connections,1);
  assert.equal(JSON.parse(r.stdout)[0].name,"script/watch");
  const missing=await invoke(["catalog","fuel"],()=>{throw Error("unexpected call")});
  assert.notEqual(missing.code,0);
  assert.match(missing.stderr,/exact tool name/);
});

test("an interrupted managed play preserves the observed delta",async()=>{
  const delta={hp:16,items:{"minecraft:raw_iron":2}};
  const r=await invoke(["play","travel","home=[1,64,3]"],(request,n)=>n===1?
    {started:true,startedAtMs:42,pinnedAbort:true}:
    {...script("script_finished"),running:false,lastError:"Script aborted: damage",delta});
  assert.equal(r.code,1,r.stderr);
  const out=JSON.parse(r.stdout);
  assert.equal(out.reason,"damage");
  assert.deepEqual(out.delta,{hp:16,items:{raw_iron:2}});
  assert.equal(r.calls.length,2);
});

test("play plan only previews the file, with no execution journal",async t=>{
  const dir=fs.mkdtempSync(path.join(require("node:os").tmpdir(),"nb-preview-"));
  t.after(()=>fs.rmSync(dir,{recursive:true,force:true}));
  const file=path.join(dir,"iron.json");
  const steps=[{op:"smelt",station:"$point:furnace",input:"raw_iron",fuel:"coal",count:16,supply:{reserve:{coal:1}}}];
  fs.writeFileSync(file,JSON.stringify({steps,timeout:240}));
  const reply={ok:true,covered:false,missing:{"minecraft:coal":1},more:{"minecraft:coal":2}};
  const result=await invoke(["play","plan","--file",file],()=>reply);
  assert.equal(result.code,0,result.stderr);
  assert.equal(result.calls.length,1);
  assert.equal(result.calls[0].name,"procedure/flow");
  assert.deepEqual(result.calls[0].arguments,{action:"plan",timeout:240,steps});
  assert.deepEqual(JSON.parse(result.stdout),{...reply,missing:{coal:1},more:{coal:2}});
  assert.deepEqual(fs.readdirSync(dir),["iron.json"]);
});

test("play exit excavates only the first leg and supports a dry opt-out",async()=>{
  const args=["play","exit","exit=$point:mine_exit","home=$point:workshop","timeout=90","radius=3","maxDy=0"];
  const result=await invoke(args,()=>({ok:true,completed:2}));
  assert.equal(result.code,0,result.stderr);
  assert.equal(result.calls.length,1);
  assert.equal(result.calls[0].name,"procedure/flow");
  assert.equal(result.calls[0].arguments.timeout,90);
  assert.deepEqual(result.calls[0].arguments.steps,[
    {op:"mine_exit",position:"$point:mine_exit"},
    {op:"goto",position:"$point:workshop",radius:3,maxDy:0}
  ]);
  const dry=await invoke([...args,"dig=false"],()=>({ok:true}));
  assert.deepEqual(dry.calls[0].arguments.steps[0],{op:"goto",position:"$point:mine_exit",radius:1,maxDy:1});
  const denied=await invoke([...args,"dig=yes"],()=>({ok:true}));
  assert.equal(denied.code,1);
  assert.equal(denied.calls.length,0);
});

test("compact identifiers preserve arbitrary text, namespaces, collisions and raw consumers",async()=>{
  const data={biome:"minecraft:plains",dimension:"minecraft:overworld",item:"minecraft:oak_log",
    screen:"net.minecraft.client.gui.screens.inventory.ChestScreen",chat:{item:"minecraft:test"},
    delta:{items:{"minecraft:oak_log":2,"create:oak_log":3}},missing:{oak_log:1,"minecraft:oak_log":2},
    mine:{"minecraft:oak_log":1},result:{item:"minecraft:stone"},missingFromIndex:["minecraft:birch_log"],
    lastResult:JSON.stringify({item:"minecraft:stone"}),name:"minecraft:test"};
  const read=async args=>JSON.parse((await invoke(args,()=>data)).stdout);
  const out=await read(["status"]);
  assert.equal(out.screen,"ChestScreen");
  assert.equal(out.biome,"plains");
  assert.equal(out.name,data.name);
  assert.deepEqual(out.chat,data.chat);
  assert.deepEqual(out.missing,data.missing);
  assert.deepEqual(out.delta.items,{oak_log:2,"create:oak_log":3});
  assert.deepEqual(out.mine,{oak_log:1});
  assert.deepEqual(out.missingFromIndex,["birch_log"]);
  assert.deepEqual(out.result,data.result);
  assert.equal(out.lastResult.item,"minecraft:stone");
  assert.deepEqual(await read(["status","--full"]),data);
  assert.deepEqual(await read(["status","--fields","item"]),{item:"oak_log"});
  assert.equal((await read(["eval-str","1"])).item,data.item);
});

test("typed inventory, entity, build and procedure views preserve raw IDs on request",async()=>{
  for (const cmd of [["entities","12"],["stock","1"],["combat","trace"],["run","@equip_gear"],["run","@hunt_food"]]){
    const reply=()=>({weapon:"minecraft:stone_sword",offhand:"minecraft:shield",stock:[{item:"minecraft:dirt"}],itemId:"mod:x"});
    for(const flags of [[],["--full"],["--fields","offhand"]]){
      const r=await invoke([...cmd,...flags],reply);
      assert.equal(r.code,0,r.stderr);
      const data=JSON.parse(r.stdout);
      assert.equal(data.offhand,flags[0]==="--full"?"minecraft:shield":"shield");
      if(!flags.length)assert.deepEqual([data.weapon,data.stock[0].item,data.itemId],["stone_sword","dirt","mod:x"]);
    }
  }
  const slotReply=()=>({slots:[{slot:40,id:"minecraft:shield",count:1,durabilityLeft:300},{slot:0,id:"mod:x",count:2}]});
  for(const flags of [[],["--full"],["--fields","slots"]]){
    const r=await invoke(["slots","all",...flags],slotReply);
    assert.equal(r.code,0,r.stderr);
    assert.equal(r.calls[0].name,"player/state");
    assert.deepEqual(r.calls[0].arguments,{allSlots:true});
    const data=JSON.parse(r.stdout);
    assert.equal(data.slots.length,41);
    assert.equal(data.slots[40].id,flags[0]==="--full"?"minecraft:shield":"shield");
    assert.equal(data.slots[0].id,"mod:x");
  }
});

test("state, craft, inspect, take and batch --file map to CLI contracts", async () => {
  const dir = fs.mkdtempSync(path.join(require("node:os").tmpdir(), "nb-cli-"));
  try {
    const stateRes = await invoke(["state", "items=stone_pickaxe,torch", "all"], () => ({
      ok: true,
      pos: { x: 1.2, y: 64.0, z: -3.4 },
      hp: 20,
      hunger: 20,
      selectedSlot: 0,
      mainHand: { id: "minecraft:stone_pickaxe", count: 1, durabilityLeft: 120 },
      offhand: null,
      freeSlots: 30,
      screen: "none",
      control: { navigation: "idle", script: "idle", procedure: "idle", combat: { mode: "auto", state: "idle" } },
      items: { "minecraft:stone_pickaxe": { count: 1, slots: [{ slot: 0, count: 1, durabilityLeft: 120 }] } },
      slots: [{ slot: 0, id: "minecraft:stone_pickaxe", count: 1, durabilityLeft: 120 }],
    }));
    assert.equal(stateRes.code, 0, stateRes.stderr);
    assert.equal(stateRes.calls[0].name, "player/state");
    assert.deepEqual(stateRes.calls[0].arguments, { items: ["stone_pickaxe", "torch"], allSlots: true });
    const stateOut = JSON.parse(stateRes.stdout);
    assert.equal(stateOut.mainHand.id, "stone_pickaxe");
    assert.ok(stateOut.items.stone_pickaxe);

    const craftRes = await invoke(["craft", "torch", "16"], () => ({
      ok: true, item: "minecraft:torch", crafted: 4, have: 16
    }));
    assert.equal(craftRes.code, 0, craftRes.stderr);
    assert.equal(craftRes.calls[0].name, "inv/craft");
    assert.deepEqual(craftRes.calls[0].arguments, { item: "torch", count: 16 });
    assert.deepEqual(JSON.parse(craftRes.stdout), { ok: true, item: "torch", crafted: 4, have: 16 });

    const inspectRes = await invoke(["inspect", "radius=16", "limit=8"], () => ({
      ok: true, scanId: "v1", inspected: 1, empty: 0, unreachable: 0, uninspected: 0,
      chests: [{ pos: [10, 64, 10], type: "chest", status: "inspected", items: { "minecraft:bread": 6 } }]
    }));
    assert.equal(inspectRes.code, 0, inspectRes.stderr);
    assert.equal(inspectRes.calls[0].name, "storage");
    assert.deepEqual(inspectRes.calls[0].arguments, { action: "inspect", radius: 16, limit: 8 });
    assert.equal(JSON.parse(inspectRes.stdout).chests[0].items.bread, 6);

    const takeRes = await invoke(["--cursors", dir, "take", "runId="+RUN_ID, "scanId=v1", "bread=6", "iron_ingot=3"], () => ({
      ok: true, scanId: "v1", runId: RUN_ID,
      taken: { "minecraft:bread": 6, "minecraft:iron_ingot": 3 }, chestsVisited: 1
    }));
    assert.equal(takeRes.code, 0, takeRes.stderr);
    assert.equal(takeRes.calls[0].name, "storage");
    assert.deepEqual(takeRes.calls[0].arguments, {
      action: "take", runId: RUN_ID, scanId: "v1", items: { bread: 6, iron_ingot: 3 }
    });
    assert.deepEqual(JSON.parse(takeRes.stdout).taken, { bread: 6, iron_ingot: 3 });

    const batchFile = path.join(dir, "steps.jsonl");
    fs.writeFileSync(batchFile, [
      JSON.stringify({ id: "s1", tool: "player/state" }),
      JSON.stringify({ id: "c1", tool: "inv/craft", args: { item: "stone_pickaxe", count: 1 } }),
      JSON.stringify({ id: "after", tool: "status" }),
    ].join("\n"));
    const batchRes = await invoke(["batch", "--file", batchFile], (params) => {
      if (params.name === "player/state") return { ok: true, freeSlots: 30 };
      if (params.name === "inv/craft") return { ok: false, reason: "missing_materials", missing: { "minecraft:cobblestone": 2 } };
      return { ok: true };
    });
    assert.equal(batchRes.code, 1);
    assert.equal(batchRes.calls.length, 2);
    const lines = batchRes.stdout.trim().split("\n").map((l) => JSON.parse(l));
    assert.equal(lines.length, 2);
    assert.equal(lines[0].ok, true);
    assert.equal(lines[1].ok, false);
    assert.deepEqual(lines[1].completed, ["s1"]);
    assert.deepEqual(lines[1].result.missing, { cobblestone: 2 });
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test("goto omits absent options to use server defaults and rejects bad inputs before connecting", async () => {
  const defaults = await invoke(["goto", "10", "64", "-20"], () => ({ ok: true, reason: "verified" }));
  assert.equal(defaults.code, 0, defaults.stderr);
  assert.deepEqual(defaults.calls, [{ name: "baritone/goto", arguments: { x: 10, y: 64, z: -20 } }]);

  const explicit = await invoke(["goto", "10", "64", "-20", "0", "12.5", "0.5"], () => ({ ok: true, reason: "verified" }));
  assert.equal(explicit.code, 0, explicit.stderr);
  assert.deepEqual(explicit.calls, [{
    name: "baritone/goto",
    arguments: { x: 10, y: 64, z: -20, radius: 0, timeoutSeconds: 12.5, stallSeconds: 0.5 },
  }]);

  for (const bad of [
    ["goto", "10", "64"],
    ["goto", "10", "64", "20", "2", "30", "5", "1"],
    ["goto", "10.5", "64", "20"],
    ["goto", "10.0", "64", "20"],
    ["goto", "10abc", "64", "20"],
    ["goto", "2147483648", "64", "20"],
    ["goto", "-2147483649", "64", "20"],
    ["goto", "10", "64", "20", "-1"],
    ["goto", "10", "64", "20", "1.5"],
    ["goto", "10", "64", "20", "2147483648"],
    ["goto", "10", "64", "20", "2", "0.5"],
    ["goto", "10", "64", "20", "2", "601"],
    ["goto", "10", "64", "20", "2", "Infinity"],
    ["goto", "10", "64", "20", "2", "30s"],
    ["goto", "10", "64", "20", "2", "30", "-1"],
  ]) {
    const res = await invoke(bad, () => ({ ok: true }));
    assert.equal(res.code, 1, bad.join(" "));
    assert.equal(res.connections, 0, bad.join(" "));
    assert.ok(JSON.parse(res.stderr).error, bad.join(" "));
  }
});

test("storage deadlines cover JVM execution, grace and transport for aliases and raw calls", () => {
  const {storageTimeout} = require("./storage.cjs");
  const {McpClient} = require("./client.cjs");
  const client = new McpClient();
  client.request = (method, params, timeout) => timeout;
  for (const action of ["take", "inspect", "scan"]) {
    assert.equal(client.callTool("storage", {action, timeout:280}), 340000);
    assert.equal(client.callTool("storage/" + action, {seconds:280}), 340000);
    assert.equal(storageTimeout("storage", {action, timeout:1, seconds:280}), 125000);
    assert.throws(() => storageTimeout("storage", {action, timeout:281}), /timeout/);
  }
  assert.equal(storageTimeout("storage", {action:"take"}), 150000);
  assert.equal(storageTimeout("storage", {action:"inspect"}), 125000);
  assert.equal(storageTimeout("storage", {action:"find"}), undefined);
});

test("take persists the actual UUID before sending, reports disconnect and never retries", async t => {
  const dir = fs.mkdtempSync(path.join(require("node:os").tmpdir(), "nb-take-"));
  t.after(() => fs.rmSync(dir, {recursive:true, force:true}));
  const log = path.join(dir, "takes.jsonl");
  const order = {action:"take", scanId:"x", items:{bread:2}, seconds:280};
  const recorded = [];
  await withMock(() => {
    recorded.push(JSON.parse(fs.readFileSync(log, "utf8").trim().split("\n").at(-1)));
    return "disconnect";
  }, async execute => {
    const commands = [
      [["take", "scanId=x", "bread=2"]],
      [["call", "storage", JSON.stringify({...order, runId:RUN_ID})]],
      [["batch"], JSON.stringify({tool:"storage", args:order}) + "\n" + JSON.stringify({tool:"status"})],
    ];
    for (const [command, stdin] of commands) {
      const result = await execute(["--cursors", dir, ...command], stdin);
      assert.equal(result.code, 1);
      assert.equal(result.calls.length, 1);
      const failure = JSON.parse(stdin ? result.stdout : result.stderr);
      const saved = recorded.at(-1);
      assert.equal(failure.reason, "take_outcome_unknown");
      assert.match(saved.runId, /^[0-9a-f-]{36}$/);
      assert.equal(failure.runId, saved.runId);
      assert.equal(result.calls[0].arguments.runId, saved.runId);
      assert.deepEqual(saved.items, order.items);
      assert.equal(saved.scanId, "x");
    }
  });
  assert.equal(recorded[1].runId, RUN_ID);
  assert.notEqual(recorded[0].runId, recorded[2].runId);
  const late = await invoke(["--cursors", dir, "take", "scanId=x", "bread=2", "runId="+RUN_ID],
    () => "delayed_take");
  assert.equal(late.code, 0, late.stderr);
  assert.equal(late.calls.length, 1);
  assert.equal(JSON.parse(late.stdout).runId, RUN_ID);
  const failed = await invoke(["--cursors", log, "take", "scanId=x", "bread=2"], () => "disconnect");
  assert.equal(failed.code, 1);
  assert.equal(failed.connections, 0);
});

test("fishing watch distinguishes completed wait from goalMet across catch, timeout, cancel and legacy replies", async () => {
  const mkWatch = (event, resultExtras) => ({
    event,
    ...(typeof resultExtras.goalMet === "boolean" ? { goalMet: resultExtras.goalMet } : {}),
    result: { ok: true, runId: RUN_ID, running: event === "wait_timeout", ...resultExtras },
  });

  const caught = await invoke(["--until", "4", "call", "player/fish", "action=watch", "runId=" + RUN_ID], (_, i) =>
    mkWatch(i === 1 ? "wait_timeout" : "finished", {
      goalMet: i !== 1,
      reason: i === 1 ? "waiting" : "target_reached",
      caught: i === 1 ? {} : { "minecraft:cod": 2 },
    }));
  assert.equal(caught.code, 0, caught.stderr);
  const caughtOut = JSON.parse(caught.stdout);
  assert.equal(caughtOut.event, "finished");
  assert.equal(caughtOut.waitCompleted, true);
  assert.equal(caughtOut.goalMet, true);

  const partialTimeout = await invoke(["--until", "4", "call", "player/fish/watch", "runId=" + RUN_ID], () =>
    mkWatch("finished", { goalMet: false, reason: "timeout", caught: { "minecraft:cod": 1 } }));
  assert.equal(partialTimeout.code, 1);
  const partialOut = JSON.parse(partialTimeout.stdout);
  assert.equal(partialOut.event, "finished");
  assert.equal(partialOut.waitCompleted, true);
  assert.equal(partialOut.goalMet, false);
  assert.equal(partialOut.result.ok, true);
  assert.equal(partialOut.result.caught["minecraft:cod"], 1);

  const zeroTimeout = await invoke(["call", "player/fish/watch", "runId=" + RUN_ID], () =>
    mkWatch("finished", { goalMet: false, reason: "timeout", caught: {} }));
  assert.equal(zeroTimeout.code, 1);
  assert.equal(JSON.parse(zeroTimeout.stdout).goalMet, false);

  const timedSuccess = await invoke(["call", "player/fish/watch", "runId=" + RUN_ID], () =>
    mkWatch("finished", { goalMet: true, reason: "timeout", caught: {} }));
  assert.equal(timedSuccess.code, 0, timedSuccess.stderr);
  assert.equal(JSON.parse(timedSuccess.stdout).goalMet, true);

  const cancelledWatch = await invoke(["--until", "4", "call", "player/fish", "action=watch", "runId=" + RUN_ID], () =>
    mkWatch("finished", { goalMet: false, reason: "cancelled", caught: {} }));
  assert.equal(cancelledWatch.code, 1);
  assert.equal(JSON.parse(cancelledWatch.stdout).reason, "cancelled");

  const directCancel = await invoke(["call", "player/fish", "action=cancel"], () => ({
    ok: true, goalMet: false, running: false, reason: "cancelled", casts: 1, bites: 0, caught: {}, runId: RUN_ID,
  }));
  assert.equal(directCancel.code, 0, directCancel.stderr);
  assert.equal(JSON.parse(directCancel.stdout).goalMet, false);

  const legacyTimeout = await invoke(["call", "player/fish/watch", "runId=" + RUN_ID], () =>
    mkWatch("finished", { reason: "timeout", caught: { "minecraft:cod": 1 } }));
  assert.equal(legacyTimeout.code, 1);
  assert.equal(JSON.parse(legacyTimeout.stdout).goalMet, false);

  const legacyCancel = await invoke(["--until", "4", "call", "player/fish/watch", "runId=" + RUN_ID], () =>
    mkWatch("finished", { reason: "cancelled" }));
  assert.equal(legacyCancel.code, 1);

  const legacyTarget = await invoke(["--until", "4", "call", "player/fish/watch", "runId=" + RUN_ID], () =>
    mkWatch("finished", { reason: "target_reached" }));
  assert.equal(legacyTarget.code, 0, legacyTarget.stderr);

  const batchFish = await invoke(["batch"], () =>
    mkWatch("finished", { goalMet: false, reason: "timeout", caught: { "minecraft:cod": 1 } }),
    ndjson({ id: "w1", tool: "player/fish/watch", args: { runId: RUN_ID } }, { id: "after", tool: "health" }));
  assert.equal(batchFish.code, 1);
  assert.equal(batchFish.calls.length, 1);
  const batchLines = readNdjson(batchFish.stdout);
  assert.equal(batchLines[0].ok, false);
  assert.equal(batchLines[0].result.goalMet, false);
});

test("cli accepts --port and --host override and rejects invalid --port before connecting", async () => {
  await withMock(() => ({ ok: true }), async (execute) => {
    const bad = await execute(["--port", "70000", "health"]);
    assert.equal(bad.code, 1);
    assert.equal(bad.connections, 0);
    assert.match(bad.stderr, /Invalid --port/);
  });

  const server = net.createServer((socket) => {
    socket.setEncoding("utf8");
    let buf = "";
    socket.on("data", (chunk) => {
      buf += chunk;
      const lines = buf.split("\n");
      buf = lines.pop();
      for (const line of lines) {
        if (!line.trim()) continue;
        const { id, method } = JSON.parse(line);
        const result = method === "initialize"
          ? { protocolVersion: "2024-11-05" }
          : { content: [{ type: "text", text: JSON.stringify({ ok: true, overridden: true }) }] };
        socket.write(JSON.stringify({ jsonrpc: "2.0", id, result }) + "\n");
      }
    });
  });
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  try {
    const env = { ...process.env, NEUROBRIDGE_HOST: "127.0.0.1", NEUROBRIDGE_PORT: "1" };
    const res = await new Promise((resolve) => {
      execFile(process.execPath, [CLI, "--port", String(server.address().port), "--host", "127.0.0.1", "health"],
        { env, timeout: 8000 }, (error, stdout, stderr) => resolve({ code: error ? error.code : 0, stdout, stderr }));
    });
    assert.equal(res.code, 0, res.stderr);
    assert.equal(JSON.parse(res.stdout).overridden, true);
  } finally {
    server.close();
    await once(server, "close");
  }
});

test("storage CLI validates per-action inspect/take args, supports summary=true, and exposes help", async () => {
  const summaryRes = await invoke(["inspect", "summary=true", "radius=16"], () => ({
    ok: true, scanId: "v2", summary: true, complete: true, inspected: 2, empty: 0, unreachable: 0, uninspected: 0,
    distinctItems: 3, totalItems: 18, elapsedMs: 12,
  }));
  assert.equal(summaryRes.code, 0, summaryRes.stderr);
  assert.deepEqual(summaryRes.calls[0].arguments, { action: "inspect", summary: true, radius: 16 });
  assert.equal(JSON.parse(summaryRes.stdout).summary, true);

  const flagRes = await invoke(["inspect", "--summary"], () => ({
    ok: true, scanId: "v3", summary: true, complete: true, inspected: 0, empty: 1, unreachable: 0, uninspected: 0,
    distinctItems: 0, totalItems: 0, elapsedMs: 5,
  }));
  assert.equal(flagRes.code, 0, flagRes.stderr);
  assert.deepEqual(flagRes.calls[0].arguments, { action: "inspect", summary: true });

  for (const badInspect of [
    ["inspect", "radius=0"],
    ["inspect", "x=10", "y=64"],
    ["inspect", "scanId=v1"],
    ["inspect", "unknown=1"],
  ]) {
    const bad = await invoke(badInspect, () => ({ ok: true }));
    assert.equal(bad.code, 1, badInspect.join(" "));
    assert.equal(bad.calls.length, 0, badInspect.join(" "));
  }

  const dir = fs.mkdtempSync(path.join(require("node:os").tmpdir(), "nb-take-str-"));
  try {
    const numericScan = await invoke(["--cursors", dir, "take", "scanId=12345", "runId=" + RUN_ID, "bread=6"], () => ({
      ok: true, scanId: "12345", runId: RUN_ID, taken: { "minecraft:bread": 6 }, chestsVisited: 1,
    }));
    assert.equal(numericScan.code, 0, numericScan.stderr);
    assert.equal(typeof numericScan.calls[0].arguments.scanId, "string");
    assert.equal(numericScan.calls[0].arguments.scanId, "12345");

    for (const badTake of [
      ["--cursors", dir, "take", "scanId=v1", "bread=2305"],
      ["--cursors", dir, "take", JSON.stringify({ scanId: "v1", items: { bread: 1 }, radius: 10 })],
      ["--cursors", dir, "take", JSON.stringify({ scanId: "v1", items: {} })],
    ]) {
      const bad = await invoke(badTake, () => ({ ok: true }));
      assert.equal(bad.code, 1, badTake.join(" "));
      assert.equal(bad.calls.length, 0, badTake.join(" "));
    }
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }

  for (const topic of ["storage", "find", "inspect", "take"]) {
    const helpRes = await invoke(["help", topic], () => ({ ok: true }));
    assert.equal(helpRes.code, 0, helpRes.stderr);
    assert.equal(helpRes.calls.length, 0);
    assert.ok(helpRes.stdout.trim().length > 20, topic);
  }
});

test("scan_village sync and async CLI accept ok boolean results and fail on errors", async () => {
  const noCandidate = { ok: true, candidate: null, reason: "no_candidate", dimension: "minecraft:overworld", checks: 1, limited: false, elapsedMs: 12 };
  const syncOk = await invoke(["run", "@scan_village"], () => noCandidate);
  assert.equal(syncOk.code, 0, syncOk.stderr);
  assert.deepEqual(syncOk.calls[0], { name: "script/library", arguments: { action: "run", name: "scan_village", data: { args: {} } } });
  assert.equal(JSON.parse(syncOk.stdout).reason, "no_candidate");

  const syncFail = await invoke(["run", "@scan_village"], () => ({ ok: false, candidate: null, reason: "dimension_changed" }));
  assert.equal(syncFail.code, 1, syncFail.stderr);
  assert.equal(JSON.parse(syncFail.stdout).reason, "dimension_changed");

  const asyncOk = await invoke(["run-async", "@scan_village", "--until", "10", "seconds=5"], (_, n) => n === 1
    ? { ...playAck, name: "scan_village", version: 1 }
    : { event: "script_finished", startedAtMs: 42, running: false, lastError: "", lastResult: JSON.stringify(noCandidate) });
  assert.equal(asyncOk.code, 0, asyncOk.stderr);
  assert.deepEqual(asyncOk.calls[0], { name: "script/library", arguments: { action: "runAsync", name: "scan_village", data: { args: { seconds: 5 } } } });
  assert.equal(JSON.parse(asyncOk.stdout).ok, true);

  const asyncFail = await invoke(["run-async", "@scan_village", "--until", "10"], (_, n) => n === 1
    ? { ...playAck, name: "scan_village", version: 1 }
    : { event: "script_finished", startedAtMs: 42, running: false, lastError: "", lastResult: JSON.stringify({ ok: false, candidate: null, reason: "aborted" }) });
  assert.equal(asyncFail.code, 1, asyncFail.stderr);
  assert.equal(JSON.parse(asyncFail.stdout).reason, "aborted");
});

test("inv/refill forwards expectedId and exchange and propagates top-level failures", async () => {
  const checked = await invoke(["call", "inv/refill", "slot=1", "item=iron_axe", "expectedId=minecraft:iron_pickaxe", "exchange=true"], () => ({
    ok: true, slot: 1, id: "iron_axe", count: 1, selectedSlot: 1, mainHand: { slot: 1, id: "iron_axe", count: 1 },
    refilled: { ok: true, slot: 1, id: "iron_axe", count: 1 },
  }));
  assert.equal(checked.code, 0, checked.stderr);
  assert.deepEqual(checked.calls[0], {
    name: "inv/refill",
    arguments: { slot: 1, item: "iron_axe", expectedId: "minecraft:iron_pickaxe", exchange: true },
  });

  const emptyGuard = await invoke(["call", "inv/refill", JSON.stringify({ slot: 2, item: "torch", expectedId: "" })], () => ({
    ok: false, reason: "blocked", slot: 2, detail: "Hotbar slot changed or protected",
    refilled: { ok: false, reason: "blocked", slot: 2 },
  }));
  assert.equal(emptyGuard.code, 1, emptyGuard.stderr);
  assert.deepEqual(emptyGuard.calls[0], {
    name: "inv/refill",
    arguments: { slot: 2, item: "torch", expectedId: "" },
  });
  const body = JSON.parse(emptyGuard.stdout);
  assert.equal(body.ok, false);
  assert.equal(body.reason, "blocked");
  assert.equal(body.refilled.ok, false);
});

test("play gather sends one item order, rejects executor and mixed count before transport",async()=>{
  const args=["play","gather","item=raw_iron","gain=2","maxRadius=32","minY=40","runId="+RUN_ID];
  const result=await invoke(args,()=>"disconnect");
  assert.equal(result.calls.length,1);
  assert.equal(result.calls[0].name,"procedure/flow");
  assert.equal(result.calls[0].arguments.runId,RUN_ID);
  assert.deepEqual(result.calls[0].arguments.steps,[{op:"gather",item:"raw_iron",gain:2,maxRadius:32,minY:40}]);
  for(const field of ["executor=exact","count=1","until=3"]) {
    const bad=await invoke([...args,field],()=>"disconnect");
    assert.equal(bad.calls.length,0);
  }
});

test("gather keeps the run and measurements, full and fields bypass compaction",async()=>{
  const args=["play","gather","block=example:custom_rock","count=2","runId="+RUN_ID];
  const reply={runId:RUN_ID,event:"completed",ok:true,broken:2,remaining:0,mineReason:"satisfied",pages:3,idle:true,acceptedPaths:2,pickupStage:"approach",pickupReason:"no_path",leftoverDrops:1};
  const r=await invoke(args,()=>reply);
  assert.equal(r.code,0,r.stderr);
  assert.deepEqual(JSON.parse(r.stdout),{runId:RUN_ID,event:"completed",ok:true,block:"example:custom_rock",count:2,broken:2,remaining:0,reason:"satisfied"});
  assert.deepEqual(JSON.parse((await invoke(["--full",...args],()=>reply)).stdout),reply);
  assert.deepEqual(JSON.parse((await invoke(["--fields","pages,idle,pickupReason",...args],()=>reply)).stdout),{pages:3,idle:true,pickupReason:"no_path"});
  const unknown=await invoke(args,()=>({runId:RUN_ID,event:"needs_check",ok:false,reason:"break_unconfirmed"}));
  assert.equal(unknown.code,1);
  assert.deepEqual(JSON.parse(unknown.stdout),{runId:RUN_ID,event:"needs_check",ok:false,block:"example:custom_rock",count:2,reason:"break_unconfirmed",uncertain:true});
  const item=await invoke(["play","gather","item=coal","gain=3"],()=>({runId:RUN_ID,event:"blocked",ok:false,reason:"exhausted",gained:1,remaining:2,pages:4}));
  assert.deepEqual(JSON.parse(item.stdout),{runId:RUN_ID,event:"blocked",ok:false,reason:"exhausted",item:"coal",gain:3,gained:1,remaining:2});
});

test("gather exit route gather preserve independent CLI dispatch",async()=>{
  await withMock(({name,arguments:args})=>{
    if (name==="script/library") return {...playAck,name:"route"};
    if (name==="script/watch") return finished;
    return {ok:true,event:"completed",runId:args.runId};
  },async execute=>{
    const ids=[];
    for (const command of [["gather","item=coal","gain=1"],["exit","exit=$point:mine_exit","home=$point:base"],
        ["route","home=$point:base"],["gather","block=stone","count=1"]]) {
      const r=await execute(["play",...command]);
      assert.equal(r.code,0,r.stderr);
      const first=r.calls[0];
      assert.equal(first.name,command[0]==="route"?"script/library":"procedure/flow");
      if (command[0]==="gather") ids.push(first.arguments.runId);
    }
    assert.notEqual(ids[0],ids[1]);
  });
});
