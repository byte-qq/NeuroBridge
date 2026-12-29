const test=require("node:test");
const assert=require("node:assert/strict");
const fs=require("node:fs");
const path=require("node:path");
const os=require("node:os");
const crypto=require("node:crypto");
const {plan,remember}=require("./sequence.cjs");
const {catalog,search}=require("./catalog.cjs");

function dir(t) {
  const d=fs.mkdtempSync(path.join(os.tmpdir(),"nb-sequence-"));
  t.after(()=>fs.rmSync(d,{recursive:true,force:true}));
  return d;
}

test("usage audit separates cached input and watch metadata from calls",()=>{
  const {report}=require("./audit.cjs");
  const calls=[{tool:"script/library",cli:"1",at:1,stage:"play",bytes:1},
    {tool:"script/watch",cli:"1",at:2,stage:"play",bytes:2},{at:2,stage:"play",stop:"verified"}];
  const event={type:"token_usage_record",timestamp:new Date(2).toISOString(),
    payload:{usage:{input_tokens:1000,cached_input_tokens:900,output_tokens:20,reasoning_output_tokens:10}}};
  const r=report(calls,[event],{stage:"play",start:0,end:3,completed:1});
  assert.equal(r.total,120);
  assert.equal(r.cliWithMcp,1);
  assert.equal(r.mcp,2);
  assert.equal(r.coverage,"unverified");
});
test("single operation uses a pinned flow with an explicit deadline",t=>{
  const d=dir(t);
  const p=plan("smelt",{station:"[1,2,3]",input:"raw_iron",count:10,timeout:140});
  assert.equal(p.delta,"brief");
  assert.deepEqual(p.steps,[{op:"smelt",station:[1,2,3],input:"raw_iron",count:10}]);
  remember(p,d,{port:25741});
  const saved=JSON.parse(fs.readFileSync(path.join(d,"flows.jsonl")));
  assert.equal(saved.runId,p.runId);
  assert.equal(plan("sequence",{steps:p.steps,runId:p.runId},true).delta,"full");
  assert.throws(()=>plan("sequence",{steps:[]}));
  assert.throws(()=>plan("store",{op:"craft"}));
  assert.throws(()=>plan("sequence",{steps:p.steps,timeout:301}));
});

test("preview does not issue a run ID and preserves supply",()=>{
  const steps=[{op:"smelt",station:[1,2,3],input:"raw_iron",count:16,fuel:"coal",supply:{reserve:{coal:1}}}];
  assert.deepEqual(plan("plan",{steps}),{action:"plan",timeout:280,steps});
  assert.throws(()=>plan("plan",{steps,execute:true}));
  assert.deepEqual(plan("sequence",{steps}).steps,steps);
});

test("catalog validates bytes and endpoint and falls back on damage or changed server",t=>{
  const d=dir(t),file=path.join(d,"catalog.json");
  const tools=[{name:"inv/furnaceLoad",description:"Heat ore",inputSchema:{properties:{fuel:{}}}}];
  const bytes=JSON.stringify(tools);
  fs.writeFileSync(file,bytes);
  const c=catalog(d,{port:1},file);
  const h={version:"test",catalogHash:crypto.createHash("sha256").update(bytes).digest("hex")};
  assert.equal(c.read(),undefined);
  assert.equal(c.sync({version:"0.9.0"}),false);
  assert.equal(c.legacy(),true);
  assert.ok(c.sync(h));
  assert.equal(c.legacy(),false);
  assert.deepEqual(c.read(),tools);
  assert.equal(search(c.read(),"heat fuel")[0].name,tools[0].name);
  assert.equal(catalog(d,{port:2},file).read(),undefined);
  fs.appendFileSync(file," ");
  assert.equal(c.read(),undefined);
  assert.equal(c.sync({...h,catalogHash:"new"}),false);
  fs.writeFileSync(file,bytes);
  assert.equal(c.read(),undefined);
});

test("audit flags calls crossing an interval and counts repeated checks separately",()=>{
  const {report}=require("./audit.cjs");
  const call={stage:"game",tool:"health",hash:"a",started:1,at:2,bytes:5,cli:"1"};
  const usage={input_tokens:100,cached_input_tokens:25,output_tokens:25};
  const records=[{type:"token_usage_record",timestamp:new Date(2).toISOString(),payload:{usage}}];
  const phase={stage:"game",start:1,end:5,completed:2,complete:true};
  const r=report([call,call],records,phase);
  assert.equal(r.repeatedCheckShare,0.5);
  assert.equal(r.stagesPer100k,2000);
  const cut=report([call,{...call,at:5}],records,phase);
  assert.equal(cut.crossingCalls,1);
  assert.equal(cut.stagesPer100k,null);
});

test("packaged skill version excludes sentence punctuation",t=>{
  const d=dir(t),file=path.join(d,"catalog.json"),skill=path.join(d,"SKILL.md");
  const bytes=JSON.stringify([{name:"health",inputSchema:{}}]);
  fs.writeFileSync(file,bytes);
  fs.writeFileSync(skill,"Use NeuroBridge 1.0.0. Check the client.");
  const c=catalog(d,{port:2},file,skill);
  const catalogHash=crypto.createHash("sha256").update(bytes).digest("hex");
  assert.ok(c.sync({version:"1.0.0",catalogHash}));
  assert.equal(c.sync({version:"0.9.0",catalogHash}),false);
  assert.equal(c.read(),undefined);
});

test("iron example is the documented production sequence",()=>{
  const text=fs.readFileSync(path.join(__dirname,"examples/iron-cycle.json"),"utf8");
  const docs=fs.readFileSync(path.join(__dirname,"../../docs/gameplay.md"),"utf8");
  assert.ok(docs.replaceAll("\r","").includes(text.replaceAll("\r","").trim()));
  const p=plan("sequence",JSON.parse(text));
  assert.deepEqual(p.steps.map(s=>s.op),["gather","travel","smelt","visit","craft","store"]);
});

test("exit uses one journal and restricts excavation to the first leg",()=>{
  const args={exit:"$point:mine_exit",home:"[52,65,378]"};
  assert.deepEqual(plan("exit",args).steps,[
    {op:"mine_exit",position:args.exit},
    {op:"goto",position:[52,65,378],radius:2,maxDy:1}]);
  for (const bad of [{exit:null},{home:[1,2]},{dig:"false"},{allowWater:true},{radius:9},{maxDy:-1}])
    assert.throws(()=>plan("exit",{...args,...bad}));
});

test("audit separates growth, cache drops and shrinking prompts within each phase",()=>{
  const {report}=require("./audit.cjs");
  const rows=[[99000,0],[10000,9000],[10500,4000],[2000,1000],[13000,4000]]
    .map(([input_tokens,cached_input_tokens],i)=>({type:"token_usage_record",timestamp:new Date(i).toISOString(),
      payload:{usage:{input_tokens,cached_input_tokens,output_tokens:1}}}));
  const r=report([],rows,{stage:"play",start:1,end:5,completed:0});
  assert.equal(r.cache.baselineFresh,1000);
  assert.equal(r.cache.overlapFresh,7000);
  assert.equal(r.cache.growthFresh,9500);
  assert.equal(r.cache.shrinks,1);
  assert.equal(r.cache.drops.length,1);
  assert.equal(r.spikes[0].cachedDelta,-5000);
  assert.equal(r.spikes[1].overlapFresh,0);
  assert.equal(r.total,17504);
  assert.equal(r.stagesPer100k,null);
});

test("audit matches shared token-source fixture per window without mixing or double counting",()=>{
  const {report}=require("./audit.cjs");
  const fixture=JSON.parse(fs.readFileSync(path.join(__dirname,"../../src/test/resources/token_sources.json"),"utf8"));
  for (const [name,spec] of Object.entries(fixture.windows)) {
    const start=Date.parse(spec.window.start);
    const end=Date.parse(spec.window.end);
    const exclude=spec.window.exclude?.map(item=>({start:Date.parse(item.start),end:Date.parse(item.end)}));
    const calls=[{stage:name,tool:"status",cli:"1",at:start,bytes:10,hash:"h1"}];
    const r=report(calls,fixture.rollout,{stage:name,start,end,completed:1,complete:true,...(exclude?{exclude}:{})});
    assert.equal(r.modelResponses,spec.expected.responses,name);
    assert.equal(r.fresh,spec.expected.fresh,name);
    assert.equal(r.cached,spec.expected.cached,name);
    assert.equal(r.output,spec.expected.output,name);
    assert.equal(r.total,spec.expected.total,name);
    assert.equal(r.coverage,(name==="fallback_only"||name==="excluded_records")?"unverified":"operator-confirmed",name);
  }
  const malformed=[{type:"token_usage_record",timestamp:new Date(2).toISOString(),payload:{usage:null}},
    {type:"event_msg",timestamp:new Date(2).toISOString(),payload:{type:"token_count",info:{last_token_usage:{input_tokens:20,cached_input_tokens:5,output_tokens:2}}}}];
  const r=report([{stage:"p",tool:"status",cli:"1",at:2,bytes:1}],malformed,{stage:"p",start:0,end:5,completed:1,complete:true});
  assert.equal(r.total,17);
  assert.equal(r.coverage,"unverified");
});

test("audit applies half-open exclusions before source selection and avoids double counting",()=>{
  const {report}=require("./audit.cjs");
  const base=Date.parse("2026-12-13T00:05:00Z");
  const t=(sec)=>new Date(base+sec*1000).toISOString();
  const rollout=[
    {timestamp:t(10),type:"token_usage_record",payload:{usage:{input_tokens:100,cached_input_tokens:20,output_tokens:5}}},
    {timestamp:t(10),type:"event_msg",payload:{type:"token_count",info:{last_token_usage:{input_tokens:100,cached_input_tokens:20,output_tokens:5}}}},
    {timestamp:t(20),type:"token_usage_record",payload:{usage:{input_tokens:900,cached_input_tokens:0,output_tokens:50}}},
    {timestamp:t(25),type:"response_item",payload:{type:"function_call",name:"exec",call_id:"ex1"}},
    {timestamp:t(40),type:"event_msg",payload:{type:"token_count",info:{last_token_usage:{input_tokens:200,cached_input_tokens:150,output_tokens:10}}}},
  ];
  const calls=[
    {stage:"ex",tool:"status",cli:"1",started:base+5000,at:base+6000,bytes:10,hash:"h1"},
    {stage:"ex",tool:"status",cli:"1",started:base+22000,at:base+25000,bytes:999,hash:"h2"},
  ];
  const r=report(calls,rollout,{
    stage:"ex",
    start:base,
    end:base+60000,
    exclude:[{start:base+20000,end:base+40000}],
    completed:1,
    complete:true,
  });
  assert.equal(r.modelResponses,1);
  assert.equal(r.fresh,80);
  assert.equal(r.cached,20);
  assert.equal(r.output,5);
  assert.equal(r.total,85);
  assert.equal(r.mcp,1);
  assert.equal(r.bytes,10);
  assert.equal(r.codexToolCalls,0);
  assert.equal(r.crossingCalls,0);

  assert.throws(()=>report([],rollout,{stage:"ex",start:base,end:base+60000,exclude:"bad",completed:0}));
  assert.throws(()=>report([],rollout,{stage:"ex",start:base,end:base+60000,exclude:[{start:10,end:10}],completed:0}));
});

test("one item order has identical bounds in sequence, preview and gather",()=>{
  const body={item:"example:drop",block:"other:raw/ore",until:2304,seconds:280,maxRadius:32,minY:-64};
  assert.deepEqual(plan("gather",body).steps,[{op:"gather",...body}]);
  for (const extra of [{item:"bad id"},{item:"air"},{gain:2},{block:2},{count:1},{executor:"exact"},
      {minY:320},{maxRadius:33},{maxRadius:0},{until:0},{seconds:281},{seconds:1.1},{maxRadius:"2"}]) {
    const bad={...body,...extra};
    assert.throws(()=>plan("gather",bad));
    for (const cmd of ["plan","sequence"]) assert.throws(()=>plan(cmd,{steps:[{op:"gather",...bad}]}));
  }
});

test("shared order vectors agree across all entry points",()=>{
  for (const [kind,list] of Object.entries(require("../../src/test/resources/gather-vectors.json"))) {
    for (const body of list) {
      const steps=[{op:"gather",...body}];
      for (const command of ["plan","sequence","gather"]) {
        const run=()=>plan(command,command==="gather"?body:{steps});
        if(kind==="valid") assert.deepEqual(run().steps,steps);
        else assert.throws(run);
      }
    }
  }
});
