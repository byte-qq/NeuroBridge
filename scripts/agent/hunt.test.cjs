const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

function fixture() {
  const state = {followRadius:3,allowBreak:false,allowPlace:false,allowBreakAnyway:'[]',failureTimeoutMS:1500};
  const hits = [], mobs = [];
  let idle = true, hp = 20, now = 0, aim, gained = 0;
  const br = {
    setting(k,v) { if(v !== undefined) state[k]=v; return state[k]; },
    isIdle:()=>idle, cancelOwned(){idle=true;},
    command(cmd){ assert.equal(cmd,'follow entity chicken'); idle=false; return true; },
    gotoNear(){ assert.equal(state.allowBreak,true); idle=false; return true; },
    waitUntil(){ return {ok:true,reason:'completed'}; }
  };
  const mc = {
    gui:{isOpen:()=>false}, inv:{countItem:()=>gained, selectHotbar:()=>true},
    world:{getNearbyEntities:()=>mobs,rayTrace:()=>({type:aim===1?'block':'miss'})},
    waitTick(t){now+=50*t;},
    player:{
      getPos:()=>({x:1,y:64,z:2}),getHealth:()=>hp,getEyePos:()=>({x:0,y:1,z:0}),
      lookAt(x){aim=x;},collectNearbyDrops(){gained=hits.length;},
      attackEntity(id){
        assert.ok(idle);
        hits.push(id);
        mobs.find(e=>e.id===id).health=0;
        return {ok:true,entityId:id};
      }
    }
  };
  function run(ARGS,name='hunt_food'){
    const code=fs.readFileSync(path.join(__dirname,'../../skills/neurobridge-play/scripts',name+'.js'),'utf8');
    return JSON.parse(vm.runInNewContext(code,{mc,br,ARGS,Date:{now:()=>now}},{timeout:1000}));
  }
  return {state,br,mc,hits,run,damage(){hp--;},
    add(id,x,type='chicken'){mobs.push({id,x,y:0,z:0,type:'minecraft:'+type,distance:x,health:4});},
    hunt(opts){return run({animal:'chicken',aura:true,id:0,limit:2,seconds:10,follow:true,...opts});}};
}

test('aura sorts by range, skips obstacles and other species, caps targets',()=>{
  const f=fixture();
  f.add(1,1); f.add(2,0.5,'player'); f.add(3,2.7); f.add(4,2); f.add(5,2.5);
  assert.equal(f.hunt().gained,2);
  assert.deepEqual(f.hits,[4,5]);
  assert.equal(f.state.followRadius,3);
});
test('pursuit reacquires nearby animal and stops before attack',()=>{
  const f=fixture(); f.add(1,10);
  const wait=f.mc.waitTick;
  f.mc.waitTick=t=>{wait(t);if(t===3)f.add(2,2);};
  assert.ok(f.hunt({limit:1}).ok);
  assert.deepEqual(f.hits,[2]);
});
test('fixed ID does not switch, invalid aura and non-food targets rejected',()=>{
  const f=fixture(); f.add(1,2); f.add(2,2.5);
  assert.equal(f.hunt({animal:'player'}).reason,'invalid_target');
  assert.equal(f.hunt({id:1}).reason,'invalid_target');
  assert.ok(f.hunt({aura:false,id:2}).ok);
  assert.deepEqual(f.hits,[2]);
});
for(const cause of ['timeout','interrupted']){
  test('pursuit restores settings on '+cause,()=>{
    const f=fixture(); f.add(1,10);
    if(cause==='interrupted') f.mc.waitTick=f.damage;
    assert.equal(f.hunt().reason,cause);
    assert.ok(f.br.isIdle()); assert.equal(f.state.followRadius,3);
    assert.deepEqual(f.hits,[]);
  });
}
test('exit checks actual position and restores original timeout',()=>{
  const f=fixture();
  assert.equal(f.run({target:[1,95,2],dig:true},'field_return').reason,'missed_exit');
  assert.ok(f.run({target:[1,64,2],dig:true},'field_return').ok);
  assert.equal(f.state.failureTimeoutMS,1500);
  assert.ok(!f.state.allowPlace && !f.state.allowBreak && f.br.isIdle());
});
