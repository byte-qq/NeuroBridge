// Equip an item and return the observed offhand.
(function (args) {
  var item = args.item || "minecraft:shield";
  if (mc.gui.isOpen()) {
    var closed = mc.gui.close();
    if (!closed.ok) return mc.log(JSON.stringify(closed));
  }

  var ok = mc.inv.equipOffhand(item);
  mc.log(JSON.stringify({ ok: ok, item: item, offhand: mc.inv.getItemOffhand() }));
})(typeof ARGS === "undefined" ? {} : ARGS);
