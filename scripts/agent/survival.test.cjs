const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

function fixture() {
  const pos = [2,64,3], blocks = {}, items = {};
  let selected, menu;
  const mc = {
    waitTick() {},
    gui: { isOpen: () => !!menu },
    world: {
      getBlock: (...p) => blocks[p] ?? 'minecraft:dirt',
      getBlockInfo: (...p) => ({id:mc.world.getBlock(...p),properties:{level:"0"}}),
      findBlocks: () => ({blocks:[{x:2,y:64,z:3}]})
    },
    player: {
      getHealth: () => 20, getPos: () => ({x:0,y:65,z:0}), lookAt() {},
      canInteract: () => ({ok:true}), collectNearbyDrops() {},
      breakBlockAt(x,y,z,tool,expected) {
        assert.equal(blocks[[x,y,z]], expected);
        blocks[[x,y,z]]='minecraft:air';
        items[expected]=(items[expected]||0)+1;
        return {ok:true};
      },
      pourWaterAt(x,y,z) { return this.interactBlock(x,y-1,z); },
      interactBlock(x,y,z) {
        const above=[x,y+1,z];
        if (selected==='minecraft:stone_hoe') blocks[[x,y,z]]='minecraft:farmland';
        else if (selected==='minecraft:water_bucket') {
          blocks[above]='minecraft:water'; items['minecraft:bucket']=1;
        } else if (selected==='minecraft:bucket') items['minecraft:water_bucket']=1;
        else if (selected) blocks[above]=selected.replace('pumpkin_seeds','pumpkin_stem').replace('wheat_seeds','wheat');
        else menu='minecraft:generic_9x3';
        return {ok:true};
      }
    },
    inv: {
      getContainerType: () => menu, getItemInHand: () => ({id:selected||'minecraft:air'}),
      countItem: id => items[id]||0, selectHotbar(id) {
        if (!items[id]) return false;
        selected=id; return true;
      },
      refillSlot: () => ({ok:false,reason:'slot_changed'}),
      depositItem: (id,n) => ({ok:true,moved:n}), takeContainerItem: () => ({ok:false,moved:0})
    }
  };
  const br={isIdle:()=>true};
  function run(name,ARGS) {
    const file=path.resolve(__dirname,'../../skills/neurobridge-play/scripts',name+'.js');
    const params=require('../../skills/neurobridge-play/scripts/survival.json')[name].params;
    for (const key of Object.keys(ARGS)) assert.ok(Object.hasOwn(params,key));
    ARGS={...params,...ARGS};
    return JSON.parse(vm.runInNewContext(fs.readFileSync(file,'utf8'),{ARGS,mc,br},{timeout:1000}));
  }
  return {run,pos,blocks,items,mc,br};
}

for (const [seed,crop] of [['wheat_seeds','wheat'],['pumpkin_seeds','pumpkin_stem'],['sugar_cane','sugar_cane']]) {
  test('sow '+crop+' and verify a second run makes no edits',()=>{
    const {run,pos,blocks,items}=fixture();
    items['minecraft:'+seed]=items['minecraft:stone_hoe']=1;
    blocks[[2,65,3]]='minecraft:air';
    const args={tiles:[pos],crop:crop==='wheat'?undefined:crop};
    assert.equal(run('shore_sow',args).ok,true);
    assert.deepEqual(run('shore_sow',args).planted,[]);
    blocks[pos]='minecraft:stone'; blocks[[2,65,3]]='minecraft:air';
    assert.equal(run('shore_sow',args).ok,false);
  });
}
test('exact log, protected cane base and sheared leaves',()=>{
  const {run,pos,blocks,items}=fixture();
  blocks[pos]='minecraft:sugar_cane';
  assert.equal(run('mine_vein',{block:'sugar_cane',targets:[pos]}).reason,'unexpected_block');
  blocks[pos]='minecraft:oak_log';
  assert.equal(run('mine_vein',{block:'oak_log',targets:[pos]}).gained,1);
  blocks[pos]='minecraft:oak_leaves'; items['minecraft:shears']=1;
  assert.equal(run('mine_vein',{block:'oak_leaves',tool:'shears'}).brokenCount,1);
});
test('irrigation rejects an open side and verifies contained water',()=>{
  const {run,pos,blocks,items}=fixture();
  blocks[pos]='minecraft:water'; items['minecraft:bucket']=1;
  assert.equal(run('field_water',{target:pos,action:'fill'}).ok,true);
  items['minecraft:bucket']=0; items['minecraft:torch']=1;
  blocks[pos]='minecraft:grass_block'; blocks[[3,64,3]]='minecraft:air';
  const args={target:pos,action:'pour',dig:true};
  assert.equal(run('field_water',args).reason,'uncontained');
  assert.equal(blocks[pos],'minecraft:grass_block');
  blocks[[3,64,3]]='minecraft:farmland';
  assert.equal(run('field_water',args).ok,true);
});
test('refill stops on a changed slot',()=>{
  const {run}=fixture();
  assert.equal(run('field_hand',{item:'shears',slot:1,expected:''}).reason,'slot_changed');
});
test('open a verified chest and check both transfer outcomes',()=>{
  const {run,pos,blocks,mc}=fixture();
  const args={items:[['dirt',2]]};
  assert.equal(run('store_items',args).ok,false);
  blocks[pos]='minecraft:chest';
  assert.equal(run('open_station',{x:2,y:64,z:3}).reason,'unsafe_hand');
  assert.equal(mc.gui.isOpen(),false);
  mc.player.canInteract=()=>({ok:true,hand:{mainUnsafe:false,offUnsafe:false}});
  assert.equal(run('open_station',{x:2,y:64,z:3}).ok,true);
  assert.equal(run('store_items',args).ok,true);
  assert.equal(run('store_items',{...args,take:true}).ok,false);
});
test('field surveys batch reads and only sample rows for the optional map',()=>{
  const {run,mc,pos}=fixture();
  const requests=[];
  mc.world.getBlock=()=>assert.fail('no per-cell bridge calls');
  mc.world.scanTerrain=raw=>{
    const q=JSON.parse(raw); requests.push(q);
    return JSON.stringify({ok:true,step:1,rows:q.map?[[1,2,3],[4,5,6],[7,8,9]]:undefined});
  };
  assert.deepEqual(run('field_ground',{origin:pos,radius:1,step:2,map:true}).rows,[[1,3],[7,9]]);
  assert.equal(run('field_ground',{origin:pos}).rows,undefined);
  assert.equal(run('field_scan',{terrain:{origin:pos,radius:3}}).ok,true);
  assert.deepEqual(requests[2],{origin:pos,radius:3});
  assert.equal(requests.length,3);
  assert.throws(()=>run('field_scan',{terrain:{origin:pos},points:[pos]}),/alone/);
});
test('scan IDs, points and slices',()=>{
  const {run,pos}=fixture();
  assert.deepEqual(run('field_scan',{ids:['dirt']}).results[0][1],[pos]);
  assert.equal(run('field_scan',{points:[pos]}).results[0][1],'minecraft:dirt');
  assert.deepEqual(run('field_scan',{origin:pos,size:[2,1,1]}).rows,[[0,0]]);
});

test('field_scan box mode normalizes, respects manifest defaults, rejects mixed/invalid args and guards responses',()=>{
  const {run,mc,pos}=fixture();
  const calls=[];
  mc.world.getBlock=()=>assert.fail('box mode must not call getBlock per cell');
  mc.world.scanBox=(...args)=>{
    calls.push(args);
    return {ok:true,id:args[0],count:17,sample:[[101,64,202],[102,64,202]].slice(0,args[7]),truncated:17>Math.min(2,args[7]),complete:true,unloadedChunks:0};
  };
  const r=run('field_scan',{box:[119,64,204,100,64,200],ids:['dirt_path'],limit:2});
  assert.deepEqual(r,{ok:true,id:'minecraft:dirt_path',count:17,sample:[[101,64,202],[102,64,202]],truncated:true,complete:true,unloadedChunks:0});
  assert.deepEqual(calls[0],['minecraft:dirt_path',100,64,200,119,64,204,2]);

  // Merged manifest default radius:24 works; count-only uses limit:1.
  const countOnly=run('field_scan',{box:[100,64,200,119,64,204],ids:['minecraft:dirt_path'],limit:1});
  assert.deepEqual([countOnly.ok,countOnly.count,countOnly.sample.length,countOnly.truncated],[true,17,1,true]);

  for (const bad of [
    {box:[100,64,200,119,64,204],ids:['dirt_path'],terrain:{origin:pos}},
    {box:[100,64,200,119,64,204],ids:['dirt_path'],points:[pos]},
    {box:[100,64,200,119,64,204],ids:['dirt_path'],origin:pos},
    {box:[100,64,200,119,64,204],ids:['dirt_path'],size:[1,1,1]},
    {box:[100,64,200,119,64,204],ids:['dirt_path','stone']},
    {box:[100,64,200,119,64,204],ids:['dirt_path,stone']},
    {box:[100,64,200,119,64,204],ids:[]},
    {box:[100,64,200,119,64,204]},
    {box:[0,0,0,100000,0,0],ids:['stone']},
    {box:[100.5,64,200,101,64,200],ids:['stone']},
    {box:[30000001,64,200,30000001,64,200],ids:['stone']},
    {box:[100,64,200,101,64,200],ids:['stone'],limit:0},
    {box:[100,64,200,101,64,200],ids:['stone'],limit:25},
    {box:true,ids:['stone']},
    {box:null,ids:['stone']}
  ]) {
    assert.throws(()=>run('field_scan',bad),JSON.stringify(bad));
  }

  mc.world.scanBox=()=>({ok:false,reason:'out_of_bounds',detail:'outside build height'});
  assert.deepEqual(run('field_scan',{box:[0,-65,0,0,-65,0],ids:['stone']}),
    {ok:false,reason:'out_of_bounds',detail:'outside build height'});

  mc.world.scanBox=()=>({ok:true,id:'minecraft:stone',count:1,sample:[],truncated:false,complete:true,unloadedChunks:0});
  assert.equal(run('field_scan',{box:[0,64,0,0,64,0],ids:['stone']}).reason,'invalid_result');

  for (const malformed of [
    // Foreign block ID.
    {ok:true,id:'minecraft:dirt',count:1,sample:[[0,64,0]],truncated:false,complete:true,unloadedChunks:0},
    // Count exceeds box volume (2 cells total).
    {ok:true,id:'minecraft:stone',count:3,sample:[[0,64,0]],truncated:true,complete:true,unloadedChunks:0},
    // Sample length exceeds count.
    {ok:true,id:'minecraft:stone',count:1,sample:[[0,64,0],[1,64,0]],truncated:false,complete:true,unloadedChunks:0},
    // Sample coordinate outside requested box bounds (x, y, z).
    {ok:true,id:'minecraft:stone',count:1,sample:[[2,64,0]],truncated:false,complete:true,unloadedChunks:0},
    {ok:true,id:'minecraft:stone',count:1,sample:[[0,65,0]],truncated:false,complete:true,unloadedChunks:0},
    {ok:true,id:'minecraft:stone',count:1,sample:[[0,64,-1]],truncated:false,complete:true,unloadedChunks:0},
  ]) {
    mc.world.scanBox=()=>malformed;
    assert.equal(run('field_scan',{box:[1,64,0,0,64,0],ids:['stone'],limit:2}).reason,'invalid_result',JSON.stringify(malformed));
  }

  delete mc.world.scanBox;
  assert.equal(run('field_scan',{box:[0,64,0,0,64,0],ids:['stone']}).reason,'api_unavailable');
});

test('irrigation rejects side hits and a source lost after switching away',()=>{
  const {run,pos,blocks,items,mc}=fixture();
  const args={target:pos,action:'pour'};
  items['minecraft:torch']=1;
  items['minecraft:water_bucket']=1;
  blocks[pos]='minecraft:air';
  const pour=mc.player.pourWaterAt;
  mc.player.pourWaterAt=()=>({ok:false,reason:"blocked"});
  assert.equal(run('field_water',args).reason,'blocked');
  mc.player.pourWaterAt=pour;
  mc.waitTick=n=>{if(n===10) blocks[pos]='minecraft:air';};
  assert.equal(run('field_water',args).reason,'source_changed');
});

test('sowing approaches the soil then rechecks actual reach',()=>{
  const {run,pos,blocks,items,br,mc}=fixture();
  let arrived=false;
  br.approachBlock=()=>arrived=true;
  mc.player.canInteract=()=>({ok:arrived});
  items['minecraft:wheat_seeds']=1;
  blocks[pos]='minecraft:farmland';
  blocks[[2,65,3]]='minecraft:air';
  assert.ok(run('shore_sow',{tiles:[pos]}).ok);
  assert.ok(arrived);
});

function grassFixture() {
  const f=fixture();
  f.br.setting=k=>k==='allowBreakAnyway'?'[]':'false';
  f.br.grassSeeds=()=>{throw Error('unexpected mining');};
  f.mc.player.collectNearbyDrops=()=>{throw Error('unexpected pickup');};
  return f;
}

test('existing seed stock and zero limit never dispatch a mine',()=>{
  const {run,items}=grassFixture();
  items['minecraft:wheat_seeds']=4;
  assert.equal(run('grass_seeds',{until:4}).reason,'target');
  assert.equal(run('grass_seeds',{until:5,max:0}).reason,'limit');
});

test('native grass collection stops with actual stock and skips redundant pickup',()=>{
  const {run,br,items}=grassFixture();
  br.grassSeeds=(max,until,seconds)=>{
    assert.deepEqual([max,until],[9,4]);
    assert.ok(seconds>0 && seconds<=12);
    items['minecraft:wheat_seeds']=4;
    return {reason:'target',cut:6,skipped:0,idle:true};
  };
  const r=run('grass_seeds',{max:9,until:4,seconds:12});
  assert.deepEqual([r.ok,r.gained,r.cut,r.pickups],[true,4,6,0]);
});

test('seed pickup after mining filters drops and excludes prior stock',()=>{
  const {run,br,mc,items}=grassFixture();
  items['minecraft:wheat_seeds']=1;
  br.grassSeeds=()=>({reason:'limit',cut:2,skipped:0,idle:true});
  mc.player.collectNearbyDrops=(r,n,ids)=>{
    assert.deepEqual([...ids],['minecraft:wheat_seeds']);
    items[ids[0]]++;
  };
  const r=run('grass_seeds',{max:2,until:4});
  assert.deepEqual([r.ok,r.before,r.gained,r.seeds,r.cut,r.reason,r.pickups],[false,1,1,2,2,'limit',1]);
});

test('timeout preserves partial results without starting another action',()=>{
  const {run,br,items}=grassFixture();
  br.grassSeeds=()=>{
    items['minecraft:wheat_seeds']=1;
    return {reason:'timeout',cut:3,skipped:0,idle:true};
  };
  const r=run('grass_seeds',{until:2});
  assert.deepEqual([r.ok,r.gained,r.cut,r.reason,r.idle],[false,1,3,'timeout',true]);
});

test('grass pickup requires restored settings and idle navigation',()=>{
  const {run,br}=grassFixture();
  br.grassSeeds=()=>{
    br.setting=k=>k==='allowBreak'?'true':k==='allowBreakAnyway'?'[]':'false';
    return {reason:'limit',cut:3,skipped:0,idle:true};
  };
  assert.equal(run('grass_seeds',{}).reason,'unsafe_navigation_settings');
});

function villageFixture() {
  let now = 1000, dim = 'minecraft:overworld', aborted = false;
  let entities = [], bells = { blocks: [], truncated: false, unloadedChunks: 0 }, beds = { blocks: [], truncated: false, unloadedChunks: 0 };
  const sleeps = [];
  const mc = {
    time: () => now,
    isAborted: () => aborted,
    sleep: (ms) => { sleeps.push(ms); now += ms; },
    log: () => assert.fail('scan_village must not rely on mc.log'),
    world: {
      getDimension: () => dim,
      getNearbyEntities: () => entities,
      findBlocks: (id) => { assert.equal(id, 'minecraft:bell'); return bells; },
      findBeds: () => beds
    }
  };
  const file = path.resolve(__dirname, '../../skills/neurobridge-play/scripts/scan_village.js');
  const code = fs.readFileSync(file, 'utf8');
  const manifest = require('../../skills/neurobridge-play/scripts/survival.json').scan_village;
  function run(args, useManifest = true) {
    const context = { mc };
    if (useManifest) {
      for (const key of Object.keys(args || {})) assert.ok(Object.hasOwn(manifest.params, key), 'undeclared ' + key);
      context.ARGS = { ...manifest.params, ...args };
    } else if (args !== undefined) {
      context.ARGS = args;
    }
    const raw = vm.runInNewContext(code, context, { timeout: 1000 });
    assert.equal(typeof raw, 'string');
    return JSON.parse(raw);
  }
  return {
    run, sleeps, mc,
    setNow: v => { now = v; },
    setDim: v => { dim = v; },
    setAborted: v => { aborted = v; },
    setEntities: v => { entities = v; },
    setBells: v => { bells = v; },
    setBeds: v => { beds = v; }
  };
}

test('scan_village returns ok JSON for direct execution, manifest defaults, villager, bell, weak clues and no_candidate', () => {
  const f = villageFixture();
  const emptyDirect = f.run(undefined, false);
  assert.deepEqual([emptyDirect.ok, emptyDirect.reason, emptyDirect.candidate, emptyDirect.checks, emptyDirect.limited],
    [true, 'no_candidate', null, 1, false]);
  assert.deepEqual(f.sleeps, []);

  const emptyManifest = f.run({});
  assert.deepEqual([emptyManifest.ok, emptyManifest.reason, emptyManifest.candidate, emptyManifest.checks],
    [true, 'no_candidate', null, 1]);

  f.setBeds({ blocks: [{ x: 40, y: 64, z: 0 }], truncated: true, unloadedChunks: 0 });
  const bed = f.run({});
  assert.deepEqual([bed.ok, bed.reason, bed.candidate, bed.limited],
    [true, 'weak_clue', { type: 'bed', x: 40, y: 64, z: 0 }, true]);

  f.setEntities([{ type: 'minecraft:iron_golem', x: 50, y: 64, z: 0, health: 100 }]);
  const golem = f.run({});
  assert.deepEqual([golem.ok, golem.reason, golem.candidate],
    [true, 'weak_clue', { type: 'iron_golem', x: 50, y: 64, z: 0 }]);

  f.setBells({ blocks: [{ x: 60.7, y: 65, z: -2.1 }], truncated: false, unloadedChunks: 2 });
  const bell = f.run({});
  assert.deepEqual([bell.ok, bell.reason, bell.candidate, bell.limited],
    [true, 'candidate', { type: 'bell', x: 60, y: 65, z: -3 }, true]);

  f.setEntities([{ type: 'minecraft:villager', x: 10.2, y: 64, z: 5.9, health: 20 }]);
  const villager = f.run({});
  assert.deepEqual([villager.ok, villager.reason, villager.candidate],
    [true, 'candidate', { type: 'villager', x: 10, y: 64, z: 5 }]);
});

test('scan_village applies base exclusion, false sentinel and rejects invalid arguments', () => {
  const f = villageFixture();
  f.setEntities([
    { type: 'minecraft:villager', x: 10, y: 64, z: 10, health: 20 },
    { type: 'minecraft:villager', x: 50, y: 64, z: 0, health: 20 }
  ]);
  const excluded = f.run({ exclude: [0, 0], excludeRadius: 20 });
  assert.deepEqual([excluded.ok, excluded.reason, excluded.candidate],
    [true, 'candidate', { type: 'villager', x: 50, y: 64, z: 0 }]);

  const unexcluded = f.run({ exclude: false, excludeRadius: 100 });
  assert.equal(unexcluded.candidate.x, 10);

  for (const bad of [
    { radius: 0 }, { radius: 97 }, { radius: 1.5 },
    { seconds: -1 }, { seconds: 91 },
    { excludeRadius: -1 },
    { exclude: null }, { exclude: true }, { exclude: [1] }, { exclude: [1, 2, 3] }, { exclude: [NaN, 0] }
  ]) {
    const r = f.run(bad);
    assert.deepEqual([r.ok, r.reason], [false, 'invalid_argument'], JSON.stringify(bad));
  }
});

test('scan_village separates failed reads, dimension switch, abort and respects timeout', () => {
  const f = villageFixture();
  f.setBells({ ok: false, reason: 'chunk_error', detail: 'bad chunk' });
  const badBell = f.run({});
  assert.deepEqual([badBell.ok, badBell.reason, badBell.candidate, badBell.detail],
    [false, 'chunk_error', null, 'bad chunk']);

  f.setBells({ blocks: [], truncated: false, unloadedChunks: 0 });
  f.mc.world.getNearbyEntities = () => { throw new Error('boom'); };
  const thrown = f.run({});
  assert.deepEqual([thrown.ok, thrown.reason, thrown.candidate], [false, 'read_failed', null]);

  // Dimension change during scan must not leak an earlier weak clue.
  const dimSwitch = villageFixture();
  dimSwitch.setEntities([{ type: 'minecraft:iron_golem', x: 40, y: 64, z: 0, health: 50 }]);
  dimSwitch.mc.world.findBlocks = () => { dimSwitch.setDim('minecraft:the_nether'); return { blocks: [], truncated: false, unloadedChunks: 0 }; };
  const changed = dimSwitch.run({ seconds: 10 });
  assert.deepEqual([changed.ok, changed.reason, changed.candidate], [false, 'dimension_changed', null]);

  // Dimension change during the final sleep (as deadline expires) must not leak an earlier weak clue.
  const lastSleepSwitch = villageFixture();
  lastSleepSwitch.setEntities([{ type: 'minecraft:iron_golem', x: 40, y: 64, z: 0, health: 50 }]);
  const baseSleep = lastSleepSwitch.mc.sleep;
  lastSleepSwitch.mc.sleep = (ms) => { baseSleep(ms); lastSleepSwitch.setDim('minecraft:the_nether'); };
  const changedOnLastSleep = lastSleepSwitch.run({ seconds: 2 });
  assert.deepEqual([changedOnLastSleep.ok, changedOnLastSleep.reason, changedOnLastSleep.candidate], [false, 'dimension_changed', null]);
  assert.deepEqual(lastSleepSwitch.sleeps, [2000]);

  // Abort during scan must return ok:false without leaking clues.
  const aborted = villageFixture();
  aborted.setEntities([{ type: 'minecraft:iron_golem', x: 40, y: 64, z: 0, health: 50 }]);
  aborted.mc.sleep = () => { aborted.setAborted(true); };
  const stop = aborted.run({ seconds: 10 });
  assert.deepEqual([stop.ok, stop.reason, stop.candidate], [false, 'aborted', null]);

  // Timeout sleeps in <=3000ms slices and finishes with no_candidate.
  const timed = villageFixture();
  const done = timed.run({ seconds: 5 });
  assert.deepEqual([done.ok, done.reason, done.checks], [true, 'no_candidate', 2]);
  assert.deepEqual(timed.sleeps, [3000, 2000]);
});
