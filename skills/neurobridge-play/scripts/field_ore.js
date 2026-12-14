(function(a){
var names=["allowBreak","allowPlace","failureTimeoutMS"],wanted=["true","true","2000"];
function read(){return names.map(function(k){return String(br.setting(k))})}
function count(){return mc.inv.countItem(a.item)}
var old=read(),start=count(),hp=mc.player.getHealth(),out={before:start},own=false,i=0;
if(!br.isIdle()||String(br.setting("allowBreakAnyway"))!=="[]"||!/^(true|false)$/.test(old[0])||!/^(true|false)$/.test(old[1])||!/^\d+$/.test(old[2])||mc.gui.isOpen()||!(a.until>start&&a.until<=64)||!(a.seconds>=1&&a.seconds%1===0&&a.seconds<=180))throw Error("preconditions");
try{
for(i=0;i<3;i++)br.setting(names[i],i===2?2000:true);
if(String(read())!==String(wanted))throw Error("settings");
own=br.mine(a.block,a.until,a.seconds);
if(!own)throw Error("mine rejected");
for(var t=0;t<a.seconds*4;t++){
mc.waitTick(5);
if(count()>=a.until){out.reason="target";break}
if(mc.player.getHealth()<hp||mc.gui.isOpen()){out.reason="interrupted";break}
if(t>12&&br.isIdle()){out.reason="idle";break}
}
if(!out.reason)out.reason="timeout";
}finally{
if(own&&!br.isIdle()){br.cancelOwned();mc.waitTick(5)}
for(var j=0;j<i;j++)if(String(br.setting(names[j]))===wanted[j]&&old[j]!==wanted[j])br.setting(names[j],j===2?Number(old[j]):old[j]==="true");
out.restored=String(read())===String(old);out.idle=br.isIdle()
}
out.after=count();out.ok=out.after>=a.until&&out.idle&&out.restored;out.pos=mc.player.getPos();return JSON.stringify(out)
})(ARGS)
