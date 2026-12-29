const fs=require("node:fs");
const path=require("node:path");
const {createHash}=require("node:crypto");
const {assertNotDisposableBuildPath}=require("./endpoint.cjs");
const digest=data=>createHash("sha256").update(data).digest("hex");

function catalog(directory,endpoint,file=path.join(__dirname,"catalog.json"),
                 skill=path.join(__dirname,"..","SKILL.md")) {
  function compatible(version) {
    if (!version) return false;
    if (!fs.existsSync(skill)) return true;
    const match=fs.readFileSync(skill,"utf8").match(/NeuroBridge (\d+\.\d+\.\d+[-.\w]*\b)/);
    return match?.[1]===version;
  }
  const pin=directory && path.join(directory,"catalog-"+digest(JSON.stringify(endpoint)).slice(0,20)+".json");
  function load(hash) {
    try {
      const contents=fs.readFileSync(file);
      if (digest(contents)!==hash) return;
      const tools=JSON.parse(contents);
      if (Array.isArray(tools) && tools.length && tools.every(t=>t.name && t.inputSchema)) return tools;
    } catch { /* Missing or damaged files fall back to the server. */ }
  }
  return {
    sync({version,catalogHash}) {
      if (!pin) return false;
      assertNotDisposableBuildPath(directory,"catalog pin");
      fs.mkdirSync(directory,{recursive:true});
      const ok=compatible(version) && !!load(catalogHash);
      fs.writeFileSync(pin,JSON.stringify(ok?{version,catalogHash}:{legacy:!catalogHash}));
      return ok;
    },
    legacy() {
      if (!pin) return false;
      try { return JSON.parse(fs.readFileSync(pin)).legacy===true; }
      catch { return false; }
    },
    read() {
      if (!pin) return;
      try {
        const {version,catalogHash}=JSON.parse(fs.readFileSync(pin));
        if (compatible(version)) return load(catalogHash);
      } catch { return; }
    }
  };
}

function search(tools,query,full) {
  const words=query.toLowerCase().split(/\s+/).filter(Boolean);
  return tools.filter(t=>words.every(w=>[t.name,t.description,...Object.keys(t.inputSchema.properties||{})]
    .join(" ").toLowerCase().includes(w))).map(t=>full?t:{
      name:t.name, purpose:t.description, args:Object.keys(t.inputSchema.properties||{}),
      example:({
        "inv/furnaceLoad":"fload minecraft:raw_iron 10 minecraft:coal",
        "procedure/flow":"play sequence --file plan.json",
        "world/snapshot":"snap",
        "baritone/status":"bstatus path=true",
        "script/library":"lib info NAME",
        "health":"health --fields hp,breath"
      })[t.name] || "list "+t.name
    });
}
module.exports={catalog,search};
