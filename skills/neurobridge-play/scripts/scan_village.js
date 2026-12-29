// Observe loaded terrain. A candidate still needs confirmation before treating it as a village.
(function (args) {
  function finite(n) { return typeof n === "number" && isFinite(n); }
  function elapsed(started) { return started === null ? 0 : Math.max(0, mc.time() - started); }
  function result(ok, reason, candidate, dimension, checks, limited, started, detail) {
    var out = {
      ok: ok,
      candidate: candidate,
      reason: reason,
      dimension: dimension,
      checks: checks,
      limited: limited,
      elapsedMs: elapsed(started)
    };
    if (detail !== undefined && detail !== null && detail !== "") out.detail = String(detail);
    return JSON.stringify(out);
  }
  function isAborted() {
    return typeof mc.isAborted === "function" && mc.isAborted() === true;
  }
  function readFailure(value, fallback) {
    if (value && typeof value === "object" && value.ok === false) {
      return { reason: typeof value.reason === "string" && value.reason ? value.reason : fallback, detail: value.detail };
    }
    return { reason: fallback, detail: "Unexpected response from world read" };
  }

  if (!args || typeof args !== "object" || Array.isArray(args)) {
    return result(false, "invalid_argument", null, null, 0, false, null,
      "Use radius 1-96, seconds 0-90, and optional exclude [x,z] with excludeRadius");
  }
  var radius = args.radius === undefined ? 48 : args.radius;
  var seconds = args.seconds === undefined ? 0 : args.seconds;
  var hasExclude = args.exclude !== undefined && args.exclude !== false;
  var base = hasExclude ? args.exclude : null;
  var excludeRadius = args.excludeRadius === undefined ? 32 : args.excludeRadius;
  if (!finite(radius) || Math.floor(radius) !== radius || radius < 1 || radius > 96 ||
      !finite(seconds) || seconds < 0 || seconds > 90 ||
      !finite(excludeRadius) || excludeRadius < 0 ||
      (hasExclude && (!Array.isArray(base) || base.length !== 2 || !base.every(finite)))) {
    return result(false, "invalid_argument", null, null, 0, false, null,
      "Use radius 1-96, seconds 0-90, and optional exclude [x,z] with excludeRadius");
  }

  function outsideBase(p) {
    if (base === null) return true;
    var dx = p.x - base[0], dz = p.z - base[1];
    return dx * dx + dz * dz > excludeRadius * excludeRadius;
  }

  function clue(type, p) {
    return { type: type, x: Math.floor(p.x), y: Math.floor(p.y), z: Math.floor(p.z) };
  }

  var started = mc.time();
  var deadline = started + seconds * 1000;
  var checks = 0;
  var limited = false;
  var weak = null;
  var hit = null;
  var dimension = null;
  var reason = "no_candidate";
  var ok = true;
  var detail = undefined;

  function checkContext() {
    if (isAborted()) {
      ok = false;
      reason = "aborted";
      hit = null;
      weak = null;
      return false;
    }
    var current = mc.world.getDimension();
    if (typeof current !== "string" || !current) {
      var err = readFailure(current, "world_unavailable");
      ok = false;
      reason = err.reason;
      detail = err.detail;
      hit = null;
      weak = null;
      return false;
    }
    if (current !== dimension) {
      ok = false;
      reason = "dimension_changed";
      hit = null;
      weak = null;
      return false;
    }
    return true;
  }

  try {
    if (isAborted()) {
      return result(false, "aborted", null, null, 0, false, started);
    }
    var initial = mc.world.getDimension();
    if (typeof initial !== "string" || !initial) {
      var initErr = readFailure(initial, "world_unavailable");
      return result(false, initErr.reason, null, null, 0, false, started, initErr.detail);
    }
    dimension = initial;

    do {
      if (!checkContext()) break;
      checks++;

      var entities = mc.world.getNearbyEntities(radius);
      if (!Array.isArray(entities)) {
        var entErr = readFailure(entities, "read_failed");
        ok = false;
        reason = entErr.reason;
        detail = entErr.detail;
        hit = null;
        weak = null;
        break;
      }
      if (!checkContext()) break;

      for (var i = 0; i < entities.length; i++) {
        var e = entities[i];
        if (!e || typeof e !== "object" || !finite(e.x) || !finite(e.y) || !finite(e.z)) continue;
        if (!outsideBase(e) || e.health <= 0) continue;
        if (e.type === "minecraft:villager") {
          hit = clue("villager", e);
          break;
        }
        if (!weak && e.type === "minecraft:iron_golem") weak = clue("iron_golem", e);
      }
      if (hit) break;

      var bells = mc.world.findBlocks("minecraft:bell", radius, 24);
      if (!bells || typeof bells !== "object" || bells.ok === false || !Array.isArray(bells.blocks)) {
        var bellErr = readFailure(bells, "read_failed");
        ok = false;
        reason = bellErr.reason;
        detail = bellErr.detail;
        hit = null;
        weak = null;
        break;
      }
      if (!checkContext()) break;
      limited = limited || bells.truncated === true || bells.unloadedChunks > 0;
      var bell = bells.blocks.filter(function (b) {
        return b && typeof b === "object" && finite(b.x) && finite(b.y) && finite(b.z) && outsideBase(b);
      })[0];
      if (bell) {
        hit = clue("bell", bell);
        break;
      }

      if (!weak) {
        var beds = mc.world.findBeds(radius, 24);
        if (!beds || typeof beds !== "object" || beds.ok === false || !Array.isArray(beds.blocks)) {
          var bedErr = readFailure(beds, "read_failed");
          ok = false;
          reason = bedErr.reason;
          detail = bedErr.detail;
          hit = null;
          weak = null;
          break;
        }
        if (!checkContext()) break;
        limited = limited || beds.truncated === true || beds.unloadedChunks > 0;
        var bed = beds.blocks.filter(function (b) {
          return b && typeof b === "object" && finite(b.x) && finite(b.y) && finite(b.z) && outsideBase(b);
        })[0];
        if (bed) weak = clue("bed", bed);
      }

      if (isAborted()) {
        ok = false;
        reason = "aborted";
        hit = null;
        weak = null;
        break;
      }
      var remaining = deadline - mc.time();
      if (remaining <= 0) break;
      mc.sleep(Math.min(3000, remaining));
      if (!checkContext()) break;
    } while (mc.time() < deadline);
  } catch (err) {
    return result(false, isAborted() ? "aborted" : "read_failed", null, dimension, checks, limited, started,
      err && err.message ? err.message : err);
  }

  if (!ok) {
    return result(false, reason, null, dimension, checks, limited, started, detail);
  }
  if (hit) {
    return result(true, "candidate", hit, dimension, checks, limited, started);
  }
  return result(true, weak ? "weak_clue" : "no_candidate", weak, dimension, checks, limited, started);
})(typeof ARGS === "undefined" ? {} : ARGS);
