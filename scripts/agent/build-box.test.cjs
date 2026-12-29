const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const test = require("node:test");
const vm = require("node:vm");

const file = path.resolve(__dirname, "../../skills/neurobridge-play/scripts/build_box.js");
const template = new vm.Script(fs.readFileSync(file, "utf8"), { filename: file });
const cell = { x1: 0, y1: 0, z1: 0, x2: 0, y2: 0, z2: 0 };
const cube = { ...cell, x1: 2, y1: 2, z1: 2 };
const cobble = "minecraft:cobblestone";
const stone = "minecraft:stone";

function run(args, initial = {}, { interact = () => true, stock = true } = {}) {
  const blocks = new Map(Object.entries(initial));
  const writes = [], logs = [];
  let selected;
  const mc = {
    log: text => logs.push(JSON.parse(text)),
    gui: { isOpen: () => false },
    world: { getBlock: (...xyz) => blocks.get(xyz.join()) ?? "minecraft:air" },
    inv: {
      findSlot(id) { selected = id; return stock ? { inv: 1 } : null; },
      selectHotbar: slot => slot === 1
    },
    player: {
      getX: () => -1, getY: () => 0, getZ: () => 0, distanceTo: () => 3,
      canInteract: (...xyz) => ({ ok: interact(blocks, xyz.join()) }),
      breakBlockAt(x, y, z, wait) {
        assert.equal(wait, true);
        const key = [x, y, z].join();
        writes.push(["break", key]);
        return { ok: blocks.delete(key) };
      },
      placeBlockAt(...xyz) {
        const key = xyz.join();
        writes.push(["place", key]);
        assert.equal(blocks.has(key), false);
        blocks.set(key, selected);
        return { ok: true };
      }
    }
  };
  template.runInNewContext({ ARGS: args, mc }, { timeout: 1000 });
  assert.equal(logs.length, 1);
  return { report: logs[0], blocks, writes };
}

test("build_box normalizes reversed bounds and verifies solid and hollow cells separately", () => {
  const solid = run(cube);
  assert.equal(solid.report.placed, 27);
  assert.equal(solid.blocks.get("1,1,1"), cobble);
  const shell = run({ ...cube, hollow: true, replace: true }, { "1,1,1": stone });
  assert.equal(shell.report.ok, true);
  assert.deepEqual(shell.report.bounds, { ...cell, x2: 2, y2: 2, z2: 2 });
  assert.equal(shell.report.placed, 26);
  assert.equal(shell.writes.length, 26);
  assert.equal(shell.blocks.get("1,1,1"), stone);
  assert.equal([...shell.blocks.values()].filter(id => id === cobble).length, 26);
});

test("build_box replace is opt-in and skips already matching blocks", () => {
  const args = { ...cell, x2: 1, block: "stone" };
  const initial = { "0,0,0": cobble, "1,0,0": stone };
  const keep = run(args, initial);
  assert.deepEqual(keep.writes, []);
  assert.equal(keep.report.ok, false);
  assert.equal(keep.report.missing, 1);
  const replace = run({ ...args, replace: true }, initial);
  assert.deepEqual(replace.writes, [["break", "0,0,0"], ["place", "0,0,0"]]);
  assert.equal(replace.report.ok, true);
  assert.equal(replace.blocks.get("0,0,0"), stone);
});

test("build_box replace rechecks access and block identity before breaking", () => {
  for (const interact of [() => false, (blocks, key) => {
    blocks.set(key, "minecraft:chest");
    return true;
  }]) {
    const result = run({ ...cell, replace: true }, { "0,0,0": stone }, { interact });
    assert.deepEqual(result.writes, []);
    assert.equal(result.report.missing, 1);
  }
});

test("build_box clearGrass also visits the hollow interior before placement", () => {
  const result = run({ ...cube, hollow: true, clearGrass: true }, { "1,1,1": "minecraft:fern" });
  assert.deepEqual(result.writes[0], ["break", "1,1,1"]);
  assert.equal(result.report.grassCleared, 1);
  assert.equal(result.blocks.has("1,1,1"), false);
  assert.equal(result.report.ok, true);
});

test("build_box reports missing stock and rejects invalid bounds or passes without writes", () => {
  const empty = run(cell, {}, { stock: false });
  assert.equal(empty.report.outOfStock, true);
  assert.equal(empty.report.missing, 1);
  assert.equal(empty.report.ok, false);
  for (const invalid of [{ x2: 125 }, { y1: 0.5 }, { passes: 0 }, { passes: 4 }]) {
    const result = run({ ...cell, ...invalid });
    assert.deepEqual(result.writes, []);
    assert.equal(result.report.reason, "invalid_argument");
  }
});
