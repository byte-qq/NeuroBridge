const fs = require("node:fs");
const path = require("node:path");
const { randomUUID } = require("node:crypto");

function plan(name, input, full = false) {
  if (!input || typeof input !== "object" || Array.isArray(input)) throw Error("Expected plan object");
  const {runId = randomUUID(), timeout = 280, ...body} = input;
  if (!/^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/i.test(runId)) throw Error("Expected UUID");
  if (!Number.isInteger(timeout) || timeout < 1 || timeout > 300) throw Error("Expected timeout 1..300");
  let steps;
  if (name === "exit") {
    const {exit,home,radius=2,maxDy=1,dig=true}=body;
    if (Object.keys(body).some(k=>!["exit","home","radius","maxDy","dig"].includes(k)))
      throw Error("Expected exit, home, dig, radius, maxDy, timeout and runId only");
    function position(p) {
      if (typeof p==="string" && /^\$point:[a-zA-Z0-9_-]+$/.test(p)) return p;
      if (typeof p==="string" && p.startsWith("[")) p=JSON.parse(p);
      if (!Array.isArray(p)||p.length!==3||!p.every(Number.isSafeInteger)) throw Error("Expected [x,y,z] or $point:name");
      return p;
    }
    if (![radius,maxDy].every(v=>Number.isInteger(v)&&v>=0&&v<=8)) throw Error("Expected radius and maxDy in 0..8");
    if (typeof dig!=="boolean") throw Error("Expected boolean dig");
    steps=[dig ? {op:"mine_exit",position:position(exit)} : {op:"goto",position:position(exit),radius:1,maxDy:1},
           {op:"goto",position:position(home),radius,maxDy}];
  } else if (name === "sequence" || name === "plan") {
    if (Object.keys(body).some(k => k !== "steps")) throw Error("Expected steps, runId and timeout only");
    steps = body.steps;
  } else {
    if (Object.hasOwn(body,"op")) throw Error("Unexpected op");
    if (typeof body.station === "string" && body.station.startsWith("[")) body.station = JSON.parse(body.station);
    steps = [{op:name,...body}];
  }
  if (!Array.isArray(steps) || steps.length < 1 || steps.length > 32) throw Error("Expected 1-32 steps");
  if (name === "plan") return {action:"plan",timeout,steps};
  return {action:"run",runId,timeout,steps,delta:full?"full":"brief"};
}

function remember(request, directory, endpoint) {
  const {runId} = request;
  if (directory) {
    fs.mkdirSync(directory,{recursive:true});
    fs.appendFileSync(path.join(directory,"flows.jsonl"),JSON.stringify({at:Date.now(),endpoint,runId})+"\n");
  } else {
    // Preserve the ID in the caller's transcript even if the transport dies.
    console.error(JSON.stringify({runId}));
  }
}
module.exports={plan,remember};
