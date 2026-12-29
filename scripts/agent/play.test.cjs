const assert = require("node:assert/strict");
const test = require("node:test");
const vm = require("node:vm");
const fs = require("node:fs");
const path = require("node:path");

const read = name => fs.readFileSync(path.join(__dirname,"play",name+".js"),"utf8");
const id="minecraft:oak_planks", tool="minecraft:stone_pickaxe", air="minecraft:air";
function fixture() {
  const f={now:1, moves:[], pos:{x:0,y:64,z:0}, starts:0, cancels:0, own:false,
    settings:{allowInventory:false,allowBreak:false,allowBreakAnyway:"[]",allowPlace:false,
      buildInLayers:false,layerOrder:false,layerHeight:1},
    bar:[{id:tool,count:1,maxDamage:8,slot:0}], stock:2, matched:0, size:2};
  const br={isIdle:()=>!f.own || !!f.idle, setting:k=>String(f.settings[k]),
    enterScopedSettings(name){
      assert.equal(name,"protected_walk");
      if(!br.isIdle()) return {ok:false,reason:"navigation_busy",restored:true};
      const {allowBreak,allowPlace,allowBreakAnyway}=f.settings;
      f.walk={allowBreak,allowPlace,allowBreakAnyway};
      Object.assign(f.settings,{allowBreak:false,allowPlace:false,allowBreakAnyway:"[]"});
      return {ok:true,token:1};
    },
    exitScopedSettings(token){
      assert.equal(token,1);
      Object.assign(f.settings,f.walk);
      delete f.walk;
      return {restored:true};
    },
    settings:(...keys)=>Object.fromEntries(keys.map(k=>[k,String(f.settings[k])])),
    cancelOwned(){assert.ok(f.own); f.own=false; f.cancels++; if (f.saved) f.settings={...f.saved};},
    gotoNear(x,y,z){f.moves.push([x,y,z]); f.own=true; return true;},
    waitUntil(){return f.arrive?.() || {ok:true};}};
  const inv={getItemInHand:()=>f.bar[0],getItemOffhand:()=>null,getAllItems:()=>f.bar.filter(Boolean),getItemInSlot:i=>f.bar[i],
    refillSlot(i,item,before){
      assert.equal(before, f.bar[i]?.id || "");
      assert.notEqual(f.bar[i]?.id,tool);
      if (!f.reject) f.bar[i]={slot:i,id:item,count:1,blockItem:true};
      return {ok:true};
    }};
  const player={getHealth:()=>20,getPos:()=>({...f.pos}),landing(x,y,z,r,dy,swim,search) {
    const pos={...f.pos}, h=(Math.floor(pos.x)-x)**2+(Math.floor(pos.z)-z)**2<=r*r;
    const reason=!h?"goal_unmet":Math.abs(Math.floor(pos.y)-y)>dy?"height_mismatch":
      f.wet&&!swim?"in_water":"verified";
    const hand=f.hand ? f.hand(search) : {mainUnsafe:false,offUnsafe:false,routeSlot:-1};
    return {ok:reason==="verified",pos,reason:search&&f.blocked?"no_safe_landing":reason,
      target:search&&!f.blocked?(f.alt||[x,y,z]):null,footing:f.wet&&!swim?"in_water":null,
      ...(hand===undefined?{}:{hand})};
  },canInteract:()=>({ok:false,reason:"out_of_reach",hand:{mainUnsafe:false,offUnsafe:false}})};
  const build={
    progress:()=>({ready:!f.blocked, matched:f.matched,missing:f.size-f.matched,complete:f.matched===f.size,
      layer:64,target:[2,64,2], stock:[{item:id,bar:f.bar.find(x=>x?.id===id)?.count||0,total:f.stock}]}),
    verify:()=>({...build.progress(), examples:[],conflicts:f.blocked?1:0}),
    startLayers(){
      assert.ok(!f.own);
      f.starts++; f.own=true; f.saved={...f.settings};
      assert.equal(f.settings.allowBreak,false);
      assert.equal(f.settings.allowPlace,false);
      Object.assign(f.settings,{allowInventory:false,allowBreak:f.breakAllowed!==false,allowPlace:true,buildInLayers:true});
      return {ok:true};
    }};
  const mc=f.mc={inv,build,player,world:{},gui:{isOpen:()=>false},
    waitTick:n=>{f.now+=n*50; if(f.own) f.tick?.();}};
  f.br=br;
  f.run=(name,args)=>JSON.parse(vm.runInNewContext("(function(a){\n"+read("common")+"\nfunction gatherSeeds(ARGS){return "+
    fs.readFileSync(path.join(__dirname,"../../skills/neurobridge-play/scripts/grass_seeds.js"),"utf8")+"\n}\n"+read(name)+
    "\nreturn finish(main());})(args)",{args,mc,br,Date:{now:()=>f.now}},{timeout:2000}));
  f.build=(args={})=>f.run("build",{id:1,seconds:20,stall:3,inventory:true,...args});
  return f;
}
test("managed layers use build permissions only while running and restore caller settings",()=>{
  for (const breakAllowed of [true,false]) {
    const f=fixture();
    f.breakAllowed=breakAllowed;
    Object.assign(f.settings,{allowBreak:true,allowPlace:true,allowBreakAnyway:"[dirt]"});
    const before={...f.settings};
    f.tick=()=>{
      assert.equal(f.settings.allowBreak,breakAllowed);
      assert.equal(f.settings.allowPlace,true);
      assert.equal(f.settings.allowBreakAnyway,"[]");
      f.matched=f.size;
    };
    assert.ok(f.build().ok);
    assert.deepEqual(f.settings,before);
    assert.equal(f.walk,undefined);
  }
});
test("managed construction handles stack exhaustion, preserves tools and restores both initial settings",()=>{
  for (const allow of [false,true]) {
    const f=fixture();
    f.settings.allowInventory=allow;
    f.tick=()=>{f.stock--;f.matched++;delete f.bar[1];};
    const r=f.build();
    assert.ok(r.ok && r.restored && r.idle);
    assert.equal(r.refills,2);
    assert.ok(r.firstGainMs>0 && r.afterRefillMs>0);
    assert.equal(f.bar[0].id,tool);
    assert.equal(f.settings.allowInventory,allow);
    assert.equal(f.starts,2);
  }
});
test("no start on blocked plans, unsafe slots, failed swaps or denied transfers",()=>{
  for (const reason of ["plan_blocked","no_safe_slot","refill_unverified","inventory_disabled"]) {
    const f=fixture();
    if (reason==="plan_blocked") f.blocked=true;
    if (reason==="no_safe_slot") f.bar=Array.from({length:9},(_,slot)=>({...f.bar[0],slot}));
    if (reason==="refill_unverified") f.reject=true;
    assert.equal(f.build({inventory:reason!=="inventory_disabled"}).reason,reason);
    assert.equal(f.starts,0);
  }
});
test("resume reads the plan, verifies work, bounds recovery and reports actual access",()=>{
  const f=fixture(); f.matched=1;
  const r=f.build();
  assert.equal(r.reason,"stalled"); assert.equal(r.before,1);
  assert.equal(r.access,"out_of_reach"); assert.equal(f.starts,2); assert.equal(f.cancels,2);
  f.matched=2;
  assert.ok(f.build().ok); assert.equal(f.starts,2);
});
test("walking does not count as a stall, idle alone never completes",()=>{
  const f=fixture(); f.tick=()=>{f.pos.x++;if(f.pos.x===14) f.matched=2;};
  assert.ok(f.build().ok); assert.equal(f.starts,1);
  const idle=fixture(); idle.tick=()=>{idle.idle=true;idle.settings=idle.saved;};
  assert.equal(idle.build({attempts:1}).reason,"idle_incomplete");
});
test("unknown plans, deadlines and user setting changes never cause a restart",()=>{
  const stale=fixture();
  stale.mc.build.progress=stale.mc.build.verify=()=>({ok:false,reason:"unknown_plan"});
  assert.equal(stale.build().reason,"unknown_plan"); assert.equal(stale.starts,0);
  const timed=fixture();
  const r=timed.build({seconds:1});
  assert.equal(r.reason,"timeout"); assert.ok(r.restored); assert.equal(timed.cancels,1);
  const changed=fixture();
  changed.tick=()=>{changed.settings.layerHeight=3;changed.saved.layerHeight=3;};
  const res=changed.build();
  assert.equal(res.reason,"settings_changed"); assert.equal(changed.settings.layerHeight,3);
  assert.equal(changed.starts,1); assert.equal(changed.cancels,1);
});
test("exceptions still release owned navigation",()=>{
  const f=fixture(); f.tick=()=>{throw Error("unexpected");};
  assert.throws(()=>f.build(),/unexpected/); assert.equal(f.cancels,1); assert.ok(!f.settings.allowPlace);
});
test("route rechecks actual position, accepts one specified detour and stays protected",()=>{
  const f=fixture(), home=[4,64,0], via=[2,64,2];
  f.arrive=()=>{
    if (f.moves.length===1) return {ok:false,reason:"stalled"};
    const [x,y,z]=f.moves.at(-1); f.pos={x,y,z};
  };
  assert.ok(f.run("route",{home,via}).ok);
  assert.deepEqual(f.moves,[home,via,home]);
  const g=fixture();
  assert.equal(g.run("route",{home}).reason,"goal_unmet");
  g.settings.allowPlace=true;
  assert.equal(g.run("route",{home,via}).reason,"unsafe_navigation_settings");
  assert.equal(g.moves.length,1);
});
test("fit accepts wall torch and both door halves, rejects wrong stairs, slabs and occupied cells",()=>{
  const f=fixture();
  const cells=[[0,64,0,"torch"],[1,64,0,"minecraft:oak_door"],
    [2,64,0,"minecraft:oak_stairs",{facing:"north",half:"bottom"}],
    [3,64,0,"minecraft:oak_slab",{type:"top"}],[4,64,0,air]];
  f.mc.world.getBlockInfo=(x,y)=>({id:x===0?"minecraft:wall_torch":x===4?id:cells[x][3],
    properties:{half:y===64?"lower":"upper",facing:"south",type:"bottom"}});
  const result=f.run("fit",{cells});
  assert.equal(result.matched,2); assert.equal(result.occupied,3);
  assert.throws(()=>f.run("fit",{cells:[[0,0,0,"minecraft:oak_stairs"]]}),/facing/);
  f.mc.world.getBlockInfo=()=>({id:"minecraft:oak_door",properties:{half:"lower"}});
  assert.equal(f.run("fit",{cells:[cells[1]]}).ok,false);
});
test("fit replaces thin snow and grass once, preserving thick snow, liquids and occupied cells",()=>{
  const f=fixture(), table="minecraft:crafting_table", calls=[];
  const blocks=[
    {id:"minecraft:snow",properties:{layers:"1"},replaceable:false},
    {id:"minecraft:grass",replaceable:true},
    {id:"minecraft:snow",properties:{layers:"2"},replaceable:true},
    {id:"minecraft:water",liquid:true,replaceable:true},
    {id:"minecraft:chest",blockEntity:true,replaceable:true},
    {id:"minecraft:stone",replaceable:false}
  ];
  const cells=blocks.map((_,x)=>[x,64,0,table]);
  f.mc.world.getBlockInfo=x=>blocks[x];
  f.mc.inv.selectHotbar=()=>true;
  f.mc.player.placeBlockAt=(x,y,z,block)=>{
    calls.push(x);
    blocks[x]={id:block,properties:{}};
    return {ok:true};
  };
  assert.equal(f.run("fit",{cells}).occupied,4);
  assert.deepEqual(calls,[]);
  const r=f.run("fit",{cells,place:true});
  assert.equal(r.placed,2);
  assert.equal(r.occupied,4);
  assert.equal(f.run("fit",{cells,place:true}).placed,0);
  assert.deepEqual(calls,[0,1]);
});
test("fit requests the planned slab half and leaves unsupported cells empty",()=>{
  const f=fixture(), slab="minecraft:oak_slab", calls=[];
  f.mc.world.getBlockInfo=()=>({id:air,air:true});
  f.mc.inv.selectHotbar=()=>true;
  f.mc.player.placeBlockAt=(x,y,z,id,type)=>{
    calls.push([x,y,z,id,type]);
    return {ok:false,reason:"blocked",detail:"no_"+type+"_slab_support"};
  };
  const cells=["bottom","top","double"].map((type,x)=>[x,64,0,slab,{type}]);
  const r=f.run("fit",{cells,place:true});
  assert.deepEqual(calls,[[0,64,0,slab,"bottom"],[1,64,0,slab,"top"]]);
  assert.equal(r.sample[1].detail,"no_top_slab_support");
  assert.equal(r.sample[2].reason,"unsupported_slab_type");
  assert.equal(r.occupied,0);
});
test("fit retries only pre-click failures with newly confirmed adjacent support",()=>{
  for (const [attempts,reason,expected] of [[1,"blocked",1],[2,"blocked",2],[2,"not_verified",1]]) {
    const f=fixture(), blocks={}, calls=[];
    f.mc.world.getBlockInfo=x=>blocks[x] || {air:true,id:air};
    f.mc.inv.selectHotbar=()=>true;
    f.mc.player.placeBlockAt=x=>{
      calls.push(x);
      if (x===0 && !blocks[1]) return {ok:false,reason,detail:"no_visible_support"};
      blocks[x]={id,properties:{}};
      return {ok:true};
    };
    const cells=[[0,64,0,id],[1,64,0,id]];
    assert.equal(f.run("fit",{cells}).matched,0);
    const result=f.run("fit",{cells,place:true,attempts});
    assert.equal(result.matched,expected);
    assert.deepEqual(calls,expected===2?[0,1,0]:[0,1]);
    assert.deepEqual(f.moves,[]);
  }
});
test("fit samples sapling soil, target and actual obstruction without breaking anything",()=>{
  const f=fixture(), sapling="minecraft:birch_sapling";
  f.mc.world.getBlockInfo=(x,y)=>y===67?{id:"minecraft:dirt"}:{id:air,air:true};
  f.mc.inv.selectHotbar=()=>true;
  f.mc.player.placeBlockAt=()=>({ok:false,reason:"blocked",detail:"no_visible_support"});
  f.mc.player.canInteract=(x,y,z)=>{assert.equal(y,67);return {ok:false,reason:"blocked",blockedBy:{x:-71}};};
  const r=f.run("fit",{cells:[[-70,68,297,sapling]],place:true});
  assert.deepEqual(r.sample,[{index:0,at:[-70,68,297],actual:air,reason:"blocked",
    soil:"minecraft:dirt",soilAccess:"blocked",blockedBy:{x:-71},detail:"no_visible_support"}]);
});
test("zero random drops remain separate from successful grass breaks",()=>{
  const f=fixture();
  Object.assign(f.mc.inv,{countItem:()=>0,getItemInHand:()=>null});
  f.mc.world.getBlock=()=>air;
  f.br.grassSeeds=()=>({cut:2,skipped:0,idle:true,reason:"limit"});
  f.mc.player.collectNearbyDrops=(r,n,ids)=>assert.deepEqual([...ids],["minecraft:wheat_seeds"]);
  const r=f.run("farm",{home:[0,64,0],tiles:[[0,63,0]],max:2});
  assert.equal(r.broken,2); assert.equal(r.gained,0); assert.equal(r.reason,"seed_shortage");
});
test("farm tills and plants only missing crops and rechecks before repeating",()=>{
  const f=fixture(), wheat="minecraft:wheat", seeds="minecraft:wheat_seeds", hoe="minecraft:stone_hoe";
  let stock=1, selected, soil="minecraft:dirt", crop=air, interactions=0;
  Object.assign(f.mc.inv,{countItem:()=>stock,selectHotbar:x=>{selected=x;return true;},
    getItemInHand:()=>({id:selected,durabilityLeft:10})});
  f.mc.world.getBlock=(x,y)=>x===1?wheat:y===63?soil:crop;
  Object.assign(f.mc.player,{canInteract:()=>({ok:true}),interactBlock(x){
    assert.equal(x,2); interactions++;
    if(selected===hoe) soil="minecraft:farmland";
    else {assert.equal(selected,seeds); crop=wheat; stock--;}
  }});
  const args={home:[0,64,0],tiles:[[1,63,0],[2,63,0]],max:0};
  const r=f.run("farm",args);
  assert.ok(r.ok); assert.equal(r.gained,0); assert.equal(r.tilled,1); assert.equal(r.planted,1);
  assert.equal(f.run("farm",args).existing,2); assert.equal(interactions,2);
});
test("builder clears only confirmed plant cells and rechecks before placement",()=>{
  const f=fixture(), verify=f.mc.build.verify;
  let plant=true;
  f.mc.build.verify=()=>plant?{...verify(),ready:false,plants:1,canPrepare:true,plantAt:[2,64,2],plantId:"minecraft:grass"}:verify();
  f.mc.player.canInteract=()=>({ok:true});
  f.mc.inv.getItemInHand=()=>null;
  f.mc.player.breakBlockAt=(...args)=>{
    assert.deepEqual(args,[2,64,2,false,"minecraft:grass"]);
    assert.equal(f.starts,0); plant=false; return {ok:true};
  };
  f.tick=()=>{f.matched=f.size;};
  assert.equal(f.build({prepare:false}).reason,"plan_blocked");
  assert.ok(plant);
  const r=f.build();
  assert.ok(r.ok && r.cleared===1);
});
test("no clearance or construction with mixed obstructions, foundation holes or unsafe descent",()=>{
  for (const [site,reason] of [[{plants:2,canPrepare:false},"plan_blocked"],
      [{foundationGaps:1},"uneven_foundation"],[{descentRisk:[2,70,2]},"descent_required"]]) {
    const f=fixture(), verify=f.mc.build.verify;
    f.mc.build.verify=()=>({...verify(),...site});
    assert.equal(f.build().reason,reason);
    assert.equal(f.starts,0);
  }
});
test("refill rechecks a late swap before issuing another click",()=>{
  const f=fixture(), refill=f.mc.inv.refillSlot;
  let clicks=0;
  f.mc.inv.refillSlot=(...args)=>{assert.ok(!f.own); clicks++; refill(...args); return {ok:false};};
  f.tick=()=>{f.matched=f.size;};
  const r=f.build();
  assert.ok(r.ok && r.refillRetries===1); assert.equal(clicks,1);
});
test("a rejected swap gets one retry while idle",()=>{
  const f=fixture(), refill=f.mc.inv.refillSlot;
  let clicks=0;
  f.mc.inv.refillSlot=(...args)=>++clicks===1?{ok:false}:refill(...args);
  f.tick=()=>{f.matched=f.size;};
  assert.ok(f.build().ok); assert.equal(clicks,2);
});
test("completed roof descends before guarded cleanup, verifies ownership report and supports opt-out",()=>{
  for (const mode of ["success","blocked","manual","stale"]) {
    const f=fixture(),progress=f.mc.build.progress;
    let calls=0,remaining=1;
    f.mc.build.progress=()=>({...progress(),complete:false,scaffolds:remaining});
    f.mc.build.verify=()=>({...progress(),examples:[],exit:[1,64,0],groundY:64,scaffolds:remaining,
      complete:remaining===0 && mode!=="stale"});
    f.tick=()=>{if(f.settings.allowPlace){f.pos.y=70;f.matched=f.size;}};
    f.arrive=()=>{f.pos={x:1,y:64,z:0};};
    f.mc.build.cleanup=plan=>{
      assert.equal(plan,1); assert.ok(!f.own && !f.settings.allowPlace); assert.equal(f.pos.y,64);
      calls++; if(mode!=="blocked") remaining=0;
      return {ok:true,remaining,removed:1-remaining};
    };
    const r=f.build(mode==="manual"?{cleanup:false}:{});
    assert.equal(r.reason,mode==="success"?"verified":mode==="stale"?"incomplete":"cleanup_required");
    assert.equal(calls,mode==="manual"?0:1);
    assert.equal(f.moves.length,calls);
    assert.equal(r.scaffolds,remaining);
  }
});
test("scaffold retry needs protected movement, a live plan and a confirmed approach",()=>{
  for (const mode of ["success","busy","once","blocked","changed"]) {
    const f=fixture(),progress=f.mc.build.progress;
    let calls=0,moves=0;
    f.matched=f.size;
    f.mc.build.progress=()=>({...progress(),complete:false,scaffolds:1});
    f.mc.build.verify=()=>({...progress(),examples:[],scaffolds:calls<2?1:0,complete:calls===2,
      ready:!(moves && mode==="changed")});
    f.mc.build.cleanup=()=>{
      calls++;
      if(mode==="busy") f.own=true;
      return {ok:true,remaining:2-calls,examples:[{pos:[1,65,2],reason:"blocked"}]};
    };
    f.br.approachBlock=(x,y,z,seconds,force)=>{
      assert.deepEqual([x,y,z,seconds,force],[1,65,2,8,true]);
      moves++;
      return mode!=="blocked";
    };
    const r=f.build({attempts:mode==="once"?1:2});
    assert.equal(r.ok,mode==="success");
    assert.equal(calls,mode==="success"?2:1);
    assert.equal(moves,mode==="once"||mode==="busy"?0:1);
  }
});
test("completed roof uses protected exit and reports a failed descent separately",()=>{
  for(const stuck of [false,true]) {
    const f=fixture(),verify=f.mc.build.verify;
    f.mc.build.verify=()=>({...verify(),exit:[1,64,0],groundY:64});
    f.tick=()=>{if(f.settings.allowPlace){f.pos.y=70;f.matched=f.size;}};
    f.arrive=()=>{if(!stuck) f.pos={x:1,y:64,z:0};};
    const r=f.build();
    assert.equal(r.reason,stuck?"descent_failed":"verified");
    assert.ok(r.restored && r.idle); assert.equal(r.missing,0);
  }
});
test("harvest handles only mature crops and retries planting from a different side",()=>{
  const f=fixture(),wheat="minecraft:wheat",ages=[7,3];
  let tries=0,steps=0;
  f.mc.world.getBlock=(x,y)=>y===63?"minecraft:farmland":ages[x]===null?air:wheat;
  f.mc.world.getBlockInfo=x=>({id:wheat,properties:{age:String(ages[x])}});
  Object.assign(f.mc.inv,{countItem:()=>2,selectHotbar:()=>true,getItemInHand:()=>null});
  Object.assign(f.mc.player,{canInteract:()=>({ok:true}),collectNearbyDrops:(r,n,ids)=>assert.deepEqual([...ids],["minecraft:wheat_seeds",wheat]),
    breakBlockAt(...args){assert.deepEqual(args,[0,64,0,false,wheat,true]); ages[0]=null;return {ok:true};},
    interactBlock(x){if(++tries===2) ages[x]=0;}});
  f.br.approachBlock=(x,y,z,t,force)=>{assert.ok(force);steps++;return true;};
  const args={harvest:true,tiles:[[0,63,0],[1,63,0]],home:[0,64,0]};
  const r=f.run("farm",args);
  assert.ok(r.ok && r.harvested===1 && r.planted===1 && r.ripeLeft===0);
  assert.deepEqual(ages,[0,3]);assert.equal(steps,1);
  assert.equal(f.run("farm",args).harvested,0);
});
test("iron pipeline verifies yield, menu identity, smelting and final craft",()=>{
  const f=fixture(); let menu, raw=0, ingots=0, buckets=0;
  Object.assign(f.mc.inv,{countItem:i=>i.endsWith("raw_iron")?raw:i.endsWith("ingot")?ingots:buckets,
    selectBestTool:()=>true,getItemInHand:()=>({id:tool,durabilityLeft:8}),getContainerType:()=>menu,
    furnaceStatus:()=>raw?{}:{output:{id:"minecraft:iron_ingot",count:3}},
    furnaceLoad(){raw=0;return {ok:true};}, furnaceTake(){ingots=3;return {ok:true};},
    craftRecipe(){buckets++;ingots=0;return {ok:true};}});
  f.mc.world.getBlock=x=>x===1?"minecraft:furnace":x===2?"minecraft:crafting_table":"minecraft:iron_ore";
  Object.assign(f.mc.player,{canInteract:()=>({ok:true,hand:{mainUnsafe:false,offUnsafe:false}}),breakBlockAt(){raw=3;return {ok:true};},
    interactBlock(x){menu=x===2?"minecraft:crafting":f.mc.world.getBlock(x);return {ok:true};}});
  f.mc.gui={isOpen:()=>!!menu,close:()=>{menu=null;}};
  const args={home:[0,64,0],furnace:[1,64,0],table:[2,64,0],ore:[[0,64,1]]};
  const r=f.run("iron",args);
  assert.ok(r.ok && r.returned); assert.equal(r.gained,3); assert.equal(r.smelted,3); assert.equal(r.crafted,1);
  assert.equal(menu,null);
  assert.equal(f.run("iron",{...args,ore:[]}).reason,"ore_shortage");
});

test("arrival separates height from radius, checks real footing and retries a dry cell",()=>{
  const home=[10,68,369], f=fixture();
  f.pos={x:7.24,y:62.54,z:367.24}; f.wet=true;
  const r=f.run("route",{home,radius:7});
  assert.equal(r.reason,"height_mismatch"); assert.equal(r.reached,false);
  assert.equal(r.footing,"in_water"); assert.deepEqual(r.pos,f.pos);
  assert.equal(f.run("route",{home,radius:7,maxDy:6}).reason,"in_water");
  assert.ok(f.run("route",{home,radius:7,maxDy:6,allowWater:true}).ok);
  f.blocked=true;
  assert.equal(f.run("route",{home,radius:7}).reason,"no_safe_landing");
  f.blocked=false; f.alt=[11,68,369];
  f.arrive=()=>{f.wet=false;f.pos={x:11,y:68,z:369};};
  const dry=f.run("route",{home,radius:7});
  assert.ok(dry.ok); assert.deepEqual(dry.alternative,f.alt);
  assert.throws(()=>f.run("route",{home,allowWater:"true"}),/boolean/);
  assert.throws(()=>f.run("route",{home,maxDy:9}),/integer/);
});

test("route does not travel holding a bucket in either hand",()=>{
  const f=fixture(),home=[9,64,0];
  let selected=0, mainUnsafe=false, offUnsafe=false, recheckFlip=false;
  const routeSafe=/^minecraft:(stick|raw_iron|coal|iron_ingot|[a-z]+_pickaxe)$/;
  f.hand=search=>{
    if (!search && recheckFlip) return {mainUnsafe:true,offUnsafe:false,routeSlot:-1};
    const routeSlot=mainUnsafe && !offUnsafe
      ? f.bar.findIndex((item,i)=>i<9 && item && routeSafe.test(item.id) && !item.hazard)
      : -1;
    return {mainUnsafe,offUnsafe,routeSlot};
  };
  // Offhand hazard (e.g. modded BucketItem with unrelated ID) blocks route.
  offUnsafe=true;
  assert.equal(f.run("route",{home}).reason,"unsafe_offhand");
  offUnsafe=false;
  // Main-hand hazard with no permitted replacement blocks route without moving.
  f.bar=[{slot:0,id:"somemod:crimson_vessel",hazard:true}];
  mainUnsafe=true;
  assert.equal(f.run("route",{home}).reason,"unsafe_hand");
  assert.equal(f.moves.length,0);
  // Missing hand safety signal fails closed.
  f.hand=()=>undefined;
  assert.equal(f.run("route",{home}).reason,"unsafe_hand");
  // Restore signal: switching to a safe hotbar item succeeds after recheck.
  f.hand=search=>{
    if (!search && recheckFlip) return {mainUnsafe:true,offUnsafe:false,routeSlot:-1};
    const routeSlot=mainUnsafe && !offUnsafe
      ? f.bar.findIndex((item,i)=>i<9 && item && routeSafe.test(item.id) && !item.hazard)
      : -1;
    return {mainUnsafe,offUnsafe,routeSlot};
  };
  f.bar.push({slot:1,id:tool});
  f.mc.inv.selectHotbar=slot=>{selected=slot;mainUnsafe=!!f.bar[slot]?.hazard;return true;};
  // Changed hand between selection and revalidation fails closed.
  recheckFlip=true;
  assert.equal(f.run("route",{home}).reason,"unsafe_hand");
  assert.equal(selected,1);
  assert.equal(f.moves.length,0);
  // Normal switch succeeds; harmless non-bucket with _bucket suffix is allowed without switching.
  recheckFlip=false; mainUnsafe=true;
  f.arrive=()=>{f.pos={x:9,y:64,z:0};};
  assert.ok(f.run("route",{home}).ok);
  f.pos={x:0,y:64,z:0}; f.bar=[{slot:0,id:"somemod:decorative_bucket",hazard:false}]; mainUnsafe=false;
  assert.ok(f.run("route",{home}).ok);
});

test("iron and open_station rely on server hand signal, fail closed and revalidate before interactBlock",()=>{
  const openStation=fs.readFileSync(path.join(__dirname,"../../skills/neurobridge-play/scripts/open_station.js"),"utf8");
  function runOpen(checks,actual="minecraft:crafting_table",interactResult={ok:true}) {
    let calls=0, interacted=0, denyFlags=[];
    const mc={
      gui:{isOpen:()=>interacted>0 && interactResult.ok},
      world:{getDimension:()=>"minecraft:overworld",getBlock:()=>actual},
      inv:{getItemInHand:()=>({id:"somemod:decorative_bucket"}),getContainerType:()=>"minecraft:crafting"},
      player:{canInteract:()=>checks[Math.min(calls++,checks.length-1)],
        interactBlock:(x,y,z,deny)=>{denyFlags.push(deny);interacted++;return interactResult;}},
      waitTick(){}
    };
    const br={mode:()=>"none",isIdle:()=>true};
    return {res:JSON.parse(vm.runInNewContext(openStation,{ARGS:{x:1,y:64,z:1,block:actual},mc,br},{timeout:2000})),interacted,denyFlags};
  }
  assert.equal(runOpen([{ok:true}]).res.reason,"unsafe_hand");
  assert.equal(runOpen([{ok:true,hand:{mainUnsafe:true,offUnsafe:false}}]).res.reason,"unsafe_hand");
  assert.equal(runOpen([{ok:true,hand:{mainUnsafe:false,offUnsafe:false}},{ok:true,hand:{mainUnsafe:true,offUnsafe:false}}]).interacted,0);
  // Race between canInteract and interactBlock: Java rejects atomically via denyBucket=true.
  const openRace=runOpen([{ok:true,hand:{mainUnsafe:false,offUnsafe:false}}],"minecraft:crafting_table",{ok:false,reason:"unsafe_hand"});
  assert.equal(openRace.res.ok,false);
  assert.equal(openRace.res.reason,"unsafe_hand");
  assert.deepEqual(openRace.denyFlags,[true]);
  const ok=runOpen([{ok:true,hand:{mainUnsafe:false,offUnsafe:false}}]);
  assert.equal(ok.res.ok,true);
  assert.equal(ok.interacted,1);
  assert.deepEqual(ok.denyFlags,[true]);

  const f=fixture(); let menu=null, raw=0, ingots=0, openCalls=0, ironDeny=[];
  Object.assign(f.mc.inv,{countItem:i=>i.endsWith("raw_iron")?raw:ingots,
    selectBestTool:()=>true,getItemInHand:()=>({id:tool,durabilityLeft:8}),
    getContainerType:()=>menu,furnaceStatus:()=>({}),furnaceLoad:()=>({ok:true})});
  f.mc.world.getBlock=x=>x===1?"minecraft:furnace":"minecraft:iron_ore";
  f.mc.player.canInteract=()=>({ok:true}); // missing hand signal -> fail closed in iron open()
  f.mc.player.interactBlock=(x,y,z,deny)=>{ironDeny.push(deny);openCalls++;menu="minecraft:furnace";return {ok:true};};
  f.mc.gui={isOpen:()=>!!menu,close:()=>{menu=null;}};
  f.mc.player.breakBlockAt=()=>{raw=3;return {ok:true};};
  assert.equal(f.run("iron",{home:[0,64,0],furnace:[1,64,0],table:[2,64,0],ore:[[0,64,1]]}).reason,"unsafe_hand");
  assert.equal(openCalls,0);
  assert.equal(menu,null);

  // Race between canInteract and interactBlock in iron.js: atomic Java rejection propagates unsafe_hand.
  f.mc.player.canInteract=()=>({ok:true,hand:{mainUnsafe:false,offUnsafe:false}});
  f.mc.player.interactBlock=(x,y,z,deny)=>{ironDeny.push(deny);return {ok:false,reason:"unsafe_hand"};};
  assert.equal(f.run("iron",{home:[0,64,0],furnace:[1,64,0],table:[2,64,0],ore:[[0,64,1]]}).reason,"unsafe_hand");
  assert.deepEqual(ironDeny,[true]);
  assert.equal(menu,null);
});
