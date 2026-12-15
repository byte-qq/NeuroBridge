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
          } else if (reply === "stall") {
            continue;
          } else if (reply === "rpc_error") {
            send({ error: { code: -32603, message: "mock failure" } });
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
  assert.equal(out.startedAtMs,42);
  assert.equal(out.running,true);
  assert.ok(r.calls.slice(1).every(c=>c.name==="script/watch"));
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
    assert.deepEqual(out.widgets[20],[20,"minecraft:andesite",6,{customName:"keep me"}]);
    assert.deepEqual(out.widgets[62],[62,"minecraft:air",0,{active:false}]);
    assert.ok(reply.stdout.length < JSON.stringify(data).length*0.25);
  }
  for(const flags of [["--full"],["--fields","widgets"]]){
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

test("mine watch requests cancellation only for a matching, supported run",async()=>{
  for (const [pin,supported,abort] of [[42,true,true],[43,true,false],[42,false,false]]) {
    const r=await invoke(["run-async","@field_ore","--until","20"],(_,n)=>n===1?
      {...playAck,name:"field_ore",pinnedAbort:supported}:n===2?
      {...script("baritone_warning",pin),running:true}:{aborted:true});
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
  assert.deepEqual(out.delta,delta);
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
  assert.deepEqual(JSON.parse(result.stdout),reply);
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
