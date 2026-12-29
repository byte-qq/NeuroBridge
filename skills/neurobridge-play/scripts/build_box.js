// Rhino ES5 template: clear soft foliage, build a solid or hollow 3D box with reach/self-overlap checks and a verification pass.
// Params via ARGS: x1, y1, z1, x2, y2, z2, block (default "minecraft:cobblestone"),
//   hollow (default false), clearGrass (default false), replace (default false), passes (default 2)
var A = (typeof ARGS !== "undefined") ? ARGS : {};
var blockId = A.block || "minecraft:cobblestone";
if (blockId.indexOf(":") < 0) blockId = "minecraft:" + blockId;
var hollow = (A.hollow === true);
var clearGrass = (A.clearGrass === true);
var replaceExisting = (A.replace === true);
var maxPasses = A.passes === undefined ? 2 : A.passes;

function integer(value) {
  return typeof value === "number" && isFinite(value) && Math.floor(value) === value;
}

var volume = (Math.abs(A.x2 - A.x1) + 1) * (Math.abs(A.y2 - A.y1) + 1) * (Math.abs(A.z2 - A.z1) + 1);
if (![A.x1, A.y1, A.z1, A.x2, A.y2, A.z2].every(integer) || volume > 125 ||
    !integer(maxPasses) || maxPasses < 1 || maxPasses > 3) {
  mc.log(JSON.stringify({ ok: false, reason: "invalid_argument", detail: "Provide integer box bounds up to 125 cells and 1 to 3 passes" }));
} else {
  var minX = Math.min(A.x1, A.x2), maxX = Math.max(A.x1, A.x2);
  var minY = Math.min(A.y1, A.y2), maxY = Math.max(A.y1, A.y2);
  var minZ = Math.min(A.z1, A.z2), maxZ = Math.max(A.z1, A.z2);

  function isSoft(b) {
    return b === "minecraft:grass" || b === "minecraft:tall_grass" || b === "minecraft:fern" ||
           b === "minecraft:large_fern" || b === "minecraft:dandelion" || b === "minecraft:poppy" ||
           b === "minecraft:azure_bluet" || b === "minecraft:cornflower" || b === "minecraft:oxeye_daisy";
  }

  function isAirOrSoft(b) {
    return b === "minecraft:air" || isSoft(b);
  }

  function ensureBlock(id) {
    var slot = mc.inv.findSlot(id);
    if (!slot || slot.ok === false) return false;
    if (slot.inv >= 0 && slot.inv <= 8) {
      return mc.inv.selectHotbar(slot.inv);
    }
    if (!mc.gui.openInventory().ok) return false;
    slot = mc.inv.findSlot(id);
    var swapped = !!(slot && slot.ok !== false && mc.inv.swapSlots(slot, { menu: mc.inv.toMenuSlot(2) }));
    var closed = mc.gui.close();
    return closed.ok && swapped && mc.inv.selectHotbar(id);
  }

  function playerInCell(x, y, z) {
    var px = Math.floor(mc.player.getX());
    var py = Math.floor(mc.player.getY());
    var pz = Math.floor(mc.player.getZ());
    return px === x && pz === z && (py === y || py + 1 === y);
  }

  function moveInReach(x, y, z) {
    if (playerInCell(x, y, z)) {
      if (br.mode() !== "none" && br.gotoNear(x + 2, y, z, 1)) {
        br.waitUntil(8, 3);
      }
      return;
    }
    if (mc.player.distanceTo(x + 0.5, y + 0.5, z + 0.5) > 4.0) {
      if (br.mode() !== "none" && br.gotoNear(x, y, z, 3)) {
        br.waitUntil(10, 3);
      }
    }
  }

  function shouldPlace(x, y, z) {
    if (!hollow) return true;
    return x === minX || x === maxX || y === minY || y === maxY || z === minZ || z === maxZ;
  }

  if (mc.gui.isOpen() && !mc.gui.close().ok) throw new Error("Close the screen before building");

  var grassCleared = 0;
  if (clearGrass) {
    for (var gx = minX; gx <= maxX; gx++) {
      for (var gz = minZ; gz <= maxZ; gz++) {
        for (var gy = minY; gy <= Math.min(maxY, minY + 2); gy++) {
          if (isSoft(mc.world.getBlock(gx, gy, gz))) {
            moveInReach(gx, gy, gz);
            if (mc.player.canInteract(gx, gy, gz).ok && isSoft(mc.world.getBlock(gx, gy, gz)) &&
                mc.player.breakBlockAt(gx, gy, gz, true).ok) grassCleared++;
          }
        }
      }
    }
  }

  var placed = 0;
  var outOfStock = false;

  for (var pass = 0; pass < maxPasses && !outOfStock; pass++) {
    var passPlaced = 0;
    for (var y = minY; y <= maxY && !outOfStock; y++) {
      for (var x = minX; x <= maxX && !outOfStock; x++) {
        for (var z = minZ; z <= maxZ && !outOfStock; z++) {
          if (!shouldPlace(x, y, z)) continue;
          var cur = mc.world.getBlock(x, y, z);
          if (cur === blockId) continue;
          if (!isAirOrSoft(cur)) {
            if (!replaceExisting) continue;
            moveInReach(x, y, z);
            if (!mc.player.canInteract(x, y, z).ok || mc.world.getBlock(x, y, z) !== cur ||
                !mc.player.breakBlockAt(x, y, z, true).ok) continue;
          }
          moveInReach(x, y, z);
          if (playerInCell(x, y, z)) continue;
          if (!ensureBlock(blockId)) {
            outOfStock = true;
            break;
          }
          if (mc.player.placeBlockAt(x, y, z).ok && mc.world.getBlock(x, y, z) === blockId) {
            placed++;
            passPlaced++;
          }
        }
      }
    }
    if (passPlaced === 0) break;
  }

  var missing = 0;
  for (var vy = minY; vy <= maxY; vy++) {
    for (var vx = minX; vx <= maxX; vx++) {
      for (var vz = minZ; vz <= maxZ; vz++) {
        if (!shouldPlace(vx, vy, vz)) continue;
        if (mc.world.getBlock(vx, vy, vz) !== blockId) missing++;
      }
    }
  }

  mc.log(JSON.stringify({
    ok: missing === 0,
    block: blockId,
    bounds: { x1: minX, y1: minY, z1: minZ, x2: maxX, y2: maxY, z2: maxZ },
    grassCleared: grassCleared,
    placed: placed,
    missing: missing,
    outOfStock: outOfStock
  }));
}
