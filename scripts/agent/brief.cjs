const PREVIEWS = new Map([
  ["liveLogs", { limit: 3, recent: true }],
  ["logs", { limit: 3, recent: true }],
  ["baritoneRecent", { limit: 3, recent: true }],
  ["blocks", { limit: 5 }],
  ["entities", { limit: 5 }],
  ["hostile", { limit: 5 }],
  ["passive", { limit: 5 }],
  ["samples", { limit: 5 }],
  ["states", { limit: 5 }],
  ["widgets", { limit: 5 }],
]);
const TEXT_LIMIT = 512;

function isStateEvidence(value) {
  if (Array.isArray(value)) return value.some(isStateEvidence);
  if (!value || typeof value !== "object") return false;
  return Object.entries(value).some(([key, field]) =>
    (field != null && (/count$|^total$|^remaining$|^more$/i.test(key) ||
      /reason|detail|warn|error|uncertain|unverified|partial|truncat|pending|gap|^hasMore$/i.test(key)) &&
      field !== "" && field !== false) ||
    ((key === "fresh" || key === "ok") && field === false) ||
    isStateEvidence(field));
}

function pointer(path, key) {
  return path + "/" + String(key).replace(/~/g, "~0").replace(/\//g, "~1");
}

function briefOutput(value, { catalog = false } = {}) {
  const omitted = Object.create(null);

  function visit(entry, path, key, schema) {
    if (typeof entry === "string" && entry.length > TEXT_LIMIT && (key === "lastResult" || key === "liveLogs" || path === "")) {
      // A script may serialize machine-readable progress as a string.
      try {
        const parsed = JSON.parse(entry);
        if (typeof parsed === "object") return entry;
      } catch {
        // Plain text can be previewed as-is.
      }
      const prefix = key === "liveLogs" && entry.startsWith("...\n") ? "...\n" : "";
      const preview = key === "liveLogs"
        ? prefix + entry.slice(-(TEXT_LIMIT - prefix.length)).replace(/^[\uDC00-\uDFFF]/, "")
        : entry.slice(0, TEXT_LIMIT).replace(/[\uD800-\uDBFF]$/, "");
      omitted[path] = { chars: entry.length, shown: preview.length };
      return preview;
    }
    if (Array.isArray(entry)) {
      const preview = key === "widgets" && entry.every(Array.isArray) ? null : PREVIEWS.get(key);
      const start = preview?.recent ? Math.max(0, entry.length - preview.limit) : 0;
      const end = preview ? start + preview.limit : entry.length;
      const result = [];
      for (const [index, item] of entry.entries()) {
        if ((index < start || index >= end) && !isStateEvidence(item)) continue;
        result.push(visit(item, pointer(path, index), "", schema));
      }
      if (result.length !== entry.length) omitted[path] = { entries: entry.length, shown: result.length };
      return result;
    }
    if (!entry || typeof entry !== "object") return entry;
    const result = Object.create(null);
    for (const [field, content] of Object.entries(entry)) {
      const fieldPath = pointer(path, field);
      if (schema && field === "inputSchema") {
        omitted[fieldPath] = true;
      } else if (typeof content === "string" && content.length > TEXT_LIMIT &&
          (field === "base64" || (entry.type === "image" && field === "data"))) {
        omitted[fieldPath] = { chars: content.length, shown: 0 };
      } else {
        result[field] = visit(content, fieldPath, field, false);
      }
    }
    return result;
  }

  const result = visit(value, "", "", catalog);
  if (Object.keys(omitted).length === 0) return value;
  if (result && typeof result === "object" && !Array.isArray(result) && !Object.hasOwn(result, "_brief")) {
    return { ...result, _brief: { omitted } };
  }
  return { value: result, _brief: { omitted } };
}

function briefGather(reply, step) {
  if (!reply?.runId || !reply.event || typeof reply.ok !== "boolean") return reply;
  const measured = reply.results?.[0] ?? reply;
  const out = {runId:reply.runId,event:reply.event,ok:reply.ok};
  for (const key of ["item","block","count","gain","until"])
    if (Object.hasOwn(step,key)) out[key] = measured[key] ?? step[key];
  for (const key of ["itemTarget",step.count ? "broken" : "gained","remaining"])
    if (measured[key] != null) out[key] = measured[key];
  if (reply.reason || measured.mineReason) out.reason = reply.reason ?? measured.mineReason;
  if (measured.uncertain || reply.event === "needs_check") out.uncertain = true;
  return out;
}

module.exports = { briefOutput, briefGather };
