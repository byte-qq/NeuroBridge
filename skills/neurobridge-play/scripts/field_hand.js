// Select a stack or swap it into an explicitly checked hotbar slot.
(function(a){
  if (!br.isIdle() || mc.gui.isOpen()) return JSON.stringify({ok:false,reason:"busy"});
  if (typeof a.item!=="string" || !a.item.length) throw Error("Expected item ID");
  var id=a.item.indexOf(":")<0?"minecraft:"+a.item:a.item, slot=a.slot;
  if (!mc.inv.selectHotbar(id)) {
    if (typeof slot!=="number" || slot%1!==0 || slot<0 || slot>8 || typeof a.expected!=="string")
      return JSON.stringify({ok:false,reason:"need_slot_and_expected"});
    var r=mc.inv.refillSlot(slot,id,a.expected,true);
    if (!r.ok) return JSON.stringify(r);
    mc.waitTick(3);
    if (!mc.inv.selectHotbar(id)) return JSON.stringify({ok:false,reason:"selection_failed"});
  }
  var held=mc.inv.getItemInHand();
  return JSON.stringify({ok:!!held && held.id===id,item:held && held.id});
})(ARGS);
