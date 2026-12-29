// Explicit ore targets keep protected travel separate from mining.
function main() {
  var home=point(a.home), via=a.via && point(a.via), furnace=point(a.furnace), table=point(a.table);
  var ore=a.ore || [], raw="minecraft:raw_iron", ingot="minecraft:iron_ingot";
  var target=integer(a.until,3,1,16), product=item(a.product||"minecraft:bucket"), i, reason;
  var fuel=item(a.fuel||"minecraft:coal");
  if (fuel!=="minecraft:coal" && fuel!=="minecraft:charcoal") throw Error("Use coal or charcoal");
  if (!Array.isArray(ore) || ore.length>32) throw Error("Expected up to 32 ore positions");
  for (i=0;i<ore.length;i++) point(ore[i]);
  function count(id) { return mc.inv.countItem(id); }
  function open(p,id,menu) {
    var err=protectedWalk();
    if (err) return err;
    if (mc.world.getBlock(p[0],p[1],p[2])!==id) return "unexpected_station";
    var check=mc.player.canInteract(p[0],p[1],p[2]);
    if (!check.ok) return "station_unreachable";
    if (!check.hand || check.hand.mainUnsafe !== false) return "unsafe_hand";
    if (left()<=0) return "timeout";
    var result=mc.player.interactBlock(p[0],p[1],p[2],true);
    if (!result.ok) return result.reason==="unsafe_hand" ? "unsafe_hand" : "station_not_open";
    if (!mc.gui.isOpen() || mc.inv.getContainerType()!==(menu||id)) return "station_not_open";
  }
  out.stage="mine"; out.before=count(raw); out.gained=0; out.broken=0;
  if ((reason=protectedWalk())) return reason;
  for (i=0;i<ore.length && count(raw)<target;i++) {
    var p=ore[i], x=p[0],y=p[1],z=p[2];
    if ((reason=walk(p,2,20))) return reason;
    if ((reason=protectedWalk())) return reason;
    var block=mc.world.getBlock(x,y,z);
    if (block==="minecraft:air") continue;
    if (block!=="minecraft:iron_ore" && block!=="minecraft:deepslate_iron_ore") return "unexpected_block";
    if (Math.floor(mc.player.getPos().y)>y || !mc.player.canInteract(x,y,z).ok) return "unsafe_target";
    mc.inv.selectBestTool(x,y,z,5);
    var hand=mc.inv.getItemInHand();
    if (!hand || !/^minecraft:(stone|iron|diamond|netherite)_pickaxe$/.test(hand.id) || hand.durabilityLeft<=5)
      return "need_pickaxe";
    if (left()<=0) return "timeout";
    var before=count(raw), hit=mc.player.breakBlockAt(x,y,z,5,block);
    if (!hit.ok) return hit.reason || "break_failed";
    out.broken++; mc.waitTick(10);
    if (left()>0 && count(raw)<=before) mc.player.collectNearbyDrops(4,2);
    out.gained=count(raw)-out.before;
    if (count(raw)<=before) return "no_verified_drop";
  }
  out.stage="return";
  if ((reason=travel(home,1,via))) return reason;
  out.returned=true;
  if (count(raw)<target) return "ore_shortage";
  out.stage="smelt";
  if (left()<target*10+3) return "insufficient_time";
  var base=count(ingot);
  if ((reason=open(furnace,"minecraft:furnace"))) return reason;
  try {
    var f=mc.inv.furnaceStatus();
    if (f.ok===false || f.input || f.output || f.fuel) return "furnace_busy";
    if (left()<=0) return "timeout";
    var load=mc.inv.furnaceLoad(raw,target,fuel,Math.ceil(target/8));
    if (!load.ok) return load.reason || "load_unverified";
    out.loaded=target;
    while (true) {
      if (left()<=0) return "smelt_timeout";
      mc.waitTick(10);
      f=mc.inv.furnaceStatus();
      if (f.ok===false || (f.input && f.input.id!==raw) || (f.output && f.output.id!==ingot)) return "furnace_changed";
      if (!f.input && f.output && f.output.count===target) break;
    }
    if (left()<=0) return "smelt_timeout";
    var take=mc.inv.furnaceTake();
    out.smelted=count(ingot)-base;
    if (!take.ok || out.smelted!==target) return "take_unverified";
  } finally { if (mc.inv.getContainerType()==="minecraft:furnace") mc.gui.close(); }
  out.stage="craft";
  if ((reason=open(table,"minecraft:crafting_table","minecraft:crafting"))) return reason;
  try {
    base=count(product);
    if (left()<=0) return "timeout";
    var craft=mc.inv.craftRecipe(product,1,false);
    out.crafted=count(product)-base;
    if (!craft.ok || out.crafted<1) return craft.reason || "craft_unverified";
  } finally { if (mc.inv.getContainerType()==="minecraft:crafting") mc.gui.close(); }
  out.stage="done";
}
