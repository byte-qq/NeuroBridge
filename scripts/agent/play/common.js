// Shared private-world runner. LibraryRuntime owns the Flow guard and input lease.
var out = {ok:false}, started = Date.now(), limit = integer(a.seconds, 90, 1, 280);
var swimming=false;
var attempts = integer(a.attempts, 2, 1, 2);
var inventory = String(br.setting("allowInventory"));
if (a.inventory !== undefined && typeof a.inventory !== "boolean") throw Error("Invalid inventory");
var transfer = a.inventory === undefined ? inventory === "true" : a.inventory;
function integer(n, fallback, low, high) {
  if (n === undefined) n = fallback;
  if (typeof n !== "number" || Math.floor(n) !== n || n < low || n > high) throw Error("Invalid integer");
  return n;
}
function point(p) {
  if (!Array.isArray(p) || p.length !== 3) throw Error("Expected [x,y,z]");
  for (var i=0;i<3;i++) integer(p[i],null,-30000000,30000000);
  return p;
}
function item(id) {
  if (typeof id === "string" && id.indexOf(":") < 0) id="minecraft:"+id;
  if (typeof id !== "string" || !/^[a-z0-9_.-]+:[a-z0-9_./-]+$/.test(id)) throw Error("Expected namespaced id");
  return id;
}
function left() { return limit - (Date.now()-started)/1000; }
function finish(reason) {
  out.idle = br.isIdle();
  out.ok = !reason && out.idle;
  out.reason = reason || (out.idle ? "verified" : "navigation_busy");
  out.elapsedMs = Date.now()-started;
  return JSON.stringify(out);
}
function stopped() {
  if (left() <= 0) return "timeout";
  if (mc.gui.isOpen()) return "screen_open";
}
function protectedWalk() {
  var settings=br.settings("allowBreak","allowBreakAnyway","allowPlace");
  if (settings.allowBreak !== "false" || settings.allowBreakAnyway !== "[]" || settings.allowPlace !== "false") return "unsafe_navigation_settings";
  if (!br.isIdle()) return "navigation_busy";
  return stopped();
}
function distance(p,q) {
  var x=p.x-q.x, y=p.y-q.y, z=p.z-q.z;
  return x*x+y*y+z*z;
}
function near(t,r) {
  var p=mc.player.getPos();
  return distance({x:Math.floor(p.x),y:Math.floor(p.y),z:Math.floor(p.z)}, {x:t[0],y:t[1],z:t[2]}) <= r*r;
}
function landing(t,r,search) {
  if (a.allowWater !== undefined && typeof a.allowWater !== "boolean") throw Error("Expected boolean allowWater");
  var dy=integer(a.maxDy,r ? 1 : 0,0,8);
  var v=mc.player.landing(t[0],t[1],t[2],r,dy,swimming,search);
  out.pos=v.pos;
  if (v.footing) out.footing=v.footing; else delete out.footing;
  return v;
}
function walk(t,r,seconds) {
  var denied=protectedWalk();
  if (denied) return denied;
  var before=landing(t,r,true);
  if (before.ok) return;
  if (!before.target && !before.unloaded) return before.reason;
  var dest=before.target || t;
  if (left()<0.5) return "timeout";
  var hand=before.hand;
  if (!hand || typeof hand.mainUnsafe !== "boolean" || typeof hand.offUnsafe !== "boolean") return "unsafe_hand";
  if (hand.offUnsafe) return "unsafe_offhand";
  if (hand.mainUnsafe) {
    if (typeof hand.routeSlot !== "number" || Math.floor(hand.routeSlot) !== hand.routeSlot || hand.routeSlot < 0 || hand.routeSlot > 8)
      return "unsafe_hand";
    if (!mc.inv.selectHotbar(hand.routeSlot)) return "unsafe_hand";
    var recheck=landing(t,r,false);
    hand=recheck && recheck.hand;
    if (!hand || typeof hand.mainUnsafe !== "boolean" || typeof hand.offUnsafe !== "boolean") return "unsafe_hand";
    if (hand.offUnsafe) return "unsafe_offhand";
    if (hand.mainUnsafe) return "unsafe_hand";
  }
  if (dest[0]!==t[0] || dest[1]!==t[1] || dest[2]!==t[2]) out.alternative=dest;
  if (!br.gotoNear(dest[0],dest[1],dest[2],before.unloaded ? r : 0)) return "navigation_not_started";
  var result;
  try {
    result=br.waitUntil(Math.min(seconds,left()),6,true);
  } finally {
    if (!br.isIdle()) { br.cancelOwned(); mc.waitTick(3); }
  }
  if (!br.isIdle()) return "navigation_busy";
  var after=landing(t,r,false);
  if (after.ok) return;
  if (before.unloaded && left()>1 && !out.retargeted && (after.footing || after.reason==="height_mismatch")) {
    out.retargeted=true;
    return walk(t,r,Math.min(seconds,left()));
  }
  if (result.detail) out.routeDetail=String(result.detail).slice(0,160);
  return result.ok ? after.reason : result.reason || "navigation_failed";
}
// The caller may supply one known safe alternative. Never broaden permissions.
function travel(t,r,via) {
  var reason=walk(t,r,45);
  if (!reason) return;
  out.routeStop=reason;
  out.constraints=br.settings("allowBreak","allowPlace","allowBreakAnyway");
  if (!via || attempts < 2 || !/^(stalled|timeout|goal_unmet|baritone_not_started|goal_not_reached)$/.test(reason))
    return reason;
  out.detour=true;
  return walk(via,1,15) || walk(t,r,45);
}
function reachable(t,seconds) {
  function check() { return mc.player.canInteract(t[0],t[1],t[2]).ok; }
  if (check()) return true;
  return !protectedWalk() && left()>=1 &&
    br.approachBlock(t[0],t[1],t[2],Math.min(seconds,Math.floor(left()))) &&
    !protectedWalk() && check();
}
function freeHand() {
  var hand=mc.inv.getItemInHand();
  if (!hand || !hand.maxDamage) return;
  for (var slot=0;slot<9;slot++) {
    var stack=mc.inv.getItemInSlot(slot);
    if (!stack || !stack.maxDamage) return mc.inv.selectHotbar(slot) ? null : "selection_failed";
  }
  return "no_safe_slot";
}
function refill(id,keep) {
  if (!transfer) return "inventory_disabled";
  var denied=stopped();
  if (denied) return denied;
  var bar=[], all=mc.inv.getAllItems(), spare=-1, i;
  for (i=0;i<all.length;i++) if (all[i].slot<9) bar[all[i].slot]=all[i];
  for (i=0;i<9;i++) {
    if (!bar[i]) { spare=i; break; }
    if (bar[i].blockItem && !bar[i].maxDamage && keep.indexOf(bar[i].id)<0) spare=i;
  }
  if (spare<0) return "no_safe_slot";
  var swap=mc.inv.refillSlot(spare,id,bar[spare] ? bar[spare].id : "");
  var after=mc.inv.getItemInSlot(spare);
  if (!swap.ok || !after || after.id!==id || after.count<1) return "refill_unverified";
  out.refills=(out.refills||0)+1;
}
function equip(id) {
  if (mc.inv.selectHotbar(id)) return;
  if (!mc.inv.countItem(id)) return "missing_item";
  var error=refill(id,[id]);
  if (error) return error;
  if (!mc.inv.selectHotbar(id)) return "selection_failed";
}
