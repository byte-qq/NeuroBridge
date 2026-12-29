(function(a) {
  var seed="minecraft:wheat_seeds",max=a.max,target=a.until,seconds=a.seconds===undefined?80:a.seconds;
  if (!Number.isInteger(max) || max<0 || max>48 || !Number.isInteger(target) || target<1 || target>16 ||
      !Number.isFinite(seconds) || seconds<=0 || seconds>280) throw Error("invalid_seed_limits");
  var deadline=Date.now()+seconds*1000,hp=mc.player.getHealth();
  function count() { return mc.inv.countItem(seed); }
  var report={before:count(),cut:0,skipped:0,pickups:0};
  function guard() {
    if (!br.isIdle() || mc.gui.isOpen() || mc.player.getHealth()<hp || hp<=0) return "interrupted";
    if (String(br.setting("allowBreak"))!=="false" || String(br.setting("allowPlace"))!=="false" ||
        String(br.setting("allowBreakAnyway"))!=="[]") return "unsafe_navigation_settings";
  }
  function finish(reason) {
    report.seeds=count();
    report.gained=report.seeds-report.before;
    report.idle=br.isIdle();
    report.reason=guard() || reason;
    report.ok=report.reason==="target" && report.seeds>=target && report.idle;
    return JSON.stringify(report);
  }
  var stopped=guard();
  if (stopped) return finish(stopped);
  if (report.before>=target) return finish("target");
  if (!max) return finish("limit");
  var held=mc.inv.getItemInHand();
  if (held && held.maxDamage) {
    for (var n=0;n<9;n++) {
      var stack=mc.inv.getItemInSlot(n);
      if ((!stack || !stack.maxDamage) && mc.inv.selectHotbar(n)) break;
    }
    if (n===9) return finish("no_safe_slot");
  }
  var left=(deadline-Date.now())/1000;
  if (left<=0) return finish("timeout");
  var batch=br.grassSeeds(max,target,Math.min(seconds,left));
  report.cut=batch.cut; report.skipped=batch.skipped;
  if (!batch.idle || guard()) return finish("interrupted");
  if (["limit","no_candidates","patch_boundary","target"].indexOf(batch.reason)<0) return finish(batch.reason);
  if (report.cut && count()<target && Date.now()+1000<deadline) {
    mc.waitTick(6);
    if (!guard() && count()<target && Date.now()+500<deadline) {
      report.pickups++;
      mc.player.collectNearbyDrops(4,2,[seed]);
    }
  }
  if (count()>=target) return finish("target");
  if (Date.now()>=deadline) return finish("timeout");
  if (report.cut && count()===report.before && batch.reason!=="patch_boundary") return finish("no_drops");
  return finish(batch.reason==="target"?"seed_shortage":batch.reason);
})(ARGS);
