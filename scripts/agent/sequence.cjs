const fs = require("node:fs");
const path = require("node:path");
const { randomUUID } = require("node:crypto");
const { assertNotDisposableBuildPath } = require("./endpoint.cjs");

function validateGather(step) {
  const keys = ["op","item","block","count","gain","until","seconds","maxRadius","minY"];
  if (Object.keys(step).some(k => !keys.includes(k))) throw Error("Unknown option for gather");
  const blocks = Object.hasOwn(step,"count");
  if (blocks) {
    if (["item","gain","until"].some(k => Object.hasOwn(step,k))) throw Error("Use block and count alone");
  } else if (Object.hasOwn(step,"gain") === Object.hasOwn(step,"until")) throw Error("Choose gain or until");
  for (const key of blocks ? ["block"] : Object.hasOwn(step,"block") ? ["item","block"] : ["item"]) {
    const id = typeof step[key] === "string" && step[key].trim();
    if (!id || id.length > 128 || !/^(?:[a-z0-9_.-]+:)?[a-z0-9_./-]+$/.test(id) || ["air","minecraft:air"].includes(id))
      throw Error("Invalid " + key);
  }
  for (const [k,min,max] of [["count",1,2304],["gain",1,2304],["until",1,2304],["seconds",1,280],["maxRadius",1,32],["minY",-64,319]]) {
    if (Object.hasOwn(step,k) && (!Number.isInteger(step[k]) || step[k]<min || step[k]>max))
      throw Error(k + " must be an integer in " + min + ".." + max);
  }
}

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
  for (const step of steps) if (step?.op === "gather") validateGather(step);
  if (name === "plan") return {action:"plan",timeout,steps};
  return {action:"run",runId,timeout,steps,delta:full?"full":"brief"};
}

function remember(request, directory, endpoint) {
  const {runId} = request;
  if (directory) {
    assertNotDisposableBuildPath(directory, "flow journal");
    fs.mkdirSync(directory,{recursive:true});
    fs.appendFileSync(path.join(directory,"flows.jsonl"),JSON.stringify({at:Date.now(),endpoint,runId})+"\n");
  } else {
    // Preserve the ID in the caller's transcript even if the transport dies.
    console.error(JSON.stringify({runId}));
  }
}
module.exports={plan,remember};
