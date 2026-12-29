function main() {
  var t=point(a.home), radius=integer(a.radius,3,1,12), err=protectedWalk();
  if (err) return err;
  if (a.land!==undefined && typeof a.land!=="boolean") throw Error("Expected boolean land");
  if (a.item!==undefined && !/^minecraft:[a-z_]+_(boat|raft)$/.test(item(a.item))) throw Error("Expected boat item");
  if (a.item && !mc.player.getVehicle().mounted) {
    err=equip(item(a.item));
    if (err) return err;
  }
  if (left()<1) return "timeout";
  var report=mc.player.pilotBoat(t[0],t[1],t[2],radius,a.land!==false,!!a.item,Math.ceil(left()));
  out=report;
  return report.ok ? null : report.reason || "unverified";
}
