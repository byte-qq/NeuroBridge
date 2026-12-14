// Observe loaded terrain. A candidate still needs confirmation before treating it as a village.
(function (args) {
  var radius = args.radius === undefined ? 48 : args.radius;
  var seconds = args.seconds === undefined ? 0 : args.seconds;
  var base = args.exclude;
  var excludeRadius = args.excludeRadius === undefined ? 32 : args.excludeRadius;
  function finite(n) { return typeof n === "number" && isFinite(n); }
  if (!finite(radius) || Math.floor(radius) !== radius || radius < 1 || radius > 96 ||
      !finite(seconds) || seconds < 0 || seconds > 90 ||
      !finite(excludeRadius) || excludeRadius < 0 ||
      (base !== undefined && (!Array.isArray(base) || base.length !== 2 || !base.every(finite)))) {
    throw new Error("Use radius 1-96, seconds 0-90, and optional exclude [x,z] with excludeRadius");
  }

  function outsideBase(p) {
    if (!base) return true;
    var dx = p.x - base[0], dz = p.z - base[1];
    return dx * dx + dz * dz > excludeRadius * excludeRadius;
  }

  function clue(type, p) {
    return { type: type, x: Math.floor(p.x), y: Math.floor(p.y), z: Math.floor(p.z) };
  }

  var started = mc.time();
  var checks = 0;
  var limited = false;
  var weak = null;
  var hit = null;
  var dimension = mc.world.getDimension();
  var reason = "no_candidate";
  do {
    if (mc.world.getDimension() !== dimension) {
      reason = "dimension_changed";
      break;
    }
    checks++;
    var entities = mc.world.getNearbyEntities(radius);
    for (var i = 0; i < entities.length; i++) {
      var e = entities[i];
      if (!outsideBase(e) || e.health <= 0) continue;
      if (e.type === "minecraft:villager") {
        hit = clue("villager", e);
        break;
      }
      if (!weak && e.type === "minecraft:iron_golem") weak = clue("iron_golem", e);
    }
    if (hit) break;

    var bells = mc.world.findBlocks("minecraft:bell", radius, 24);
    limited = limited || bells.truncated || bells.unloadedChunks > 0;
    var bell = bells.blocks.filter(outsideBase)[0];
    if (bell) {
      hit = clue("bell", bell);
      break;
    }

    if (!weak) {
      var beds = mc.world.findBeds(radius, 24);
      limited = limited || beds.truncated || beds.unloadedChunks > 0;
      var bed = beds.blocks.filter(outsideBase)[0];
      if (bed) weak = clue("bed", bed);
    }
    var remaining = started + seconds * 1000 - mc.time();
    if (remaining <= 0 || mc.isAborted()) break;
    mc.sleep(Math.min(3000, remaining));
  } while (mc.time() - started < seconds * 1000 && !mc.isAborted());

  mc.log(JSON.stringify({
    candidate: hit || (reason === "dimension_changed" ? null : weak),
    reason: hit ? "candidate" : (weak && reason !== "dimension_changed" ? "weak_clue" : reason),
    dimension: dimension,
    checks: checks,
    limited: limited,
    elapsedMs: mc.time() - started
  }));
})(typeof ARGS === "undefined" ? {} : ARGS);
