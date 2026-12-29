// Save with target (XYZ or a point reference) and expected (namespaced block ID).
(function (a) {
  var p = a.target;
  if (!Array.isArray(p) || p.length !== 3 ||
      !p.every(function (n) { return typeof n === "number" && Math.floor(n) === n; }) ||
      typeof a.expected !== "string") throw new Error("Expected target XYZ and a block ID");
  var actual = mc.world.getBlock(p[0], p[1], p[2]);
  return JSON.stringify({ok: actual === a.expected, actual: actual});
})(ARGS);
