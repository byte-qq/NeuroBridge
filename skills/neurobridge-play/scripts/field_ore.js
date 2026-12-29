(function(a){
var names=["allowBreak","allowPlace","failureTimeoutMS"];
function read(){return names.map(function(k){return String(br.setting(k));});}
function count(){return mc.inv.countItem(a.item);}
var old=read(),start=count(),hp=mc.player.getHealth(),out={before:start,restored:false},own=false,scope=null,closed=null;
if(!br.isIdle()||String(br.setting("allowBreakAnyway"))!=="[]"||!/^(true|false)$/.test(old[0])||!/^(true|false)$/.test(old[1])||!/^\d+$/.test(old[2])||mc.gui.isOpen()||!(a.until>start&&a.until<=64)||!(a.seconds>=1&&a.seconds%1===0&&a.seconds<=180))throw Error("preconditions");
if(typeof br.enterScopedSettings!=="function"||typeof br.exitScopedSettings!=="function"){
out.ok=false;out.reason="api_unavailable";out.restored=true;out.idle=br.isIdle();out.after=start;out.pos=mc.player.getPos();return JSON.stringify(out);
}
try{
scope=br.enterScopedSettings("excavate");
if(!scope||!scope.ok){
out.reason=(scope&&scope.reason)||"settings";
out.restored=!!(scope&&scope.restored);
if(scope&&scope.conflicts&&scope.conflicts.length)out.conflicts=scope.conflicts;
if(scope&&scope.failed&&scope.failed.length)out.failed=scope.failed;
out.idle=br.isIdle();out.after=count();out.ok=false;out.pos=mc.player.getPos();return JSON.stringify(out);
}
own=br.mine(a.block,a.until,a.seconds);
if(!own)throw Error("mine rejected");
for(var t=0;t<a.seconds*4;t++){
mc.waitTick(5);
if(count()>=a.until){out.reason="target";break;}
if(mc.player.getHealth()<hp||mc.gui.isOpen()){out.reason="interrupted";break;}
if(t>12&&br.isIdle()){out.reason="idle";break;}
}
if(!out.reason)out.reason="timeout";
}finally{
if(own&&!br.isIdle()){br.cancelOwned();mc.waitTick(5);}
if(scope&&scope.ok){
try{closed=br.exitScopedSettings(scope.token);}catch(e){closed={ok:false,restored:false,failed:["exit_error"]};}
out.restored=!!(closed&&closed.restored);
if(closed&&closed.conflicts&&closed.conflicts.length)out.conflicts=closed.conflicts;
if(closed&&closed.failed&&closed.failed.length)out.failed=closed.failed;
}
out.idle=br.isIdle();
}
out.after=count();out.ok=out.after>=a.until&&out.idle&&out.restored;out.pos=mc.player.getPos();return JSON.stringify(out);
})(ARGS)
