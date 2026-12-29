// A live plan is the resume token. Never infer completion from an idle process.
function main() {
  var scope=br.enterScopedSettings("protected_walk");
  if (!scope.ok) { out.restored=scope.restored; return scope.reason; }
  var result, restore;
  try { result=buildLayers(); }
  finally { restore=br.exitScopedSettings(scope.token); }
  out.restored=out.restored!==false && restore.restored;
  if (!restore.restored) { out.restore=restore; return "settings_changed"; }
  return result;
}
function buildLayers() {
  if (a.cleanup!==undefined && typeof a.cleanup!=="boolean") throw Error("Expected boolean cleanup");
  var id=integer(a.id,null,1,2147483647), stall=integer(a.stall,12,3,90)*1000;
  var keys=["allowInventory","allowBreak","allowBreakAnyway","allowPlace","buildInLayers","layerOrder","layerHeight"];
  function settings() {
    var values=br.settings.apply(br,keys);
    return keys.map(function(k){return values[k];}).join("|");
  }
  var saved=settings(), own=false, reason, p, restarts=0, idleSince, anchor, changed, signature;
  var lastMatched, refilledAt, restartedAt;
  function sample(matched) {
    var now=Date.now();
    if (lastMatched!==undefined && matched>lastMatched) {
      if (out.firstGainMs===undefined) out.firstGainMs=now-started;
      if (refilledAt!==undefined) { out.afterRefillMs=now-refilledAt; refilledAt=undefined; }
      if (restartedAt!==undefined) { out.afterRestartMs=now-restartedAt; restartedAt=undefined; }
    }
    lastMatched=matched;
  }
  if (!/^(true|false)\|false\|\[\]\|(true|false)\|(true|false)\|(true|false)\|[1-9][0-9]*$/.test(saved))
    return "unsafe_build_settings";
  if (!br.isIdle()) return "navigation_busy";
  function stop() {
    if (own) {
      br.cancelOwned();
      mc.waitTick(4);
      own=false;
    }
  }
  var exit=a.exit && point(a.exit), ground;
  function prepare() {
    var last;
    while (true) {
      var site=mc.build.verify(id);
      if (site.ok===false) return site.reason || "verify_failed";
      ground=site.groundY;
      if (!exit && site.exit) exit=site.exit;
      if (site.complete) return;
      if (site.unverified) return "site_unverified";
      if (site.foundationGaps && a.allowGaps!==true) {
        out.gapAt=site.gapAt; out.foundationGaps=site.foundationGaps;
        return "uneven_foundation";
      }
      if (site.descentRisk && !a.exit) {
        out.descentRisk=site.descentRisk;
        return "descent_required";
      }
      if (!site.plants) return;
      if (!site.canPrepare || a.prepare===false) return "plan_blocked";
      var t=site.plantAt, denied=protectedWalk();
      if (denied) return denied;
      if (last===t.join(",")) return "plant_unverified";
      last=t.join(",");
      out.plantAt=t;
      // Guarded breaking refuses the cell containing the player.
      if (near(t,0) && (left()<1 || !br.approachBlock(t[0],t[1],t[2],Math.min(8,Math.floor(left())),true)))
        return stopped() || "plant_unreachable";
      if (!reachable(t,8)) return stopped() || "plant_unreachable";
      if ((denied=protectedWalk()) || (denied=freeHand())) return denied;
      var hit=mc.player.breakBlockAt(t[0],t[1],t[2],false,site.plantId);
      if (!hit.ok) return hit.reason || "plant_blocked";
      mc.waitTick(3);
      out.cleared=(out.cleared||0)+1;
      delete out.plantAt;
    }
  }
  function stock() {
    var keep=[], i;
    for (i=0;i<p.stock.length;i++) keep.push(p.stock[i].item);
    if (keep.length>9) return "no_safe_slot";
    for (i=0;i<p.stock.length;i++) {
      var row=p.stock[i];
      if (!row.bar) {
        out.material=row.item;
        // Pause before SWAP so placement cannot consume the stack during verification.
        if (own) {
          stop();
          if (!br.isIdle() || settings()!==saved) return "settings_changed";
          return "resample";
        }
        if (settings()!==saved || !br.isIdle()) return "settings_changed";
        var error=refill(row.item,keep);
        if (error==="refill_unverified" && attempts>1 && !stopped() && br.isIdle() && settings()===saved) {
          mc.waitTick(3);
          var fresh=mc.build.progress(id);
          if (fresh.complete) return "resample";
          if (!fresh.ready || !fresh.stock) return error;
          var missing=fresh.stock.some(function(s){return s.item===row.item && !s.bar;});
          out.refillRetries=(out.refillRetries||0)+1;
          if (!missing || fresh.layer!==p.layer) return "resample";
          error=refill(row.item,keep);
        }
        if (error) return error;
        refilledAt=Date.now();
        delete out.material;
      }
    }
  }
  function run() {
    var pending=0;
    while (true) {
      var denied=stopped();
      if (denied) return denied;
      p=mc.build.progress(id);
      if (p.ok===false) return p.reason || "progress_failed";
      if (out.before===undefined) out.before=p.matched;
      sample(p.matched);
      if (p.complete) return;
      if (p.unverified && pending++ < 4) { mc.waitTick(4); continue; }
      if (!p.ready) return "plan_blocked";
      pending=0;
      if (!p.missing) return "cleanup_required";
      var current=settings();
      if (own ? !/^false\|(true|false)\|\[\]\|true\|true\|false\|1$/.test(current) && (current!==saved || !br.isIdle()) : current!==saved)
        return "settings_changed";
      if (!p.stock || !p.stock.length) return "missing_layer";
      var issue=stock();
      if (issue==="resample") { delete out.material; continue; }
      if (issue) return issue;
      var pos=mc.player.getPos(), now=Date.now();
      var key=p.matched+"/"+p.layer+"/"+p.stock.map(function(row){return row.total;}).join(",");
      if (key!==signature || !anchor || distance(pos,anchor)>=1) {
        anchor=pos; signature=key; changed=now;
      }
      if (own && br.isIdle()) {
        if (!idleSince) idleSince=now;
      } else idleSince=0;
      if (own && ((idleSince && now-idleSince>=1500) || now-changed>=stall)) {
        out.processStop=idleSince ? "idle_incomplete" : "stalled";
        stop();
        if (p.target) {
          out.target=p.target;
          var check=mc.player.canInteract(p.target[0],p.target[1],p.target[2]);
          out.access=check.ok ? "reachable" : check.reason || "unreachable";
          if (check.blockedBy) out.blockedBy=check.blockedBy;
        }
        if (++restarts>=attempts) return out.processStop;
        out.restarts=restarts;
        continue;
      }
      if (!own) {
        if (!br.isIdle()) return "navigation_busy";
        if ((denied=stopped())) return denied;
        var start=mc.build.startLayers(id);
        if (!start.ok || start.complete) return start.complete ? null : start.reason || "start_failed";
        own=true; changed=Date.now(); idleSince=0;
        if (restarts) restartedAt=changed;
      }
      mc.waitTick(8);
    }
  }
  try { reason=prepare() || run(); }
  finally { stop(); }
  out.restored=settings()===saved;
  var v=mc.build.verify(id);
  if (v.ok===false) return v.reason || "verify_failed";
  function cleanupOnly() {
    return v.ready && !v.missing && v.scaffolds>0 && !v.conflicts && !v.obstructed && !v.unverified;
  }
  if (out.restored && reason==="cleanup_required" && cleanupOnly() && a.cleanup!==false) {
    var denied=stopped();
    if (denied || !br.isIdle()) return denied || "navigation_busy";
    if (exit && (a.exit || Math.floor(mc.player.getPos().y)>ground)) {
      out.exit=exit;
      out.routeReason=walk(exit,0,20);
      out.descended=!out.routeReason;
      v=mc.build.verify(id);
      if (v.ok===false) return v.reason || "verify_failed";
    }
    for (var pass=0;pass<attempts && cleanupOnly();pass++) {
      if (stopped() || !br.isIdle() || settings()!==saved || out.routeReason) break;
      if (pass) {
        var issue=out.cleanup.examples && out.cleanup.examples[0];
        if (!issue || !/^(blocked|blocked_or_out_of_reach|out_of_reach)$/.test(issue.reason)
            || protectedWalk() || left()<2) break;
        var q=issue.pos;
        out.cleanupApproach=q;
        if (!br.approachBlock(q[0],q[1],q[2],Math.min(8,Math.floor(left())),true)
            || protectedWalk() || settings()!==saved) break;
        v=mc.build.verify(id);
        if (v.ok===false) return v.reason || "verify_failed";
        if (!cleanupOnly()) break;
        out.firstCleanup=out.cleanup;
      }
      out.cleanup=mc.build.cleanup(id);
      v=mc.build.verify(id);
      if (v.ok===false) return v.reason || "verify_failed";
    }
    out.restored=settings()===saved;
    if (v.complete) reason=out.routeReason ? "descent_failed" : null;
    else if (!cleanupOnly()) reason="incomplete";
  }
  if (v.scaffoldAt) out.scaffoldAt=v.scaffoldAt;
  sample(v.matched);
  out.matched=v.matched; out.missing=v.missing; out.conflicts=v.conflicts;
  out.unsupported=v.unsupported; out.keepClear=v.keepClear;
  out.obstructed=v.obstructed; out.unverified=v.unverified; out.scaffolds=v.scaffolds;
  if (!v.ready) { out.shortage=v.shortage; out.examples=v.examples.slice(0,2); }
  if (!out.restored) return "settings_changed";
  if (!v.complete) return reason || "incomplete";
  if (!reason && !out.descended && exit && (a.exit || Math.floor(mc.player.getPos().y)>ground)) {
    out.exit=exit;
    var travelError=walk(exit,0,20);
    if (travelError) { out.routeReason=travelError; return "descent_failed"; }
    out.descended=true;
  }
  return reason;
}
