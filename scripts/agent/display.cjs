const {briefOutput} = require("./brief.cjs");

// Project only typed game data, before packing slots and after all script decisions.
const ids = new Set(("id type biome dimension item block entity effect recipe menu containerType " +
  "input fuel output product resultItem blockId itemId recipeId entityType fluid seed hoe footing " +
  "held palette tool weapon offhand armor material expected actual missingFromIndex unknownItems expectedBlock actualBlock ingredients alternatives").split(" "));
const maps = new Set(("items inventory counts missing remaining gained required available moved stored " +
  "keep reserve need have totals materials cost deficit supplies mine more found results blocks effects taken").split(" "));
const opaque = new Set(("chat messages logs liveLogs baritoneRecent lastResult result code source scripts points " +
  "task metadata properties tags nbt args data text").split(" "));
function shortId(s) {
  return typeof s === "string" && /^minecraft:[a-z0-9_./-]+$/.test(s) ? s.slice(10) : s;
}
function projectIds(value, field = "") {
  if (opaque.has(field)) return value;
  if (Array.isArray(value)) return value.map(v => projectIds(v,field));
  if (typeof value === "string") {
    if (field === "screen") return value.replace(/^net\.minecraft\.client\.gui\.screens\.(?:inventory\.)?([A-Za-z0-9]+Screen)$/, "$1");
    return ids.has(field) || maps.has(field) ? shortId(value) : value;
  }
  if (!value || typeof value !== "object") return value;
  const out = Object.create(null);
  const rename = maps.has(field) && !Object.keys(value).some(k => k !== shortId(k) && Object.hasOwn(value,shortId(k)));
  for (const [k,v] of Object.entries(value)) out[rename ? shortId(k) : k] = projectIds(v,k);
  return out;
}

const geometry = new Set(["x","y","width","height","guiX","guiY","pxX","pxY","pxWidth","pxHeight"]);
function slots(rows) {
  // Mixed menus (buttons, text inputs) still need their geometry.
  if (!rows.length || !rows.every(r => Number.isInteger(r?.slot) && typeof r.id === "string" &&
      Number.isInteger(r.count) && typeof r.active === "boolean")) return rows;
  return rows.map(({slot,id,count,active,...rest}) => {
    const extra = Object.fromEntries(Object.entries(rest).filter(([k]) => !geometry.has(k)));
    if (!active) extra.active = false;
    const row = [slot,id,count];
    if (Object.keys(extra).length) row.push(extra);
    return row;
  });
}

function compact(value, key = "") {
  if (Array.isArray(value)) {
    if (key === "widgets") return slots(value);
    if (key === "inventory" && value.every(r => typeof r?.id === "string" &&
        Number.isInteger(r.count) && Object.keys(r).length === 2)) return value.map(r => [r.id,r.count]);
    return value.map(v => compact(v));
  }
  if (!value || typeof value !== "object") return value;
  const out = Object.create(null);
  const position = ["pos","position","playerPos"].includes(key) &&
    ["x","y","z"].every(k => Number.isFinite(value[k]));
  for (let [field,v] of Object.entries(value)) {
    if (position && ["x","y","z"].includes(field)) {
      // Keep the correct block even at a negative coordinate on a boundary.
      const round = Math.round(v*100)/100;
      if (Math.floor(round) === Math.floor(v)) v = round;
    }
    // Entity distances are floats. Keep the exact value in scripts and raw/full replies.
    if (field === "distance" && Number.isFinite(v) && v > 0 &&
        (typeof value.id === "string" || (Number.isInteger(value.id) && typeof value.type === "string"))) {
      const round = Math.round(v*100)/100;
      if (round > 0 && Math.floor(round) === Math.floor(v)) v = round;
    }
    if (field === "lastResult" && typeof v === "string" && !value.lastResultTruncated) {
      try {
        const parsed = JSON.parse(v);
        if (parsed && typeof parsed === "object") v = parsed;
      } catch { /* Plain script text. */ }
    }
    if (field === "lastError" && v === "" && value.event === "script_finished") continue;
    out[field] = compact(v, field);
  }
  return out;
}

function omitKey(obj, key) {
  if (!obj || typeof obj !== "object" || Array.isArray(obj) || !Object.hasOwn(obj, key)) return obj;
  const out = Object.create(null);
  for (const [k, v] of Object.entries(obj)) {
    if (k !== key) out[k] = v;
  }
  return out;
}

function isBusyEnvelope(value) {
  return Boolean(value && typeof value === "object" && !Array.isArray(value) &&
    value.ok === false && value.reason === "engine_busy" &&
    value.running && typeof value.running === "object" && !Array.isArray(value.running) &&
    typeof value.hint === "string" && value.hint.includes("script/abort"));
}

function projectSystemEnvelope(value, options) {
  if (!value || typeof value !== "object" || Array.isArray(value)) return value;
  const mode = options?.stripSystem;
  let out = value;
  if (isBusyEnvelope(out)) {
    const running = omitKey(out.running, "startedAtMs");
    if (running !== out.running) out = { ...out, running };
  }
  if (!mode) return out;
  if (mode === "play") {
    out = omitKey(out, "startedAtMs");
    if ((out.event === "stopped" || out.reason === "script_changed") && out.last && typeof out.last === "object") {
      const last = omitKey(out.last, "startedAtMs");
      if (last !== out.last) out = { ...out, last };
    }
    return out;
  }
  if (mode === "scriptAsync") {
    return out.started === true ? omitKey(out, "startedAtMs") : out;
  }
  if (mode === "scriptObserver") {
    if ((out.event === "stopped" || out.reason === "script_changed") && out.last && typeof out.last === "object") {
      const last = omitKey(out.last, "startedAtMs");
      return last !== out.last ? { ...out, last } : out;
    }
    return omitKey(out, "startedAtMs");
  }
  return out;
}

function display(value, options, catalog) {
  if (options.full || options.raw) return value;
  if (catalog) return options.brief ? briefOutput(value,{catalog}) : value.map(({name}) => ({name}));
  const stripped = projectSystemEnvelope(value, options);
  const projected = compact(options.keepIds ? stripped : projectIds(stripped));
  // Slot tuples represent every slot. Do not sample them again.
  return briefOutput(projected);
}

module.exports = {display, compact, projectIds, projectSystemEnvelope};
