const {briefOutput} = require("./brief.cjs");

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

function display(value, options, catalog) {
  if (options.full || options.raw) return value;
  if (catalog) return options.brief ? briefOutput(value,{catalog}) : value.map(({name}) => ({name}));
  const projected = compact(value);
  // Slot tuples represent every slot. Do not sample them again.
  return briefOutput(projected);
}

module.exports = {display, compact};
