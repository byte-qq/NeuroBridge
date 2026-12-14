(function (a) {
  var preset = {
    smoothLook: true, smoothLookTicks: 5, freeLook: false,
    blockReachDistance: 4, itemSaver: true, itemSaverThreshold: 10,
    allowInventory: true, inventoryMoveOnlyIfStationary: true,
    renderPath: false, renderGoal: false, renderSelection: false,
    renderSelectionBoxes: false, renderCachedChunks: false
  };
  var keys = Object.keys(preset), missing = [], changed = [];
  function diff() {
    return keys.filter(function (key) {
      var actual = br.setting(key), target = preset[key];
      if (actual == null) { missing.push(key); return true; }
      return typeof target === "number" ? Number(actual) !== target : String(actual) !== String(target);
    });
  }
  var pending = diff();
  if (a.apply === true && pending.length && !missing.length) {
    if (!br.isIdle()) return JSON.stringify({ok:false, reason:"busy"});
    pending.forEach(function (key) { br.setting(key, preset[key]); });
    var remaining = diff();
    changed = pending.filter(function (key) { return remaining.indexOf(key) < 0; });
    pending = remaining;
  }
  return JSON.stringify({ok:!pending.length, checked:keys.length, changed:changed, pending:pending, missing:missing});
})(ARGS);
