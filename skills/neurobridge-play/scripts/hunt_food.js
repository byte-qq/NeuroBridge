(function (args) {
  var drops = {chicken:"chicken", cow:"beef", pig:"porkchop", sheep:"mutton"};
  var aura = args.aura === true, follow = args.follow === true;
  var seconds = args.seconds, limit = args.limit;
  if (!Object.prototype.hasOwnProperty.call(drops, args.animal) ||
      typeof args.animal !== "string" || typeof args.id !== "number" ||
      args.id < 0 || args.id % 1 !== 0 || (aura ? args.id !== 0 : !args.id && !follow) ||
      typeof seconds !== "number" || seconds % 1 !== 0 || seconds < 1 || seconds > 60 ||
      typeof limit !== "number" || limit % 1 !== 0 || limit < 1 || limit > 8) {
    return JSON.stringify({ok:false, reason:"invalid_target"});
  }

  var type = "minecraft:" + args.animal, item = "minecraft:" + drops[args.animal];
  var before = mc.inv.countItem(item), hp = mc.player.getHealth();
  var previousRadius = String(br.setting("followRadius"));
  var temporaryRadius = follow && previousRadius !== "1";
  var deadline = Date.now() + seconds * 1000;
  var hits = 0, selected = [], locked = args.id, chasing = false, reason = "hit_limit";

  function safe() {
    return !mc.gui.isOpen() && mc.player.getHealth() >= hp && hp > 0;
  }

  function candidates(radius) {
    return mc.world.getNearbyEntities(radius).filter(function (e) {
      return (!locked || e.id === locked) && e.type === type && e.health > 0 &&
        e.distance <= radius && (selected.length < limit || selected.indexOf(e.id) >= 0);
    }).sort(function (a,b) { return a.distance - b.distance; });
  }

  function visible(animal) {
    var heights = args.animal === "chicken" ? [0.35, 0.6] : [0.65, 1];
    var eye = mc.player.getEyePos();
    for (var i = 0; i < heights.length; i++) {
      var dx = animal.x - eye.x, dy = animal.y + heights[i] - eye.y, dz = animal.z - eye.z;
      var distance = Math.sqrt(dx * dx + dy * dy + dz * dz);
      if (distance > 3.2) continue;
      mc.player.lookAt(animal.x, animal.y + heights[i], animal.z);
      if (mc.world.rayTrace(distance).type === "miss") return true;
    }
    return false;
  }

  function stopFollow() {
    if (chasing && !br.isIdle()) br.cancelOwned();
    chasing = false;
  }

  function equip() {
    if (mc.inv.selectHotbar(args.weapon)) return true;
    var candidate = -1, expected = "";
    for (var slot=8; slot>=0; slot--) {
      var stack = mc.inv.getItemInSlot(slot);
      if (!stack) { candidate=slot; expected=""; break; }
      if (candidate<0 && stack.blockItem && !stack.maxDamage) { candidate=slot; expected=stack.id; }
    }
    return candidate>=0 && mc.inv.refillSlot(candidate,args.weapon,expected,true).ok &&
      mc.inv.selectHotbar(args.weapon);
  }

  if (!safe() || !br.isIdle() || !equip()) {
    return JSON.stringify({ok:false, reason:"unsafe_or_weapon_missing"});
  }
  if (follow && (String(br.setting("allowBreak")) !== "false" ||
      String(br.setting("allowPlace")) !== "false" ||
      String(br.setting("allowBreakAnyway")) !== "[]" ||
      !/^\d+$/.test(previousRadius))) {
    return JSON.stringify({ok:false, reason:"unsafe_baritone_settings"});
  }

  try {
    if (temporaryRadius) br.setting("followRadius", 1);
    if (follow && String(br.setting("followRadius")) !== "1") {
      return JSON.stringify({ok:false, reason:"follow_radius_unverified"});
    }
    while (hits < 4 * (aura ? limit : 1)) {
      if (Date.now() >= deadline) { reason = "timeout"; break; }
      if (!safe() || (!chasing && !br.isIdle())) { reason = "interrupted"; break; }
      var nearby = candidates(follow ? 24 : 4);
      if (!nearby.length) { reason = hits ? "targets_gone" : "target_not_nearby"; break; }
      var animal = null;
      for (var j = 0; j < nearby.length && nearby[j].distance <= 3.5; j++) {
        if (visible(nearby[j])) { animal = nearby[j]; break; }
      }
      if (!animal) {
        if (!follow) { reason = "target_blocked_or_out_of_reach"; break; }
        if (!safe() || Date.now() >= deadline) { reason = "interrupted"; break; }
        if (!chasing) {
          if (!br.isIdle()) { reason = "interrupted"; break; }
          chasing = br.command("follow entity " + args.animal);
          if (!chasing) { reason = "follow_rejected"; break; }
        } else if (br.isIdle()) { reason = "follow_stopped"; break; }
        mc.waitTick(3);
        continue;
      }
      stopFollow();
      if (!safe() || !br.isIdle() || !mc.inv.selectHotbar(args.weapon)) {
        reason = "interrupted"; break;
      }
      var id = animal.id;
      var fresh = candidates(4).filter(function (e) { return e.id === id; })[0];
      if (!fresh || !visible(fresh)) { mc.waitTick(2); continue; }
      if (!safe() || Date.now() >= deadline) { reason = safe() ? "timeout" : "interrupted"; break; }
      var result = mc.player.attackEntity(id);
      if (!result.ok || result.entityId !== id) { reason = result.reason || "attack_unverified"; break; }
      if (!aura) locked = id;
      if (selected.indexOf(id) < 0) selected.push(id);
      hits++;
      mc.waitTick(22);
    }
  } finally {
    stopFollow();
    if (temporaryRadius && String(br.setting("followRadius")) === "1") {
      br.setting("followRadius", Number(previousRadius));
    }
  }
  if (hits && safe() && br.isIdle() && Date.now() < deadline &&
      (reason === "targets_gone" || reason === "hit_limit")) {
    mc.player.collectNearbyDrops(4, 3);
  }
  var gained = mc.inv.countItem(item) - before;
  var restored = String(br.setting("followRadius")) === previousRadius;
  var ok = gained > 0 && restored && br.isIdle() && safe() &&
    (reason === "targets_gone" || reason === "hit_limit");
  return JSON.stringify({ok:ok, item:item, gained:gained, hits:hits, targets:selected.length,
    idle:br.isIdle(), restored:restored, reason:!restored ? "settings_changed" :
      !safe() ? "interrupted" : ok ? "verified" : reason});
})(ARGS);
