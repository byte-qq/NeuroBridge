"use strict";

const assert = require("node:assert/strict");
const { execFile } = require("node:child_process");
const { once } = require("node:events");
const fs = require("node:fs");
const net = require("node:net");
const os = require("node:os");
const path = require("node:path");
const test = require("node:test");
const vm = require("node:vm");

const CLI = path.join(__dirname, "mcp.cjs");
const UNKNOWN_PLAYER_STATE = {
  ok: false,
  reason: "unknown_tool",
  detail: "Unknown tool: player/state",
  closest: ["status", "health", "script/eval"],
};
const UNKNOWN_OTHER = {
  ok: false,
  reason: "unknown_tool",
  detail: "Unknown tool: player/other",
  closest: ["status"],
};
const BUSY_ENGINE = {
  ok: false,
  reason: "engine_busy",
  running: { source: "mcp", elapsedMs: 1200, startedAtMs: 42 },
  hint: "Wait or call script/abort",
};
const TRANSPORT_BUSY = {
  ok: false,
  reason: "transport_busy",
  detail: "Too many active MCP operations",
};
const NO_WORLD = {
  ok: false,
  reason: "no_world",
  detail: "No world or player loaded",
};

function makeFixtures() {
  const empty = [];
  const sparse = [
    { slot: 40, id: "minecraft:shield", count: 1, durabilityLeft: 300 },
    { slot: 0, id: "minecraft:stone_pickaxe", count: 1, durabilityLeft: 120 },
    { slot: 36, id: "minecraft:iron_boots", count: 1, durabilityLeft: 0 },
    { slot: 9, id: "mod_alpha:custom_ingot", count: 16 },
    { slot: 3, id: "minecraft:oak_log", count: 64 },
  ];
  const full = Array.from({ length: 41 }, (_, slot) => {
    if (slot === 0) return { slot, id: "minecraft:diamond_pickaxe", count: 1, durabilityLeft: 1500 };
    if (slot === 36) return { slot, id: "minecraft:iron_boots", count: 1, durabilityLeft: 100 };
    if (slot === 37) return { slot, id: "minecraft:iron_leggings", count: 1, durabilityLeft: 120 };
    if (slot === 38) return { slot, id: "minecraft:iron_chestplate", count: 1, durabilityLeft: 140 };
    if (slot === 39) return { slot, id: "minecraft:iron_helmet", count: 1, durabilityLeft: 80 };
    if (slot === 40) return { slot, id: "minecraft:shield", count: 1, durabilityLeft: 336 };
    if (slot % 5 === 0) return { slot, id: "some_mod:gear_" + slot, count: 1 };
    return { slot, id: "minecraft:cobblestone", count: 64 };
  });
  return { empty, sparse, full };
}

function makePlayerState(slots) {
  const main = slots.find((s) => s.slot === 0);
  const off = slots.find((s) => s.slot === 40);
  const hand = (entry) => entry ? {
    id: entry.id,
    count: entry.count,
    ...(Object.hasOwn(entry, "durabilityLeft") ? { durabilityLeft: entry.durabilityLeft } : {}),
  } : null;
  return {
    pos: { x: 10.5, y: 64.0, z: -22.2 },
    hp: 18.5,
    hunger: 19,
    selectedSlot: 0,
    mainHand: hand(main),
    offhand: hand(off),
    freeSlots: 36 - slots.filter((s) => s.slot >= 0 && s.slot < 36).length,
    screen: "none",
    control: {
      navigation: "idle",
      script: "idle",
      procedure: "idle",
      combat: { mode: "auto", state: "idle" },
    },
    slots,
  };
}

function evalLegacySlotsScript(code, items) {
  const raw = items.map((item) => ({
    slot: item.slot,
    id: item.id,
    name: "Stub Name",
    count: item.count,
    maxStack: Object.hasOwn(item, "durabilityLeft") ? 1 : 64,
    ...(Object.hasOwn(item, "durabilityLeft")
      ? { damage: 10, maxDamage: item.durabilityLeft + 10, durabilityLeft: item.durabilityLeft }
      : {}),
  }));
  return vm.runInNewContext(code, {
    mc: { inv: { getAllItems: () => raw } },
  });
}

function compactExpectedId(id) {
  return /^minecraft:[a-z0-9_./-]+$/.test(id) ? id.slice(10) : id;
}

function expectedRows(items, all, compact = true) {
  const bySlot = new Map(items.map((row) => [row.slot, row]));
  const rows = [];
  for (let i = 0; i < 41; i++) {
    const entry = bySlot.get(i);
    if (entry) {
      const row = { slot: i, id: compact ? compactExpectedId(entry.id) : entry.id, count: entry.count };
      if (Object.hasOwn(entry, "durabilityLeft")) row.durabilityLeft = entry.durabilityLeft;
      rows.push(row);
    } else if (all) {
      rows.push({ slot: i });
    }
  }
  return rows;
}

async function withMock(respond, use) {
  const calls = [];
  const methods = [];
  const wire = [];
  const server = net.createServer((socket) => {
    socket.setEncoding("utf8");
    socket.on("error", () => {});
    let buffer = "";
    socket.on("data", (chunk) => {
      buffer += chunk;
      const lines = buffer.split("\n");
      buffer = lines.pop();
      for (const line of lines) {
        if (!line.trim()) continue;
        const { id, method, params } = JSON.parse(line);
        methods.push(method);
        const send = (payload) => {
          const text = JSON.stringify({ jsonrpc: "2.0", id, ...payload }) + "\n";
          if (method === "tools/call") wire[wire.length - 1].responseBytes = Buffer.byteLength(text, "utf8");
          socket.write(text);
        };
        if (method === "initialize") {
          send({ result: { protocolVersion: "2024-11-05", capabilities: { tools: {} }, serverInfo: { name: "NeuroBridge", version: "1.0.0" } } });
        } else if (method === "tools/list") {
          send({ result: { tools: [] } });
        } else {
          calls.push(params);
          wire.push({ name: params.name, requestBytes: Buffer.byteLength(line + "\n", "utf8"), responseBytes: 0 });
          const reply = respond(params, calls.length);
          if (reply === "disconnect") {
            socket.destroy();
          } else if (reply === "rpc_error") {
            send({ error: { code: -32603, message: "mock failure" } });
          } else if (reply && typeof reply === "object" && reply.__raw) {
            send(reply.__raw);
          } else {
            send({ result: { content: [{ type: "text", text: typeof reply === "string" ? reply : JSON.stringify(reply) }] } });
          }
        }
      }
    });
  });
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  try {
    const port = server.address().port;
    const env = { ...process.env, NEUROBRIDGE_HOST: "127.0.0.1", NEUROBRIDGE_PORT: port };
    const invoke = (args) => new Promise((resolve) => {
      const callStart = calls.length;
      const methodStart = methods.length;
      const child = execFile(process.execPath, [CLI, ...args], { env, timeout: 8000 }, (error, stdout, stderr) => {
        resolve({
          code: error ? error.code : 0,
          stdout,
          stderr,
          methods: methods.slice(methodStart),
          calls: calls.slice(callStart),
          wire: wire.slice(callStart),
        });
      });
      child.stdin.on("error", () => {});
      child.stdin.end();
    });
    return await use(invoke, { host: "127.0.0.1", port });
  } finally {
    server.close();
    await once(server, "close");
  }
}

test("slots and slots all use player/state with exact parity across empty, sparse and full fixtures", async () => {
  const fixtures = makeFixtures();
  for (const [label, items] of Object.entries(fixtures)) {
    for (const all of [false, true]) {
      const baseArgs = all ? ["slots", "all"] : ["slots"];
      await withMock((params) => {
        assert.equal(params.name, "player/state");
        assert.deepEqual(params.arguments, { allSlots: true });
        return makePlayerState(items);
      }, async (invoke) => {
        for (const [flags, compact] of [[[], true], [["--full"], false], [["--brief"], true], [["--fields", "slots"], true]]) {
          const res = await invoke([...baseArgs, ...flags]);
          assert.equal(res.code, 0, `${label} ${baseArgs.join(" ")} ${flags.join(" ")}: ${res.stderr}`);
          assert.deepEqual(res.methods, ["initialize", "tools/call"]);
          assert.deepEqual(res.calls, [{ name: "player/state", arguments: { allSlots: true } }]);
          const out = JSON.parse(res.stdout);
          assert.deepEqual(Object.keys(out), ["slots"]);
          assert.deepEqual(out, { slots: expectedRows(items, all, compact) });
          for (const row of out.slots) {
            if (Object.hasOwn(row, "id")) {
              assert.ok(Object.keys(row).every((k) => ["slot", "id", "count", "durabilityLeft"].includes(k)));
            } else {
              assert.equal(all, true);
              assert.deepEqual(Object.keys(row), ["slot"]);
            }
          }
        }
      });
    }
  }
});

test("slots sorts unordered rows, strips extra entry fields and preserves durabilityLeft=0 and ordinary items", async () => {
  const items = [
    { slot: 40, id: "minecraft:shield", count: 1, durabilityLeft: 0, name: "Shield", damage: 336, maxDamage: 336 },
    { slot: 39, id: "minecraft:iron_helmet", count: 1, durabilityLeft: 165, blockItem: false },
    { slot: 8, id: "create:brass_ingot", count: 12, maxStack: 64 },
    { slot: 0, id: "minecraft:wooden_pickaxe", count: 1, durabilityLeft: 59 },
  ];
  await withMock(() => makePlayerState(items), async (invoke) => {
    const res = await invoke(["slots"]);
    assert.equal(res.code, 0, res.stderr);
    const out = JSON.parse(res.stdout);
    assert.deepEqual(out, {
      slots: [
        { slot: 0, id: "wooden_pickaxe", count: 1, durabilityLeft: 59 },
        { slot: 8, id: "create:brass_ingot", count: 12 },
        { slot: 39, id: "iron_helmet", count: 1, durabilityLeft: 165 },
        { slot: 40, id: "shield", count: 1, durabilityLeft: 0 },
      ],
    });
    assert.equal(Object.hasOwn(out.slots[1], "durabilityLeft"), false);
  });
});

test("slots rejects missing, malformed, duplicate and out-of-range payloads without treating them as empty", async () => {
  const badReplies = [
    ["missing slots", { pos: { x: 0, y: 64, z: 0 }, hp: 20 }],
    ["null slots", { slots: null }],
    ["non-array slots", { slots: {} }],
    ["non-object payload", "plain text"],
    ["array payload", []],
    ["slot -1", { slots: [{ slot: -1, id: "minecraft:stone", count: 1 }] }],
    ["slot 41", { slots: [{ slot: 41, id: "minecraft:stone", count: 1 }] }],
    ["float slot", { slots: [{ slot: 1.5, id: "minecraft:stone", count: 1 }] }],
    ["string slot", { slots: [{ slot: "0", id: "minecraft:stone", count: 1 }] }],
    ["duplicate slot", { slots: [{ slot: 0, id: "minecraft:stone", count: 1 }, { slot: 0, id: "minecraft:dirt", count: 2 }] }],
    ["empty placeholder on player/state", { slots: [{ slot: 0 }] }],
    ["missing id", { slots: [{ slot: 0, count: 1 }] }],
    ["blank id", { slots: [{ slot: 0, id: "   ", count: 1 }] }],
    ["zero count", { slots: [{ slot: 0, id: "minecraft:stone", count: 0 }] }],
    ["negative count", { slots: [{ slot: 0, id: "minecraft:stone", count: -1 }] }],
    ["float count", { slots: [{ slot: 0, id: "minecraft:stone", count: 1.5 }] }],
    ["null durabilityLeft", { slots: [{ slot: 0, id: "minecraft:stone", count: 1, durabilityLeft: null }] }],
    ["string durabilityLeft", { slots: [{ slot: 0, id: "minecraft:stone", count: 1, durabilityLeft: "10" }] }],
    ["float durabilityLeft", { slots: [{ slot: 0, id: "minecraft:stone", count: 1, durabilityLeft: 10.5 }] }],
    ["non-object entry", { slots: ["bad"] }],
    ["multiple content blocks", { __raw: { result: { content: [{ type: "text", text: "{\"slots\":[]}" }, { type: "text", text: "{}" }] } } }],
    ["missing content", { __raw: { result: {} } }],
  ];
  for (const all of [false, true]) {
    for (const [label, reply] of badReplies) {
      await withMock(() => reply, async (invoke) => {
        const res = await invoke(all ? ["slots", "all"] : ["slots"]);
        assert.equal(res.code, 1, `${label} (all=${all}) should fail, stdout=${res.stdout}`);
        assert.equal(res.calls.length, 1, `${label} must not fall back`);
        assert.equal(res.calls[0].name, "player/state");
      });
    }
  }
});

test("slots rejects invalid CLI arguments before connecting", async () => {
  for (const args of [["slots", "foo"], ["slots", "all", "extra"]]) {
    await withMock(() => { throw new Error("should not call server"); }, async (invoke) => {
      const res = await invoke(args);
      assert.equal(res.code, 1);
      assert.equal(res.calls.length, 0);
      assert.match(res.stderr, /Use slots or slots all/);
    });
  }
});

test("slots falls back once to legacy script/eval only on exact unknown_tool for player/state", async () => {
  const { sparse } = makeFixtures();
  for (const all of [false, true]) {
    await withMock((params, n) => {
      if (n === 1) {
        assert.equal(params.name, "player/state");
        return UNKNOWN_PLAYER_STATE;
      }
      assert.equal(params.name, "script/eval");
      return evalLegacySlotsScript(params.arguments.code, sparse);
    }, async (invoke) => {
      const res = await invoke(all ? ["slots", "all"] : ["slots"]);
      assert.equal(res.code, 0, res.stderr);
      assert.equal(res.calls.length, 2);
      assert.deepEqual(res.calls.map((c) => c.name), ["player/state", "script/eval"]);
      assert.deepEqual(JSON.parse(res.stdout), { slots: expectedRows(sparse, all, true) });
    });
  }

  // Fallback is strictly bounded to one legacy call even if script/eval is also missing.
  await withMock((params, n) => (n === 1 ? UNKNOWN_PLAYER_STATE : UNKNOWN_OTHER), async (invoke) => {
    const res = await invoke(["slots"]);
    assert.equal(res.code, 1);
    assert.equal(res.calls.length, 2);
    assert.deepEqual(res.calls.map((c) => c.name), ["player/state", "script/eval"]);
  });

  // Duplicate empty placeholders in a legacy slots all reply are rejected.
  await withMock((params, n) => (n === 1 ? UNKNOWN_PLAYER_STATE : { slots: [{ slot: 0 }, { slot: 0 }] }), async (invoke) => {
    const res = await invoke(["slots", "all"]);
    assert.equal(res.code, 1);
    assert.equal(res.calls.length, 2);
    assert.match(res.stderr, /Duplicate slot index: 0/);
  });

  // Legacy empty placeholders are rejected in non-all mode.
  await withMock((params, n) => (n === 1 ? UNKNOWN_PLAYER_STATE : { slots: [{ slot: 0 }] }), async (invoke) => {
    const res = await invoke(["slots"]);
    assert.equal(res.code, 1);
    assert.equal(res.calls.length, 2);
    assert.match(res.stderr, /Invalid item id in slot 0/);
  });
});

test("legacy slots all rejects incomplete replies on both fallback and pinned legacy paths", async () => {
  const missingOne = expectedRows([{ slot: 3, id: "minecraft:stone", count: 2 }], true, false)
    .filter((row) => row.slot !== 40);
  const incompleteCases = [
    ["empty slots array", { slots: [] }, 0],
    ["single occupied row", { slots: [{ slot: 3, id: "minecraft:stone", count: 2 }] }, 1],
    ["missing single row (slot 40)", { slots: missingOne }, 40],
  ];

  // Fallback path (unknown_tool -> script/eval).
  for (const [label, legacyReply, count] of incompleteCases) {
    await withMock((params, n) => (n === 1 ? UNKNOWN_PLAYER_STATE : legacyReply), async (invoke) => {
      const res = await invoke(["slots", "all"]);
      assert.notEqual(res.code, 0, `fallback ${label} should fail, stdout=${res.stdout}`);
      assert.equal(res.stdout, "", `fallback ${label} must not emit a success payload`);
      assert.deepEqual(res.calls.map((c) => c.name), ["player/state", "script/eval"]);
      assert.match(res.stderr, new RegExp(`expected 41 entries \\(0\\.\\.40\\), got ${count}`));
    });
  }

  // Pinned legacy path (catalog pin marks server as legacy -> direct script/eval).
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "nb-slots-legacy-incomplete-"));
  try {
    for (const [label, legacyReply, count] of incompleteCases) {
      await withMock(() => legacyReply, async (invoke, endpoint) => {
        const { catalog } = require("./catalog.cjs");
        catalog(dir, endpoint).sync({ version: "3.0.0" });
        const res = await invoke(["--cursors", dir, "slots", "all"]);
        assert.notEqual(res.code, 0, `pinned ${label} should fail, stdout=${res.stdout}`);
        assert.equal(res.stdout, "", `pinned ${label} must not emit a success payload`);
        assert.deepEqual(res.calls.map((c) => c.name), ["script/eval"]);
        assert.match(res.stderr, new RegExp(`expected 41 entries \\(0\\.\\.40\\), got ${count}`));
      });
    }
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }

  // Complete legacy slots all with placeholders and sparse legacy slots (without all) remain valid.
  const completeAll = expectedRows([{ slot: 3, id: "minecraft:stone", count: 2 }], true, false);
  await withMock((params, n) => (n === 1 ? UNKNOWN_PLAYER_STATE : { slots: completeAll }), async (invoke) => {
    const res = await invoke(["slots", "all"]);
    assert.equal(res.code, 0, res.stderr);
    assert.deepEqual(JSON.parse(res.stdout), { slots: expectedRows([{ slot: 3, id: "minecraft:stone", count: 2 }], true, true) });
  });
  await withMock((params, n) => (n === 1 ? UNKNOWN_PLAYER_STATE : { slots: [{ slot: 3, id: "minecraft:stone", count: 2 }] }), async (invoke) => {
    const res = await invoke(["slots"]);
    assert.equal(res.code, 0, res.stderr);
    assert.deepEqual(JSON.parse(res.stdout), { slots: [{ slot: 3, id: "stone", count: 2 }] });
  });
});

test("slots skips player/state when catalog pin marks server as legacy", async () => {
  const { sparse } = makeFixtures();
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "nb-slots-legacy-"));
  try {
    await withMock((params) => {
      assert.equal(params.name, "script/eval");
      return evalLegacySlotsScript(params.arguments.code, sparse);
    }, async (invoke, endpoint) => {
      const { catalog } = require("./catalog.cjs");
      catalog(dir, endpoint).sync({ version: "3.0.0" });
      const res = await invoke(["--cursors", dir, "slots", "all"]);
      assert.equal(res.code, 0, res.stderr);
      assert.equal(res.calls.length, 1);
      assert.equal(res.calls[0].name, "script/eval");
      assert.deepEqual(JSON.parse(res.stdout), { slots: expectedRows(sparse, true, true) });
    });
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test("slots never retries or falls back on errors, busy states, disconnects or ambiguous unknown_tool", async () => {
  const cases = [
    ["engine_busy", BUSY_ENGINE, "engine_busy"],
    ["transport_busy", { __raw: { result: { isError: true, content: [{ type: "text", text: JSON.stringify(TRANSPORT_BUSY) }] } } }, "transport_busy"],
    ["no_world", { __raw: { result: { isError: true, content: [{ type: "text", text: JSON.stringify(NO_WORLD) }] } } }, "no_world"],
    ["cancelRequested false", { ok: true, cancelRequested: false }, null],
    ["other unknown_tool", UNKNOWN_OTHER, "unknown_tool"],
    ["isError unknown_tool", { __raw: { result: { isError: true, content: [{ type: "text", text: JSON.stringify(UNKNOWN_PLAYER_STATE) }] } } }, "unknown_tool"],
    ["rpc_error", "rpc_error", null],
    ["disconnect", "disconnect", null],
  ];
  for (const [label, reply, expectedReason] of cases) {
    await withMock(() => reply, async (invoke) => {
      const res = await invoke(["slots"]);
      assert.equal(res.code, 1, `${label} should fail`);
      assert.equal(res.calls.length, 1, `${label} must not retry or fall back`);
      assert.equal(res.calls[0].name, "player/state");
      if (expectedReason) {
        const body = JSON.parse(res.stdout);
        assert.equal(body.reason, expectedReason);
      }
    });
  }
});

test("slots compares legacy script/eval and player/state wire sizes on identical fixtures", async () => {
  const fixtures = makeFixtures();
  const report = [];
  for (const [label, items] of Object.entries(fixtures)) {
    for (const all of [false, true]) {
      const args = all ? ["slots", "all"] : ["slots"];
      const legacy = await withMock((params, n) => {
        if (n === 1) return UNKNOWN_PLAYER_STATE;
        return evalLegacySlotsScript(params.arguments.code, items);
      }, (invoke) => invoke(args));
      const direct = await withMock(() => makePlayerState(items), (invoke) => invoke(args));
      assert.equal(legacy.code, 0, legacy.stderr);
      assert.equal(direct.code, 0, direct.stderr);
      assert.deepEqual(JSON.parse(direct.stdout), JSON.parse(legacy.stdout));
      const legacyCall = legacy.wire[1];
      const directCall = direct.wire[0];
      assert.ok(directCall.requestBytes < legacyCall.requestBytes);
      assert.ok(directCall.responseBytes > 0 && legacyCall.responseBytes > 0);
      if (!all) {
        // Without "all", legacy returns only occupied slots while player/state adds state metadata.
        assert.ok(directCall.responseBytes > legacyCall.responseBytes);
      } else if (label === "empty" || label === "sparse") {
        // With "all", legacy emits {slot:i} placeholders for empty slots; player/state omits them.
        assert.ok(directCall.responseBytes < legacyCall.responseBytes);
      } else {
        assert.ok(directCall.responseBytes > legacyCall.responseBytes);
      }
      report.push({
        fixture: label,
        mode: args.join(" "),
        legacyTool: legacyCall.name,
        legacyScriptEvals: 1,
        legacyRequestBytes: legacyCall.requestBytes,
        legacyResponseBytes: legacyCall.responseBytes,
        directTool: directCall.name,
        directScriptEvals: 0,
        directRequestBytes: directCall.requestBytes,
        directResponseBytes: directCall.responseBytes,
      });
    }
  }
  const metricsPath = process.env.NB_SLOTS_METRICS_OUT;
  if (metricsPath) {
    fs.mkdirSync(path.dirname(metricsPath), { recursive: true });
    fs.writeFileSync(metricsPath, JSON.stringify(report, null, 2) + "\n");
  }
});
