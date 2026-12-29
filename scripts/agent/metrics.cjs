const fs = require("node:fs");
const path = require("node:path");
const { createHash } = require("node:crypto");

function signature(tool, args) {
  return createHash("sha256").update(JSON.stringify([tool, args])).digest("hex").slice(0, 24);
}

class Metrics {
  constructor(file, stage) {
    this.file = file;
    this.cli = require("node:crypto").randomUUID();
    this.stage = stage || "default";
    if (!/^[\p{L}\p{N}_.-]{1,64}$/u.test(this.stage)) throw new Error("Invalid stage");
    fs.mkdirSync(path.dirname(file), {recursive:true});
    fs.closeSync(fs.openSync(file, "a"));
  }
  append(data) {
    fs.appendFileSync(this.file, JSON.stringify({at:Date.now(), stage:this.stage, cli:this.cli, ...data}) + "\n");
  }
  mark({tokens, modelCalls}) {
    if (tokens === undefined && modelCalls === undefined) throw new Error("Expected tokens or modelCalls");
    for (const n of [tokens, modelCalls]) {
      if (n !== undefined && (!Number.isSafeInteger(n) || n < 0)) throw new Error("Expected cumulative counters");
    }
    this.append({tokens, modelCalls});
    return {stage:this.stage, tokens, modelCalls};
  }
  async measure(tool, args, request, size) {
    const started=Date.now();
    const start = performance.now(), hash = signature(tool, args);
    let stop = "transport_error";
    try {
      const reply = await request();
      stop = reply.error || reply.result?.isError ? "mcp_error" : undefined;
      for (const entry of reply.result?.content || []) {
        if (entry.type !== "text") continue;
        try {
          const value = JSON.parse(entry.text);
          stop ||= value?.reason || value?.event || (value?.ok === false ? "failed" : undefined);
        } catch { /* Plain text has no structured reason. */ }
      }
      return reply;
    } finally {
      // A broken log must never turn a completed mutation into a retryable failure.
      try { this.append({tool, hash, started, ...(tool==='procedure/flow' && args?.runId?{runId:args.runId}:{}), ms:Math.round(performance.now()-start), bytes:size(), stop}); }
      catch (err) { console.error("Metrics write failed", err.message); }
    }
  }
  summary() {
    const stages = new Map();
    for (const line of fs.readFileSync(this.file,"utf8").split(/\r?\n/)) {
      if (!line) continue;
      const r = JSON.parse(line);
      if (!stages.has(r.stage)) stages.set(r.stage, {stage:r.stage, calls:0, bytes:0, ms:0, repeats:0,
        stops:Object.create(null), seen:new Set(), commands:new Set(), first:{}});
      const s = stages.get(r.stage);
      if (r.tool) {
        if (r.cli) s.commands.add(r.cli);
        s.calls++; s.bytes+=r.bytes; s.ms+=r.ms;
        if (s.seen.has(r.hash)) s.repeats++;
        s.seen.add(r.hash);
      }
      if (r.stop) s.stops[r.stop]=(s.stops[r.stop]||0)+1;
      for (const key of ["tokens","modelCalls"]) if (r[key] !== undefined) {
        if (s.first[key] === undefined) s.first[key]=r[key];
        else s[key]=r[key]>=s.first[key] ? r[key]-s.first[key] : null;
      }
    }
    return Array.from(stages.values(), ({seen,commands,first,...data}) => commands.size?{...data,cliWithMcp:commands.size}:data);
  }
}
module.exports={Metrics};
