// Batched terrain survey. Request rows explicitly; step subsamples the returned map only.
(function(a) {
  if (!Number.isInteger(a.step) || a.step<1 || a.step>8) throw Error("Expected step 1..8");
  var opts={origin:a.origin,radius:a.radius,depth:a.depth,limit:a.limit,maxRise:a.maxRise,map:a.map};
  if (a.width!==0) opts.width=a.width;
  if (a.length!==0) opts.length=a.length;
  var raw=mc.world.scanTerrain(JSON.stringify(opts));
  var result=typeof raw==="string" ? JSON.parse(raw) : raw;
  if (result.rows && a.step!==1) {
    var keep=function(_,i){return i%a.step===0;};
    result.rows=result.rows.filter(keep).map(function(row){return row.filter(keep);});
    result.step=a.step;
  }
  return JSON.stringify(result);
})(ARGS);
