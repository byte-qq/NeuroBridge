const test = require("node:test");
const assert = require("node:assert/strict");
const vm = require("node:vm");
const fs = require("node:fs");
const path = require("node:path");
const stone = "minecraft:stone", dirt = "minecraft:dirt", air = "minecraft:air";
const replace = {action:"replace",region:[1,64,1,3,64,1],from:stone,to:dirt};
const mine = {block:stone,item:"minecraft:cobblestone",until:1};

function fixture() {
  const f = {cells:[stone,stone,dirt],reachable:true,stock:5,have:0,hits:0,walks:0,hp:20};
  const world = {
    getDimension:()=>"world",
    regionSnapshot:(x1,y1,z1,x2,y2,z2)=>JSON.stringify({session:"one",dimension:"world",region:[x1,y1,z1,x2,y2,z2],ids:f.cells,states:f.cells}),
    getBlock:x=>f.cells[x-1],
    getBlockInfo:(x,y)=> y===63 ? {solid:!f.noSupport} :
      {id:f.cells[x-1],blockEntity:!!f.entity,air:f.cells[x-1]===air,hardness:1},
    findBlocks:()=>({blocks:[1,2].map(x=>({x,y:64,z:1}))})
  };
  const player = {
    getHealth:()=>f.hp, getPos:()=>({x:0,y:64,z:0}), canInteract:()=>({ok:f.reachable}),
    breakBlockAt(x,y,z,reserve,expected) {
      assert.equal(expected,f.cells[x-1]);
      f.hits++;
      f.cells[x-1]=air;
      return {ok:true};
    },
    placeBlockAt(x,y,z,to) {
      if (f.fail) return {ok:false,reason:"blocked"};
      f.cells[x-1]=to;
      return {ok:true};
    },
    collectNearbyDrops:()=>({ok:true})
  };
  const inv = {countItem:id=>id===dirt?f.stock:f.have,findSlot:()=>({inv:2}),
    selectBestTool:()=>0,getItemInHand:()=>({durabilityLeft:f.durability??50})};
  const br = {isIdle:()=>true,setting:k=>k==="allowBreakAnyway"?"[]":String(!!f.unsafe),
    gotoNear:()=>++f.walks,waitUntil:()=>{f.reachable=true; f.arrive?.(); return {ok:!f.timeout};},
    cancelOwned:()=>{f.cancelled=true;},
    cancel:()=>{throw new Error("must not call unowned br.cancel");}};
  f.br = br;
  f.player = player;
  f.run = (args=replace,name="region")=>JSON.parse(vm.runInNewContext(
    fs.readFileSync(path.join(__dirname,name+".js"),"utf8"),
    {ARGS:args,br,mc:{world,player,inv,gui:{isOpen:()=>false},waitTick:()=>f.tick?.()}}));
  f.mine = (args={})=>f.run({...mine,...args},"mine");
  return f;
}

test("replacement verifies exact targets and reports collateral state changes",()=>{
  const f=fixture();
  f.tick=()=>{f.cells[2]=stone;};
  const out=f.run();
  assert.equal(out.ok,false);
  assert.equal(out.replaced,2);
  assert.equal(out.collateral,1);
  assert.equal(out.remaining,0);
  assert.equal(f.hits,2);
});
test("unsupported, unsafe and short-stock plans make zero edits",()=>{
  for (const flags of [{noSupport:true},{entity:true},{stock:1},{reachable:false}]) {
    const f=Object.assign(fixture(),flags);
    assert.equal(f.run().ok,false);
    assert.equal(f.hits,0);
  }
  assert.throws(()=>fixture().run({...replace,to:"minecraft:chest"}));
});
test("failed placement reports the hole and stops",()=>{
  const f=fixture();
  f.fail=true;
  const out=f.run();
  assert.equal(out.reason,"blocked");
  assert.deepEqual(out.at,[1,64,1]);
  assert.equal(out.remaining,2);
  assert.equal(f.hits,1);
});
test("walk rechecks support and rejects late placement loss",()=>{
  const f=fixture();
  f.reachable=false;
  f.arrive=()=>{f.noSupport=true;};
  assert.equal(f.run({...replace,walk:true}).reason,"precondition_changed");
  assert.equal(f.hits,0);
  const g=fixture();
  g.tick=()=>{g.cells[0]=air;};
  assert.equal(g.run().reason,"placement_unverified");
  assert.equal(g.hits,1);
  assert.equal(fixture().run().ok,true);
});
test("mining verifies pickups and stops at goal",()=>{
  const f=fixture();
  f.tick=()=>f.have++;
  assert.equal(f.mine({block:"stone",item:"cobblestone"}).ok,true);
  assert.equal(f.mine().broken,0);
  assert.equal(f.hits,1);
  assert.equal(fixture().mine().reason,"no_verified_drop");
  const g=fixture();
  g.unsafe=true;
  assert.equal(g.mine().reason,"unsafe_navigation_settings");
});
test("navigation never starts with unsafe settings and cancels on timeout",()=>{
  const f=fixture();
  f.reachable=false;
  f.unsafe=true;
  assert.equal(f.mine({walk:true}).reason,"unsafe_navigation_settings");
  assert.equal(f.walks,0);
  f.unsafe=false;
  f.timeout=true;
  assert.equal(f.mine({walk:true}).ok,false);
  assert.equal(f.cancelled,true);
  assert.equal(f.hits,0);
});
test("damage, changed target, tool reserve or pickup during travel prevent another hit",()=>{
  for (const changes of [{hp:19},{entity:true},{durability:5},{have:1}]) {
    const f=fixture();
    f.reachable=false;
    f.arrive=()=>Object.assign(f,changes);
    assert.equal(f.mine({walk:true}).ok,!!changes.have);
    assert.equal(f.hits,0);
  }
});

test("mine and region share br.protectedApproach(x,y,z,2,20,5) and never call unowned cancel",()=>{
  for (const mode of ["mine","region"]) {
    const calls = [];
    const f = fixture();
    f.reachable = false;
    f.br.protectedApproach = (x,y,z,r,t,s) => {
      calls.push([x,y,z,r,t,s]);
      f.reachable = true;
      return {ok:true};
    };
    f.tick = () => { f.have++; };
    const out = mode === "mine" ? f.mine({walk:true}) : f.run({...replace,walk:true});
    assert.equal(out.ok, true, mode);
    assert.deepEqual(calls[0], [1,64,1,2,20,5], mode);
    assert.equal(f.walks, 0, mode);

    for (const reason of ["unsafe_navigation_settings","navigation_busy","navigation_changed","timeout"]) {
      const g = fixture();
      g.reachable = false;
      g.br.protectedApproach = () => ({ok:false, reason});
      const res = mode === "mine" ? g.mine({walk:true}) : g.run({...replace,walk:true});
      assert.equal(res.ok, false, mode + ":" + reason);
      assert.equal(res.reason, reason, mode + ":" + reason);
      assert.equal(g.hits, 0, mode + ":" + reason);
      assert.equal(g.walks, 0, mode + ":" + reason);
    }
  }
});

test("standalone fallback rejects missing/wrong settings, allowBreakAnyway and never calls br.cancel",()=>{
  const badSets = [
    undefined,
    {allowBreak:"false", allowPlace:"false", allowBreakAnyway:"[minecraft:stone]"},
    {allowBreak:"true", allowPlace:"false", allowBreakAnyway:"[]"},
    {allowBreak:"false", allowPlace:undefined, allowBreakAnyway:"[]"},
    {allowBreak:"false", allowPlace:"false", allowBreakAnyway:"missing"},
  ];
  for (const s of badSets) {
    const f = fixture();
    f.reachable = false;
    f.br.settings = () => s;
    const out = f.mine({walk:true});
    assert.equal(out.ok, false);
    assert.equal(out.reason, "unsafe_navigation_settings");
    assert.equal(f.walks, 0);
  }
  const rejected = fixture();
  rejected.reachable = false;
  rejected.br.gotoNear = () => false;
  assert.equal(rejected.run({...replace,walk:true}).reason, "navigation_not_started");
  assert.equal(rejected.cancelled, undefined);

  // Without cancelOwned, timeout must never fall back to unowned br.cancel.
  const noOwnedCancel = fixture();
  noOwnedCancel.reachable = false;
  noOwnedCancel.timeout = true;
  delete noOwnedCancel.br.cancelOwned;
  assert.equal(noOwnedCancel.mine({walk:true}).ok, false);
  assert.equal(noOwnedCancel.hits, 0);
});

test("mine rejects unsafe settings before collecting nearby drops",()=>{
  const f = fixture();
  f.tick = () => {};
  let collected = 0;
  f.player.collectNearbyDrops = () => { collected++; return {ok:true}; };
  f.br.settings = () => ({allowBreak:"true", allowPlace:"false", allowBreakAnyway:"[]"});
  assert.equal(f.mine().reason, "unsafe_navigation_settings");
  assert.equal(f.hits, 1);
  assert.equal(collected, 0);
});
