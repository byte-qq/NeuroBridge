// Preview a relative structure or legacy plan without starting Baritone.
(function (args) {
  function origin() {
    var values = args.origin || [args.x, args.y, args.z];
    if (!Array.isArray(values) || values.length !== 3 || !values.every(function (n) { return typeof n === "number" && isFinite(n) && Math.floor(n) === n; })) {
      throw new Error("Provide integer x, y and z for the plan origin");
    }
    return values;
  }

  function tower() {
    var base = origin();
    var wall = args.wall || "minecraft:cobblestone";
    var trim = args.trim || "minecraft:cobbled_deepslate";
    var blocks = [];
    var clear = [];

    for (var y = 0; y <= 5; y++) {
      for (var x = 0; x < 5; x++) {
        for (var z = 0; z < 5; z++) {
          var sideX = x === 0 || x === 4;
          var sideZ = z === 0 || z === 4;
          var doorway = x === 0 && z === 2 && y < 2;
          var window = y === 4 && ((sideX && z === 2) || (sideZ && x === 2));
          if ((!sideX && !sideZ) || doorway || window) {
            clear.push([x, y, z]);
          } else {
            blocks.push([x, y, z, sideX && sideZ ? trim : wall]);
          }
        }
      }
    }

    var merlons = [[0,0], [2,0], [4,0], [0,4], [2,4], [4,4], [0,2], [4,2]];
    for (var i = 0; i < merlons.length; i++) {
      blocks.push([merlons[i][0], 6, merlons[i][1], trim]);
    }
    return mc.build.create(base, blocks, clear);
  }

  function pixelArt() {
    var base = origin();
    var rows = args.rows;
    var palette = args.palette;
    if (!Array.isArray(rows) || !rows.length || typeof rows[0] !== "string" || !rows[0].length ||
        !palette || typeof palette !== "object" || Array.isArray(palette)) {
      throw new Error("Provide a rectangular array of rows and a palette of glyphs to block IDs");
    }
    var blocks = [];
    for (var z = 0; z < rows.length; z++) {
      if (typeof rows[z] !== "string" || rows[z].length !== rows[0].length) {
        throw new Error("Pixel art rows must have equal width");
      }
      for (var x = 0; x < rows[z].length; x++) {
        var glyph = rows[z].charAt(x);
        if (glyph === ".") continue;
        if (!Object.prototype.hasOwnProperty.call(palette, glyph) || typeof palette[glyph] !== "string") {
          throw new Error("Missing block ID for glyph: " + glyph);
        }
        blocks.push([x, 0, z, palette[glyph]]);
      }
    }
    if (!blocks.length) throw new Error("The pattern contains no blocks");
    return mc.build.create(base, blocks);
  }

  // Inclusive boxes, single blocks and openings share one relative coordinate space.
  function structure() {
    var base = origin(), blocks = [], clear = [], cells = [], seen = {}, count = 0;
    function xyz(p) {
      if (!Array.isArray(p) || p.length !== 3 || !p.every(function(n) {
        return typeof n === "number" && Math.abs(n) <= 2048 && Math.floor(n) === n;
      })) throw Error("Expected three relative integers within +/-2048");
      return p;
    }
    function reserve(p) {
      var key = xyz(p).join(",");
      if (seen[key]) throw Error("Overlapping targets at " + key);
      seen[key] = true;
      if (++count > 2048) throw Error("Plan exceeds 2048 cells");
    }
    function add(p, raw, detail, props) {
      reserve(p);
      if (typeof raw !== "string" || !/^([a-z0-9_.-]+:)?[a-z0-9_./-]+$/.test(raw))
        throw Error("Expected a block ID");
      var id = raw.indexOf(":") < 0 ? "minecraft:" + raw : raw;
      if (id === "minecraft:air") { clear.push(p); return; }
      if (!detail && !/(_stairs|_slab|_door|_trapdoor|_fence|_fence_gate|_pane|_wall|:torch|_torch|:chest|:barrel|:furnace)$/.test(id)) {
        blocks.push(p.concat(id));
        return;
      }
      var state = props === undefined ? {} : props;
      if (!state || typeof state !== "object" || Array.isArray(state)) throw Error("Expected block properties");
      if (/_stairs$/.test(id) && (!/^(north|south|east|west)$/.test(state.facing) || !/^(bottom|top)$/.test(state.half)))
        throw Error("Specify stair facing and half");
      if (/_slab$/.test(id) && !/^(bottom|top|double)$/.test(state.type)) throw Error("Specify slab type");
      if (/_door$/.test(id)) reserve([p[0],p[1]+1,p[2]]);
      cells.push([base[0]+p[0],base[1]+p[1],base[2]+p[2],id,state]);
      if (cells.length > 64) throw Error("Split details into batches of at most 64");
    }
    function rows(key, fn) {
      if (args[key] === undefined) return;
      if (!Array.isArray(args[key])) throw Error("Expected array: " + key);
      args[key].forEach(fn);
    }
    rows("boxes", function(b) {
      if (!Array.isArray(b) || b.length !== 3) throw Error("Expected [from,to,id]");
      var lo = xyz(b[0]), hi = xyz(b[1]);
      for (var k=0;k<3;k++) if (lo[k]>hi[k]) throw Error("Reversed box bounds");
      for (var y=lo[1];y<=hi[1];y++) for (var z=lo[2];z<=hi[2];z++)
        for (var x=lo[0];x<=hi[0];x++) add([x,y,z],b[2],false);
    });
    function row(r, detail) {
      if (!Array.isArray(r) || r.length<4 || r.length>5) throw Error("Expected [dx,dy,dz,id,properties?]");
      add(r.slice(0,3),r[3],detail || r.length===5,r[4]);
    }
    rows("blocks",function(r){row(r,false);});
    rows("details",function(r){row(r,true);});
    rows("keepClear",function(p){reserve(p);clear.push(p);});
    if (!blocks.length && !cells.length) throw Error("No build targets");
    cells.sort(function(a,b){return a[1]-b[1];});
    var result = {ok:true,fullBlocks:blocks.length,openings:clear.length,details:cells.length};
    if (cells.length) result.fit = {cells:cells,place:false,inventory:false};
    if (blocks.length) {
      var made = mc.build.create(base,blocks,clear);
      if (!made.planId) return made;
      result.planId = made.planId;
      result.preview = mc.build.preview(made.planId);
      result.ok = result.preview.ok === true;
    } else if (clear.length) {
      throw Error("keepClear requires a full block plan");
    }
    return result;
  }

  // Survey first. Compute the footprint including negative offsets and reserved openings.
  if (args.terrain) {
    if (typeof args.terrain!=="object" || Array.isArray(args.terrain) || args.origin ||
        args.kind && args.kind!=="structure" || ["x","y","z"].some(function(k){return typeof args[k]==="number";}))
      throw Error("Use terrain instead of a fixed structure origin");
    var min=[Infinity,Infinity,Infinity], max=[-Infinity,-Infinity,-Infinity];
    var include=function(p) {
      if (!Array.isArray(p) || p.length<3) throw Error("Expected XYZ offsets");
      for (var k=0;k<3;k++) {
        if (!Number.isInteger(p[k]) || Math.abs(p[k])>2048) throw Error("Invalid offset");
        min[k]=Math.min(min[k],p[k]); max[k]=Math.max(max[k],p[k]);
      }
    };
    (args.boxes||[]).forEach(function(b){include(b[0]); include(b[1]);});
    ["blocks","details","keepClear"].forEach(function(k){(args[k]||[]).forEach(include);});
    if (!isFinite(min[0])) throw Error("Expected a relative plan");
    var options=args.terrain;
    options.width=max[0]-min[0]+1;
    options.length=max[2]-min[2]+1;
    options.map=false;
    var scan=mc.world.scanTerrain(JSON.stringify(options));
    if (typeof scan==="string") scan=JSON.parse(scan);
    if (!scan.ok) return JSON.stringify(scan);
    var site=scan.candidates[0];
    if (!site) return JSON.stringify({ok:false,reason:"no_site",unknown:scan.unknown,features:scan.features});
    args.origin=[site.x-min[0],site.y-min[1],site.z-min[2]];
    var plan=structure();
    plan.origin=args.origin;
    plan.site=site;
    return JSON.stringify(plan);
  }

  var created;
  switch (args.kind || 'structure') {
    case 'structure':
      return JSON.stringify(structure());
    case "tower":
      created = tower();
      break;
    case "pixel":
      created = pixelArt();
      break;
    case "road":
      created = mc.build.road(args.points, args.width, args.maxFill, { flush: args.flush === true });
      break;
    default:
      throw new Error("Choose kind=structure, kind=tower, kind=pixel, or kind=road");
  }

  return JSON.stringify(created.planId ? mc.build.preview(created.planId) : created);
})(typeof ARGS === "undefined" ? {} : ARGS);
