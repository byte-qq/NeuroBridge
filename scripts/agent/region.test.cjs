const test = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const vm = require("node:vm");
const { regionCommand, diff, cells, validate, parseCoordinateToken } = require("./region.cjs");

const REGION_JS = fs.readFileSync(path.join(__dirname, "region.js"), "utf8");
const MAX_COORD = 30000000;
const MAX_Y = 2048;

function tempDir(t) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "nb-region-"));
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
  return dir;
}

function makeSnapshot(region, overrides = {}) {
  const count = cells(region);
  return {
    session: "s1",
    dimension: "minecraft:overworld",
    region: region.slice(),
    states: Array(count).fill("minecraft:stone"),
    ...overrides,
  };
}

function runRegionJs(args, snapshotFn, overrides = {}) {
  let reads = 0;
  const world = {
    getDimension: () => "minecraft:overworld",
    regionSnapshot(...coords) {
      reads++;
      return JSON.stringify(snapshotFn(...coords));
    },
    getBlock: () => "minecraft:stone",
    getBlockInfo: () => ({ id: "minecraft:stone", solid: true, liquid: false, replaceable: false, blockEntity: false, air: false, hardness: 1 }),
    ...overrides.world,
  };
  const br = {
    isIdle: () => true,
    setting: () => "false",
    ...overrides.br,
  };
  const out = vm.runInNewContext(REGION_JS, {
    ARGS: args,
    br,
    mc: {
      world,
      player: {
        getHealth: () => 20,
        getPos: () => ({ x: 0, y: 64, z: 0 }),
        canInteract: () => ({ ok: true }),
        ...overrides.player,
      },
      inv: { countItem: () => 0, findSlot: () => null, ...overrides.inv },
      gui: { isOpen: () => false, ...overrides.gui },
      waitTick: () => {},
    },
  });
  return { out: JSON.parse(out), reads };
}

test("region.cjs enforces 1/511/512/513 cell limits, endpoints, reversed axes, and huge volumes", () => {
  assert.equal(cells([0, 0, 0, 0, 0, 0]), 1);
  assert.equal(cells([0, 0, 0, 510, 0, 0]), 511);
  assert.equal(cells([0, 0, 0, 511, 0, 0]), 512);
  assert.equal(cells([0, 0, 0, 7, 7, 7]), 512);
  assert.equal(cells([-MAX_COORD, -MAX_COORD, -MAX_COORD, -MAX_COORD, -MAX_COORD, -MAX_COORD]), 1);
  assert.equal(cells([MAX_COORD, MAX_COORD, MAX_COORD, MAX_COORD, MAX_COORD, MAX_COORD]), 1);

  for (const bad of [
    [0, 0, 0, 512, 0, 0],
    [0, 0, 0, 8, 7, 7],
    [10, 0, 0, 9, 0, 0],
    [10, 0, 10, 9, 0, 9],
    [-MAX_COORD, -MAX_COORD, -MAX_COORD, MAX_COORD, MAX_COORD, MAX_COORD],
    [MAX_COORD + 1, 0, 0, MAX_COORD + 1, 0, 0],
    [-MAX_COORD - 1, 0, 0, -MAX_COORD - 1, 0, 0],
    [0, 0, 0, 0, 0],
    [0, 0, 0, 0, 0, 0.5],
    [0, 0, 0, 0, 0, NaN],
    [0, 0, 0, 0, 0, Infinity],
  ]) {
    assert.throws(() => cells(bad), JSON.stringify(bad));
  }
});

test("region.cjs rejects empty and malformed CLI tokens without reading world or writing files", async (t) => {
  const dir = tempDir(t);
  const file = path.join(dir, "base.json");
  let reads = 0;
  const read = async () => { reads++; return {}; };

  for (const token of ["", " ", "1.0", "1.5", "1e2", "0x10", "+1", "1abc", "NaN", "Infinity"]) {
    assert.throws(() => parseCoordinateToken(token), JSON.stringify(token));
    await assert.rejects(() => regionCommand(true, [file, token, "0", "0", "0", "0", "0"], read));
  }
  assert.equal(parseCoordinateToken("-0"), 0);
  await assert.rejects(() => regionCommand(true, [file, "10", "0", "10", "9", "0", "9"], read));
  assert.equal(reads, 0);
  assert.equal(fs.existsSync(file), false);
});

test("region.cjs validates malformed baselines before reading world and preserves exclusive writes", async (t) => {
  const dir = tempDir(t);
  const file = path.join(dir, "baseline.json");
  let reads = 0;
  const read = async () => { reads++; return {}; };

  for (const bad of [
    "null",
    "[]",
    "{\"region\":[0,0,0,0,0,0]}",
    "{\"session\":1,\"dimension\":\"w\",\"region\":[0,0,0,0,0,0],\"states\":[\"air\"]}",
    "{\"session\":\"s\",\"dimension\":\"\",\"region\":[0,0,0,0,0,0],\"states\":[\"air\"]}",
    "{\"session\":\"s\",\"dimension\":\"w\",\"region\":[1,0,0,0,0,0],\"states\":[\"air\"]}",
    "{\"session\":\"s\",\"dimension\":\"w\",\"region\":[0,0,0,512,0,0],\"states\":[]}",
    "{\"session\":\"s\",\"dimension\":\"w\",\"region\":[0,0,0,1,0,0],\"states\":[\"air\"]}",
    "{\"session\":\"s\",\"dimension\":\"w\",\"region\":[0,0,0,0,0,0],\"states\":[123]}",
    "{broken",
  ]) {
    fs.writeFileSync(file, bad);
    await assert.rejects(() => regionCommand(false, [file], read), bad);
  }
  assert.equal(reads, 0);

  const region = [1, 2, 3, 2, 3, 3];
  const saveFile = path.join(dir, "saved.json");
  const initial = makeSnapshot(region);
  const saved = await regionCommand(true, [saveFile, ...region.map(String)], async () => initial);
  assert.deepEqual(saved, { ok: true, cells: 4 });
  await assert.rejects(() => regionCommand(true, [saveFile, ...region.map(String)], async () => initial));
  assert.deepEqual(JSON.parse(fs.readFileSync(saveFile, "utf8")), initial);
  const changed = makeSnapshot(region, { states: ["minecraft:dirt", ...initial.states.slice(1)] });
  assert.deepEqual(await regionCommand(false, [saveFile], async () => changed), {
    ok: true,
    changed: 1,
    samples: [[[1, 2, 3], "minecraft:stone", "minecraft:dirt"]],
  });
});

test("region.cjs maps exact changed coordinates in x/y/z order and rejects session/dimension mismatches", () => {
  const region = [10, 64, -2, 11, 65, -1];
  const before = makeSnapshot(region);
  const afterStates = before.states.slice();
  // x=10,y=64,z=-2 -> 0; x=10,y=64,z=-1 -> 1; x=10,y=65,z=-2 -> 2; x=11,y=64,z=-1 -> 5
  afterStates[1] = "minecraft:dirt";
  afterStates[5] = "minecraft:cobblestone";
  const after = { ...before, states: afterStates };
  assert.deepEqual(diff(before, after), {
    ok: true,
    changed: 2,
    samples: [
      [[10, 64, -1], "minecraft:stone", "minecraft:dirt"],
      [[11, 64, -1], "minecraft:stone", "minecraft:cobblestone"],
    ],
  });

  assert.throws(() => diff(before, { ...after, session: "other" }));
  assert.throws(() => diff(before, { ...after, dimension: "minecraft:the_nether" }));
  assert.throws(() => validate({ ...before, states: ["minecraft:stone"] }, region));
  assert.throws(() => validate({ ...before, states: Array(8).fill(null) }, region));

  const manyRegion = [0, 0, 0, 9, 0, 0];
  const manyBefore = makeSnapshot(manyRegion);
  const manyAfter = makeSnapshot(manyRegion, { states: Array(10).fill("minecraft:dirt") });
  const capped = diff(manyBefore, manyAfter);
  assert.equal(capped.changed, 10);
  assert.equal(capped.samples.length, 8);
  assert.deepEqual(capped.samples[0], [[0, 0, 0], "minecraft:stone", "minecraft:dirt"]);
  assert.deepEqual(capped.samples[7], [[7, 0, 0], "minecraft:stone", "minecraft:dirt"]);
});

test("bundled region.js preserves conservative Y guard, cell limits, and rejects invalid inputs before reading", () => {
  for (const bad of [
    [0, 0, 0, 512, 0, 0],
    [0, 0, 0, 8, 7, 7],
    [10, 0, 10, 9, 0, 9],
    [-MAX_COORD, -MAX_Y, -MAX_COORD, MAX_COORD, MAX_Y, MAX_COORD],
    [0, MAX_Y + 1, 0, 0, MAX_Y + 1, 0],
    [0, -MAX_Y - 1, 0, 0, -MAX_Y - 1, 0],
    [0, 0, 0, 0, 0, 0.5],
    [0, 0, 0, 0, 0, NaN],
    [0, 0, 0, 0, 0, Infinity],
  ]) {
    let called = false;
    assert.throws(() => runRegionJs({ region: bad }, () => { called = true; return {}; }), JSON.stringify(bad));
    assert.equal(called, false);
  }

  const ok = [0, 0, 0, 511, 0, 0];
  const { out, reads } = runRegionJs({ region: ok, action: "count" }, () => ({
    session: "s1",
    dimension: "minecraft:overworld",
    region: ok,
    states: Array(512).fill("minecraft:stone"),
    ids: Array(512).fill("minecraft:stone"),
  }));
  assert.equal(reads, 1);
  assert.deepEqual(out, { ok: true, counts: { "minecraft:stone": 512 } });

  for (const r of [
    [0, 0, 0, 0, 0, 0],
    [0, 0, 0, 510, 0, 0],
    [-MAX_COORD, -MAX_Y, -MAX_COORD, -MAX_COORD, -MAX_Y, -MAX_COORD],
    [MAX_COORD, MAX_Y, MAX_COORD, MAX_COORD, MAX_Y, MAX_COORD],
  ]) {
    const count = cells(r);
    const res = runRegionJs({ region: r, action: "count" }, () => ({
      session: "s1",
      dimension: "minecraft:overworld",
      region: r,
      states: Array(count).fill("minecraft:stone"),
      ids: Array(count).fill("minecraft:stone"),
    }));
    assert.equal(res.reads, 1);
    assert.deepEqual(res.out, { ok: true, counts: { "minecraft:stone": count } });
  }

  let calls = 0;
  const diffRegion = [10, 64, -2, 11, 64, -1];
  const diffRes = runRegionJs({ region: diffRegion, action: "diff", ticks: 1 }, () => {
    calls++;
    const states = calls === 1
      ? ["minecraft:stone", "minecraft:stone", "minecraft:stone", "minecraft:stone"]
      : ["minecraft:stone", "minecraft:dirt", "minecraft:stone", "minecraft:stone"];
    return { session: "s1", dimension: "minecraft:overworld", region: diffRegion, states, ids: states };
  });
  assert.deepEqual(diffRes.out, {
    ok: true,
    unsupported: 0,
    samples: [[[10, 64, -1], "minecraft:stone", "minecraft:dirt"]],
    changed: 1,
  });

  calls = 0;
  const changedSession = runRegionJs({ region: [0, 0, 0, 0, 0, 0], action: "diff", ticks: 1 }, () => ({
    session: ++calls === 1 ? "s1" : "s2",
    dimension: "minecraft:overworld",
    region: [0, 0, 0, 0, 0, 0],
    states: ["minecraft:stone"],
    ids: ["minecraft:stone"],
  }));
  assert.equal(changedSession.out.ok, false);
  assert.equal(changedSession.out.reason, "world_changed");

  assert.throws(() => runRegionJs({ region: [0, 0, 0, 1, 0, 0], action: "count" }, () => ({
    session: "s1",
    dimension: "minecraft:overworld",
    region: [0, 0, 0, 1, 0, 0],
    states: ["minecraft:stone"],
    ids: ["minecraft:stone"],
  })));
  assert.throws(() => runRegionJs({ region: [0, 0, 0, 0, 0, 0], action: "count" }, () => ({
    session: "s1",
    dimension: "minecraft:overworld",
    states: ["minecraft:stone"],
    ids: ["minecraft:stone"],
  })));
  assert.throws(() => runRegionJs({ region: [0, 0, 0, 0, 0, 0], action: "count" }, () => ({
    session: "s1",
    dimension: "minecraft:overworld",
    region: [1, 0, 0, 1, 0, 0],
    states: ["minecraft:stone"],
    ids: ["minecraft:stone"],
  })));
  assert.throws(() => runRegionJs({ region: [0, 0, 0, 0, 0, 0], action: "count" }, () => ({
    session: "s1",
    dimension: "minecraft:overworld",
    region: [0, 0, 0, 0, 0, 0],
    states: [123],
    ids: ["minecraft:stone"],
  })));
});

test("region.js walk uses br.protectedApproach and rechecks session after arrival", () => {
  let snapCount = 0;
  let reachable = false;
  let broken = 0;
  const calls = [];
  const res = runRegionJs(
    { action: "replace", region: [1, 64, 1, 1, 64, 1], from: "minecraft:stone", to: "minecraft:dirt", walk: true },
    () => ({
      session: ++snapCount === 1 ? "s1" : "s2",
      dimension: "minecraft:overworld",
      region: [1, 64, 1, 1, 64, 1],
      states: ["minecraft:stone"],
      ids: ["minecraft:stone"],
    }),
    {
      br: {
        isIdle: () => true,
        setting: () => "false",
        protectedApproach: (x, y, z, r, t, s) => {
          calls.push([x, y, z, r, t, s]);
          reachable = true;
          return { ok: true };
        },
        cancel: () => { throw new Error("must not call unowned br.cancel"); },
      },
      player: {
        getHealth: () => 20,
        getPos: () => ({ x: 0, y: 64, z: 0 }),
        canInteract: () => ({ ok: reachable }),
        breakBlockAt: () => { broken++; return { ok: true }; },
      },
      inv: { countItem: () => 2, findSlot: () => ({ inv: 2 }) },
    }
  );
  assert.deepEqual(calls, [[1, 64, 1, 2, 20, 5]]);
  assert.equal(res.out.ok, false);
  assert.equal(res.out.reason, "world_changed");
  assert.equal(broken, 0);

  const foreign = runRegionJs(
    { action: "replace", region: [1, 64, 1, 1, 64, 1], from: "minecraft:stone", to: "minecraft:dirt", walk: true },
    () => ({
      session: "s1",
      dimension: "minecraft:overworld",
      region: [1, 64, 1, 1, 64, 1],
      states: ["minecraft:stone"],
      ids: ["minecraft:stone"],
    }),
    {
      br: {
        isIdle: () => true,
        setting: () => "false",
        protectedApproach: () => ({ ok: false, reason: "navigation_changed" }),
        cancel: () => { throw new Error("must not call unowned br.cancel"); },
      },
      player: {
        getHealth: () => 20,
        getPos: () => ({ x: 0, y: 64, z: 0 }),
        canInteract: () => ({ ok: false }),
      },
      inv: { countItem: () => 2, findSlot: () => ({ inv: 2 }) },
    }
  );
  assert.equal(foreign.out.ok, false);
  assert.equal(foreign.out.reason, "navigation_changed");
});
