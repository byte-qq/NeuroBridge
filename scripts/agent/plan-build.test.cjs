const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const root = path.resolve(__dirname, '../../skills/neurobridge-play/scripts');
const source = fs.readFileSync(path.join(root, 'plan_build.js'), 'utf8');
const defaults = require(path.join(root, 'survival.json')).plan_build.params;

function plan(input,world) {
  const calls = [];
  const build = {
    create(...args) { calls.push(JSON.parse(JSON.stringify(args))); return {planId:7}; },
    road(...args) { calls.push(args); return {planId:7}; },
    preview(planId) { return {ok:true,planId}; }
  };
  const ARGS = {...defaults,...input};
  return {calls, result:JSON.parse(vm.runInNewContext(source,{ARGS,mc:{build,world}},{timeout:1000}))};
}
test('relative boxes, openings, mixed materials and absolute fit targets',()=>{
  const stair = {facing:'west',half:'top'};
  const {calls,result} = plan({origin:[-10,63,7],boxes:[[[-1,0,0],[0,0,0],'stone']],
    keepClear:[[0,1,1]],blocks:[[1,0,0,'mod:block'],[0,1,0,'oak_stairs',stair]],
    details:[[2,0,0,'torch']]});
  assert.deepEqual(calls,[[[-10,63,7],[[-1,0,0,'minecraft:stone'],[0,0,0,'minecraft:stone'],[1,0,0,'mod:block']],[[0,1,1]]]]);
  assert.equal(result.planId,7);
  assert.deepEqual(result.fit,{place:false,inventory:false,cells:[[-8,63,7,'minecraft:torch',{}],[-10,64,7,'minecraft:oak_stairs',stair]]});
});
test('details alone do not replace the active plan',()=>{
  const {calls,result}=plan({x:0,y:0,z:0,blocks:[[0,0,0,'oak_fence']]});
  assert.equal(calls.length,0);
  assert.equal(result.details,1);
  assert.equal(result.planId,undefined);
});
test('reject collisions, invalid states, oversized volumes and missing origins',()=>{
  const origin=[0,0,0];
  assert.throws(()=>plan({blocks:[[0,0,0,'stone']]}),/origin/);
  assert.throws(()=>plan({origin,blocks:[[0,0,0,'oak_door']],keepClear:[[0,1,0]]}),/Overlapping/);
  assert.throws(()=>plan({origin,blocks:[[0,0,0,'oak_stairs']]}),/facing/);
  assert.throws(()=>plan({origin,blocks:[[0,0,0,'oak_slab']]}),/slab/);
  assert.throws(()=>plan({origin,boxes:[[[0,0,0],[2048,0,0],'stone']]}),/2048/);
  assert.throws(()=>plan({origin,boxes:[[[0,0,0],[64,0,0],'torch']]}),/64/);
});
test('survey accounts for negative offsets and returns a checked preview only for a real candidate',()=>{
  const args={terrain:{origin:[1,70,2]},boxes:[[[-2,-1,0],[1,1,2],"stone"]],keepClear:[[2,1,-1]]};
  const world={scanTerrain(raw){
    const q=JSON.parse(raw);
    assert.deepEqual([q.width,q.length,q.map],[5,4,false]);
    return JSON.stringify({ok:true,candidates:[{x:10,y:63,z:8}]});
  }};
  const {calls,result}=plan(args,world);
  assert.deepEqual(result.origin,[12,64,9]);
  assert.deepEqual(calls[0][0],result.origin);
  world.scanTerrain=()=>JSON.stringify({ok:true,candidates:[],unknown:1});
  assert.equal(plan(args,world).result.reason,"no_site");
  assert.throws(()=>plan({...args,x:1},world),/fixed/);
});
test('old plan kinds retain preview support',()=>{
  for (const kind of ['tower','pixel','road']) {
    const {result}=plan({kind,x:1,y:2,z:3,rows:['A'],palette:{A:'stone'},points:[[0,0,0],[1,0,0]]});
    assert.equal(result.planId,7);
  }
});
