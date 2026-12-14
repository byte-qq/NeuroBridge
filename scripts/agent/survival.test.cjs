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
  const {run,pos,blocks}=fixture();
  const args={items:[['dirt',2]]};
  assert.equal(run('store_items',args).ok,false);
  blocks[pos]='minecraft:chest';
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

test('grass skips inaccessible first match and prefers a reachable one',()=>{
  const {run,mc,br,blocks,items}=fixture();
  br.setting=k=>k==='allowBreakAnyway'?'[]':'false';
  mc.world.findBlocks=()=>({blocks:[{x:9,y:64,z:3},{x:2,y:64,z:3}]});
  mc.player.canInteract=x=>({ok:x===2});
  blocks[[2,64,3]]='minecraft:grass';
  mc.player.collectNearbyDrops=()=>{items['minecraft:wheat_seeds']=1;};
  assert.ok(run('grass_seeds',{until:1}).ok);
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
