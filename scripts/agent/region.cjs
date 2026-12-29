const fs = require("node:fs");

const MAX_COORD = 30000000;
const MAX_CELLS = 512;
const INT_TOKEN = /^-?\d+$/;

function parseCoordinateToken(token) {
  if (typeof token !== "string" || !INT_TOKEN.test(token)) {
    throw new Error("Provide six integer coordinates");
  }
  const value = Number(token);
  if (!Number.isSafeInteger(value)) throw new Error("Provide six integer coordinates");
  return value === 0 ? 0 : value;
}

function cells(region) {
  if (!Array.isArray(region) || region.length !== 6 || !region.every(Number.isSafeInteger))
    throw new Error("Provide six integer coordinates");
  let size = 1;
  for (let k = 0; k < 3; k++) {
    if (region[k] < -MAX_COORD || region[k+3] > MAX_COORD || region[k] > region[k+3])
      throw new Error("Invalid region bounds");
    const extent = region[k+3] - region[k] + 1;
    if (extent > Math.floor(MAX_CELLS / size)) throw new Error("Region exceeds 512 cells");
    size *= extent;
  }
  return size;
}

function sameRegion(a, b) {
  return Array.isArray(a) && a.length === 6 && a.every((v, i) => v === b[i]);
}

function validate(data, region) {
  const expected = cells(region);
  if (!data || typeof data !== "object" || Array.isArray(data) ||
      typeof data.session !== "string" || !data.session ||
      typeof data.dimension !== "string" || !data.dimension ||
      !sameRegion(data.region, region) ||
      !Array.isArray(data.states) || data.states.length !== expected ||
      !data.states.every(state => typeof state === "string")) throw new Error("Invalid region snapshot");
  return expected;
}

function diff(before, after) {
  if (!before || typeof before !== "object" || Array.isArray(before))
    throw new Error("Invalid region snapshot");
  const r = before.region;
  validate(before, r);
  validate(after, r);
  if (before.session !== after.session || before.dimension !== after.dimension)
    throw new Error("World session changed, capture a new baseline");
  let i = 0, changed = 0;
  const samples = [];
  for (let x=r[0];x<=r[3];x++) for (let y=r[1];y<=r[4];y++) for (let z=r[2];z<=r[5];z++,i++) {
    if (before.states[i] === after.states[i]) continue;
    changed++;
    if (samples.length < 8) samples.push([[x,y,z],before.states[i],after.states[i]]);
  }
  return {ok:true,changed,samples};
}

async function regionCommand(save, args, read) {
  if (args.length !== (save ? 7 : 1)) throw new Error("region-save file x1 y1 z1 x2 y2 z2 or region-diff file");
  const [file,...coords] = args;
  let before = null;
  let region;
  let size;
  if (save) {
    region = coords.map(parseCoordinateToken);
    size = cells(region);
  } else {
    before = JSON.parse(fs.readFileSync(file,"utf8"));
    if (!before || typeof before !== "object" || Array.isArray(before))
      throw new Error("Invalid region snapshot");
    region = before.region;
    size = validate(before, region);
  }
  const current = await read("mc.world.regionSnapshot(" + region.join(",") + ")");
  validate(current,region);
  if (!save) return diff(before,current);
  fs.writeFileSync(file,JSON.stringify(current),{flag:"wx"});
  return {ok:true,cells:size};
}

module.exports = { regionCommand, diff, cells, validate, parseCoordinateToken };
