// Absolute [x,y,z,block,optional properties] rows. Audit again after all placements
// because adjacent stairs and doors can change previously placed states.
function main() {
  var rows=a.cells, failures=[], work=[], i, pos;
  if (!Array.isArray(rows) || !rows.length || rows.length>64 ||
      (a.place!==undefined && typeof a.place!=="boolean")) throw Error("Expected 1-64 cells and boolean place");
  function info(p,dy) { return mc.world.getBlockInfo(p[0],p[1]+dy,p[2]); }
  function matches(p,b) {
    var id=p[3], want=p[4]||{}, props=b.properties;
    if (b.ok===false) return false;
    if (b.id!==id && !(id==="minecraft:torch" && b.id==="minecraft:wall_torch")) return false;
    for (var k in want) if (!Object.prototype.hasOwnProperty.call(props,k) || String(want[k])!==String(props[k])) return false;
    if (/_door$/.test(id)) {
      var top=info(p,1);
      if (props.half!=="lower" || top.id!==id || top.properties.half!=="upper" ||
          top.properties.facing!==props.facing || top.properties.hinge!==props.hinge ||
          top.properties.open!==props.open) return false;
    }
    return true;
  }
  var seen={};
  for (i=0;i<rows.length;i++) {
    var r=rows[i];
    if (!Array.isArray(r) || r.length<4 || r.length>5) throw Error("Invalid cell");
    var key=point(r.slice(0,3)).join(",");
    if (seen[key]) throw Error("Duplicate cell");
    seen[key]=true;
    var id=item(r[3]), state=r[4]||{};
    if (typeof state!=="object" || Array.isArray(state) ||
        (/_stairs$/.test(id) && (!state.facing || !state.half)) || (/_slab$/.test(id) && !state.type))
      throw Error("Specify stair facing and half, or slab type");
  }
  var denied=stopped();
  if (denied || !br.isIdle()) return denied || "navigation_busy";
  out.placed=0; out.matched=0; out.occupied=0;
  if (a.place) for (i=0;i<rows.length;i++) {
    pos=rows[i];
    if ((denied=stopped())) break;
    if (!info(pos,0).air || pos[3]==="minecraft:air" || (/_door$/.test(pos[3]) && !info(pos,1).air)) continue;
    var error=equip(pos[3]);
    if (error) { work[i]=error; continue; }
    if (left()<=0) { denied="timeout"; break; }
    var placed=mc.player.placeBlockAt(pos[0],pos[1],pos[2],pos[3]);
    mc.waitTick(3);
    if (matches(pos,info(pos,0))) out.placed++;
    else work[i]=placed.reason || "placement_unverified";
  }
  for (i=0;i<rows.length;i++) {
    pos=rows[i];
    var b=info(pos,0);
    if (matches(pos,b)) { out.matched++; continue; }
    if (b.ok!==false && !b.air) out.occupied++;
    if (failures.length<4) failures.push({index:i,actual:b.id,reason:b.reason || work[i] || (b.air?"missing":"conflict"),
      properties:b.air?undefined:b.properties});
  }
  out.remaining=rows.length-out.matched;
  if (failures.length) out.sample=failures;
  return denied || (out.remaining ? "incomplete" : null);
}
