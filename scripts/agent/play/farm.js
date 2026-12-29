function main() {
  var tiles=a.tiles, seeds="minecraft:wheat_seeds";
  if (!Array.isArray(tiles) || !tiles.length || tiles.length>16) throw Error("Expected 1-16 soil positions");
  var seen={}, i, p, k, error;
  for (i=0;i<tiles.length;i++) {
    k=point(tiles[i]).join(",");
    if (seen[k]) throw Error("Duplicate tile");
    seen[k]=true;
  }
  var home=point(a.home), via=a.via && point(a.via), hoe=item(a.hoe||"minecraft:stone_hoe");
  if (!/_hoe$/.test(hoe)) throw Error("Expected hoe");
  var max=integer(a.max,a.harvest===true ? 0 : 24,0,48), target=integer(a.until,tiles.length,1,tiles.length);
  function crop(t) { return mc.world.getBlock(t[0],t[1]+1,t[2]); }
  function seedCount() { return mc.inv.countItem(seeds); }
  var denied=protectedWalk();
  if (denied) return denied;
  out.before=seedCount(); out.broken=0; out.planted=0; out.gained=0; out.tilled=0;
  var existing=0;
  for (i=0;i<tiles.length;i++) {
    var plant=crop(tiles[i]);
    if (plant && plant.ok===false) return plant.reason || "tile_unverified";
    if (plant==="minecraft:wheat") existing++;
  }
  if (max && seedCount()+existing<target) {
    if (left()<=0) return "timeout";
    var batch=JSON.parse(gatherSeeds({max:max,until:target-existing,seconds:left()}));
    out.collection=batch;
    out.broken=batch.cut;
    out.gained=batch.gained;
    if (!batch.ok && ["limit","no_candidates","no_drops","out_of_reach","patch_boundary"].indexOf(batch.reason)<0)
      return batch.reason;
  }
  if ((error=travel(home,1,via))) return error;
  out.existing=existing;
  function ripe(t) {
    var info=mc.world.getBlockInfo(t[0],t[1]+1,t[2]);
    return info && info.id==="minecraft:wheat" && info.properties && String(info.properties.age)==="7";
  }
  if (a.harvest===true) {
    out.harvested=0;
    for (i=0;i<tiles.length;i++) {
      p=tiles[i];
      if ((error=protectedWalk())) return error;
      if (!ripe(p)) continue;
      var top=[p[0],p[1]+1,p[2]];
      if (!reachable(top,9) || !ripe(p)) continue;
      if ((error=protectedWalk()) || (error=freeHand())) return error;
      var cut=mc.player.breakBlockAt(top[0],top[1],top[2],false,"minecraft:wheat",true);
      if (!cut.ok) continue;
      mc.waitTick(11);
      if (crop(p)!=="minecraft:air") continue;
      out.harvested++; existing--;
      if ((error=protectedWalk())) return error;
      mc.player.collectNearbyDrops(4,2,[seeds,"minecraft:wheat"]);
    }
    target=tiles.length;
  }
  out.gained=seedCount()-out.before;
  for (var pass=0;pass<attempts && out.planted+existing<target && seedCount()>0;pass++) {
    for (i=0;i<tiles.length && out.planted+existing<target && seedCount()>0;i++) {
      if ((error=protectedWalk())) return error;
      p=tiles[i];
      if (crop(p)!=="minecraft:air") continue;
      if (pass) {
        if (left()<1 || !br.approachBlock(p[0],p[1],p[2],Math.min(10,Math.floor(left())),true)) continue;
      }
      if (!reachable(p,10) || crop(p)!=="minecraft:air") continue;
      if ((error=protectedWalk())) return error;
      var soil=mc.world.getBlock(p[0],p[1],p[2]);
      if (soil==="minecraft:grass_block" || soil==="minecraft:dirt") {
        if ((error=equip(hoe))) return error;
        if (mc.inv.getItemInHand().durabilityLeft<=1) return "low_durability";
        if (left()<=0) return "timeout";
        mc.player.interactBlock(p[0],p[1],p[2]); mc.waitTick(4);
        soil=mc.world.getBlock(p[0],p[1],p[2]);
        if (soil==="minecraft:farmland") out.tilled++;
      }
      if (soil!=="minecraft:farmland") continue;
      if ((error=equip(seeds))) return error;
      if (left()<=0) return "timeout";
      mc.player.interactBlock(p[0],p[1],p[2]); mc.waitTick(4);
      if (crop(p)==="minecraft:wheat") out.planted++;
    }
  }
  if ((error=protectedWalk())) return error;
  out.seeds=seedCount();
  out.matched=0;
  for (i=0;i<tiles.length;i++) if (crop(tiles[i])==="minecraft:wheat") out.matched++;
  if (a.harvest===true) {
    out.ripeLeft=0;
    for (i=0;i<tiles.length;i++) if (ripe(tiles[i])) out.ripeLeft++;
    if (out.ripeLeft) return "harvest_incomplete";
  }
  if (out.matched<target) return out.seeds ? "tiles_blocked" : "seed_shortage";
}
