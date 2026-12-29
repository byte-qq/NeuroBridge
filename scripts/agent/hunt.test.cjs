const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

function fixture() {
  const state = {followRadius:3,allowBreak:false,allowPlace:false,allowBreakAnyway:'[]',failureTimeoutMS:1500};
  const hits = [], mobs = [], presets = new Map();
  let idle = true, hp = 20, now = 0, aim, gained = 0, nextToken = 1;
  const br = {
    setting(k,v) { if(v !== undefined) state[k]=v; return state[k]; },
    enterScopedSettings(preset) {
      if (!idle) return {ok:false,reason:'navigation_busy',restored:true};
      if (preset === 'protected_walk') {
        const saved = Object.entries({allowBreak:false,allowPlace:false,allowBreakAnyway:'[]'})
          .map(([k,value])=>({k,before:state[k],value}));
        for (const s of saved) state[s.k]=s.value;
        const token=nextToken++;
        presets.set(token,{saved,preset});
        return {ok:true,token};
      }
      if (state.allowBreakAnyway !== '[]') return {ok:false,reason:'unsafe_navigation_settings',restored:true};
      if (preset === 'return_no_dig' && (state.allowBreak !== false || state.allowPlace !== false))
        return {ok:false,reason:'unsafe_navigation_settings',restored:true};
      if (preset !== 'excavate' && preset !== 'return_no_dig')
        return {ok:false,reason:'unknown_preset',restored:true};
      const applied = [
        ['failureTimeoutMS', 2000],
        ['allowBreak', preset === 'excavate'],
        ['allowPlace', true]
      ];
      const saved = applied.map(([k,v]) => ({k, before: state[k], value: v}));
      for (const s of saved) state[s.k] = s.value;
      const token = nextToken++;
      presets.set(token, {saved, preset});
      return {ok:true, token, presetMs:2000};
    },
    exitScopedSettings(token) {
      const entry = presets.get(token);
      if (!entry) return {ok:false,restored:false,reason:'invalid_scope',conflicts:[],failed:[]};
      presets.delete(token);
      const conflicts = [], failed = [];
      for (let i = entry.saved.length - 1; i >= 0; i--) {
        const s = entry.saved[i];
        if (state[s.k] !== s.value) { conflicts.push(s.k); continue; }
        state[s.k] = s.before;
        if (state[s.k] !== s.before) failed.push(s.k);
      }
      const restored = conflicts.length === 0 && failed.length === 0;
      return {ok:restored, restored, conflicts, failed};
    },
    isIdle:()=>idle, cancelOwned(){idle=true;},
    command(cmd){ assert.equal(cmd,'follow entity chicken'); idle=false; return true; },
    gotoNear(x,y,z,r){ if (r!==1) assert.equal(state.allowBreak,true); idle=false; return true; },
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

test('hunt scopes only follow and restores exceptions even when pursuit throws',()=>{
  const f=fixture();
  Object.assign(f.state,{allowBreak:true,allowPlace:true,allowBreakAnyway:'[dirt]'});
  const before={...f.state};
  f.add(1,10);
  f.br.gotoNear=()=>{
    assert.equal(f.state.allowBreak,false);
    assert.equal(f.state.allowPlace,false);
    assert.equal(f.state.allowBreakAnyway,'[]');
    throw Error('interrupted');
  };
  assert.throws(()=>f.hunt(),/interrupted/);
  assert.deepEqual(f.state,before);
  f.br.enterScopedSettings=()=>assert.fail('no pursuit');
  f.add(2,2);
  assert.ok(f.hunt({follow:false}).ok);
  assert.deepEqual(f.state,before);
});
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
for(const cause of ['timeout','interrupted','target_stalled']){
  test('pursuit restores settings on '+cause,()=>{
    const f=fixture(); f.add(1,10);
    if(cause==='interrupted') f.mc.waitTick=f.damage;
    assert.equal(f.hunt({seconds:cause==="timeout"?2:10}).reason,cause);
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

test('fixed hunt never pursues a different animal and ignores named or young animals',()=>{
  const f=fixture(); f.add(1,10); f.add(2,2);
  const list=f.mc.world.getNearbyEntities();
  list[0].baby=true; list[1].named=true;
  assert.equal(f.hunt().reason,'target_not_nearby');
  list[0].baby=false; list[1].named=false;
  f.br.gotoNear=x=>{assert.equal(x,10);return false;};
  assert.equal(f.hunt({aura:false,id:1}).reason,'follow_rejected');
  assert.deepEqual(f.hits,[]);
});

test('equip verifies short and canonical IDs and preserves occupied slots',()=>{
  const f=fixture(); let held=null;
  f.mc.inv.getItemOffhand=()=>held;
  f.mc.inv.equipOffhand=id=>{held={id};};
  for(const offhand of ['shield','minecraft:shield','shield'])
    assert.equal(f.run({offhand},'equip_gear').ok,true);
  assert.equal(held.id,'minecraft:shield');
  assert.equal(f.run({offhand:'mod:shield'},'equip_gear').reason,'offhand_occupied');
});

test('field_ore and field_return delegate preset to scoped bindings without hardcoded 2000',()=>{
  for (const name of ['field_ore','field_return']) {
    const src = fs.readFileSync(path.join(__dirname,'../../skills/neurobridge-play/scripts',name+'.js'),'utf8');
    assert.ok(!/\b2000\b/.test(src), name + ' must not hardcode 2000');
  }

  // field_return dig=false uses return_no_dig, requests verified gotoNear, and waits with ownedOnly=true.
  const f = fixture();
  const seen = [];
  let gotoArgs = null;
  let waitArgs = null;
  const origEnter = f.br.enterScopedSettings;
  f.br.enterScopedSettings = preset => { seen.push(preset); return origEnter(preset); };
  f.br.gotoNear = (...args) => { gotoArgs = args; assert.equal(f.state.allowBreak, false); assert.equal(f.state.allowPlace, true); return true; };
  f.br.waitUntil = (...args) => { waitArgs = args; return {ok:true,reason:'completed'}; };
  const noDig = f.run({target:[1,64,2],dig:false},'field_return');
  assert.equal(noDig.ok, true);
  assert.deepEqual(seen, ['return_no_dig']);
  assert.deepEqual(gotoArgs, [1, 64, 2, 1, true]);
  assert.deepEqual(waitArgs, [75, 10, true, true]);
  assert.equal(f.state.failureTimeoutMS, 1500);
  assert.equal(f.state.allowPlace, false);
  assert.equal(f.state.allowBreak, false);

  // Declined verified dispatch skips waitUntil and restores settings cleanly.
  const declined = fixture();
  let waited = 0;
  declined.br.gotoNear = () => false;
  declined.br.waitUntil = () => { waited++; return {ok:true,reason:'completed'}; };
  const declinedOut = declined.run({target:[1,64,2],dig:true},'field_return');
  assert.equal(declinedOut.ok, false);
  assert.equal(declinedOut.reason, 'route_rejected');
  assert.equal(declinedOut.restored, true);
  assert.equal(waited, 0);
  assert.equal(declined.state.failureTimeoutMS, 1500);
  assert.equal(declined.state.allowBreak, false);
  assert.equal(declined.state.allowPlace, false);

  // Manual edit conflict is never overwritten and marks restored=false.
  const conflict = fixture();
  conflict.br.waitUntil = () => { conflict.state.failureTimeoutMS = 999; return {ok:true,reason:'completed'}; };
  const conflictOut = conflict.run({target:[1,64,2],dig:true},'field_return');
  assert.equal(conflictOut.ok, false);
  assert.equal(conflictOut.restored, false);
  assert.equal(conflictOut.reason, 'check_navigation_settings');
  assert.deepEqual(conflictOut.conflicts, ['failureTimeoutMS']);
  assert.equal(conflict.state.failureTimeoutMS, 999);

  // Restoration failure marks ok=false and surfaces failed list.
  const broken = fixture();
  broken.br.exitScopedSettings = () => ({ok:false,restored:false,conflicts:[],failed:['allowPlace']});
  const brokenOut = broken.run({target:[1,64,2],dig:true},'field_return');
  assert.equal(brokenOut.ok, false);
  assert.equal(brokenOut.restored, false);
  assert.deepEqual(brokenOut.failed, ['allowPlace']);

  // Missing preset bindings fail explicitly without mutating settings.
  const missing = fixture();
  delete missing.br.enterScopedSettings;
  assert.equal(missing.run({target:[1,64,2],dig:true},'field_return').reason, 'api_unavailable');
  assert.equal(missing.state.failureTimeoutMS, 1500);

  // field_ore partial setup failure never dispatches br.mine.
  const ore = fixture();
  let mined = 0;
  ore.br.mine = () => { mined++; return true; };
  ore.br.enterScopedSettings = () => ({ok:false,reason:'settings_changed',restored:true,conflicts:[],failed:['allowPlace']});
  const oreFail = ore.run({block:'minecraft:coal_ore',item:'minecraft:coal',until:1,seconds:10},'field_ore');
  assert.equal(oreFail.ok, false);
  assert.equal(oreFail.reason, 'settings_changed');
  assert.equal(mined, 0);

  // field_ore restores scope even when br.mine throws.
  const oreThrow = fixture();
  oreThrow.br.mine = () => { throw new Error('mine boom'); };
  assert.throws(() => oreThrow.run({block:'minecraft:coal_ore',item:'minecraft:coal',until:1,seconds:10},'field_ore'), /mine boom/);
  assert.equal(oreThrow.state.failureTimeoutMS, 1500);
  assert.equal(oreThrow.state.allowBreak, false);
  assert.equal(oreThrow.state.allowPlace, false);
});
