// Open an exact block, or find a nearby station and optionally place one.
(function (args) {
  var dimension=args.dimension;
  if (dimension && typeof dimension==="string" && dimension.indexOf(":")<0) dimension="minecraft:"+dimension;
  var exact = [args.x,args.y,args.z].some(function(n){return n !== undefined && n !== false;});
  var blockId = args.block || (exact ? null : "minecraft:crafting_table");
  var radius = args.radius === undefined ? 10 : args.radius;
  var result = { ok: false, pos: null, placed: null };

  function report(reason, detail) {
    if (reason) result.reason = reason;
    if (detail) result.detail = detail;
    return JSON.stringify(result);
  }

  function integer(value) {
    return typeof value === "number" && isFinite(value) && Math.floor(value) === value;
  }

  if (exact && (!integer(args.x) || !integer(args.y) || !integer(args.z))) {
    return report("invalid_argument", "Provide integer x, y and z together");
  }
  if (dimension && mc.world.getDimension() !== dimension) {
    return report("wrong_dimension", "Expected " + args.dimension);
  }
  if (blockId && blockId.indexOf(":") < 0) blockId = "minecraft:" + blockId;

  if (mc.gui.isOpen() || !br.isIdle()) return report("busy");

  var target = exact ? { x: args.x, y: args.y, z: args.z } : null;
  if (!exact) {
    var found = mc.world.findBlocks(blockId, radius, 6);
    if (found.ok === false) return report(found.reason, found.detail);
    target = found.blocks[0];
    if (!target && args.place === true && mc.inv.countItem(blockId) > 0) {
      result.placed = mc.player.placeNear(blockId, { radius: 3 });
      if (!result.placed.ok) return report(result.placed.reason, result.placed.detail);
      found = mc.world.findBlocks(blockId, 5, 4);
      if (found.ok === false) return report(found.reason, found.detail);
      target = found.blocks[0];
    }
  }
  if (!target) return report("not_found");

  var x = target.x, y = target.y, z = target.z;
  result.pos = { x: x, y: y, z: z };
  var check = mc.player.canInteract(x, y, z);
  if (!check.ok && br.mode() !== "none" && br.gotoNear(x, y, z, 2)) {
    try { br.waitUntil(25, 5, true); } finally { if (!br.isIdle()) br.cancelOwned(); }
    check = mc.player.canInteract(x, y, z);
  }
  if (!check.ok) return report(check.reason, check.detail);
  if (dimension && mc.world.getDimension() !== dimension) {
    return report("wrong_dimension", "Expected " + args.dimension);
  }

  var actual = mc.world.getBlock(x, y, z);
  result.block = actual;
  if (blockId ? actual !== blockId : actual !== "minecraft:chest" && actual !== "minecraft:trapped_chest" && actual !== "minecraft:barrel") {
    return report("unexpected_block");
  }
  var recheck = mc.player.canInteract(x, y, z);
  if (!recheck.ok) return report(recheck.reason, recheck.detail);
  if (!recheck.hand || recheck.hand.mainUnsafe !== false) return report("unsafe_hand");
  var opened = mc.player.interactBlock(x, y, z, true);
  mc.waitTick(4);
  result.ok = !!(opened.ok && mc.gui.isOpen());
  if (result.ok) result.menu = mc.inv.getContainerType();
  return report(result.ok ? null : (opened.reason || "screen_not_opened"), opened.detail);
})(typeof ARGS === "undefined" ? {} : ARGS);
