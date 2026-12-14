(function(a) {
  var hp = mc.player.getHealth(), seed = "minecraft:wheat_seeds", used = {};
  var deadline = Date.now()+80000, cut = 0, skipped = 0, reason = "limit";
  function safe() {
    return br.isIdle() && !mc.gui.isOpen() && mc.player.getHealth() >= hp &&
      String(br.setting("allowBreak")) === "false" && String(br.setting("allowPlace")) === "false" &&
      String(br.setting("allowBreakAnyway")) === "[]";
  }
  if (!safe() || !(a.max>0 && a.max<=48 && a.until>0 && a.until<=16)) throw Error("preconditions");
  mc.inv.selectHotbar("minecraft:oak_log");
  for (var i=0; i<a.max && Date.now()<deadline && mc.inv.countItem(seed)<a.until; i++) {
    if (!safe()) { reason="interrupted"; break; }
    var list=mc.world.findBlocks("minecraft:grass",18,48).blocks;
    var b=null, reachable=false;
    for (var k=0;k<list.length;k++) {
      var c=list[k];
      if (used[[c.x,c.y,c.z]]) continue;
      if (!b) b=c;
      if (mc.player.canInteract(c.x,c.y,c.z).ok) { b=c; reachable=true; break; }
    }
    if (!b) { reason="no_candidates"; break; }
    var x=b.x,y=b.y,z=b.z;
    used[[x,y,z]]=true;
    if (!reachable && !br.approachBlock(x,y,z,5)) { skipped++; continue; }
    if (!safe()) { reason="interrupted"; break; }
    if (!mc.player.canInteract(x,y,z).ok || mc.world.getBlock(x,y,z)!=="minecraft:grass") { skipped++; continue; }
    var hit=mc.player.breakBlockAt(x,y,z,5,"minecraft:grass");
    if (!hit.ok) { skipped++; reason=hit.reason; continue; }
    cut++;
    mc.waitTick(6);
    if (safe()) mc.player.collectNearbyDrops(4,2);
  }
  var seeds=mc.inv.countItem(seed), ok=seeds>=a.until && safe();
  return JSON.stringify({ok:ok,seeds:seeds,cut:cut,skipped:skipped,idle:br.isIdle(),
    reason:ok?"target":!safe()?"interrupted":Date.now()>=deadline?"timeout":reason});
})(ARGS);
