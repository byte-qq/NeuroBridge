(function (a) {
  var t = a.target, own = false, out = {ok:false, reason:"route_rejected"};
  var names = ["allowBreak", "allowPlace", "failureTimeoutMS"];
  function read() { return names.map(function(k) { return String(br.setting(k)); }); }
  function coordinate(v) { return typeof v === "number" && isFinite(v); }
  if (!Array.isArray(t) || t.length !== 3 || !t.every(coordinate) || typeof a.dig !== "boolean") {
    return JSON.stringify({ok:false, reason:"invalid_exit"});
  }
  var old = read(), desired = [a.dig, true, 2000];
  if (!br.isIdle() || mc.gui.isOpen() || old[0] !== "false" || old[1] !== "false" ||
      !/^\d+$/.test(old[2]) || String(br.setting("allowBreakAnyway")) !== "[]") {
    return JSON.stringify({ok:false, reason:"unsafe_baritone_settings"});
  }
  try {
    names.forEach(function(k,i) {
      if (old[i] !== String(desired[i])) br.setting(k, desired[i]);
    });
    if (String(read()) !== String(desired)) throw Error("settings");
    own = br.gotoNear(t[0], t[1], t[2], 1);
    if (own) {
      var result = br.waitUntil(75, 10, true);
      out.reason = result.reason;
      out.ok = result.ok;
    }
  } finally {
    if (own && !br.isIdle()) { br.cancelOwned(); mc.waitTick(5); }
    names.forEach(function(k,i) {
      if (old[i] !== String(desired[i]) && String(br.setting(k)) === String(desired[i])) {
        br.setting(k, i === 2 ? Number(old[i]) : false);
      }
    });
    out.restored = String(read()) === String(old);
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
