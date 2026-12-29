// Craft via the current grid, then use a table only for a confirmed 3x3 requirement.
(function (args) {
  var item = args.item;
  var count = args.count === undefined ? 1 : args.count;
  var auto = args.auto !== false;
  if (!item || typeof count !== "number" || !isFinite(count) || count <= 0 || Math.floor(count) !== count) {
    throw new Error("Provide item and a positive integer count");
  }

  var first = mc.inv.craftRecipe(item, count, auto);
  var out = { ok: first.ok, item: item, count: count, craft: first, crafted: first.crafted || 0 };
  var openedTable = false;
  var table = "minecraft:crafting_table";

  if (!first.ok && first.reason === "blocked" && first.detail === "need 3x3 crafting table" && out.crafted < count) {
    var found = mc.world.findBlocks(table, 10, 4);
    var target = found.blocks && found.blocks[0];
    if (!target && found.ok !== false && mc.inv.countItem(table) > 0) {
      var placed = mc.player.placeNear(table, { radius: 3 });
      if (placed.ok) {
        found = mc.world.findBlocks(table, 5, 4);
        target = found.blocks && found.blocks[0];
      }
    }
    if (target) {
      var x = target.x, y = target.y, z = target.z;
      var check = mc.player.canInteract(x, y, z);
      if (!check.ok && br.mode() !== "none" && br.gotoNear(x, y, z, 2)) {
        br.waitUntil(25, 5);
        check = mc.player.canInteract(x, y, z);
      }
      if (check.ok && mc.world.getBlock(x, y, z) === table) {
        var opened = mc.player.interactBlock(x, y, z);
        openedTable = !!(opened.ok && mc.gui.isOpen() && mc.inv.getContainerType() === "minecraft:crafting");
        if (openedTable) {
          out.craft = mc.inv.craftRecipe(item, count - out.crafted, auto);
          out.crafted += out.craft.crafted || 0;
          out.ok = out.craft.ok && out.crafted >= count;
        }
      }
    }
  }

  if (openedTable && args.closeAfter !== false) out.closed = mc.gui.close();
  mc.log(JSON.stringify(out));
})(typeof ARGS === "undefined" ? {} : ARGS);
