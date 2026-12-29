// Stop on actual inventory totals, including drops from earlier actions.
(function (a) {
  function valid(id) { return typeof id === "string" && /^[a-z0-9_.-]+:[a-z0-9_./-]+$/.test(id); }
  function count(n, max) { return typeof n === "number" && n >= 1 && n <= max && Math.floor(n) === n; }
  function canonical(id) { return typeof id==="string" && id.indexOf(":")<0 ? "minecraft:"+id : id; }
  a.block=canonical(a.block); a.item=canonical(a.item);
  var limit = a.max === undefined ? 4 : a.max;
  if (!valid(a.block) || !valid(a.item) || !count(a.until, 2304) || !count(limit, 16))
    throw new Error("Expected namespaced block and item, until 1-2304, max 1-16");
  var walk = a.walk === true, radius = a.radius === undefined ? (walk ? 16 : 5) : a.radius;
  var reserve = a.minDurability === undefined ? 5 : a.minDurability;
  if ((a.walk !== undefined && typeof a.walk !== "boolean") || !count(radius,walk ? 32 : 5) ||
      !count(reserve,10000)) throw new Error("Invalid walk, radius or minDurability");
  function navigationCheck() {
    if (!br.isIdle()) return "navigation_busy";
    var s = typeof br.settings === "function"
      ? br.settings("allowBreak","allowPlace","allowBreakAnyway")
      : {allowBreak: br.setting("allowBreak"), allowPlace: br.setting("allowPlace"), allowBreakAnyway: br.setting("allowBreakAnyway")};
    if (!s || String(s.allowBreak) !== "false" || String(s.allowPlace) !== "false" ||
        String(s.allowBreakAnyway) !== "[]") return "unsafe_navigation_settings";
  }
  function approach(x,y,z) {
    if (typeof br.protectedApproach === "function") {
      var res = br.protectedApproach(x,y,z,2,20,5);
      if (!res || !res.ok) return (res && res.reason) || "navigation_failed";
      return;
    }
    var denied = navigationCheck();
    if (denied) return denied;
    if (!br.gotoNear(x,y,z,2)) return "navigation_not_started";
    var result;
    try {
      result = br.waitUntil(20,5,true);
      if (!result || !result.ok) return (result && result.reason) || "navigation_failed";
    } finally {
      if ((!result || !result.ok) && typeof br.cancelOwned === "function") br.cancelOwned();
    }
    if (!br.isIdle()) return "navigation_busy";
  }
  var dim = mc.world.getDimension(), hp = mc.player.getHealth(), broken = 0;
  function report(reason) {
    var have = mc.inv.countItem(a.item);
    return JSON.stringify({ok:!reason && have >= a.until, have:have, broken:broken, reason:reason});
  }
  function interrupted() {
    return mc.world.getDimension() !== dim || mc.player.getHealth() < hp || mc.gui.isOpen();
  }
  if (mc.inv.countItem(a.item) >= a.until) return report();
  if (!br.isIdle()) return report("navigation_busy");
  var found = mc.world.findBlocks(a.block, radius, 64);
  if (found.ok === false) return report(found.reason);
  for (var i = 0; i < found.blocks.length && broken < limit; i++) {
    if (interrupted()) return report("interrupted");
    if (mc.inv.countItem(a.item) >= a.until) return report();
    var b = found.blocks[i], pos = mc.player.getPos();
    if (b.y < Math.floor(pos.y) || mc.world.getBlock(b.x,b.y,b.z) !== a.block) continue;
    if (!mc.player.canInteract(b.x,b.y,b.z).ok) {
      if (!walk) continue;
      var reason = approach(b.x,b.y,b.z);
      if (reason || interrupted()) return report(reason || "interrupted");
      if (mc.inv.countItem(a.item) >= a.until) return report();
      if (b.y < Math.floor(mc.player.getPos().y) || !mc.player.canInteract(b.x,b.y,b.z).ok)
        return report("unreachable");
    }
    var info = mc.world.getBlockInfo(b.x,b.y,b.z);
    if (info.id !== a.block || info.blockEntity !== false || info.air || info.liquid || info.hardness < 0)
      return report("unsafe_target");
    mc.inv.selectBestTool(b.x,b.y,b.z,reserve);
    var hand = mc.inv.getItemInHand();
    if (hand && hand.durabilityLeft <= reserve) return report("low_durability");
    var before = mc.inv.countItem(a.item);
    if (interrupted()) return report("interrupted");
    if (before >= a.until) return report();
    var hit = mc.player.breakBlockAt(b.x,b.y,b.z,reserve,a.block);
    if (!hit.ok) return report(hit.reason || "break_failed");
    broken++;
    mc.waitTick(12);
    if (interrupted()) return report("interrupted");
    if (mc.inv.countItem(a.item) <= before) {
      var blocked = navigationCheck();
      if (blocked) return report(blocked);
      var drop = mc.player.collectNearbyDrops(5,2);
      if (interrupted()) return report("interrupted");
      if (mc.inv.countItem(a.item) <= before) return report(drop.reason || "no_verified_drop");
    }
    if (mc.inv.countItem(a.item) >= a.until) return report();
  }
  return report(broken === limit ? "limit" : "no_reachable_target");
})(ARGS);
