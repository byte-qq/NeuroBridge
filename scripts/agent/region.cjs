const fs = require("node:fs");

function cells(region) {
  if (!Array.isArray(region) || region.length !== 6 || !region.every(Number.isSafeInteger))
    throw new Error("Provide six integer coordinates");
  let size = 1;
  for (let k=0;k<3;k++) {
    if (region[k] < -30000000 || region[k+3] > 30000000 || region[k] > region[k+3])
      throw new Error("Invalid region bounds");
    size *= region[k+3] - region[k] + 1;
  }
  if (size > 512) throw new Error("Region exceeds 512 cells");
  return size;
}

function validate(data, region) {
  if (!data || !data.session || !data.dimension || JSON.stringify(data.region) !== JSON.stringify(region) ||
      !Array.isArray(data.states) || data.states.length !== cells(region) ||
      !data.states.every(state => typeof state === "string")) throw new Error("Invalid region snapshot");
}

function diff(before, after) {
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
  const before = save ? null : JSON.parse(fs.readFileSync(file,"utf8"));
  const region = save ? coords.map(Number) : before.region;
  const size = cells(region);
  const current = await read("mc.world.regionSnapshot(" + region.join(",") + ")");
  validate(current,region);
  if (!save) return diff(before,current);
  fs.writeFileSync(file,JSON.stringify(current),{flag:"wx"});
  return {ok:true,cells:size};
}

module.exports = { regionCommand, diff };
