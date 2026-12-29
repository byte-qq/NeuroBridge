(function (args) {
  function itemId(stack) { return stack ? stack.id : null; }

  function equipArmor(item, slot) {
    var worn = itemId(mc.inv.getItemInSlot(slot));
    if (worn === item) return "verified";
    if (worn) return "armor_slot_occupied";
    if (!mc.inv.open()) return "inventory_unavailable";
    try {
      var source = mc.inv.findSlot(item);
      if (!source || source.inv >= 36) return "armor_missing";
      if (!mc.inv.quickMove(source)) return "armor_move_failed";
      return itemId(mc.inv.getItemInSlot(slot)) === item ? "verified" : "armor_unverified";
    } finally {
      mc.inv.close();
    }
  }

  if (mc.gui.isOpen() || !br.isIdle()) return JSON.stringify({ok:false, reason:"busy"});
  if (!args.offhand && !args.armor) return JSON.stringify({ok:false, reason:"no_items"});

  function canonical(id) { return id && id.indexOf(":")<0 ? "minecraft:"+id : id; }
  args = Object.assign({},args,{armor:canonical(args.armor),offhand:canonical(args.offhand)});
  var report = {ok:true};
  if (args.armor) {
    var match = /_(boots|leggings|chestplate|helmet)$/.exec(args.armor);
    if (!match) return JSON.stringify({ok:false, reason:"unsupported_armor"});
    var slots = {boots:36, leggings:37, chestplate:38, helmet:39};
    var slot = slots[match[1]];
    report.armorResult = equipArmor(args.armor, slot);
    report.armor = itemId(mc.inv.getItemInSlot(slot));
    report.ok = report.armorResult === "verified";
  }
  if (args.offhand && report.ok) {
    var before = itemId(mc.inv.getItemOffhand());
    if (!before) mc.inv.equipOffhand(args.offhand);
    report.offhand = itemId(mc.inv.getItemOffhand());
    report.ok = report.offhand === args.offhand;
    if (!report.ok) report.reason = before ? "offhand_occupied" : "offhand_unverified";
  }
  if (mc.inv.getSelectedSlot) report.selectedSlot = mc.inv.getSelectedSlot();
  if (mc.inv.getItemInHand) report.mainHand = mc.inv.getItemInHand();
  return JSON.stringify(report);
})(ARGS);
