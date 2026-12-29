// Deposit the surplus above each explicit reserve. Never touch unspecified items.
(function (a) {
  if (!a.keep || typeof a.keep !== "object" || Array.isArray(a.keep)) throw new Error("Expected keep object");
  var canonical=Object.create(null);
  Object.keys(a.keep).forEach(function(key) {
    var id=key.indexOf(":")<0 ? "minecraft:"+key : key;
    if (id in canonical) throw new Error("Duplicate item");
    canonical[id]=a.keep[key];
  });
  a.keep=canonical;
  var ids = Object.keys(a.keep), moved = {}, menu = mc.inv.getContainerType();
  if (!ids.length || ids.length > 32 || !ids.every(function(id) {
    var n = a.keep[id];
    return /^[a-z0-9_.-]+:[a-z0-9_./-]+$/.test(id) && typeof n === "number" && n >= 0 && Math.floor(n) === n;
  })) throw new Error("Use 1-32 exact namespaced IDs with nonnegative reserves");
  if (!mc.gui.isOpen() || (menu !== "minecraft:generic_9x3" && menu !== "minecraft:generic_9x6"))
    return JSON.stringify({ok:false,reason:"open_chest_or_barrel_first"});
  for (var i=0;i<ids.length;i++) {
    var id = ids[i], n = mc.inv.countItem(id) - a.keep[id];
    if (n <= 0) continue;
    if (mc.inv.getContainerType() !== menu) return JSON.stringify({ok:false,reason:"menu_changed",moved:moved});
    var result = mc.inv.depositItem(id,n);
    moved[id] = result.moved;
    if (!result.ok || result.moved !== n || mc.inv.countItem(id) !== a.keep[id])
      return JSON.stringify({ok:false,reason:result.reason || "not_verified",item:id,moved:moved});
  }
  return JSON.stringify({ok:true,moved:moved});
})(ARGS);
