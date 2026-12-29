// Compact block search, box count/sample, sample coordinates with properties, or a rectangular slice.
(function(a){
  function integer(n){return typeof n==="number" && isFinite(n) && n%1===0;}
  function safeInt(n){return integer(n) && Math.abs(n)<=30000000;}
  function point(p){return Array.isArray(p) && p.length===3 && p.every(integer);}
  function active(v){return v!==undefined && v!==false;}
  var hasTerrain=active(a.terrain), hasBox=active(a.box), hasPoints=active(a.points),
      hasOrigin=active(a.origin), hasSize=active(a.size);
  var out=[], ok=true;
  if (hasTerrain) {
    if (typeof a.terrain!=="object" || Array.isArray(a.terrain) || a.terrain===null || a.ids || a.points || a.size || hasBox)
      throw Error("Use terrain options alone");
    var scan=mc.world.scanTerrain(JSON.stringify(a.terrain));
    return typeof scan==="string" ? scan : JSON.stringify(scan);
  }
  if (hasBox) {
    if (hasTerrain || hasPoints || hasOrigin || hasSize)
      throw Error("Use box options alone");
    if (!Array.isArray(a.box) || a.box.length!==6 || !a.box.every(safeInt))
      throw Error("Expected box as 6 integers within +/-30000000");
    if (!Array.isArray(a.ids) || a.ids.length!==1 || typeof a.ids[0]!=="string")
      throw Error("Box mode requires ids with exactly one block ID string");
    var rawId=a.ids[0].trim();
    if (!rawId || rawId.indexOf(",")>=0)
      throw Error("Box mode requires exactly one non-empty block ID");
    var id=rawId.indexOf(":")<0 ? "minecraft:"+rawId.toLowerCase() : rawId.toLowerCase();
    if (id.charAt(id.length-1)===":")
      throw Error("Invalid block ID: "+rawId);
    var boxLimit=a.limit===undefined ? 3 : a.limit;
    if (!integer(boxLimit) || boxLimit<1 || boxLimit>24)
      throw Error("Expected limit integer 1-24");
    var x1=Math.min(a.box[0],a.box[3]), x2=Math.max(a.box[0],a.box[3]);
    var y1=Math.min(a.box[1],a.box[4]), y2=Math.max(a.box[1],a.box[4]);
    var z1=Math.min(a.box[2],a.box[5]), z2=Math.max(a.box[2],a.box[5]);
    var dx=x2-x1+1, dy=y2-y1+1, dz=z2-z1+1;
    if (dx>100000 || dy>100000 || dz>100000 ||
        dx>Math.floor(100000/dy) || dx*dy>Math.floor(100000/dz))
      throw Error("Box exceeds max volume of 100000 cells");
    var volume=dx*dy*dz;
    var inBox=function(p){
      return point(p) &&
        p[0]>=x1 && p[0]<=x2 &&
        p[1]>=y1 && p[1]<=y2 &&
        p[2]>=z1 && p[2]<=z2;
    };
    if (!mc.world || typeof mc.world.scanBox!=="function")
      return JSON.stringify({ok:false,reason:"api_unavailable",detail:"mc.world.scanBox is unavailable"});
    var res;
    try {
      res=mc.world.scanBox(id,x1,y1,z1,x2,y2,z2,boxLimit);
    } catch (err) {
      return JSON.stringify({ok:false,reason:"scan_failed",detail:String(err && err.message ? err.message : err)});
    }
    if (res && typeof res==="object" && res.ok===false) {
      var fail={ok:false,reason:typeof res.reason==="string" && res.reason ? res.reason : "scan_failed"};
      if (res.detail!==undefined && res.detail!==null && res.detail!=="") fail.detail=String(res.detail);
      return JSON.stringify(fail);
    }
    if (!res || typeof res!=="object" || res.ok!==true ||
        res.id!==id ||
        !integer(res.count) || res.count<0 || res.count>volume ||
        !Array.isArray(res.sample) || res.sample.length>boxLimit || res.sample.length>res.count || !res.sample.every(inBox) ||
        typeof res.truncated!=="boolean" || res.truncated!==(res.count>res.sample.length) ||
        !integer(res.unloadedChunks) || res.unloadedChunks<0 ||
        typeof res.complete!=="boolean" || res.complete!==(res.unloadedChunks===0)) {
      return JSON.stringify({ok:false,reason:"invalid_result",detail:"Malformed scanBox response"});
    }
    return JSON.stringify({
      ok:true,
      id:res.id,
      count:res.count,
      sample:res.sample,
      truncated:res.truncated,
      complete:res.complete,
      unloadedChunks:res.unloadedChunks
    });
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
