// Absolute [x,y,z,block,optional properties] rows. Audit again after all placements
// because adjacent stairs and doors can change previously placed states.
function main() {
  var rows=a.cells, failures=[], work=[], details=[], i, pos;
  if (!Array.isArray(rows) || !rows.length || rows.length>64 ||
      (a.place!==undefined && typeof a.place!=="boolean")) throw Error("Expected 1-64 cells and boolean place");
  function info(p,dy) { return mc.world.getBlockInfo(p[0],p[1]+dy,p[2]); }
  function available(b) {
    if (b.ok===false || b.liquid || b.blockEntity) return false;
    if (b.id==="minecraft:snow") return String(b.properties.layers)==="1";
    return b.air || b.replaceable===true;
  }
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
  rows=rows.slice();
  var seen={};
  for (i=0;i<rows.length;i++) {
    var r=rows[i];
    if (!Array.isArray(r) || r.length<4 || r.length>5) throw Error("Invalid cell");
    var key=point(r.slice(0,3)).join(",");
    if (seen[key]) throw Error("Duplicate cell");
    seen[key]=true;
    var id=item(r[3]), state=r[4]||{};
    rows[i]=r.slice(); rows[i][3]=id;
    if (typeof state!=="object" || Array.isArray(state) ||
        (/_stairs$/.test(id) && (!state.facing || !state.half)) || (/_slab$/.test(id) && !state.type))
      throw Error("Specify stair facing and half, or slab type");
  }
  var denied=stopped();
  if (denied || !br.isIdle()) return denied || "navigation_busy";
  out.placed=0; out.matched=0; out.occupied=0;
  // A pre-click support rejection can become actionable later in this batch.
  var confirmed=[], pending=[];
  function supportedLater(index) {
    var p=rows[index];
    for (var j=index+1;j<rows.length;j++) {
      var q=rows[j];
      if (confirmed[j] && Math.abs(p[0]-q[0])+Math.abs(p[1]-q[1])+Math.abs(p[2]-q[2])===1 &&
          matches(q,info(q,0))) return true;
    }
    return false;
  }
  if (a.place) for (var n=0;n<rows.length+pending.length;n++) {
    var retry=n>=rows.length;
    i=retry ? pending[n-rows.length] : n;
    pos=rows[i];
    if ((denied=stopped())) break;
    if (!br.isIdle()) { denied="navigation_busy"; break; }
    if (retry && !supportedLater(i)) continue;
    var current=info(pos,0);
    if (!available(current) || current.id===pos[3] || pos[3]==="minecraft:air" ||
        (/_door$/.test(pos[3]) && !info(pos,1).air)) continue;
    if (/_slab$/.test(pos[3]) && !["top","bottom"].includes(pos[4].type)) {
      work[i]="unsupported_slab_type";
      continue;
    }
    var error=equip(pos[3]);
    if (error) { work[i]=error; continue; }
    if ((denied=stopped())) break;
    if (!br.isIdle()) { denied="navigation_busy"; break; }
    if (retry) {
      if (!available(info(pos,0)) || !supportedLater(i)) continue;
      out.supportRetries=(out.supportRetries||0)+1;
    }
    var placed=/_slab$/.test(pos[3]) ?
      mc.player.placeBlockAt(pos[0],pos[1],pos[2],pos[3],pos[4].type) :
      mc.player.placeBlockAt(pos[0],pos[1],pos[2],pos[3]);
    mc.waitTick(3);
    if (matches(pos,info(pos,0))) {
      confirmed[i]=placed.ok===true;
      out.placed++;
      work[i]=details[i]=undefined;
    }
    else {
      work[i]=placed.reason || "placement_unverified";
      details[i]=placed.detail;
      if (!retry && attempts>1 && placed.reason==="blocked" &&
          /^(no_visible_support|no_(top|bottom)_slab_support)$/.test(placed.detail))
        pending.push(i);
    }
  }
  for (i=0;i<rows.length;i++) {
    pos=rows[i];
    var b=info(pos,0);
    if (matches(pos,b)) { out.matched++; continue; }
    var free=available(b) && b.id!==pos[3] && pos[3]!=="minecraft:air";
    if (b.ok!==false && !free) out.occupied++;
    if (failures.length<4) {
      var failure={index:i,at:pos.slice(0,3),actual:b.id,reason:b.reason || work[i] || (free?"missing":"conflict"),
        detail:details[i],properties:b.air?undefined:b.properties};
      if (/_sapling$/.test(pos[3]) && b.ok!==false) {
        var soil=info(pos,-1);
        failure.soil=soil.id || soil.reason;
        if (free && soil.ok!==false && a.place && /^(blocked|out_of_reach|not_verified|placement_unverified)$/.test(failure.reason)) {
          var access=mc.player.canInteract(pos[0],pos[1]-1,pos[2]);
          failure.soilAccess=access.ok ? "reachable" : access.reason;
          if (access.blockedBy) failure.blockedBy=access.blockedBy;
        }
      }
      failures.push(failure);
    }
  }
  out.remaining=rows.length-out.matched;
  if (failures.length) out.sample=failures;
  return denied || (out.remaining ? "incomplete" : null);
}
