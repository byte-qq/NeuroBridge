// Soil coordinates. Keep the original wheat default and planted/left result.
(function (a) {
  var crops = {wheat:"wheat_seeds",pumpkin_stem:"pumpkin_seeds",sugar_cane:"sugar_cane"};
  var crop=a.crop || "wheat", cane=crop==="sugar_cane";
  if (!Object.prototype.hasOwnProperty.call(crops,crop) || !Array.isArray(a.tiles) ||
      !a.tiles.length || a.tiles.length>16 || !a.tiles.every(function(p) {
        return Array.isArray(p) && p.length===3 && p.every(function(n){return typeof n==="number" && n%1===0;});
      })) throw Error("Expected crop and 1-16 soil coordinates");
  var seed="minecraft:"+crops[crop], plant="minecraft:"+crop, hp=mc.player.getHealth();
  var planted=[], matched=0, reason=null;
  function safe(){return br.isIdle() && !mc.gui.isOpen() && mc.player.getHealth()>=hp;}
  for (var i=0;i<a.tiles.length;i++) {
    var p=a.tiles[i],x=p[0],y=p[1],z=p[2],soil=mc.world.getBlock(x,y,z);
    if (!safe()) { reason="interrupted"; break; }
    var above=mc.world.getBlock(x,y+1,z);
    if (above===plant) { matched++; continue; }
    if (above!=="minecraft:air") continue;
    if (!mc.player.canInteract(x,y,z).ok && (!br.approachBlock(x,y,z,12) || !safe()
        || !mc.player.canInteract(x,y,z).ok || mc.world.getBlock(x,y+1,z)!=="minecraft:air")) {
      reason="unreachable"; continue;
    }
    if (!mc.inv.selectHotbar(seed)) { reason="seed_not_on_hotbar"; break; }
    if (!cane && (soil==="minecraft:grass_block" || soil==="minecraft:dirt")) {
      if (!mc.inv.selectHotbar(a.hoe || "minecraft:stone_hoe")) { reason="hoe_not_on_hotbar"; break; }
      mc.player.interactBlock(x,y,z); mc.waitTick(5);
      soil=mc.world.getBlock(x,y,z);
    }
    if (cane ? !/^minecraft:(grass_block|dirt|sand|red_sand)$/.test(soil) : soil!=="minecraft:farmland") continue;
    if (!safe() || !mc.inv.selectHotbar(seed)) { reason="interrupted"; break; }
    mc.player.interactBlock(x,y,z); mc.waitTick(5);
    if (mc.world.getBlock(x,y+1,z)===plant) { planted.push(p); matched++; }
  }
  return JSON.stringify({ok:matched===a.tiles.length,planted:planted,matched:matched,
    left:mc.inv.countItem(seed),reason:reason || (matched===a.tiles.length ? "verified" : "incomplete")});
})(ARGS);
