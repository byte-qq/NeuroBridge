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
  assert.equal(c.sync({version:"beta.12"}),false);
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

test("packaged skill version excludes sentence punctuation",t=>{
  const d=dir(t),file=path.join(d,"catalog.json"),skill=path.join(d,"SKILL.md");
  const bytes=JSON.stringify([{name:"health",inputSchema:{}}]);
  fs.writeFileSync(file,bytes);
  fs.writeFileSync(skill,"Use NeuroBridge 3.1.0-beta.13. Check the client.");
  const c=catalog(d,{port:2},file,skill);
  const catalogHash=crypto.createHash("sha256").update(bytes).digest("hex");
  assert.ok(c.sync({version:"3.1.0-beta.13",catalogHash}));
  assert.equal(c.sync({version:"3.1.0-beta.12",catalogHash}),false);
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
