// Transfer exact quantities into the open chest or barrel and report observed transfers.
(function (args) {
  if (args.take !== undefined && typeof args.take !== "boolean") throw Error("Expected boolean take");
  var items = args.items;
  if (!Array.isArray(items) || !items.length) throw new Error("Provide items as [item ID, count] pairs");
  var seen = Object.create(null);
  var requests = items.map(function (pair) {
    if (!Array.isArray(pair) || pair.length !== 2 || typeof pair[0] !== "string" ||
        typeof pair[1] !== "number" || pair[1] < 1 || pair[1] > 2147483647 || Math.floor(pair[1]) !== pair[1]) {
      throw new Error("Each transfer needs an item ID and a positive integer count");
    }
    var item = pair[0].indexOf(":") < 0 ? "minecraft:" + pair[0] : pair[0];
    if (!/^[a-z0-9_.-]+:[a-z0-9_./-]+$/.test(item) || seen[item]) {
      throw new Error("Use distinct exact item IDs: " + item);
    }
    seen[item] = true;
    return [item, pair[1]];
  });

  var menu = mc.inv.getContainerType();
  if (!mc.gui.isOpen() || (menu !== "minecraft:generic_9x3" && menu !== "minecraft:generic_9x6")) {
    return JSON.stringify({ ok: false, reason: "open_chest_or_barrel_first" });
  }

  var results = [];
  for (var i = 0; i < requests.length; i++) {
    if (!mc.gui.isOpen() || mc.inv.getContainerType() !== menu) break;
    var request = requests[i];
    var result = args.take ? mc.inv.takeContainerItem(request[0], request[1]) : mc.inv.depositItem(request[0], request[1]);
    results.push({ item: request[0], requested: request[1], moved: result.moved, ok: result.ok, reason: result.reason });
    if (result.reason === "not_verified" || result.reason === "no_world" || mc.inv.getContainerType() !== menu) break;
  }
  return JSON.stringify({
    ok: requests.length === results.length && results.every(function (r) { return r.ok && r.moved === r.requested; }),
    results: results
  });
})(typeof ARGS === "undefined" ? {} : ARGS);
