// Exact targets for logs, cane, pumpkins and excavation. Bounded scan for ore or foliage.
(function (a) {
  function id(s) { return s.indexOf(":") < 0 ? "minecraft:" + s : s; }
  function point(p) {
    return Array.isArray(p) && p.length === 3 && p.every(function(n) {
      return typeof n === "number" && isFinite(n) && Math.floor(n) === n;
    });
  }
  if (!a.block && a.collectOnly!==true) throw Error("Provide an explicit block ID");
  var block = id(a.block || "iron_ore"), item = id(a.item || block);
  var max = a.max === undefined ? 8 : a.max, radius = a.radius || 14;
  var hp = mc.player.getHealth(), started = Date.now();
  function safe() {
    return br.isIdle() && !mc.gui.isOpen() && mc.player.getHealth() >= hp && Date.now()-started < 90000;
  }
  if (![max,radius].every(function(n){return typeof n==="number" && n>=1 && n<=24 && n%1===0;}))
    throw Error("Expected max and radius in 1..24");
  if (a.collectOnly===true) {
    if (!safe()) return JSON.stringify({ok:false,reason:"busy"});
    var initial=mc.inv.countItem(item);
    mc.player.collectNearbyDrops(Math.min(radius,5),3);
    var delta=mc.inv.countItem(item)-initial;
    return JSON.stringify({ok:delta>0,item:item,gained:delta});
  }
  var list, exact = a.targets !== undefined && a.targets !== false;
  if (exact) {
    if (!Array.isArray(a.targets) || !a.targets.length || a.targets.length>24 || !a.targets.every(point))
      throw Error("Expected 1-24 XYZ targets");
    list = a.targets.map(function(p){return {x:p[0],y:p[1],z:p[2]};});
  } else {
    if (/_log$|:sugar_cane$|:pumpkin$|:dirt$|:gravel$|:grass_block$/.test(block))
      throw Error("Provide exact targets");
    var found = mc.world.findBlocks(block,radius,24);
    if (found.ok === false) return JSON.stringify(found);
    list = found.blocks;
  }
  var before = mc.inv.countItem(item), broken = 0, skipped = 0, reason = null;
  var tool = a.tool && id(a.tool);
  for (var i=0; i<list.length && broken<max; i++) {
    if (!safe()) { reason="interrupted"; break; }
    var b=list[i], x=b.x, y=b.y, z=b.z, pos=mc.player.getPos();
    if (Math.floor(pos.x)===x && Math.floor(pos.z)===z && y<Math.floor(pos.y)) {
      reason="underfoot"; break;
    }
    if (mc.world.getBlock(x,y,z)!==block ||
        (block==="minecraft:sugar_cane" && mc.world.getBlock(x,y-1,z)!==block)) {
      if (exact) { reason="unexpected_block"; break; }
      skipped++; continue;
    }
    mc.player.lookAt(x+0.5,y+0.5,z+0.5);
    mc.waitTick(3);
    if (!safe()) { reason="interrupted"; break; }
    if (!mc.player.canInteract(x,y,z).ok) {
      if (exact) { reason="blocked"; break; }
      skipped++; continue;
    }
    if (tool && !mc.inv.selectHotbar(tool)) { reason="tool_not_on_hotbar"; break; }
    var hit=mc.player.breakBlockAt(x,y,z,true,block);
    if (!hit.ok) {
      skipped++;
      if (exact || (hit.reason!=="blocked" && hit.reason!=="out_of_reach")) {
        reason=hit.reason || "break_failed"; break;
      }
    } else { broken++; mc.waitTick(4); }
  }
  if (broken && safe() && a.collect!==false) {
    mc.waitTick(8);
    if (safe()) mc.player.collectNearbyDrops(4,2);
  }
  var gained=mc.inv.countItem(item)-before;
  return JSON.stringify({ok:!reason && broken>0 && (!exact || broken===Math.min(max,list.length)),
    block:block, candidates:list.length, brokenCount:broken, skippedCount:skipped,
    item:item, gained:gained, reason:reason || (broken ? "done" : "no_targets")});
})(ARGS);
