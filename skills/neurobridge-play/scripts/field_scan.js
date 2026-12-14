// Compact block search, sample coordinates with properties, or a rectangular slice.
(function(a){
  function integer(n){return typeof n==="number" && n%1===0;}
  function point(p){return Array.isArray(p) && p.length===3 && p.every(integer);}
  var out=[], ok=true;
  if (a.terrain) {
    if (typeof a.terrain!=="object" || Array.isArray(a.terrain) || a.ids || a.points || a.size)
      throw Error("Use terrain options alone");
    var scan=mc.world.scanTerrain(JSON.stringify(a.terrain));
    return typeof scan==="string" ? scan : JSON.stringify(scan);
  }
  if (a.ids) {
    var radius=a.radius || 24, limit=a.limit || 3;
    if (!Array.isArray(a.ids) || !a.ids.length || a.ids.length>12 ||
        !integer(radius) || radius<1 || radius>64 || !integer(limit) || limit<1 || limit>24)
      throw Error("Expected 1-12 IDs, radius 1-64, limit 1-24");
    a.ids.forEach(function(id){
      var r=mc.world.findBlocks(id.indexOf(":")<0?"minecraft:"+id:id,radius,limit);
      if (r.ok===false) ok=false;
      out.push([id,(r.blocks || []).map(function(b){return [b.x,b.y,b.z];}),r.reason || null]);
    });
  } else if (a.points) {
    if (!Array.isArray(a.points) || !a.points.length || a.points.length>48 || !a.points.every(point))
      throw Error("Expected up to 48 XYZ points");
    a.points.forEach(function(p){
      var b=mc.world.getBlockInfo(p[0],p[1],p[2]);
      if (b.ok===false) ok=false;
      out.push([p,b.id,b.properties,b.reason]);
    });
  } else {
    var p=a.origin,size=a.size;
    if (!point(p) || !point(size) || !size.every(function(n){return n>0 && n<=32;}) ||
        size[0]*size[1]*size[2]>256) throw Error("Expected XYZ origin and size up to 256 cells");
    var palette=[];
    for (var y=0;y<size[1];y++) for (var z=0;z<size[2];z++) {
      var row=[];
      for (var x=0;x<size[0];x++){
        var id=mc.world.getBlock(p[0]+x,p[1]+y,p[2]+z);
        if (typeof id!=="string") {ok=false;id="?";}
        if (palette.indexOf(id)<0) palette.push(id);
        row.push(palette.indexOf(id));
      }
      out.push(row);
    }
    return JSON.stringify({ok:ok,palette:palette,rows:out});
  }
  return JSON.stringify({ok:ok,results:out});
})(ARGS);
