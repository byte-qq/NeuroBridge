// Equip an item and return the observed offhand.
(function (args) {
  var item = args.item || "minecraft:shield";
  if (mc.gui.isOpen()) {
    var closed = mc.gui.close();
    if (!closed.ok) return mc.log(JSON.stringify(closed));
  }

  var ok = mc.inv.equipOffhand(item);
  var out = { ok: ok, item: item, offhand: mc.inv.getItemOffhand() };
  if (mc.inv.getSelectedSlot) out.selectedSlot = mc.inv.getSelectedSlot();
  if (mc.inv.getItemInHand) out.mainHand = mc.inv.getItemInHand();
  mc.log(JSON.stringify(out));
})(typeof ARGS === "undefined" ? {} : ARGS);
