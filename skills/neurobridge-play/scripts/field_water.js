// Target is the source cell for pickup or the future water cell for placement.
(function(a){
  var p=a.target, pickup=a.action==="fill", hp=mc.player.getHealth();
  if ((!pickup && a.action!=="pour") || !Array.isArray(p) || p.length!==3 ||
      !p.every(function(n){return typeof n==="number" && n%1===0;})) throw Error("Expected fill or pour and XYZ");
  var x=p[0],y=p[1],z=p[2], empty="minecraft:bucket", full="minecraft:water_bucket";
  var bucket=pickup?empty:full, result=pickup?full:empty, before=mc.inv.countItem(result);
  function safe(){return br.isIdle() && !mc.gui.isOpen() && mc.player.getHealth()>=hp;}
  function block(){return mc.world.getBlock(x,y,z);}
  function run(){
    if (!safe()) return "busy";
    if (pickup) {
      if (block()!=="minecraft:water") return "no_water";
    } else {
      if (typeof mc.player.pourWaterAt!=="function") return "pour_water_unavailable";
      var feet=mc.player.getPos();
      if (Math.floor(feet.x)===x && Math.floor(feet.z)===z) return "underfoot";
      var offsets=[[1,0,0],[-1,0,0],[0,0,1],[0,0,-1],[0,-1,0]];
      for(var i=0;i<offsets.length;i++){
        var q=offsets[i];
        if (!/^minecraft:(grass_block|dirt|farmland|stone|andesite|granite|cobblestone)$/.test(mc.world.getBlock(x+q[0],y+q[1],z+q[2])))
          return "uncontained";
      }
      if (a.dig===true && /^minecraft:(grass_block|dirt)$/.test(block())){
        if (!mc.inv.selectHotbar(full) || !mc.inv.selectHotbar("minecraft:torch")) return "need_bucket_and_torch";
        var hit=mc.player.breakBlockAt(x,y,z,5,block());
        if (!hit.ok) return hit.reason || "dig_failed";
        mc.waitTick(6);
      }
      if (block()!=="minecraft:air") return "occupied";
    }
    if (!safe()) return "interrupted";
    if (!mc.inv.selectHotbar(bucket)) return "bucket_not_on_hotbar";
    var use;
    if (pickup) {
      use=mc.player.interactBlock(x,y,z);
    } else {
      use=mc.player.pourWaterAt(x,y,z);
    }
    mc.waitTick(7);
    if (!use.ok) return use.reason || "blocked";
    if (mc.inv.countItem(result)!==before+1 || (!pickup && block()!=="minecraft:water")) return "unverified";
    if (!pickup && safe()) {
      var info=mc.world.getBlockInfo(x,y,z);
      if (!info.properties || String(info.properties.level)!=="0") return "not_source";
      var stowed=mc.inv.selectHotbar("minecraft:stick") || mc.inv.selectHotbar("minecraft:torch") || mc.inv.selectHotbar("minecraft:stone_pickaxe");
      if (!stowed) return "water_placed_bucket_in_hand";
      mc.waitTick(10);
      if (!safe() || block()!=="minecraft:water" || mc.inv.countItem(result)!==before+1) return "source_changed";
      info=mc.world.getBlockInfo(x,y,z);
      if (!info.properties || String(info.properties.level)!=="0") return "source_changed";
    }
    return safe() ? "verified" : "interrupted";
  }
  var reason=run();
  return JSON.stringify({ok:reason==="verified",reason:reason,block:block(),waterBuckets:mc.inv.countItem(full)});
})(ARGS);
