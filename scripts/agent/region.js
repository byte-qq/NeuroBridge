// Rhino ES5. Keep the baseline inside the script and report only bounded exceptions.
(function (a) {
  var MAX_COORD = 30000000, MAX_Y = 2048, MAX_CELLS = 512;
  var r = a && a.region, mode = (a && a.action) || "count", points = [], counts = {}, bad = [];
  if (!Array.isArray(r) || r.length !== 6 || !r.every(function (n) {
    return typeof n === "number" && isFinite(n) && Math.floor(n) === n && Math.abs(n) <= MAX_COORD;
  })) throw new Error("region must be [x1,y1,z1,x2,y2,z2]");
  if (["count","support","diff","replace"].indexOf(mode) < 0) throw new Error("Unknown operation");
  var size = 1, i, extent, p;
  for (i = 0; i < 3; i++) {
    if (r[i] > r[i+3]) throw new Error("Order corners min to max");
    extent = r[i+3] - r[i] + 1;
    if (extent > Math.floor(MAX_CELLS / size)) throw new Error("Use a smaller loaded region");
    size *= extent;
  }
  if (r[1] < -MAX_Y || r[4] > MAX_Y) throw new Error("Use a smaller loaded region");
  var from = a.from === undefined ? "minecraft:dirt_path" : a.from;
  var to = a.to === undefined ? "minecraft:gravel" : a.to;
  if (typeof from==="string" && from.indexOf(":")<0) from="minecraft:"+from;
  if (typeof to==="string" && to.indexOf(":")<0) to="minecraft:"+to;
  var walk = a.walk === true;
  if (a.walk !== undefined && typeof a.walk !== "boolean") throw new Error("walk must be boolean");
  // Only ordinary building materials with matching item IDs. Exclude interactive and multi-block targets.
  var material = /^minecraft:(stone|cobblestone|smooth_stone|stone_bricks|bricks|dirt|coarse_dirt|gravel|sand|red_sand|andesite|granite|diorite|deepslate|cobbled_deepslate|netherrack|(?:oak|spruce|birch|jungle|acacia|dark_oak|mangrove|cherry|bamboo|crimson|warped)_planks|(?:white|orange|magenta|light_blue|yellow|lime|pink|gray|light_gray|cyan|purple|blue|brown|green|red|black)_concrete)$/;
  if (mode === "replace" && (typeof from !== "string" || typeof to !== "string" ||
      (from !== "minecraft:dirt_path" && !material.test(from)) || !material.test(to) || from === to || r[1] !== r[4]))
    throw new Error("Expected distinct supported building materials in one layer");
  if (mode === "diff" && (typeof a.ticks !== "number" || Math.floor(a.ticks) !== a.ticks || a.ticks < 1 || a.ticks > 600))
    throw new Error("diff needs ticks 1-600");
  function isString(v) { return typeof v === "string"; }
  function sameRegion(x, y) {
    if (!Array.isArray(x) || x.length !== 6) return false;
    for (var k = 0; k < 6; k++) if (x[k] !== y[k]) return false;
    return true;
  }
  function checkSnapshot(snap) {
    if (!snap || typeof snap !== "object" || Array.isArray(snap) ||
        typeof snap.session !== "string" || !snap.session ||
        typeof snap.dimension !== "string" || !snap.dimension ||
        !sameRegion(snap.region, r) ||
        !Array.isArray(snap.states) || snap.states.length !== size || !snap.states.every(isString) ||
        !Array.isArray(snap.ids) || snap.ids.length !== size || !snap.ids.every(isString))
      throw new Error("Invalid region snapshot");
    return snap;
  }
  function snapshot() {
    return checkSnapshot(JSON.parse(mc.world.regionSnapshot(r[0],r[1],r[2],r[3],r[4],r[5],true)));
  }
  function supported(p) {
    var b = mc.world.getBlockInfo(p[0],p[1]-1,p[2]);
    return b.solid && !b.liquid && !b.replaceable;
  }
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
  var start = snapshot(), hp = mc.player.getHealth(), targets = [], unsupported = 0;
  function safe(p) {
    var b = mc.world.getBlockInfo(p[0],p[1],p[2]), pos = mc.player.getPos();
    return b.id === from && b.blockEntity === false && !b.air && !b.liquid && !b.replaceable &&
      b.hardness >= 0 && supported(p) && !(Math.abs(pos.x-p[0]-0.5) < 0.81 &&
      Math.abs(pos.z-p[2]-0.5) < 0.81 && pos.y >= p[1] && pos.y <= p[1]+1.1);
  }
  for (var x=r[0]; x<=r[3]; x++) for (var y=r[1]; y<=r[4]; y++) for (var z=r[2]; z<=r[5]; z++) {
    p = [x,y,z];
    var id = start.ids[points.length];
    counts[id] = (counts[id] || 0) + 1;
    points.push(p);
    if (id === from && (mode === "support" || mode === "replace")) {
      if (!supported(p)) {
        unsupported++;
        if (bad.length < 8) bad.push(p);
      } else targets.push(p);
    }
  }
  if (mode === "count") return JSON.stringify({ok:true,counts:counts});
  var out = {ok:true,unsupported:unsupported,samples:bad};
  if (mode === "support" || unsupported) {
    out.ok = !unsupported;
    out.supported = targets.length;
    if (unsupported) out.reason = "unsupported";
    return JSON.stringify(out);
  }
  if (mode === "diff") mc.waitTick(a.ticks);
  function interrupted() {
    return mc.world.getDimension() !== start.dimension || mc.player.getHealth() < hp || mc.gui.isOpen();
  }
  function replace(p) {
    var x=p[0], y=p[1], z=p[2];
    if (interrupted() || !br.isIdle()) return "interrupted";
    if (!mc.player.canInteract(x,y,z).ok) {
      if (!walk) return "unreachable";
      var reason = approach(x,y,z);
      if (reason) return reason;
    }
    var slot = mc.inv.findSlot(to);
    if (!slot || slot.inv < 0 || slot.inv >= 36 || !safe(p) || !mc.player.canInteract(x,y,z).ok ||
        interrupted() || snapshot().session !== start.session) return "precondition_changed";
    var result = mc.player.breakBlockAt(x,y,z,5,from);
    if (!result.ok) return result.reason || "break_failed";
    if (interrupted() || !supported(p) || !mc.world.getBlockInfo(x,y,z).air) return "check_hole";
    result = mc.player.placeBlockAt(x,y,z,to);
    if (!result.ok) return result.reason || "place_failed";
    mc.waitTick(6);
    if (mc.world.getBlock(x,y,z) !== to || !supported(p)) return "placement_unverified";
    out.replaced++;
  }
  if (mode === "replace") {
    if (interrupted() || !br.isIdle() || targets.length > (walk ? 64 : 16) || mc.inv.countItem(to) < targets.length)
      return JSON.stringify({ok:false,reason:"check_menu_navigation_stock_or_limit",targets:targets.length});
    for (i=0;i<targets.length;i++) {
      p = targets[i];
      if (!safe(p) || (!walk && !mc.player.canInteract(p[0],p[1],p[2]).ok))
        return JSON.stringify({ok:false,reason:"unsafe_or_unreachable",at:p});
    }
    out.replaced = 0;
    for (i=0;i<targets.length;i++) {
      var failure = replace(targets[i]);
      if (failure) { out.reason = failure; out.at = targets[i]; break; }
    }
    out.remaining = 0;
    out.collateral = 0;
    if (!out.reason && interrupted()) out.reason = "interrupted";
  }
  var end = snapshot();
  if (end.session !== start.session || end.dimension !== start.dimension)
    return JSON.stringify({ok:false,reason:"world_changed",replaced:out.replaced});
  out.changed = 0;
  for (i=0;i<points.length;i++) {
    var target = mode === "replace" && start.ids[i] === from;
    if (target ? end.ids[i] !== to : end.states[i] !== start.states[i]) {
      out.changed++;
      if (mode === "replace") {
        if (target) out.remaining++;
        else out.collateral++;
      }
      if (bad.length < 8) bad.push([points[i],start.states[i],end.states[i]]);
    }
  }
  if (mode === "replace" && out.changed && !out.reason) out.reason = "final_mismatch";
  out.ok = !out.reason;
  return JSON.stringify(out);
})(ARGS);
