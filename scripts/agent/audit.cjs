// Read-only offline accounting. Never copy prompts or command text to the report.
const fs=require("node:fs");
function read(file) {
  return fs.readFileSync(file,"utf8").replace(/^\uFEFF/,"").split(/\r?\n/).filter(Boolean).map(JSON.parse);
}
function directUsage(row) {
  if (row.type !== "token_usage_record" || !row.payload || typeof row.payload !== "object") return null;
  const usage = Object.hasOwn(row.payload, "usage") ? row.payload.usage : row.payload;
  return usage && typeof usage === "object" ? usage : null;
}
function fallbackUsage(row) {
  if (row.type !== "event_msg" || row.payload?.type !== "token_count") return null;
  const usage = row.payload.info?.last_token_usage;
  return usage && typeof usage === "object" ? usage : null;
}
function report(log,rollout,interval) {
  const {start,end,completed,stage}=interval;
  if (!Number.isSafeInteger(start) || !Number.isSafeInteger(end) || start>=end ||
      !Number.isSafeInteger(completed) || completed<0 || !stage) throw Error("Invalid interval");
  const exclude=interval.exclude ?? [];
  if (!Array.isArray(exclude)) throw Error("Invalid exclusion intervals");
  for (const item of exclude) {
    if (!item || typeof item !== "object" || !Number.isSafeInteger(item.start) ||
        !Number.isSafeInteger(item.end) || item.start>=item.end) {
      throw Error("Invalid exclusion interval");
    }
  }
  const within=t=>t>=start && t<end && !exclude.some(item=>t>=item.start && t<item.end);
  const crossing=log.filter(r=>r.tool && r.stage===stage && Number.isFinite(r.started) &&
    r.started<end && r.at>=start && (r.started<start || r.at>=end ||
      exclude.some(item=>r.started<item.end && r.at>=item.start && !(r.started>=item.start && r.at<item.end))));
  const rows=log.filter(r=>within(r.at)&&r.stage===stage);
  const calls=rows.filter(r=>r.tool);
  const commands=new Set(calls.map(r=>r.cli).filter(Boolean));
  const events=rollout.filter(r=>within(Date.parse(r.timestamp)));
  const direct=events.filter(r=>directUsage(r)!==null);
  const fallback=events.filter(r=>fallbackUsage(r)!==null)
    .map(r=>({timestamp:r.timestamp,payload:{usage:fallbackUsage(r)}}));
  const records=(direct.length?direct:fallback).sort((a,b)=>Date.parse(a.timestamp)-Date.parse(b.timestamp));
  const sums={fresh:0,cached:0,output:0};
  const spikes=[];
  // Each phase has its own baseline. A shorter prompt may be a context reset.
  const cache={baselineFresh:0,growthFresh:0,overlapFresh:0,shrinks:0,drops:[]};
  let previous;
  for(const record of records) {
    const {input_tokens:i,cached_input_tokens:c,output_tokens:o}=record.payload.usage ?? record.payload;
    if (![i,c,o].every(n=>Number.isSafeInteger(n)&&n>=0)||c>i) throw Error("Invalid token usage");
    sums.fresh+=i-c;
    sums.cached+=c;
    sums.output+=o;
    const fresh=i-c;
    const inputDelta=previous ? i-previous.input : null;
    const cachedDelta=previous ? c-previous.cached : null;
    const overlapFresh=previous ? Math.max(0,Math.min(previous.input,i)-c) : null;
    if (!previous) cache.baselineFresh=fresh;
    else {
      cache.growthFresh+=fresh-overlapFresh;
      cache.overlapFresh+=overlapFresh;
      if (inputDelta<0) cache.shrinks++;
      if (cachedDelta<=-4096) cache.drops.push({time:record.timestamp,inputDelta,cachedDelta,fresh});
    }
    if (fresh>=4096) spikes.push({time:record.timestamp,fresh,inputDelta,cachedDelta,overlapFresh});
    previous={input:i,cached:c};
  }
  const total=sums.fresh+sums.output;
  const tools=events.filter(r=>r.type==="response_item" && ["custom_tool_call","function_call"].includes(r.payload.type));
  const hashes=calls.map(c=>c.hash).filter(Boolean);
  const checks=calls.filter(r=>["status","health","world/snapshot","script/status","baritone/status","tools/list"].includes(r.tool));
  const seen=new Set();
  let repeatedChecks=0;
  for (const {hash} of checks) {
    if (!hash) continue;
    if (seen.has(hash)) repeatedChecks++;
    seen.add(hash);
  }
  const runs=[...new Set(calls.map(r=>r.runId).filter(Boolean))];
  const incomplete=!direct.length||crossing.length>0||!calls.length||calls.some(c=>!c.cli)||interval.complete!==true;
  return {stage,seconds:(end-start)/1000,completed,mcp:calls.length,cliWithMcp:commands.size||null,
    flows:runs.length,runIds:runs,crossingCalls:crossing.length,
    checks:checks.length,repeatedChecks,repeatedCheckShare:checks.length?repeatedChecks/checks.length:null,
    metadata:rows.length-calls.length,
    repeatedArguments:hashes.length-new Set(hashes).size,bytes:calls.reduce((n,r)=>n+r.bytes,0),
    codexToolCalls:tools.length,modelResponses:records.length,...sums,total,spikes,cache,
    coverage:incomplete?"unverified":"operator-confirmed",
    stagesPer100k:total && !incomplete?Math.round(completed*1e7/total)/100:null};
}
if(require.main===module){
  const [metrics,session,intervals]=process.argv.slice(2);
  if (!intervals) throw Error("Expected calls.jsonl rollout.jsonl intervals.json");
  const a=read(metrics),b=read(session);
  console.log(JSON.stringify(JSON.parse(fs.readFileSync(intervals,"utf8").replace(/^\uFEFF/,"")).map(i=>report(a,b,i)),null,2));
}
module.exports={report};
