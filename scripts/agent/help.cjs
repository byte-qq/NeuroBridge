const fs = require("node:fs");
const path = require("node:path");

// Local, targeted reference. No MCP connection or source checkout required.
const api = [
  "mc.player.getVehicle() -> {mounted,id?,type?,boat?,driver?,yaw?,speed?,inWater?}. Horizontal blocks/tick. See help boat.",
  "mc.world.scanTerrain(JSON.stringify({origin:[x,y,z],radius:8,width:5,length:5})) -> JSON string, see help terrain.",
  "mc.player.landing(x,y,z,radius,maxDy,allowWater,search) -> {ok,pos,reason,footing?,target?}. Prefer play route.",
  "mc.inv.furnaceLoad(input,count,fuel?,fuelCount?) in open furnace. Omit fuelCount for batch sizing. Explicit count adds exactly that much. Check furnaceStatus before furnaceTake.",
  "mc.inv.getAllItems() -> stacks with slot,id,count. Hotbar 0..8, backpack 9..35, armor 36..39, offhand 40.",
  "mc.inv.getItemInSlot(slot) -> stack. Player inventory index, not menu slot.",
  "mc.inv.getItemInHand() / mc.inv.getItemOffhand() -> held stacks. Check id before clicking.",
  "mc.inv.selectHotbar(slotOrId) -> boolean. Does not pull from backpack.",
  "mc.inv.refillSlot(hotbarSlot,id,expectedId,exchange?) -> {ok,reason}. Empty expectedId for an empty slot. Explicit true permits checked swaps with tools.",
  "br.approachBlock(x,y,z,seconds?) -> boolean. Library scripts only. Tries supported sides without breaking or placing.",
  "mc.inv.equipOffhand(id) -> boolean. Verify mc.inv.getItemOffhand().id.",
  "mc.inv.countItem(id) -> count. Compare before and after a transfer.",
  "mc.inv.getContainerType() -> menu id. Verify the opened station.",
  "mc.inv.quickMoveItem(menuSlot) uses the current menu slot. Verify inventory and armor after moving.",
  "mc.world.getBlock(x,y,z) -> namespaced id. Unloaded is unknown, not air.",
  "mc.world.getBlockInfo(x,y,z) -> state. Use @field_scan for multiple cells.",
  "mc.world.findBlocks(id,radius,limit) -> {blocks:[{x,y,z,...}]}. Check errors and reach.",
  "mc.world.getNearbyEntities(radius=16) -> nearby entities. Recheck the target before interaction.",
  "mc.player.getPos() -> {x,y,z}. Floor for block coordinates.",
  "mc.player.canInteract(x,y,z) -> {ok,reason}. Check obstruction before clicking.",
  "mc.player.interactBlock(x,y,z) -> {ok,reason}. Empty bucket targets a source. Avoid holding buckets at stations.",
  "mc.player.pourWaterAt(x,y,z) -> {ok,reason}. beta.5 water bucket onto the floor of a free cell. Prefer @field_water.",
  "mc.player.useItem(slot=-1,sneak=false) -> {ok,reason}. Uses current aim. Avoid for irrigation.",
  "mc.player.lookAt(x,y,z) aims at world coordinates. For a block center add 0.5.",
  "mc.player.breakBlockAt(x,y,z,minDurability,expectedId) -> {ok,reason}. Verify block and pickup separately.",
  "mc.player.attackEntity(entityId) -> {ok,reason}. Check reach and cooldown. A hit does not confirm a drop.",
  "br.isIdle() -> boolean. Verify the goal separately.",
  "br.settings(...names) -> string values. br.setting(name,value) writes. Restore temporary changes.",
  "br.gotoNear(x,y,z,radius) starts navigation. Prefer play route for protected travel.",
  "br.waitUntil(seconds,stallSeconds,true) -> {ok,reason}. br.cancelOwned() only for your own path.",
  "mc.waitTick(ticks) waits game ticks. Prefer event waits for long operations."
];
const topics = {
  exit:["gameplay","Mine exit"], scan:["gameplay","Field scan"], quick:["gameplay","Quick commands"],
  catalog:["gameplay","Local catalog"],
  sequence:["gameplay","Sequence"], gather:["gameplay","Sequence"], smelt:["gameplay","Split smelting"],
  plan:["gameplay","Production preview"], materials:["gameplay","Materials"],
  fish:["gameplay","Routine actions"], drops:["gameplay","Routine actions"],
  eat:["gameplay","Routine actions"], sleep:["gameplay","Routine actions"], watch:["gameplay","Routine actions"], store:["gameplay","Sequence"],
  terrain:["gameplay","Terrain"], route:["gameplay","Route"], boat:["gameplay","Boat"], travel:["gameplay","Travel"], build:["gameplay","Build"], fit:["gameplay","Fit"],
  iron:["gameplay","Iron"], farm:["gameplay","Farm"],
  flow:["flow","Run a private single-player task"], recovery:["flow","Recover with the original UUID"],
  library:["script-library","Contract"], wait:["script-library","Background runs"],
  compact:["agent-cli","Compact output"], water:["gameplay","Water"], points:["gameplay","Points"],
  start:["gameplay","Start"], baritone:["field-guide","Baritone"], slots:["field-guide","Slots"],
  navigation:["field-guide","Navigation"], survival:["field-guide","Survival scripts"]
};
function lookup(cmd,args) {
  const q = args.join(" ").toLowerCase();
  if (cmd === "api") {
    const matches = api.filter(line => line.toLowerCase().includes(q));
    if (!matches.length) throw Error("No local API entry. Try api inv, api player or help survival.");
    return console.log(matches.join("\n"));
  }
  if (!Object.hasOwn(topics,q)) return console.log("help " + Object.keys(topics).join("|") + " or api METHOD");
  const [file,heading] = topics[q];
  const folder = fs.existsSync(path.resolve(__dirname,"../references")) ? "../references" :
    file === "field-guide" ? "../../skills/neurobridge-play/references" : "../../docs";
  const doc = fs.readFileSync(path.resolve(__dirname,folder,file+".md"),"utf8");
  const section = doc.split(/(?=^## )/m).find(s=>s.startsWith("## "+heading));
  if (!section) throw Error("Missing help section: "+heading);
  console.log(section.trim());
}
module.exports = {lookup,topics};
