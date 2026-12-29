(function (a) {
  var t = a.target, own = false, scope = null, closed = null, out = {ok:false, reason:"route_rejected", restored:false};
  var names = ["allowBreak", "allowPlace", "failureTimeoutMS"];
  function read() { return names.map(function(k) { return String(br.setting(k)); }); }
  function coordinate(v) { return typeof v === "number" && isFinite(v); }
  if (!Array.isArray(t) || t.length !== 3 || !t.every(coordinate) || typeof a.dig !== "boolean") {
    return JSON.stringify({ok:false, reason:"invalid_exit"});
  }
  var old = read();
  if (!br.isIdle() || mc.gui.isOpen() || old[0] !== "false" || old[1] !== "false" ||
      !/^\d+$/.test(old[2]) || String(br.setting("allowBreakAnyway")) !== "[]") {
    return JSON.stringify({ok:false, reason:"unsafe_baritone_settings"});
  }
  if (typeof br.enterScopedSettings !== "function" || typeof br.exitScopedSettings !== "function") {
    return JSON.stringify({ok:false, reason:"api_unavailable", restored:true, idle:br.isIdle(), pos:mc.player.getPos()});
  }
  try {
    scope = br.enterScopedSettings(a.dig ? "excavate" : "return_no_dig");
    if (!scope || !scope.ok) {
      out.reason = (scope && scope.reason) || "settings";
      out.restored = !!(scope && scope.restored);
      if (scope && scope.conflicts && scope.conflicts.length) out.conflicts = scope.conflicts;
      if (scope && scope.failed && scope.failed.length) out.failed = scope.failed;
      out.idle = br.isIdle();
      out.pos = mc.player.getPos();
      return JSON.stringify(out);
    }
    own = br.gotoNear(t[0], t[1], t[2], 1, true);
    if (own) {
      var result = br.waitUntil(75, 10, true, true);
      out.reason = result.reason;
      out.ok = result.ok;
    }
  } finally {
    if (own && !br.isIdle()) { br.cancelOwned(); mc.waitTick(5); }
    if (scope && scope.ok) {
      try { closed = br.exitScopedSettings(scope.token); }
      catch (e) { closed = {ok:false, restored:false, failed:["exit_error"]}; }
      out.restored = !!(closed && closed.restored);
      if (closed && closed.conflicts && closed.conflicts.length) out.conflicts = closed.conflicts;
      if (closed && closed.failed && closed.failed.length) out.failed = closed.failed;
    }
    out.idle = br.isIdle();
  }
  out.pos = mc.player.getPos();
  if (!out.restored || !out.idle) {
    out.ok = false;
    out.reason = "check_navigation_settings";
  } else if (out.ok && !["x","y","z"].every(function(k,i) {
    return Math.abs(Math.floor(out.pos[k]) - Math.floor(t[i])) <= 1;
  })) {
    out.ok = false;
    out.reason = "missed_exit";
  }
  return JSON.stringify(out);
})(ARGS);
